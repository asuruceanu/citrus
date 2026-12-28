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
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import org.citrusframework.distribution.config.RunnerContract;
import org.citrusframework.distribution.coordinator.PoolDemandCalculator.Pool;
import org.citrusframework.distribution.coordinator.PoolDemandCalculator.Waiting;
import org.citrusframework.distribution.coordinator.PoolDemandCalculator.Worker;
import org.citrusframework.distribution.model.AgentPoolRecord;
import org.citrusframework.distribution.model.PoolDemand;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import static org.assertj.core.api.Assertions.assertThat;

class PoolDemandCalculatorTest {
    private static final Map<String, String> JDK17 = Map.of("jdk", "17");
    private static final Map<String, String> JDK21 = Map.of("jdk", "21");
    private static final Predicate<Map<String, String>> ANY = requirements -> true;
    private static final Predicate<Map<String, String>> NONE = requirements -> false;

    /** One row of the situations in the design: what a single pool holds and the worker count it must ask for. */
    private record Situation(Integer slots, int busy, int freeSlots, int waiting, int isolated, int min, int max, int wanted) {}

    @TestFactory
    Stream<DynamicTest> wantedWorkers() {
        return Stream.of(
                new Situation(1, 0, 0, 0, 0, 1, 20, 1),
                new Situation(1, 4, 0, 12, 0, 1, 20, 16),
                new Situation(1, 4, 0, 30, 0, 1, 20, 20),
                new Situation(2, 4, 1, 0, 0, 1, 20, 4),
                new Situation(2, 4, 1, 6, 0, 1, 20, 5),
                new Situation(2, 0, 0, 0, 3, 1, 20, 3),
                new Situation(1, 4, 0, 0, 0, 0, 2, 2),
                new Situation(null, 0, 0, 5, 0, 0, 20, 5),
                new Situation(1, 0, 0, 0, 0, 0, 20, 0)
        ).map(row -> DynamicTest.dynamicTest(row.toString(), () -> assertWanted(row)));
    }

    private static void assertWanted(Situation row) {
        var workers = Collections.nCopies(row.busy(), new Worker("busy", true, false, row.freeSlots(), ANY));
        var pool = new Pool(pool("A", row.slots(), row.min(), row.max()), Map.of(), false, row.busy(), workers);
        var waiting = Stream.concat(work(row.waiting(), Map.of()).stream(), isolated(row.isolated()).stream()).toList();

        assertThat(calculate(waiting, pool)).containsOnly(Map.entry("A", new PoolDemand("A",
                row.waiting() + row.isolated(), row.busy(), row.busy(), row.busy(),
                row.slots() == null ? 1 : row.slots(), row.wanted(), row.min(), row.max())));
    }

    @Test
    void fillsFreeSlotsBeforeGrowing() {
        var demand = calculate(work(1, Map.of()), pool("A", 5), pool("B", 5, idle(ANY)));
        assertWaiting(demand, 0, 1);
        assertThat(demand.get("A").wantedWorkers()).isZero();
        assertThat(demand.get("B").wantedWorkers()).isEqualTo(1);
    }

    @Test
    void skipsFreeSlotsOfWorkersThatCannotTakeTheWork() {
        assertWaiting(calculate(work(1, Map.of()), pool("A", 5), pool("B", 5, idle(NONE))), 1, 0);
    }

    @Test
    void asksOnlyWorkersWithAFreeSlotWhetherTheyAcceptTheWork() {
        var full = new Worker("full", true, false, 0, requirements -> {
            throw new AssertionError("a worker without a free slot was asked");
        });

        assertThat(calculate(work(1, Map.of()), pool("A", 5, full)).get("A").waitingPartitions()).isEqualTo(1);
    }

    @Test
    void isolatedWorkTakesOneSlotPerWorkerWithoutIsolatedWork() {
        var running = new Worker("running", true, true, 1, ANY);
        var idle = new Worker("idle", false, false, 2, ANY);
        // Only the idle worker can take isolated work, and only one piece of it.
        assertWaiting(calculate(isolated(3), pool("A", 5), pool("B", 5, running, idle)), 2, 1);
        assertWaiting(calculate(work(4, Map.of()), pool("A", 5), pool("B", 5, running, idle)), 1, 3);
    }

    @Test
    void spillsIntoTheNextPoolAtTheMaximum() {
        assertWaiting(calculate(work(4, Map.of()), pool("A", 2), pool("B", 5)), 2, 2);
    }

    @Test
    void countsIsolatedWorkInWorkersWhenSpilling() {
        var a = new Pool(pool("A", 2, 0, 2), null, false, 0, List.of());
        var b = new Pool(pool("B", 2, 0, 5), null, false, 0, List.of());
        assertWaiting(calculate(isolated(4), a, b), 2, 2);
    }

    @Test
    void countsTheRestForTheFirstPoolWithLimits() {
        var demand = calculate(work(5, Map.of()), pool("A", 1), pool("B", 1));
        assertWaiting(demand, 4, 1);
        assertThat(demand.values()).extracting(PoolDemand::wantedWorkers).containsExactly(1, 1);
    }

    @Test
    void prefersPoolsWithLimitsForGrowth() {
        var unlimited = new Pool(pool("A", 1, null, null), null, false, 0, List.of());
        var demand = calculate(work(2, Map.of()), unlimited, pool("B", 5));
        assertThat(demand).containsOnlyKeys("B");
        assertThat(demand.get("B").waitingPartitions()).isEqualTo(2);
    }

    @Test
    void ignoresPoolsWhoseNewestWorkerRunsAnotherJava() {
        assertWaiting(calculate(work(3, JDK21), reporting("A", JDK17), reporting("B", JDK21)), 0, 3);
    }

    @Test
    void assumesAPoolWithoutWorkerHistoryMatches() {
        assertWaiting(calculate(work(3, JDK21), reporting("A", null), reporting("B", JDK21)), 3, 0);
    }

    @Test
    void aRememberedWorkerWithoutTheRunnerContractDoesNotStopGrowth() {
        var remembered = Map.of("jdk", "21", RunnerContract.capability(2), "true");
        var needsRunner = Map.of("jdk", "21", RunnerContract.capability(1), "true");

        var growing = calculate(work(1, needsRunner), reporting("A", remembered)).get("A");
        assertThat(growing.waitingPartitions()).isEqualTo(1);
        assertThat(growing.wantedWorkers()).isEqualTo(1);

        // Any other remembered capability still rules the pool out.
        for (var other : List.of(Map.of("jdk", "17"), Map.of("citrus.workspace.v1", "true"))) {
            var requirements = new HashMap<>(needsRunner);
            requirements.putAll(other);
            assertThat(calculate(work(1, requirements), reporting("A", remembered)).get("A").wantedWorkers()).isZero();
        }
    }

    @Test
    void aConnectedWorkerWithoutTheRunnerContractStopsGrowth() {
        var pool = new Pool(pool("A", 1, 0, 5), JDK21, true, 1, List.of(new Worker("old", true, false, 0, NONE)));

        assertThat(calculate(work(1, Map.of(RunnerContract.capability(1), "true")), pool).get("A").waitingPartitions()).isZero();
        assertThat(calculate(work(1, JDK21), pool).get("A").waitingPartitions()).isEqualTo(1);
    }

    @Test
    void aDepartedWorkerDoesNotRuleOutTheRunnerContractWhileAnotherWorkerIsConnected() {
        var pool = new Pool(pool("A", 1, 0, 5), JDK21, false, 1, List.of(new Worker("java17", true, false, 0, NONE)));

        assertThat(calculate(work(1, Map.of("jdk", "21", RunnerContract.capability(1), "true")), pool).get("A").waitingPartitions())
                .isEqualTo(1);
        assertThat(calculate(work(1, JDK17), pool).get("A").waitingPartitions()).as("other capabilities still count").isZero();
    }

    @Test
    void countsWorkNoPoolCanRunForNone() {
        var demand = calculate(work(2, JDK21), reporting("A", JDK17));
        assertThat(demand.get("A").waitingPartitions()).isZero();
        assertThat(demand.get("A").wantedWorkers()).isZero();
    }

    @Test
    void resultDoesNotDependOnInputOrder() {
        var docker = Map.of("docker", "true");
        var a = new Pool(new AgentPoolRecord("A", "A", docker, 0, 1, 1, 0, null, null, null, 2, 0, 4), JDK21, true, 1,
                List.of(busy("busy"), new Worker("idle", false, false, 2, ANY)));
        var b = new Pool(pool("B", 1, 0, 3), JDK21, true, 0, List.of(idle(ANY)));
        var waiting = new ArrayList<Waiting>();
        waiting.addAll(work(4, docker));
        waiting.addAll(work(5, JDK21));
        waiting.addAll(work(3, Map.of()));
        waiting.addAll(isolated(3));
        waiting.addAll(work(2, JDK17));
        var expected = calculate(waiting, a, b);
        // One of the two JDK 17 pieces takes the last free slot. No new worker could run the other, so it counts for no pool.
        assertThat(expected.values().stream().mapToInt(PoolDemand::waitingPartitions).sum()).isEqualTo(waiting.size() - 1);

        var random = new Random(7);
        for (int i = 0; i < 50; i++) {
            Collections.shuffle(waiting, random);
            assertThat(calculate(waiting, a, b)).isEqualTo(expected);
        }
    }

    @Test
    void asksForWorkersWhenWaitingWorkIsHeldBackFromTheFreeSlots() {
        var pool = twoSlots(busy("w1"), busy("w2"));
        assertCount(calculate(heldBack(2, "w1", "w2"), pool), 2, 3);
        assertCount(calculate(work(2, Map.of()), pool), 2, 2);
    }

    @Test
    void placesHeldBackWorkBeforeWorkThatCanGoAnywhere() {
        var pool = twoSlots(busy("w1"), busy("w2"));
        // Held-back work fits only on w1, so work with the same requirements must leave that slot to it.
        assertCount(calculate(concat(work(1, Map.of()), heldBack(1, "w2")), pool), 2, 2);
        assertCount(calculate(concat(work(1, Map.of()), heldBack(2, "w2")), pool), 3, 3);
        // Work held back from more workers goes first among held-back work.
        var three = twoSlots(busy("w1"), busy("w2"), busy("w3"));
        assertCount(calculate(concat(heldBack(1, "w3"), heldBack(1, "w2", "w3")), three), 2, 3);
    }

    @Test
    void fillsBusyWorkersBeforeIdleOnes() {
        assertCount(calculate(work(1, Map.of()), twoSlots(idle(ANY), busy("w1"))), 1, 1);
    }

    @Test
    void heldBackWorkSpillsIntoTheNextPoolAtTheMaximum() {
        var a = new Pool(pool("A", 2, 0, 3), null, false, 2, List.of(busy("w1"), busy("w2")));
        assertWaiting(calculate(heldBack(4, "w1", "w2"), a, pool("B", 5)), 2, 2);
    }

    @Test
    void heldBackWorkDoesNotDependOnInputOrder() {
        var pool = twoSlots(busy("w1"), busy("w2"), busy("w3"));
        var waiting = new ArrayList<>(concat(work(1, Map.of()), heldBack(1, "w1"), heldBack(2, "w2"), heldBack(1, "w3"),
                heldBack(1, "w1", "w2")));
        var expected = calculate(waiting, pool);
        var random = new Random(7);
        for (int i = 0; i < 50; i++) {
            Collections.shuffle(waiting, random);
            assertThat(calculate(waiting, pool)).isEqualTo(expected);
        }
    }

    private static void assertCount(Map<String, PoolDemand> demand, int waiting, int wanted) {
        assertThat(demand.get("A").waitingPartitions()).as("waiting").isEqualTo(waiting);
        assertThat(demand.get("A").wantedWorkers()).as("wanted").isEqualTo(wanted);
    }

    /** A worker with one of its two slots busy. */
    private static Worker busy(String id) {
        return new Worker(id, true, false, 1, ANY);
    }

    private static Pool twoSlots(Worker... workers) {
        return new Pool(pool("A", 2, 0, 20), null, false, 0, List.of(workers));
    }

    private static List<Waiting> heldBack(int count, String... workerIds) {
        return Collections.nCopies(count, new Waiting(Map.of(), false, Set.of(workerIds)));
    }

    @SafeVarargs
    private static List<Waiting> concat(List<Waiting>... parts) {
        return Stream.of(parts).flatMap(List::stream).toList();
    }

    private static Map<String, PoolDemand> calculate(List<Waiting> waiting, Pool... pools) {
        return PoolDemandCalculator.calculate(List.of(pools), waiting);
    }

    private static void assertWaiting(Map<String, PoolDemand> demand, int a, int b) {
        assertThat(demand.get("A").waitingPartitions()).as("waiting for A").isEqualTo(a);
        assertThat(demand.get("B").waitingPartitions()).as("waiting for B").isEqualTo(b);
    }

    private static Worker idle(Predicate<Map<String, String>> accepts) {
        return new Worker("idle", false, false, 1, accepts);
    }

    private static Pool pool(String id, int max, Worker... workers) {
        int running = (int) Arrays.stream(workers).filter(Worker::busy).count();
        return new Pool(pool(id, 1, 0, max), null, false, running, List.of(workers));
    }

    private static Pool reporting(String id, Map<String, String> reported) {
        return new Pool(pool(id, 1, 0, 5), reported, false, 0, List.of());
    }

    private static AgentPoolRecord pool(String id, Integer slots, Integer min, Integer max) {
        return new AgentPoolRecord(id, id, Map.of(), 0, 1, 1, 0, null, null, null, slots, min, max);
    }

    private static List<Waiting> work(int count, Map<String, String> requirements) {
        return Collections.nCopies(count, new Waiting(requirements, false, Set.of()));
    }

    private static List<Waiting> isolated(int count) {
        return Collections.nCopies(count, new Waiting(Map.of(), true, Set.of()));
    }
}
