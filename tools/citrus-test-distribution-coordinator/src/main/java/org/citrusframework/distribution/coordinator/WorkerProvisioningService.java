/*
 * Copyright the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.citrusframework.distribution.coordinator;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

import org.citrusframework.distribution.model.ManagedSessionReceipt;
import org.citrusframework.distribution.model.WorkerDemandRequest;
import org.citrusframework.distribution.provisioning.WorkerProvisioner;
import org.citrusframework.distribution.provisioning.WorkerReservation;
import org.citrusframework.distribution.store.JdbcWorkerReservationStore;
import org.citrusframework.distribution.store.JdbcWorkerReservationStore.BorrowedSlots;
import org.citrusframework.distribution.store.JdbcWorkerReservationStore.Demand;
import org.citrusframework.distribution.store.JdbcWorkerReservationStore.Placement;
import org.citrusframework.distribution.store.JdbcWorkerReservationStore.Slot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Reconciles durable demand with the provider ledger. External I/O always follows the admission transaction. */
final class WorkerProvisioningService {

    private static final Logger LOG = LoggerFactory.getLogger(WorkerProvisioningService.class);
    private static final long WORKFLOW_EXIT_GRACE_MS = Duration.ofMinutes(1).toMillis();
    private final JdbcWorkerReservationStore ledger;
    private final Function<String, WorkerProvisioner> providers;
    private final PoolUsePolicy policy;
    private final LongSupplier clock;
    private final long grace;
    private final Consumer<String> drainReservation;

    WorkerProvisioningService(JdbcWorkerReservationStore ledger, Function<String, WorkerProvisioner> providers,
                              PoolUsePolicy policy, LongSupplier clock, long grace, Consumer<String> drainReservation) {
        this.ledger = ledger;
        this.providers = providers;
        this.policy = policy;
        this.clock = clock;
        this.grace = grace;
        this.drainReservation = drainReservation;
    }

    ManagedSessionReceipt receipt(String session) {
        Placement p = ledger.placement(session);
        return p == null ? null : p.receipt();
    }

    void notice(String session, String submission, WorkerDemandRequest request) {
        Placement p = ledger.placement(session);
        if (p == null) throw new IllegalArgumentException("Worker demand requires a managed session");
        policy.require(p.receipt().poolId(), p.launcherId());
        ledger.notice(session, submission, request, clock.getAsLong());
    }

    void prewarm(String session) {
        Placement p = ledger.placement(session);
        policy.require(p.receipt().poolId(), p.launcherId());
        ledger.prewarm(session, clock.getAsLong());
    }

    synchronized void reconcile() {
        long now = clock.getAsLong();
        Map<String, Placement> live = new HashMap<>();
        for (Placement p : ledger.sessions()) {
            if (!ledger.expire(p.sessionId(), now, grace) && policy.allows(p.receipt().poolId(), p.launcherId())) {
                live.put(p.sessionId(), p);
            }
        }

        for (Slot slot : ledger.outstanding()) {
            if (!live.containsKey(slot.reservation().sessionId())) {
                ledger.requestRelease(slot.reservation().reservationId(), now);
            }
        }
        // Provider calls can block. Observe them before reading demand and outside the drain/admission lock.
        ledger.outstanding().stream().filter(Slot::dispatchClaimed).filter(slot -> now >= slot.nextRetryAt())
                .forEach(slot -> observe(slot, now));
        // A sibling claim would change both demand and occupied slots. Hold its monitor through admission.
        synchronized (ledger) {
            planCapacity(live, now);
        }
        for (Slot slot : ledger.outstanding()) {
            if (now < slot.nextRetryAt() || slot.dispatchClaimed() || !live.containsKey(slot.reservation().sessionId())) continue;
            WorkerProvisioner provider;
            try {
                provider = providers.apply(slot.providerId());
            } catch (IllegalStateException unavailable) {
                continue;
            }
            if (ledger.claimDispatch(slot, provider.requiresPoolRegistrationKey(), now)) {
                observe(slot, now);
            }
        }
    }

    private void planCapacity(Map<String, Placement> live, long now) {
        List<Demand> demands = new ArrayList<>();
        for (Placement placement : live.values()) {
            demands.addAll(ledger.demand(placement, now));
        }
        Map<String, Integer> desired = new HashMap<>();
        Map<String, Integer> isolated = new HashMap<>();
        for (Demand d : demands) {
            desired.merge(d.session(), d.count(), Math::addExact);
            isolated.merge(d.session(), d.isolatedCount(), Math::addExact);
        }
        var borrowed = ledger.borrowedSlots();
        var outstanding = ledger.outstanding();
        var desiredIsolated = new HashMap<>(isolated);
        for (Slot slot : outstanding) {
            String session = slot.reservation().sessionId();
            var occupied = borrowed.get(slot.reservation().reservationId());
            if (occupied != null && slot.offersCapacity() && live.containsKey(session)) {
                desired.merge(session, occupied.count(), Math::addExact);
                if (occupied.isolated()) desiredIsolated.merge(session, 1, Math::addExact);
            }
        }
        desired.replaceAll((session, count) -> runnersNeeded(count, desiredIsolated.getOrDefault(session, 0), live.get(session)));
        var held = new HashMap<String, Integer>();
        for (Slot slot : outstanding) {
            String session = slot.reservation().sessionId();
            int position = slot.offersCapacity() ? held.merge(session, 1, Integer::sum) : 0;
            if ("ESTIMATED".equals(slot.tier()) && position > desired.getOrDefault(session, 0)) {
                ledger.reclaimSpeculative(slot.reservation().reservationId(), now);
            }
        }
        allocate(demands, live, isolated, borrowed, now);
    }

    synchronized void reconcileReservation(String id, String actor) {
        var slot = ledger.outstanding().stream().filter(s -> s.reservation().reservationId().equals(id))
                .findFirst().orElseThrow(() -> new java.util.NoSuchElementException("Unknown outstanding reservation"));
        long now = clock.getAsLong();
        ledger.recordReconciliation(slot, actor, now);
        if (slot.dispatchClaimed()) observe(slot, now);
    }

    private void observe(Slot slot, long now) {
        var lookup = new WorkerReservation.Lookup(slot.reservation(), slot.handle(),
                slot.dispatchClaimed() ? Instant.ofEpochMilli(slot.dispatchClaimedAt()) : null);
        WorkerReservation.Result observation;
        try {
            var provider = providers.apply(slot.providerId());
            if (slot.releaseRequested() && !slot.cancellationAccepted()) {
                if (slot.sessionCompleted() && slot.registeredAt() != null
                        && now - slot.releaseRequestedAt() < WORKFLOW_EXIT_GRACE_MS) {
                    notifyDrainingWorker(slot.reservation().reservationId());
                    observation = provider.lookup(lookup);
                } else {
                    observation = provider.release(lookup);
                }
            } else if (slot.dispatchClaimed()) {
                if (slot.operatorDraining() && !slot.releaseRequested()) {
                    notifyDrainingWorker(slot.reservation().reservationId());
                }
                observation = provider.lookup(lookup);
            } else {
                observation = provider.request(slot.reservation());
            }
        } catch (RuntimeException e) {
            LOG.warn("Worker provider {} could not reconcile reservation {} ({})",
                    slot.providerId(), slot.reservation().reservationId(), e.getClass().getSimpleName());
            observation = new WorkerReservation.Result(WorkerReservation.State.UNKNOWN, slot.handle(), "", Instant.ofEpochMilli(now));
        }
        ledger.observe(slot.reservation().reservationId(), UUID.randomUUID().toString(), observation);
    }

    private void notifyDrainingWorker(String reservationId) {
        try {
            drainReservation.accept(reservationId);
        } catch (RuntimeException e) {
            // A dead socket can precede provider termination. Always check the provider's state.
            LOG.warn("Could not notify draining worker for reservation {} ({})", reservationId, e.getClass().getSimpleName());
        }
    }

    private void allocate(List<Demand> demands, Map<String, Placement> sessions, Map<String, Integer> isolated,
                          Map<String, BorrowedSlots> borrowed, long now) {
        Map<String, List<RunnerCapacity>> reusable = new HashMap<>();
        for (Slot slot : ledger.outstanding()) {
            if (slot.offersCapacity()) {
                var reservation = slot.reservation();
                addRunner(reusable, isolated, reservation.sessionId(), reservation.reservationId(), slot.operationId(),
                        WorkerReservation.maxSlotsPerWorker(reservation.settings()),
                        borrowed.getOrDefault(reservation.reservationId(), BorrowedSlots.NONE));
            }
        }
        for (String tier : List.of("ACCEPTED", "ESTIMATED", "PREWARM")) {
            var round = new ArrayList<>(demands.stream().filter(d -> d.tier().equals(tier)).toList());
            if (round.isEmpty()) continue;
            var last = ledger.lastAdmissions(tier);
            round.sort(Comparator.comparingLong((Demand d) -> Math.max(d.since(), last.getOrDefault(d.session(), 0L)))
                    .thenComparing(d -> last.containsKey(d.session())).thenComparingLong(Demand::since)
                    .thenComparing(Demand::session).thenComparing(Demand::operation));
            var blocked = new HashMap<String, Integer>();
            var blockedIsolated = new HashMap<String, Integer>();
            while (!round.isEmpty()) {
                var next = new ArrayList<Demand>();
                var visited = new java.util.HashSet<String>();
                for (Demand d : round) {
                    if (!visited.add(d.session())) {
                        next.add(d);
                        continue;
                    }
                    Placement session = sessions.get(d.session());
                    var runners = reusable.computeIfAbsent(d.session(), key -> new ArrayList<>());
                    int remaining = d.count();
                    int remainingIsolated = d.isolatedCount();
                    for (RunnerCapacity runner : runners) {
                        int isolatedTaken = runner.takeIsolated(remainingIsolated);
                        int taken = isolatedTaken + runner.takeOrdinary(remaining - remainingIsolated);
                        if (taken > 0 && !runner.operation.equals(d.operation())) {
                            ledger.linkReused(runner.id, d.operation(), now);
                        }
                        remaining -= taken;
                        remainingIsolated -= isolatedTaken;
                        if (remaining == 0) break;
                    }
                    if (remaining == 0) continue;
                    String id = UUID.randomUUID().toString();
                    if (ledger.reserve(id, d.session(), d.operation(), tier, d.requirements(), now)) {
                        var runner = addRunner(reusable, isolated, d.session(), id, d.operation(),
                                session.config().maxSlotsPerWorker(), BorrowedSlots.NONE);
                        int isolatedTaken = runner.takeIsolated(remainingIsolated);
                        remaining -= isolatedTaken + runner.takeOrdinary(remaining - remainingIsolated);
                        if (remaining > 0) {
                            next.add(new Demand(d.session(), d.operation(), tier, remaining, d.since(),
                                    d.requirements(), remainingIsolated - isolatedTaken));
                        }
                    } else if ("ACCEPTED".equals(tier)) {
                        blocked.merge(d.session(), remaining, Math::addExact);
                        blockedIsolated.merge(d.session(), remainingIsolated, Math::addExact);
                    }
                }
                round = next;
            }
            var blockedByPool = new HashMap<String, Integer>();
            blocked.forEach((id, count) -> {
                var session = sessions.get(id);
                blockedByPool.merge(session.receipt().poolId(), runnersNeeded(count, blockedIsolated.get(id), session), Math::addExact);
            });
            blockedByPool.forEach((pool, count) -> reclaim(pool, count, demands, now));
        }
    }

    private static int runnersNeeded(int batches, int isolated, Placement session) {
        return Math.max(isolated, Math.ceilDiv(batches, session.config().maxSlotsPerWorker()));
    }

    private static RunnerCapacity addRunner(Map<String, List<RunnerCapacity>> bySession, Map<String, Integer> isolated,
                                            String session, String id, String operation, int slots, BorrowedSlots borrowed) {
        var runners = bySession.computeIfAbsent(session, key -> new ArrayList<>());
        // An isolated sibling batch already occupies this runner's only isolation slot.
        int available = Math.max(0, slots - borrowed.count());
        int isolatedSlots = 0;
        if (available > 0 && !borrowed.isolated() && isolated.getOrDefault(session, 0) > 0) {
            isolatedSlots = 1;
            isolated.put(session, isolated.get(session) - 1);
        }
        var runner = new RunnerCapacity(id, operation, isolatedSlots, available - isolatedSlots);
        runners.add(runner);
        return runner;
    }

    private static final class RunnerCapacity {
        final String id;
        final String operation;
        int isolated;
        int ordinary;

        RunnerCapacity(String id, String operation, int isolated, int ordinary) {
            this.id = id;
            this.operation = operation;
            this.isolated = isolated;
            this.ordinary = ordinary;
        }

        int takeIsolated(int count) {
            int taken = Math.min(isolated, count);
            isolated -= taken;
            return taken;
        }

        int takeOrdinary(int count) {
            int taken = Math.min(ordinary, count);
            ordinary -= taken;
            return taken;
        }
    }

    private void reclaim(String poolId, int count, List<Demand> demands, long now) {
        var slots = ledger.outstanding().stream().filter(s -> poolId.equals(s.reservation().poolId())).toList();
        long needed = count - slots.stream().filter(Slot::releaseRequested).count();
        if (needed <= 0) return;
        var candidates = slots.stream().filter(s -> s.offersCapacity() && priority(s.tier()) > 0)
                .filter(s -> demands.stream().noneMatch(d -> d.session().equals(s.reservation().sessionId()) && priority(d.tier()) == 0))
                .sorted(Comparator.comparingInt((Slot s) -> priority(s.tier())).thenComparingLong(Slot::createdAt)
                        .reversed().thenComparing(s -> s.reservation().reservationId()))
                .toList();
        for (var candidate : candidates) {
            if (ledger.reclaimSpeculative(candidate.reservation().reservationId(), now) && --needed == 0) break;
        }
    }

    private static int priority(String tier) {
        return switch (tier) {
            case "ACCEPTED" -> 0;
            case "ESTIMATED" -> 1;
            case "PREWARM" -> 2;
            default -> throw new IllegalArgumentException("Unknown worker demand tier");
        };
    }
}
