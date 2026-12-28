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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;

import org.citrusframework.distribution.model.AgentPoolRecord;
import org.citrusframework.distribution.model.PoolDemand;
import org.citrusframework.distribution.scheduler.CapabilityMatcher;

/**
 * Works out how many workers each independently managed pool needs. Every waiting partition counts for at most one
 * pool, so autoscalers reading different pools never start workers for the same work twice.
 */
final class PoolDemandCalculator {

    /**
     * @param reported          built-ins of the pool's newest worker, or null if none is known
     * @param newestIsConnected whether one of {@code workers} has these built-ins, so they are not from before an upgrade
     */
    record Pool(AgentPoolRecord pool, Map<String, String> reported, boolean newestIsConnected, int runningPartitions,
                List<Worker> workers) {}

    /** A connected worker that is not draining. {@code accepts} is the check that assigns work. */
    record Worker(String id, boolean busy, boolean runsIsolated, int freeSlots, Predicate<Map<String, String>> accepts) {}

    /** @param heldBackFrom IDs of workers with a free slot that this work may not use yet, although they accept it */
    record Waiting(Map<String, String> requirements, boolean isolated, Set<String> heldBackFrom) {}

    /** Work with equal keys may go to the same places. */
    private record PlacementKey(Map<String, String> requirements, Set<String> heldBackFrom) {}

    private record Placement(boolean isolated, Options options) {}

    private PoolDemandCalculator() {
    }

    /** Pools in priority order. The result holds every pool that has limits, by pool ID. */
    static Map<String, PoolDemand> calculate(List<Pool> pools, List<Waiting> waiting) {
        List<Tally> tallies = pools.stream().map(Tally::new).toList();
        // Many partitions may go to the same places, so work out each distinct set of places only once.
        Map<PlacementKey, Options> options = new HashMap<>();
        waiting.stream()
                .map(work -> new Placement(work.isolated(), options.computeIfAbsent(
                        new PlacementKey(work.requirements(), work.heldBackFrom()), key -> Options.of(key, tallies))))
                .sorted(Comparator.comparing(Placement::options, Options.MOST_RESTRICTED_FIRST)
                        .thenComparing(placement -> !placement.isolated())
                        .thenComparing(placement -> placement.options().heldBackKey()))
                .forEach(placement -> placement.options().place(placement.isolated()));

        Map<String, PoolDemand> demand = new LinkedHashMap<>();
        for (Tally tally : tallies) {
            if (tally.hasLimits()) {
                demand.put(tally.pool.poolId(), tally.demand());
            }
        }
        return demand;
    }

    /** What one pool holds, and the waiting work counted for it so far. */
    private static final class Tally {
        private final AgentPoolRecord pool;
        private final Map<String, String> reported;
        private final boolean newestIsConnected;
        private final int running;
        private final List<Slots> workers;
        private final int slotsPerWorker;
        private final int busy;
        private int waiting;
        /** Waiting work placed on a free slot of a busy worker, which needs no new worker. */
        private int shared;
        private int isolatedWaiting;

        private Tally(Pool source) {
            pool = source.pool();
            reported = source.reported();
            newestIsConnected = source.newestIsConnected();
            running = source.runningPartitions();
            // Busy workers first: their free slots need no additional worker.
            workers = source.workers().stream().sorted(Comparator.comparing(worker -> !worker.busy())).map(worker -> new Slots(this, worker)).toList();
            slotsPerWorker = pool.maxSlotsPerWorker() == null ? 1 : pool.maxSlotsPerWorker();
            busy = (int) source.workers().stream().filter(Worker::busy).count();
        }

        private boolean hasLimits() {
            return pool.minWorkers() != null && pool.maxWorkers() != null;
        }

        /**
         * Whether a new worker, assumed to be like the newest one, could run the work. Once the newest one has left,
         * it may be from before an upgrade, so it does not rule out a runner contract.
         */
        private boolean canGrowFor(Map<String, String> requirements) {
            return reported == null || CapabilityMatcher.matches(CapabilityMatcher.builtIns(
                    newestIsConnected ? requirements : CapabilityMatcher.withoutRunnerContract(requirements)), reported);
        }

        private boolean hasRoomFor(boolean isolated) {
            return hasLimits() && need(waiting + 1, isolatedWaiting + (isolated ? 1 : 0)) <= pool.maxWorkers();
        }

        private void place(boolean isolated, Slots slots) {
            slots.use(isolated);
            if (slots.worker.busy()) {
                shared++;
            }
            count(isolated);
        }

        private void count(boolean isolated) {
            waiting++;
            if (isolated) {
                isolatedWaiting++;
            }
        }

        /** Workers needed before the limits apply. A worker runs at most one isolated partition at a time. */
        private int need(int waiting, int isolatedWaiting) {
            return busy + Math.max(isolatedWaiting, Math.ceilDiv(waiting - shared, slotsPerWorker));
        }

        private PoolDemand demand() {
            int wanted = Math.clamp(need(waiting, isolatedWaiting), pool.minWorkers(), pool.maxWorkers());
            return new PoolDemand(pool.poolId(), waiting, running, workers.size(), busy, slotsPerWorker, wanted,
                    pool.minWorkers(), pool.maxWorkers());
        }
    }

    /** The slots of one worker that placed work has not used up yet. */
    private static final class Slots {
        private final Tally owner;
        private final Worker worker;
        private int free;
        private boolean runsIsolated;

        private Slots(Tally owner, Worker worker) {
            this.owner = owner;
            this.worker = worker;
            free = worker.freeSlots();
            runsIsolated = worker.runsIsolated();
        }

        private boolean fits(boolean isolated) {
            return free > 0 && !(isolated && runsIsolated);
        }

        private void use(boolean isolated) {
            free--;
            runsIsolated |= isolated;
        }
    }

    /**
     * Where work with the same requirements that is held back from the same workers may go.
     *
     * @param candidates how many pools declare the required capabilities
     * @param heldBack   how many workers the work is held back from
     * @param accepting  workers of those pools that may take the work, in pool priority order
     * @param growable   those pools whose new workers could run the work, in priority order
     */
    private record Options(int candidates, int heldBack, String requirementsKey, String heldBackKey,
                           List<Slots> accepting, List<Tally> growable) {

        /** Work with fewer places to go is placed first, so that work which can go anywhere leaves room for it. */
        private static final Comparator<Options> MOST_RESTRICTED_FIRST = Comparator.comparingInt(Options::candidates)
                .thenComparing(Comparator.comparingInt(Options::heldBack).reversed())
                .thenComparing(Options::requirementsKey);

        private static Options of(PlacementKey key, List<Tally> tallies) {
            Map<String, String> requirements = key.requirements();
            List<Tally> candidates = tallies.stream()
                    .filter(tally -> CapabilityMatcher.matchesPool(requirements, tally.pool.capabilities())).toList();
            List<Slots> accepting = new ArrayList<>();
            for (Tally tally : candidates) {
                tally.workers.stream().filter(slots -> slots.free > 0 && !key.heldBackFrom().contains(slots.worker.id())
                        && slots.worker.accepts().test(requirements)).forEach(accepting::add);
            }
            return new Options(candidates.size(), key.heldBackFrom().size(), new TreeMap<>(requirements).toString(),
                    new TreeSet<>(key.heldBackFrom()).toString(), accepting,
                    candidates.stream().filter(tally -> tally.canGrowFor(requirements)).toList());
        }

        /** Counts one piece of work for the pool that should run it, or for none if no pool could. */
        private void place(boolean isolated) {
            for (Slots slots : accepting) {
                if (slots.fits(isolated)) {
                    slots.owner.place(isolated, slots);
                    return;
                }
            }
            growable.stream().filter(tally -> tally.hasRoomFor(isolated)).findFirst()
                    .or(() -> growable.stream().filter(Tally::hasLimits).findFirst())
                    .or(() -> growable.stream().findFirst())
                    .ifPresent(tally -> tally.count(isolated));
        }
    }
}
