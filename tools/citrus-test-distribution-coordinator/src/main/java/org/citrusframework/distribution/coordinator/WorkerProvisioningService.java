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

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;

import org.citrusframework.distribution.model.ManagedSessionReceipt;
import org.citrusframework.distribution.model.WorkerDemandRequest;
import org.citrusframework.distribution.provisioning.WorkerProvisioner;
import org.citrusframework.distribution.provisioning.WorkerReservation;
import org.citrusframework.distribution.store.JdbcWorkerReservationStore;
import org.citrusframework.distribution.store.JdbcWorkerReservationStore.Demand;
import org.citrusframework.distribution.store.JdbcWorkerReservationStore.Placement;
import org.citrusframework.distribution.store.JdbcWorkerReservationStore.Slot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Reconciles durable demand with the provider ledger. External I/O always follows the admission transaction. */
final class WorkerProvisioningService {

    private static final Logger LOG = LoggerFactory.getLogger(WorkerProvisioningService.class);
    private final JdbcWorkerReservationStore ledger;
    private final Function<String, WorkerProvisioner> providers;
    private final PoolUsePolicy policy;
    private final LongSupplier clock;
    private final long grace;

    WorkerProvisioningService(JdbcWorkerReservationStore ledger, Function<String, WorkerProvisioner> providers,
                              PoolUsePolicy policy, LongSupplier clock, long grace) {
        this.ledger = ledger;
        this.providers = providers;
        this.policy = policy;
        this.clock = clock;
        this.grace = grace;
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
        List<Demand> demands = new ArrayList<>();
        for (Placement p : ledger.sessions()) {
            if (!ledger.expire(p.sessionId(), now, grace) && policy.allows(p.receipt().poolId(), p.launcherId())) {
                live.put(p.sessionId(), p);
                demands.addAll(ledger.demand(p, now));
            }
        }

        Map<String, Integer> desired = new HashMap<>();
        demands.forEach(d -> desired.merge(d.session(), d.count(), Math::addExact));
        var held = new HashMap<String, Integer>();
        for (Slot slot : ledger.outstanding()) {
            String session = slot.reservation().sessionId();
            int position = slot.releaseRequested() ? 0 : held.merge(session, 1, Integer::sum);
            if (!live.containsKey(session) || ("ESTIMATED".equals(slot.tier()) && position > desired.getOrDefault(session, 0))) {
                ledger.requestRelease(slot.reservation().reservationId(), now);
            }
        }
        List<Slot> existing = ledger.outstanding();
        // Lookup or cancel previously sent jobs before sizing the next round.
        existing.stream().filter(Slot::dispatchClaimed).forEach(slot -> observe(slot, now));
        allocate(demands, live, now);
        for (Slot slot : ledger.outstanding()) {
            if (slot.dispatchClaimed() || !live.containsKey(slot.reservation().sessionId())) continue;
            try {
                providers.apply(slot.providerId());
            } catch (IllegalStateException unavailable) {
                continue;
            }
            if (ledger.claimDispatch(slot.reservation().reservationId(), now)) {
                observe(slot, now);
            }
        }
    }

    private void observe(Slot slot, long now) {
        var lookup = new WorkerReservation.Lookup(slot.reservation(), slot.handle());
        WorkerReservation.Result observation;
        try {
            var provider = providers.apply(slot.providerId());
            if (slot.releaseRequested()) {
                observation = provider.release(lookup);
            } else if (slot.dispatchClaimed()) {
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

    private void allocate(List<Demand> demands, Map<String, Placement> sessions, long now) {
        // An existing slot belongs to one build. Adopt it against that build's highest-priority demand first.
        var slots = ledger.outstanding();
        Map<String, Integer> reusable = new HashMap<>();
        slots.stream().filter(s -> !s.releaseRequested()).forEach(s -> reusable.merge(s.reservation().sessionId(), 1, Integer::sum));
        var pending = new ArrayList<Demand>();
        demands.sort(Comparator.comparingInt((Demand d) -> priority(d.tier())).thenComparingLong(Demand::since)
                .thenComparing(Demand::session).thenComparing(Demand::operation));
        for (Demand demand : demands) {
            int adopted = Math.min(demand.count(), reusable.getOrDefault(demand.session(), 0));
            reusable.merge(demand.session(), -adopted, Integer::sum);
            if (demand.count() > adopted) {
                pending.add(new Demand(demand.session(), demand.operation(), demand.tier(), demand.count() - adopted,
                        demand.since(), demand.requirements()));
            }
        }
        for (String tier : List.of("ACCEPTED", "ESTIMATED", "PREWARM")) {
            var round = new ArrayList<>(pending.stream().filter(d -> d.tier().equals(tier)).toList());
            while (!round.isEmpty()) {
                var next = new ArrayList<Demand>();
                var visited = new java.util.HashSet<String>();
                for (Demand d : round) {
                    if (!visited.add(d.session())) {
                        next.add(d);
                        continue;
                    }
                    if (ledger.reserve(UUID.randomUUID().toString(), d.session(), d.operation(), tier, d.requirements(), now)) {
                        if (d.count() > 1) {
                            next.add(new Demand(d.session(), d.operation(), tier, d.count() - 1, d.since(), d.requirements()));
                        }
                    } else if ("ACCEPTED".equals(tier)) {
                        reclaim(sessions.get(d.session()).receipt().poolId(), demands, now);
                    }
                }
                round = next;
            }
        }
    }

    private void reclaim(String poolId, List<Demand> demands, long now) {
        var slots = ledger.outstanding().stream().filter(s -> poolId.equals(s.reservation().poolId())).toList();
        if (slots.stream().anyMatch(Slot::releaseRequested)) {
            return;
        }
        slots.stream().filter(s -> priority(s.tier()) > 0)
                .filter(s -> demands.stream().noneMatch(d -> d.session().equals(s.reservation().sessionId()) && priority(d.tier()) == 0))
                .sorted(Comparator.comparingInt((Slot s) -> priority(s.tier())).thenComparingLong(Slot::createdAt)
                        .reversed().thenComparing(s -> s.reservation().reservationId()))
                .findFirst().ifPresent(s -> ledger.reclaimSpeculative(s.reservation().reservationId(), now));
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
