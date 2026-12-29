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

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import org.citrusframework.distribution.config.ProtocolVersion;
import org.citrusframework.distribution.auth.SessionService;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.config.RunnerContract;
import org.citrusframework.distribution.model.InputPreparation;
import org.citrusframework.distribution.model.AgentPoolRecord;
import org.citrusframework.distribution.model.ArtifactKind;
import org.citrusframework.distribution.model.ArtifactRef;
import org.citrusframework.distribution.model.BuildSessionRecord;
import org.citrusframework.distribution.model.CompleteSessionRequest;
import org.citrusframework.distribution.model.CoordinatorEvent;
import org.citrusframework.distribution.model.CreateSessionRequest;
import org.citrusframework.distribution.model.PartitionAssignPayload;
import org.citrusframework.distribution.model.PartitionCompletedPayload;
import org.citrusframework.distribution.model.PartitionPolicy;
import org.citrusframework.distribution.model.PartitionRecord;
import org.citrusframework.distribution.model.PartitionState;
import org.citrusframework.distribution.model.PoolDemand;
import org.citrusframework.distribution.model.ReportLocalTestsRequest;
import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.OutputChunk;
import org.citrusframework.distribution.model.RunnerBundle;
import org.citrusframework.distribution.model.TestLogRecord;
import org.citrusframework.distribution.model.SessionStatus;
import org.citrusframework.distribution.model.SessionSummary;
import org.citrusframework.distribution.model.SubmitWorkRequest;
import org.citrusframework.distribution.model.SubmitWorkResponse;
import org.citrusframework.distribution.model.TestExecutionRecord;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.TestOutputState;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerCacheStats;
import org.citrusframework.distribution.model.WorkerHeartbeatPayload;
import org.citrusframework.distribution.model.WorkerReconnectPayload;
import org.citrusframework.distribution.model.WorkerRecord;
import org.citrusframework.distribution.model.WorkerRegisterPayload;
import org.citrusframework.distribution.model.WorkerState;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.citrusframework.distribution.model.WorkerWarningCode;
import org.citrusframework.distribution.model.WorkerWsMessage;
import org.citrusframework.distribution.model.WorkspaceFileSet;
import org.citrusframework.distribution.provisioning.WorkerReservation;
import org.citrusframework.distribution.store.DistributionStore;
import org.citrusframework.distribution.store.JdbcAccountStore;
import org.citrusframework.distribution.store.JdbcDistributionStore;
import org.citrusframework.distribution.store.JdbcWorkerReservationStore;
import org.citrusframework.distribution.store.StoreUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.citrusframework.distribution.coordinator.SubmittedRunner.withRunner;
import static org.citrusframework.distribution.testsupport.PostgresTestDatabase.newDatabaseUrl;
import static org.citrusframework.distribution.testsupport.PostgresTestDatabase.username;
import static org.citrusframework.distribution.testsupport.PostgresTestDatabase.password;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionCoordinatorTest {

    private static final long LEASE_MS = 50L;
    private static final Map<String, String> WORKSPACE_CAPS = Map.of(DistributionSettings.WORKSPACE_CAPABILITY_KEY, "true");

    @TempDir
    Path tempDir;

    private final AtomicLong fixtureClock = new AtomicLong(System.currentTimeMillis());
    private JdbcDistributionStore store;
    private CoordinatorEventStreamHub hub;
    private SessionCoordinator coordinator;
    /** Every coordinator a test creates, closed afterwards so their writer threads do not outlive the test. */
    private final List<SessionCoordinator> createdCoordinators = new ArrayList<>();

    private final Set<DistributionStore> createdStores = new HashSet<>();

    private SessionCoordinator newCoordinator(DistributionCoordinatorConfig config, DistributionStore store,
                                              CoordinatorEventStreamHub eventHub) {
        SessionCoordinator created = new SessionCoordinator(config, store, eventHub);
        synchronized (createdCoordinators) {
            createdCoordinators.add(created);
            createdStores.add(store);
        }
        return created;
    }

    @AfterEach
    void closeCoordinators() {
        synchronized (createdCoordinators) {
            createdCoordinators.forEach(SessionCoordinator::close);
            createdCoordinators.clear();
            createdStores.forEach(DistributionStore::close);
            createdStores.clear();
        }
    }

    @BeforeEach
    void setUp() {
        DistributionCoordinatorConfig config = DistributionCoordinatorConfig.builder()
                .cacheDir(tempDir.resolve("cache"))
                .clock(fixtureClock::get)
                .leaseTimeoutMs(LEASE_MS)
                .build();
        store = new JdbcDistributionStore(newDatabaseUrl(), username(), password());
        store.initialize();
        hub = new CoordinatorEventStreamHub(store);
        coordinator = newCoordinator(config, store, hub);
    }

    @Test
    void exposesTimingOnlyFromTheAssignedAttemptAndKeepsCoordinatorElapsed() {
        AtomicLong clock = useControlledClock(false, LEASE_MS);
        String sessionId = newSession(1);
        Worker worker = register("conn-1", "worker-1", Map.of());
        submit(sessionId, "sub-1", List.of(), List.of(), false, unit("pkg.BaseTest"));
        var assignment = worker.lastAssignment();
        long assignedAt = partition(sessionId).startedAt();
        clock.addAndGet(120);
        var completion = new java.util.HashMap<String, Object>();
        completion.put("partitionId", assignment.partitionId());
        completion.put("sessionId", sessionId);
        completion.put("attempt", 2);
        completion.put("success", true);
        completion.put("timing", Map.of("executionMs", 70, "downloadBytes", 0, "reusedJvm", true));
        worker.send(WorkerWsMessage.PARTITION_COMPLETED, completion);
        assertThat(partition(sessionId).timing()).isNull();
        completion.put("attempt", 1);
        worker.send(WorkerWsMessage.PARTITION_COMPLETED, completion);
        var record = coordinator.getSessionDetail(sessionId).orElseThrow().partitions().getFirst();
        assertThat(record.finishedAt() - record.startedAt()).isEqualTo(120);
        assertThat(record.startedAt()).isEqualTo(assignedAt);
        assertThat(record.timing().executionMs()).isEqualTo(70);
        assertThat(record.timing().downloadBytes()).isZero();
        assertThat(record.timing().reportingMs()).isNull();
        assertThat(store.listPartitions(sessionId).getFirst().timing()).isEqualTo(record.timing());
    }

    @Test
    void observedPeakCountsDistinctOverlappingUnitsInOneAttempt() {
        String session = newSession(1);
        recordTestEvent(session, "A", "first", "STARTED", 1);
        recordTestEvent(session, "A", "second", "STARTED", 1);
        recordTestEvent(session, "A", "first", "PASSED", 1);
        recordTestEvent(session, "B", "third", "STARTED", 1);
        recordTestEvent(session, "C", "fourth", "STARTED", 2);
        recordTestEvent(session, "A", "second", "PASSED", 1);
        recordTestEvent(session, "D", "fifth", "STARTED", 1);
        assertThat(coordinator.observedWorkUnitPeak(session, "part-test", 1)).isEqualTo(2);
        assertThat(coordinator.observedWorkUnitPeak(session, "part-test", 2)).isEqualTo(1);
        assertThat(coordinator.observedWorkUnitPeak(session, "part-test", 3)).isZero();
    }

    private void recordTestEvent(String session, String unit, String test, String status, int attempt) {
        store.appendEvent(new CoordinatorEvent(0, "test.event", session, "part-test", "worker", 0,
                Map.of("attempt", attempt, "workUnitKey", unit, "uniqueId", test, "status", status)),
                null, null, List.of());
    }

    @Test
    void shouldPackFastUnitsAdaptivelyWhenSessionMaxPartitionSizeIsDefaultZero() {
        assertFastUnitsScheduled(0, List.of(), 12, 1);
    }

    @Test
    void lptKeepsSplittingWhenOnlySplitRunsOfAChangedSelectionRemainInHistory() {
        var units = IntStream.range(0, 4).mapToObj(i -> new WorkUnitSpec("K" + i, "K" + i, null, null, Map.of("os", "linux"), 10_000L)).toList();
        store.saveSession(new BuildSessionRecord("history", "sample", "main", "abc", SessionStatus.FAILED,
                1, 50_001, 4, 3, 1, 0, 0, 0, 100_000, 50_000), 0, "name:sample");
        store.savePartition(new PartitionRecord("previous-a", "history", "first", PartitionState.COMPLETED, 1,
                50_000, 1, 50_001, Map.of(), units.subList(0, 2), "module", false, "", List.of(), List.of(), List.of(), null));
        store.savePartition(new PartitionRecord("previous-b", "history", "second", PartitionState.FAILED, 1,
                50_000, 1, 50_001, Map.of(), units.subList(2, 4), "module", false, "", List.of(), List.of(), List.of(), null));
        IntStream.range(0, 4).forEach(i -> register("w" + i, "w" + i, Map.of("os", "linux")));
        var renamed = new java.util.ArrayList<>(units.subList(0, 3));
        renamed.add(new WorkUnitSpec("K4", "K4", null, null, Map.of("os", "linux"), 10_000L));

        var session = coordinator.createSession(new CreateSessionRequest("sample", "main", "abc", List.of(), 0, 0)).sessionId();
        coordinator.submitWork(session, withRunner(TestWork.submission("first", "module", List.of(), Map.of(), renamed, 0, 0)));

        assertThat(store.listPartitions(session)).hasSizeGreaterThan(1);
    }

    @Test
    void lptSharesWorkersAmongRunningShardsAndReleasesCapacityWhenAShardFinishes() {
        var units = IntStream.range(0, 4).mapToObj(i -> new WorkUnitSpec("K" + i, "K" + i, null, null, Map.of("os", "linux"), 10_000L)).toList();
        store.saveSession(new BuildSessionRecord("history", "sample", "main", "abc", SessionStatus.PASSED,
                1, 40_001, 4, 4, 0, 0, 0, 0, 40_000, 40_000), 0, "name:sample");
        store.savePartition(new PartitionRecord("previous", "history", "first", PartitionState.COMPLETED, 1,
                100_000, 1, 100_001, Map.of(), units, "module", false, "", List.of(), List.of(), List.of(), null));
        var workers = IntStream.range(0, 4).mapToObj(i -> register("w" + i, "w" + i, Map.of("os", "linux"))).toList();
        var request = new CreateSessionRequest("sample", "main", "abc", List.of(), 0, 0, List.of(), null, "shards");
        var first = coordinator.createSession(request).sessionId();
        var sibling = coordinator.createSession(request).sessionId();
        var work = withRunner(TestWork.submission("first", "module", List.of(), Map.of(), units, 0, 0));
        coordinator.submitWork(first, work);
        assertThat(store.listPartitions(first)).hasSize(2);
        for (var worker : workers) {
            for (var assignment : worker.assignments()) {
                worker.complete(assignment, assignment.attempt(), List.of());
            }
        }
        coordinator.completeSession(first, new CompleteSessionRequest(0, 0, 0, 0L));
        coordinator.submitWork(sibling, work);
        assertThat(store.listPartitions(sibling)).hasSize(4);

        for (var worker : workers) {
            for (var assignment : worker.assignments()) {
                if (sibling.equals(assignment.sessionId())) {
                    worker.complete(assignment, assignment.attempt(), List.of());
                }
            }
        }
        coordinator.completeSession(sibling, new CompleteSessionRequest(0, 0, 0, 0L));
        for (String label : List.of("short", "long")) {
            long duration = label.equals("short") ? 80_000 : 400_000;
            store.saveSession(new BuildSessionRecord("previous-" + label, label, "main", "abc",
                    SessionStatus.PASSED, 1, 1 + duration, 4, 4, 0, 0, 0, 0, duration, duration,
                    null, List.of(), "previous-group"), 0, "name:" + label);
        }
        var balanced = IntStream.range(0, 12).mapToObj(i ->
                new WorkUnitSpec("U" + i, "U" + i, null, null, Map.of("os", "linux"), 10_000L)).toList();
        store.savePartition(new PartitionRecord("previous-short-phase", "previous-short", "first",
                PartitionState.COMPLETED, 1, 80_000, 1, 80_001, Map.of(), balanced, "phase", false,
                "", List.of(), List.of(), List.of(), null));
        String shortShard = coordinator.createSession(new CreateSessionRequest("short", "main", "abc",
                List.of(), 0, 0, List.of(), null, "next-group")).sessionId();
        coordinator.createSession(new CreateSessionRequest("long", "main", "abc",
                List.of(), 0, 0, List.of(), null, "next-group"));
        register("other", "other", Map.of("os", "windows"));
        String unrelated = newSession(1);
        coordinator.submitWork(unrelated, withRunner(TestWork.submission("windows-only", "windows", List.of(), Map.of(),
                List.of(new WorkUnitSpec("W", "W", null, null, Map.of("os", "windows"), 100)), 0, 0)));
        coordinator.submitWork(shortShard, withRunner(TestWork.submission("submission", "phase", List.of(), Map.of(), balanced, 0, 0)));
        assertThat(store.listPartitions(shortShard)).hasSize(2);

        // Two workers are occupied when this measured phase arrives. The other two start it.
        var borrowing = coordinator.createSession(new CreateSessionRequest("sample", "main", "abc",
                List.of(), 0, 0)).sessionId();
        coordinator.submitWork(borrowing, work);
        var batches = store.listPartitions(borrowing);
        assertThat(batches).flatExtracting(PartitionRecord::workUnits).extracting(WorkUnitSpec::key)
                .containsExactlyInAnyOrderElementsOf(units.stream().map(WorkUnitSpec::key).toList());
        assertThat(batches).filteredOn(p -> p.state() == PartitionState.ASSIGNED).hasSize(2);
        assertThat(batches).anyMatch(p -> p.state() == PartitionState.PENDING);
        var lender = workers.stream().filter(worker -> shortShard.equals(worker.lastAssignment().sessionId()))
                .findFirst().orElseThrow();
        var finished = lender.lastAssignment();
        lender.complete(finished, finished.attempt(), List.of());
        assertThat(lender.lastAssignment().sessionId()).isEqualTo(borrowing);
        assertThat(store.listPartitions(borrowing)).filteredOn(p -> p.state() == PartitionState.ASSIGNED).hasSize(3);
    }

    private record PendingLoan(String jdbcUrl, DistributionCoordinatorConfig config, String sessionId,
                               String extraPartitionId) {
    }

    /**
     * Submits a measured phase while worker "busy" runs another session and worker "idle" is free, so the phase gets
     * one initial batch on "idle" and one extra batch reserved for "busy". The coordinator then stops.
     */
    private PendingLoan submitLoanBatchesAndStopTheCoordinator(String name) {
        String jdbcUrl = newDatabaseUrl();
        var config = DistributionCoordinatorConfig.builder().cacheDir(tempDir.resolve(name + "-cache"))
                .minPartitionDurationMs(5_000).build();
        var units = IntStream.range(0, 4).mapToObj(i -> new WorkUnitSpec("L" + i, "L" + i, null, null, Map.of(), 10_000L)).toList();
        try (var running = new JdbcDistributionStore(jdbcUrl, username(), password())) {
            running.initialize();
            coordinator = newCoordinator(config, running, new CoordinatorEventStreamHub(running));
            running.saveSession(new BuildSessionRecord("history", "lending", "main", "abc", SessionStatus.PASSED,
                    1, 40_001, 4, 4, 0, 0, 0, 0, 40_000, 40_000), 0, "name:lending");
            running.savePartition(new PartitionRecord("previous", "history", "w", PartitionState.COMPLETED, 1,
                    40_000, 1, 40_001, Map.of(), units, "phase", false, "", List.of(), List.of(), List.of(), null));
            String other = coordinator.createSession(new CreateSessionRequest("other", "main", "abc", List.of(), 0, 1)).sessionId();
            register("busy-connection", "busy", Map.of());
            coordinator.submitWork(other, withRunner(TestWork.submission("other", "other", List.of(), Map.of(), List.of(unit("pkg.OtherIT")), 0, 0)));
            register("idle-connection", "idle", Map.of());

            String lending = coordinator.createSession(new CreateSessionRequest("lending", "main", "abc", List.of(), 0, 1)).sessionId();
            coordinator.submitWork(lending, withRunner(TestWork.submission("phase", "phase", List.of(), Map.of(), units, 0, 0)));
            var batches = running.listPartitions(lending);
            assertThat(batches).extracting(PartitionRecord::state)
                    .containsExactlyInAnyOrder(PartitionState.ASSIGNED, PartitionState.PENDING);
            String extra = batches.stream().filter(p -> p.state() == PartitionState.PENDING).findFirst().orElseThrow().partitionId();
            String initial = batches.stream().filter(p -> p.state() == PartitionState.ASSIGNED).findFirst().orElseThrow().partitionId();
            assertThat(running.listLendingPreferences(lending)).singleElement().satisfies(preference -> {
                assertThat(preference.partitionId()).isEqualTo(extra);
                assertThat(preference.initialPartitionIds()).containsExactly(initial);
                assertThat(preference.busyWorkerIds()).containsExactly("busy");
            });
            coordinator.abortSession(other, "finished");
            return new PendingLoan(jdbcUrl, config, lending, extra);
        }
    }

    @Test
    void keepsLendingPreferencesOfQueuedBatchesAcrossACoordinatorRestart() {
        PendingLoan loan = submitLoanBatchesAndStopTheCoordinator("lending");

        try (var restarted = new JdbcDistributionStore(loan.jdbcUrl(), username(), password())) {
            restarted.initialize();
            coordinator = newCoordinator(loan.config(), restarted, new CoordinatorEventStreamHub(restarted));
            coordinator.restorePendingWork();
            Worker first = register("first-connection", "first", Map.of());
            assertThat(first.lastAssignment().partitionId()).isNotEqualTo(loan.extraPartitionId());
            // The initial batch runs again, so a worker that was idle at submission does not take the extra batch.
            Worker fresh = register("fresh-connection", "fresh", Map.of());
            assertThat(fresh.assignments()).isEmpty();
            Worker lender = register("busy-again", "busy", Map.of());
            assertThat(lender.lastAssignment().partitionId()).isEqualTo(loan.extraPartitionId());
            assertThat(lender.lastAssignment().sessionId()).isEqualTo(loan.sessionId());
        }
    }

    @Test
    void restoredLendingPreferencesRestrictPlacementOnlyUntilTheInitialBatchesFinish() {
        PendingLoan loan = submitLoanBatchesAndStopTheCoordinator("lending-release");

        try (var restarted = new JdbcDistributionStore(loan.jdbcUrl(), username(), password())) {
            restarted.initialize();
            coordinator = newCoordinator(loan.config(), restarted, new CoordinatorEventStreamHub(restarted));
            coordinator.restorePendingWork();
            assertThat(restarted.listLendingPreferences(loan.sessionId())).singleElement()
                    .extracting(DistributionStore.LendingPreference::partitionId).isEqualTo(loan.extraPartitionId());
            Worker first = register("first-connection", "first", Map.of());
            var initial = first.lastAssignment();
            assertThat(initial.partitionId()).isNotEqualTo(loan.extraPartitionId());
            Worker fresh = register("fresh-connection", "fresh", Map.of());
            fresh.heartbeat(null);
            assertThat(fresh.assignments()).as("restored preference keeps the extra batch for a lender").isEmpty();

            first.complete(initial, initial.attempt(), List.of());

            // With the initial batch finished, any idle worker may take the extra batch.
            var taken = java.util.stream.Stream.of(first, fresh)
                    .flatMap(worker -> worker.assignments().stream())
                    .filter(assignment -> assignment.partitionId().equals(loan.extraPartitionId()))
                    .toList();
            assertThat(taken).singleElement().satisfies(assignment ->
                    assertThat(assignment.sessionId()).isEqualTo(loan.sessionId()));
        }
    }

    @Test
    void loanDoesNotTakeAWorkerThatWasIdleAtSubmission() {
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder().cacheDir(tempDir.resolve("loan-cache"))
                .minPartitionDurationMs(5_000).build(), store, hub);
        var units = IntStream.range(0, 6).mapToObj(i -> new WorkUnitSpec("I" + i, "I" + i, null, null, Map.of(), 10_000L)).toList();
        store.saveSession(new BuildSessionRecord("history", "loan", "main", "abc", SessionStatus.PASSED,
                1, 60_001, 6, 6, 0, 0, 0, 0, 60_000, 60_000), 0, "name:loan");
        store.savePartition(new PartitionRecord("previous", "history", "w", PartitionState.COMPLETED, 1,
                60_000, 1, 60_001, Map.of(), units, "phase", false, "", List.of(), List.of(), List.of(), null));
        String other = coordinator.createSession(new CreateSessionRequest("other", "main", "abc", List.of(), 0, 1)).sessionId();
        Worker busy = register("busy-connection", "busy", Map.of());
        coordinator.submitWork(other, withRunner(TestWork.submission("other", "other", List.of(), Map.of(), List.of(unit("pkg.OtherIT")), 0, 0)));
        var otherBatch = busy.lastAssignment();
        List<Worker> idle = IntStream.range(0, 3).mapToObj(i -> register("idle-connection-" + i, "idle-" + i, Map.of())).toList();

        // The sibling shard keeps one idle worker reserved, so the phase starts on two and lends one more batch.
        var request = new CreateSessionRequest("loan", "main", "abc", List.of(), 0, 1, List.of(), null, "shards");
        String loaning = coordinator.createSession(request).sessionId();
        coordinator.createSession(request);
        coordinator.submitWork(loaning, withRunner(TestWork.submission("phase", "phase", List.of(), Map.of(), units, 0, 0)));
        var batches = store.listPartitions(loaning);
        assertThat(batches).extracting(PartitionRecord::state).containsExactlyInAnyOrder(
                PartitionState.ASSIGNED, PartitionState.ASSIGNED, PartitionState.PENDING);
        String extra = batches.stream().filter(p -> p.state() == PartitionState.PENDING).findFirst().orElseThrow().partitionId();
        assertThat(store.listLendingPreferences(loaning)).singleElement().satisfies(preference -> {
            assertThat(preference.partitionId()).isEqualTo(extra);
            assertThat(preference.busyWorkerIds()).containsExactly("busy");
        });

        Worker spare = idle.stream().filter(worker -> worker.assignments().isEmpty()).collect(
                java.util.stream.Collectors.collectingAndThen(java.util.stream.Collectors.toList(), List::getFirst));
        spare.heartbeat(null);
        assertThat(spare.assignments()).as("a worker idle at submission is not a lender").isEmpty();
        assertThat(store.listPartitions(loaning)).filteredOn(p -> p.partitionId().equals(extra))
                .extracting(PartitionRecord::state).containsExactly(PartitionState.PENDING);

        // The busy lender offers a second compatible slot while the reserved worker stays idle.
        var overflow = new Worker("busy-overflow");
        coordinator.registerWorker(overflow.connectionId,
                new WorkerRegisterPayload("busy", "host", null, null, null, Map.of(), null, true),
                overflow.received::add);
        assertThat(overflow.assignments()).singleElement()
                .extracting(PartitionAssignPayload::partitionId).isEqualTo(extra);
        busy.complete(otherBatch, otherBatch.attempt(), List.of());
        assertThat(busy.assignments()).hasSize(1);
        assertThat(spare.assignments()).isEmpty();
    }

    @Test
    void workerThatConnectsAfterSubmissionTakesALoanBatch() {
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder().cacheDir(tempDir.resolve("newcomer-cache"))
                .minPartitionDurationMs(5_000).build(), store, hub);
        var units = IntStream.range(0, 6).mapToObj(i -> new WorkUnitSpec("I" + i, "I" + i, null, null, Map.of(), 10_000L)).toList();
        store.saveSession(new BuildSessionRecord("history", "loan", "main", "abc", SessionStatus.PASSED,
                1, 60_001, 6, 6, 0, 0, 0, 0, 60_000, 60_000), 0, "name:loan");
        store.savePartition(new PartitionRecord("previous", "history", "w", PartitionState.COMPLETED, 1,
                60_000, 1, 60_001, Map.of(), units, "phase", false, "", List.of(), List.of(), List.of(), null));
        String other = coordinator.createSession(new CreateSessionRequest("other", "main", "abc", List.of(), 0, 1)).sessionId();
        Worker busy = register("busy-connection", "busy", Map.of());
        coordinator.submitWork(other, withRunner(TestWork.submission("other", "other", List.of(), Map.of(), List.of(unit("pkg.OtherIT")), 0, 0)));
        var otherBatch = busy.lastAssignment();
        List<Worker> idle = IntStream.range(0, 3).mapToObj(i -> register("idle-connection-" + i, "idle-" + i, Map.of())).toList();

        // The sibling shard keeps one idle worker reserved, so the phase starts on two and lends one more batch.
        var request = new CreateSessionRequest("loan", "main", "abc", List.of(), 0, 1, List.of(), null, "shards");
        String loaning = coordinator.createSession(request).sessionId();
        coordinator.createSession(request);
        coordinator.submitWork(loaning, withRunner(TestWork.submission("phase", "phase", List.of(), Map.of(), units, 0, 0)));
        var batches = store.listPartitions(loaning);
        assertThat(batches).extracting(PartitionRecord::state).containsExactlyInAnyOrder(
                PartitionState.ASSIGNED, PartitionState.ASSIGNED, PartitionState.PENDING);
        String extra = batches.stream().filter(p -> p.state() == PartitionState.PENDING).findFirst().orElseThrow().partitionId();
        assertThat(store.listLendingPreferences(loaning)).singleElement().satisfies(preference -> {
            assertThat(preference.partitionId()).isEqualTo(extra);
            assertThat(preference.busyWorkerIds()).containsExactly("busy");
        });

        Worker newcomer = register("newcomer-connection", "newcomer", Map.of());
        assertThat(newcomer.lastAssignment().partitionId()).isEqualTo(extra);
        assertThat(newcomer.lastAssignment().sessionId()).isEqualTo(loaning);
    }

    @Test
    void headroomPlansExtraLoanBatchesForWorkersThatMayArrive() {
        var pool = headroomPool(2, HEADROOM_UNITS, true);
        join("w1", pool.pool().poolId(), pool.generatedKey().secretKey(), Map.of());
        join("w2", pool.pool().poolId(), pool.generatedKey().secretKey(), Map.of());
        String session = coordinator.createSession(new CreateSessionRequest("loan", "main", "abc", List.of(), 0, 1)).sessionId();
        coordinator.submitWork(session, withRunner(TestWork.submission("phase", "phase", List.of(), Map.of(), headroomUnits(HEADROOM_UNITS), 0, 0)));

        assertThat(store.listPartitions(session)).extracting(PartitionRecord::state).containsExactlyInAnyOrder(
                PartitionState.ASSIGNED, PartitionState.ASSIGNED, PartitionState.PENDING, PartitionState.PENDING);
        assertThat(store.listLendingPreferences(session)).hasSize(2);

        Worker third = join("w3", pool.pool().poolId(), pool.generatedKey().secretKey(), Map.of());
        assertThat(third.lastAssignment().sessionId()).isEqualTo(session);
        assertThat(store.listPartitions(session)).filteredOn(p -> p.partitionId().equals(third.lastAssignment().partitionId()))
                .extracting(PartitionRecord::state).containsExactly(PartitionState.ASSIGNED);
        assertThat(store.listLendingPreferences(session)).extracting(DistributionStore.LendingPreference::partitionId)
                .contains(third.lastAssignment().partitionId());
    }

    @Test
    void zeroHeadroomSplitsExactlyAsToday() {
        var pool = headroomPool(0, 6, true);
        join("w1", pool.pool().poolId(), pool.generatedKey().secretKey(), Map.of());
        join("w2", pool.pool().poolId(), pool.generatedKey().secretKey(), Map.of());
        String session = coordinator.createSession(new CreateSessionRequest("loan", "main", "abc", List.of(), 0, 1)).sessionId();
        coordinator.submitWork(session, withRunner(TestWork.submission("phase", "phase", List.of(), Map.of(), headroomUnits(6), 0, 0)));

        assertThat(store.listPartitions(session)).extracting(PartitionRecord::state)
                .containsExactly(PartitionState.ASSIGNED, PartitionState.ASSIGNED);
        assertThat(store.listLendingPreferences(session)).isEmpty();
    }

    @Test
    void headroomBatchesRunOnExistingWorkersWhenNoWorkerArrives() {
        var pool = headroomPool(2, HEADROOM_UNITS, true);
        Worker first = join("w1", pool.pool().poolId(), pool.generatedKey().secretKey(), Map.of());
        Worker second = join("w2", pool.pool().poolId(), pool.generatedKey().secretKey(), Map.of());
        String session = coordinator.createSession(new CreateSessionRequest("loan", "main", "abc", List.of(), 0, 1)).sessionId();
        coordinator.submitWork(session, withRunner(TestWork.submission("phase", "phase", List.of(), Map.of(), headroomUnits(HEADROOM_UNITS), 0, 0)));
        assertThat(store.listPartitions(session)).hasSize(4);

        Set<String> ran = new HashSet<>();
        for (Worker worker : List.of(first, second)) {
            var initial = worker.lastAssignment();
            ran.add(initial.partitionId());
            worker.complete(initial, initial.attempt(), List.of());
            var extra = worker.lastAssignment();
            assertThat(extra.partitionId()).as("%s takes an extra batch", worker.connectionId).isNotEqualTo(initial.partitionId());
            assertThat(extra.sessionId()).isEqualTo(session);
            ran.add(extra.partitionId());
        }
        for (Worker worker : List.of(first, second)) {
            var extra = worker.lastAssignment();
            worker.complete(extra, extra.attempt(), List.of());
        }

        assertThat(ran).hasSize(4);
        assertThat(store.listPartitions(session)).hasSize(4)
                .extracting(PartitionRecord::state).containsOnly(PartitionState.COMPLETED);
    }

    @Test
    void headroomDoesNotSplitAFirstRun() {
        var pool = headroomPool(2, 6, false);
        join("w1", pool.pool().poolId(), pool.generatedKey().secretKey(), Map.of());
        join("w2", pool.pool().poolId(), pool.generatedKey().secretKey(), Map.of());
        String session = coordinator.createSession(new CreateSessionRequest("loan", "main", "abc", List.of(), 0, 1)).sessionId();
        coordinator.submitWork(session, withRunner(TestWork.submission("phase", "phase", List.of(), Map.of(), headroomUnits(6), 0, 0)));

        assertThat(store.listPartitions(session)).hasSize(1);
        assertThat(store.listLendingPreferences(session)).isEmpty();
    }

    /** Equal 10 s units; 8 so that LPT's cost model takes both headroom batches (with 6 it stops at 3 batches). */
    private static final int HEADROOM_UNITS = 8;

    private static List<WorkUnitSpec> headroomUnits(int count) {
        return IntStream.range(0, count).mapToObj(i -> new WorkUnitSpec("I" + i, "I" + i, null, null, Map.of(), 10_000L)).toList();
    }

    /** A coordinator with a 5 s fork budget, a pool without capabilities and, if asked, a measured run of the phase. */
    private SessionCoordinator.CreatedAgentPool headroomPool(int splitAheadWorkers, int units, boolean measured) {
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder().cacheDir(tempDir.resolve("headroom-cache"))
                .minPartitionDurationMs(5_000).build(), store, hub);
        if (measured) {
            long wall = units * 10_000L;
            store.saveSession(new BuildSessionRecord("history", "loan", "main", "abc", SessionStatus.PASSED,
                    1, wall + 1, units, units, 0, 0, 0, 0, wall, wall), 0, "name:loan");
            store.savePartition(new PartitionRecord("previous", "history", "w", PartitionState.COMPLETED, 1,
                    wall, 1, wall + 1, Map.of(), headroomUnits(units), "phase", false, "", List.of(), List.of(), List.of(), null));
        }
        return coordinator.createAgentPool("Headroom", Map.of(), splitAheadWorkers, true, "");
    }

    @Test
    void readsSubmissionHistoryWithoutHoldingTheCoordinatorMonitor() {
        var owner = new java.util.concurrent.atomic.AtomicReference<SessionCoordinator>();
        var lockedReads = new CopyOnWriteArrayList<String>();
        var reads = new CopyOnWriteArrayList<String>();
        JdbcDistributionStore observing = new JdbcDistributionStore(newDatabaseUrl(), username(), password()) {
            @Override
            public Map<String, Long> findHistoricalDurationsMs(java.util.Collection<String> keys, int recentLimit,
                                                               String historyScope) {
                record("durations");
                return super.findHistoricalDurationsMs(keys, recentLimit, historyScope);
            }

            @Override
            public java.util.OptionalLong recentPartitionWallMs(String scope, String module, boolean fork,
                                                                String workingDirectory, List<WorkUnitSpec> group) {
                record("wall");
                return super.recentPartitionWallMs(scope, module, fork, workingDirectory, group);
            }

            private void record(String read) {
                reads.add(read);
                if (owner.get() != null && Thread.holdsLock(owner.get())) {
                    lockedReads.add(read);
                }
            }
        };
        observing.initialize();
        owner.set(newCoordinator(DistributionCoordinatorConfig.builder().cacheDir(tempDir.resolve("unlocked"))
                        .minPartitionDurationMs(5_000).build(),
                observing, new CoordinatorEventStreamHub(observing)));
        String session = owner.get().createSession(new CreateSessionRequest("unlocked", "main", "abc", List.of(), 0, 0)).sessionId();
        var units = IntStream.range(0, 4).mapToObj(i ->
                new WorkUnitSpec("H" + i, "H" + i, null, null, Map.of(), 30_000L)).toList();

        owner.get().submitWork(session, withRunner(TestWork.submission("history", "phase", List.of(), Map.of(), units, 0, 0)));

        assertThat(reads).contains("durations", "wall");
        assertThat(lockedReads).isEmpty();
        assertThat(observing.listPartitions(session)).flatExtracting(PartitionRecord::workUnits).hasSize(4);
    }

    @Test
    void lptKeepsAnUnmeasuredPhaseTogetherInSubmissionOrder() {
        var session = coordinator.createSession(new CreateSessionRequest("cold", "main", "abc", List.of(), 0, 0)).sessionId();
        register("first", "first", Map.of());
        register("second", "second", Map.of());
        var units = IntStream.range(0, 20).mapToObj(i -> {
            var name = "Cold" + i;
            return new WorkUnitSpec(name, name, null, null, Map.of(), 30_000L + i);
        }).toArray(WorkUnitSpec[]::new);
        submit(session, "cold", List.of(), List.of(), false, units);
        assertThat(store.listPartitions(session)).singleElement().satisfies(p ->
                assertThat(p.workUnits()).extracting(WorkUnitSpec::key)
                        .containsExactlyElementsOf(java.util.Arrays.stream(units).map(WorkUnitSpec::key).toList()));
    }

    @Test
    void shouldHonorExplicitPositiveSessionMaxPartitionSizeWithoutAdaptivePacking() {
        assertFastUnitsScheduled(2, List.of(), 6, 3);
    }

    @Test
    void shouldHonorExplicitPartitionCapAfterRestart() {
        assertPartitionSizingAfterRestart(2, 3, 2);
    }

    @Test
    void shouldRetainAdaptivePartitionSizingAfterRestart() {
        assertPartitionSizingAfterRestart(0, 1, 6);
    }

    private void assertPartitionSizingAfterRestart(int requestedSize, int partitionCount, int largestPartition) {
        String jdbcUrl = newDatabaseUrl();
        String sessionId;
        try (JdbcDistributionStore before = new JdbcDistributionStore(jdbcUrl, username(), password())) {
            before.initialize();
            SessionCoordinator running = newCoordinator(
                    DistributionCoordinatorConfig.builder().defaultMaxPartitionSize(10).build(),
                    before, new CoordinatorEventStreamHub(before));
            sessionId = running.createSession(
                    new CreateSessionRequest("citrus", "main", "abc", List.of(), requestedSize, 1)).sessionId();
        }

        try (JdbcDistributionStore after = new JdbcDistributionStore(jdbcUrl, username(), password())) {
            after.initialize();
            SessionCoordinator restarted = newCoordinator(
                    DistributionCoordinatorConfig.builder().defaultMaxPartitionSize(4).minPartitionDurationMs(5_000L).build(),
                    after, new CoordinatorEventStreamHub(after));
            List<WorkUnitSpec> units = IntStream.range(0, 6).mapToObj(i -> unit("pkg.RestartTest" + i)).toList();
            restarted.submitWork(sessionId, withRunner(TestWork.submission("sub-after-restart", "module", List.of(), Map.of(),
                    units, 0, 0)));

            assertThat(after.listPartitions(sessionId)).hasSize(partitionCount)
                    .allSatisfy(partition -> assertThat(partition.workUnits()).hasSize(largestPartition));
        }
    }

    @Test
    void shouldRestoreAssignmentsAndDeduplicateReplayedWorkerResultsAfterRestart() {
        String jdbcUrl = newDatabaseUrl();
        var config = DistributionCoordinatorConfig.builder().defaultMaxPartitionSize(1).build();
        String sessionId;
        PartitionAssignPayload interrupted;
        assertThat(DistributionJson.fromJson(
                "{\"submissionId\":\"legacy\",\"partitionsCreated\":0,\"partitionIds\":[],\"cachedBlobs\":0,\"uploadedBlobs\":0}",
                org.citrusframework.distribution.model.SubmitWorkResponse.class).afterSequence()).isZero();
        Long firstSubmittedAt;
        SubmitWorkRequest request = withRunner(TestWork.submission("stable-submission", "module", List.of(),
                Map.of("test.setting", "durable"), List.of(unit("pkg.First"), unit("pkg.Second")), 0, 0));
        try (var running = new JdbcDistributionStore(jdbcUrl, username(), password())) {
            running.initialize();
            coordinator = newCoordinator(config, running, new CoordinatorEventStreamHub(running));
            sessionId = coordinator.createSession(new CreateSessionRequest("citrus", "main", "abc", List.of(), 1, 2))
                    .sessionId();
            assertThat(coordinator.getSessionDetail(sessionId).orElseThrow().firstSubmittedAt()).isNull();
            var initial = coordinator.submitWork(sessionId, request);
            firstSubmittedAt = coordinator.getSessionDetail(sessionId).orElseThrow().firstSubmittedAt();
            assertThat(firstSubmittedAt).isNotNull().isEqualTo(initial.acceptedAt());
            assertThat(initial.afterSequence()).isPositive();
            assertThat(coordinator.submitWork(sessionId, request)).isEqualTo(initial);
            assertThat(running.findWorkSubmission(sessionId, request.submissionId())).contains(initial);
            Worker worker = register("old-connection", "worker-a", Map.of());
            interrupted = worker.lastAssignment();
            assertThat(running.listPartitions(sessionId)).extracting(PartitionRecord::state)
                    .containsExactlyInAnyOrder(PartitionState.ASSIGNED, PartitionState.PENDING);
        }
        try (var persisted = new JdbcDistributionStore(jdbcUrl, username(), password())) {
            persisted.initialize();
            coordinator = newCoordinator(config, persisted, new CoordinatorEventStreamHub(persisted));
            coordinator.restorePendingWork();
            assertThat(coordinator.submitWork(sessionId, request).partitionIds()).hasSize(2);
            assertThat(coordinator.getSessionDetail(sessionId).orElseThrow().firstSubmittedAt()).isEqualTo(firstSubmittedAt);
            Worker recovered = register("new-connection", "worker-a", Map.of());
            var test = new WorkerTestEventPayload(interrupted.partitionId(), sessionId, 1, "key", "pkg.Test", "one",
                    TestOutcomeStatus.PASSED, 10L, null, null, List.of());
            Map<String, Object> delivery = new java.util.LinkedHashMap<>(DistributionJson.mapper().convertValue(test,
                    new tools.jackson.core.type.TypeReference<Map<String, Object>>() { }));
            delivery.put(WorkerWsMessage.DELIVERY_ID, "0000000000000000001-00000000-0000-0000-0000-000000000001");
            recovered.send(WorkerWsMessage.TEST_EVENT, delivery);
            recovered.send(WorkerWsMessage.TEST_EVENT, delivery);
            assertThat(recovered.messagesOfType(WorkerWsMessage.RESULT_ACK)).hasSize(2);
            assertThat(persisted.listTestExecutions(sessionId)).hasSize(1);

            Worker another = register("another-connection", "worker-b", Map.of());
            var retried = List.of(recovered.lastAssignment(), another.lastAssignment()).stream()
                    .filter(a -> a.partitionId().equals(interrupted.partitionId())).findFirst().orElseThrow();
            assertThat(retried.attempt()).isEqualTo(2);
            assertThat(retried.systemProperties()).containsEntry("test.setting", "durable");
            for (Worker worker : List.of(recovered, another)) {
                var assignment = worker.lastAssignment();
                worker.testEvent(assignment, assignment.attempt(),
                        assignment.partitionId().equals(retried.partitionId()) ? "one" : "two");
                worker.complete(assignment, assignment.attempt(), List.of());
            }
            assertThat(coordinator.completeSession(sessionId, new CompleteSessionRequest(0, 0, 0, 0L)).passedTests())
                    .isEqualTo(2);
            List<CoordinatorEvent> events = new java.util.ArrayList<>();
            persisted.replayEvents(sessionId, 0, 0, events::add);
            assertThat(events).extracting(CoordinatorEvent::type)
                    .contains("session.created", "work.submitted", "partition.requeued", "session.completed");
            assertThat(events).extracting(CoordinatorEvent::sequence).doesNotHaveDuplicates().isSorted();
        }
    }

    @Test
    void acknowledgesBatchesThatCanNeverBeRecordedWithoutStoringThem() {
        String session = newSession(1);
        submit(session, "work", List.of(), List.of(), false, unit("pkg.Test"));
        Worker worker = register("connection", "worker-a", Map.of());
        var assignment = worker.lastAssignment();
        worker.send("test.events", Map.of("events", List.of(), WorkerWsMessage.DELIVERY_ID,
                "0000000000000000001-00000000-0000-0000-0000-000000000011"));
        var mixed = List.of(
                new WorkerTestEventPayload(assignment.partitionId(), session, assignment.attempt(), "key", "pkg.Test",
                        "one", TestOutcomeStatus.PASSED, 5L, null, null, List.of()),
                new WorkerTestEventPayload("other-partition", session, assignment.attempt(), "key", "pkg.Test",
                        "two", TestOutcomeStatus.PASSED, 5L, null, null, List.of()));
        worker.send("test.events", Map.of("events", mixed, WorkerWsMessage.DELIVERY_ID,
                "0000000000000000001-00000000-0000-0000-0000-000000000012"));

        assertThat(worker.messagesOfType(WorkerWsMessage.RESULT_ACK)).hasSize(2);
        assertThat(store.listTestExecutions(session)).isEmpty();
    }

    @Test
    void recordsAndAcknowledgesRetriedBatchExactlyOnce() {
        String session = newSession(1);
        submit(session, "work", List.of(), List.of(), false, unit("pkg.Test"));
        Worker worker = register("connection", "worker-a", Map.of());
        var assignment = worker.lastAssignment();
        var events = List.of("one", "two").stream().map(name -> new WorkerTestEventPayload(
                assignment.partitionId(), session, assignment.attempt(), "key", "pkg.Test", name,
                TestOutcomeStatus.PASSED, 5L, null, null, List.of())).toList();
        var envelope = Map.of("events", events, WorkerWsMessage.DELIVERY_ID,
                "0000000000000000001-00000000-0000-0000-0000-000000000001");
        worker.send("test.events", envelope);
        worker.send("test.events", envelope);
        assertThat(worker.messagesOfType(WorkerWsMessage.RESULT_ACK)).hasSize(2);
        assertThat(store.listTestExecutions(session)).extracting(row -> row.testName())
                .containsExactlyInAnyOrder("one", "two");
        List<CoordinatorEvent> history = new java.util.ArrayList<>();
        store.replayEvents(session, 0, 0, history::add);
        assertThat(history.stream().filter(event -> event.type().equals("test.event")))
                .extracting(event -> event.data().get("testName")).containsExactly("one", "two");
    }

    @Test
    void redeliversABatchWhoseAckWasLostAcrossAReconnectAndRecordsEachEventExactlyOnce() {
        String session = newSession(1);
        submit(session, "work", List.of(), List.of(), false, unit("pkg.Test"));
        Worker before = register("before-reconnect", "worker-a", Map.of());
        var assignment = before.lastAssignment();
        var journal = new org.citrusframework.distribution.model.ResultJournal(tempDir.resolve("worker-journal"));
        var events = List.of("one", "two", "three").stream().map(name -> DistributionJson.convert(
                new WorkerTestEventPayload(assignment.partitionId(), session, assignment.attempt(), "key", "pkg.Test",
                        name, TestOutcomeStatus.PASSED, 5L, null, null, List.of()), Map.class)).toList();
        WorkerWsMessage batch = journal.persist(WorkerWsMessage.TEST_EVENTS, Map.of("events", events));

        // The coordinator records the batch, but the connection drops before its ack reaches the worker.
        before.send(batch.type(), batch.payload());
        assertThat(before.messagesOfType(WorkerWsMessage.RESULT_ACK)).hasSize(1);
        coordinator.handleWorkerDisconnect("before-reconnect");

        Worker after = register("after-reconnect", "worker-a", Map.of());
        journal.replay(message -> after.send(message.type(), message.payload()), true);
        assertThat(after.messagesOfType(WorkerWsMessage.RESULT_ACK)).singleElement().satisfies(ack ->
                assertThat(ack.payload()).containsEntry(WorkerWsMessage.DELIVERY_ID,
                        batch.payload().get(WorkerWsMessage.DELIVERY_ID)));
        after.messagesOfType(WorkerWsMessage.RESULT_ACK).forEach(ack ->
                journal.acknowledge((String) ack.payload().get(WorkerWsMessage.DELIVERY_ID)));

        assertThat(store.listTestExecutions(session)).extracting(TestExecutionRecord::testName)
                .containsExactlyInAnyOrder("one", "two", "three");
        List<CoordinatorEvent> history = new java.util.ArrayList<>();
        store.replayEvents(session, 0, 0, history::add);
        assertThat(history.stream().filter(event -> event.type().equals("test.event")))
                .extracting(event -> event.data().get("testName")).containsExactly("one", "two", "three");
        var remaining = new java.util.ArrayList<WorkerWsMessage>();
        new org.citrusframework.distribution.model.ResultJournal(tempDir.resolve("worker-journal")).replay(remaining::add, true);
        assertThat(remaining).isEmpty();
    }

    @Test
    void failureOutputNeverReachesEventHistory() {
        // The hub broadcasts to SSE subscribers exactly the events of the writes it committed.
        var live = new CopyOnWriteArrayList<CoordinatorEvent>();
        store = new JdbcDistributionStore(newDatabaseUrl(), username(), password()) {
            @Override
            public List<Long> appendTestEvents(String deliveryId, List<TestEventWrite> writes) {
                writes.forEach(write -> live.add(write.event()));
                return super.appendTestEvents(deliveryId, writes);
            }
        };
        store.initialize();
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder().cacheDir(tempDir.resolve("cache"))
                .clock(fixtureClock::get).leaseTimeoutMs(LEASE_MS).build(), store, new CoordinatorEventStreamHub(store));
        String session = newSession(1);
        submit(session, "work", List.of(), List.of(), false, unit("pkg.Test"));
        Worker worker = register("connection", "worker-a", Map.of());
        var assignment = worker.lastAssignment();
        var output = new FailureOutput(TestOutputState.CAPTURED,
                List.of(OutputChunk.out("x".repeat(10 * 1024)), OutputChunk.err("trace")), 10 * 1024 + 5, 10 * 1024 + 5, false);
        var failed = new WorkerTestEventPayload(assignment.partitionId(), session, assignment.attempt(), "key", "pkg.Test",
                "fails", TestOutcomeStatus.FAILED, 5L, "boom", "stack", List.of(), "uid",
                org.citrusframework.distribution.model.TestFailureKind.ASSERTION, output);

        worker.send(WorkerWsMessage.TEST_EVENTS, Map.of("events", List.of(DistributionJson.convert(failed, Map.class)),
                WorkerWsMessage.DELIVERY_ID, "0000000000000000001-00000000-0000-0000-0000-000000000001"));
        assertThat(worker.messagesOfType(WorkerWsMessage.RESULT_ACK)).hasSize(1);

        List<CoordinatorEvent> history = new ArrayList<>();
        store.replayEvents(session, 0, 0, history::add);
        assertThat(history).isNotEmpty().allSatisfy(event ->
                assertThat(DistributionJson.toJson(event)).doesNotContain("\"output\"").doesNotContain("xxxxxxxx"));
        assertThat(history.stream().filter(event -> event.type().equals("test.event")))
                .singleElement().satisfies(event -> assertThat(event.data()).containsEntry("failureKind", "ASSERTION"));
        assertThat(live).hasSize(1).allSatisfy(event ->
                assertThat(DistributionJson.toJson(event)).doesNotContain("\"output\"").doesNotContain("xxxxxxxx"));
        assertThat(DistributionJson.toJson(coordinator.getSessionDetail(session).orElseThrow()))
                .doesNotContain("\"output\"").doesNotContain("xxxxxxxx");
        TestExecutionRecord result = store.listTestExecutions(session).getFirst();
        assertThat(DistributionJson.toJson(result)).doesNotContain("xxxxxxxx");

        assertThat(coordinator.listTestLogs(session)).extracting(TestLogRecord::executionId).containsExactly(result.id());
        assertThat(coordinator.findTestLog(session, result.id())).hasValueSatisfying(log -> {
            assertThat(log.chunks()).containsExactlyElementsOf(output.chunks());
            assertThat(log.reportFile()).isEqualTo("TEST-pkg.Test.xml");
        });
    }

    @Test
    void passedTestOutputIsNotStored() {
        String session = newSession(1);
        submit(session, "work", List.of(), List.of(), false, unit("pkg.Test"));
        Worker worker = register("connection", "worker-a", Map.of());
        var assignment = worker.lastAssignment();
        var output = new FailureOutput(TestOutputState.CAPTURED, List.of(OutputChunk.out("passing output")), 14, 14, false);
        var passed = new WorkerTestEventPayload(assignment.partitionId(), session, assignment.attempt(), "key", "pkg.Test",
                "passes", TestOutcomeStatus.PASSED, 5L, null, null, List.of(), "uid", null, output);

        worker.send(WorkerWsMessage.TEST_EVENTS, Map.of("events", List.of(DistributionJson.convert(passed, Map.class)),
                WorkerWsMessage.DELIVERY_ID, "0000000000000000001-00000000-0000-0000-0000-000000000001"));
        assertThat(worker.messagesOfType(WorkerWsMessage.RESULT_ACK)).hasSize(1);

        assertThat(store.listTestExecutions(session)).hasSize(1);
        assertThat(coordinator.listTestLogs(session)).isEmpty();
        List<CoordinatorEvent> history = new ArrayList<>();
        store.replayEvents(session, 0, 0, history::add);
        assertThat(history).allSatisfy(event ->
                assertThat(DistributionJson.toJson(event)).doesNotContain("passing output"));
    }

    @Test
    void localFailedTestOutputIsStored() {
        String sessionId = newSession(1);
        var output = new FailureOutput(TestOutputState.CAPTURED, List.of(OutputChunk.out("local failure output")),
                20, 20, false);
        var failed = new WorkerTestEventPayload("local", sessionId, 1, "key", "pkg.LocalIT", "fails",
                TestOutcomeStatus.FAILED, 7L, "boom", null, List.of(), "uid", null, output);
        var passed = new WorkerTestEventPayload("local", sessionId, 1, "key2", "pkg.LocalIT", "passes",
                TestOutcomeStatus.PASSED, 7L, null, null, List.of(), "uid2", null, output);

        assertThat(coordinator.reportLocalTests(sessionId, new ReportLocalTestsRequest("local-host",
                List.of(failed, passed)))).isEqualTo(2);

        TestExecutionRecord failedRow = store.listTestExecutions(sessionId).stream()
                .filter(row -> row.status() == TestOutcomeStatus.FAILED).findFirst().orElseThrow();
        assertThat(coordinator.listTestLogs(sessionId)).extracting(TestLogRecord::executionId)
                .containsExactly(failedRow.id());
        assertThat(coordinator.findTestLog(sessionId, failedRow.id())).hasValueSatisfying(log ->
                assertThat(log.chunks()).containsExactlyElementsOf(output.chunks()));
        List<CoordinatorEvent> history = new ArrayList<>();
        store.replayEvents(sessionId, 0, 0, history::add);
        assertThat(history).isNotEmpty().allSatisfy(event ->
                assertThat(DistributionJson.toJson(event)).doesNotContain("local failure output"));
    }

    @Test
    void shouldStoreRepeatedLocalJournalDeliveryOnce() {
        String sessionId = coordinator.createSession(new CreateSessionRequest("citrus", "main", "abc", List.of(), 0, 1))
                .sessionId();
        var event = new WorkerTestEventPayload("local", sessionId, 1, "key", "pkg.Test", "test",
                TestOutcomeStatus.PASSED, 7L, null, null, List.of());
        var delivery = new ReportLocalTestsRequest("local-host", List.of(event),
                "0000000000000000001-00000000-0000-0000-0000-000000000002");
        assertThat(coordinator.reportLocalTests(sessionId, delivery)).isEqualTo(1);
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder().build(), store, new CoordinatorEventStreamHub(store));
        assertThat(coordinator.reportLocalTests(sessionId, delivery)).isZero();
        assertThat(store.listTestExecutions(sessionId)).hasSize(1);
        assertThat(coordinator.completeSession(sessionId, new CompleteSessionRequest(0, 0, 0, 0L)).passedTests())
                .isEqualTo(1);
    }

    @Test
    void acknowledgesSingleAndBatchedLocalRetriesWithAnOversizedEndpointList() {
        String session = newSession(1);
        String deliveryId = "0000000000000000001-00000000-0000-0000-0000-000000000001";
        var endpoints = List.of("jms:input", "long-endpoint-" + "x".repeat(4096));
        var result = new WorkerTestEventPayload("local", session, 1, "unit", "Test", "example",
                TestOutcomeStatus.PASSED, 2, null, null, endpoints);
        var single = new ReportLocalTestsRequest("mac", List.of(result), deliveryId);
        var batch = ReportLocalTestsRequest.batch("mac", List.of(new ReportLocalTestsRequest.Delivery(deliveryId, result)));

        assertThat(coordinator.reportLocalTests(session, single)).isOne();
        assertThat(coordinator.reportLocalTests(session, single)).isZero();
        assertThat(coordinator.reportLocalTests(session, batch)).isZero();
        assertThat(coordinator.getSessionDetail(session).orElseThrow().session().passedTests()).isOne();
        assertThat(store.listTestExecutions(session)).singleElement()
                .satisfies(record -> assertThat(record.endpoints()).containsExactly("jms:input"));
        List<CoordinatorEvent> events = new ArrayList<>();
        store.replayEvents(session, 0, 0, events::add);
        assertThat(events).filteredOn(event -> "test.event".equals(event.type())).singleElement()
                .satisfies(event -> assertThat(event.data().get("endpoints")).isEqualTo(endpoints));
    }

    @Test
    void deduplicatesLocalBatchesByIndividualIdWhenRetriedOrRegrouped() {
        String sessionId = newSession(1);
        String firstId = "0000000000000000001-00000000-0000-0000-0000-000000000001";
        String secondId = "0000000000000000002-00000000-0000-0000-0000-000000000002";
        String thirdId = "0000000000000000003-00000000-0000-0000-0000-000000000003";
        var output = new FailureOutput(TestOutputState.CAPTURED, List.of(OutputChunk.out("local failure output")),
                20, 20, false);
        var failed = new WorkerTestEventPayload("local", sessionId, 1, "unit", "pkg.Tests", "retries",
                TestOutcomeStatus.FAILED, 10L, "boom", null, List.of(), "retry", null, output);
        var passed = new WorkerTestEventPayload("local", sessionId, 1, "unit", "pkg.Tests", "retries",
                TestOutcomeStatus.PASSED, 5L, null, null, List.of(), "retry");
        var other = new WorkerTestEventPayload("local", sessionId, 1, "unit", "pkg.Tests", "other",
                TestOutcomeStatus.PASSED, 5L, null, null, List.of(), "other");

        var batch = ReportLocalTestsRequest.batch("local-host", List.of(
                new ReportLocalTestsRequest.Delivery(firstId, failed), new ReportLocalTestsRequest.Delivery(secondId, passed)));
        assertThat(coordinator.reportLocalTests(sessionId, batch)).isEqualTo(2);
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder().build(), store, new CoordinatorEventStreamHub(store));
        assertThat(coordinator.reportLocalTests(sessionId, batch)).isZero();
        assertThat(coordinator.reportLocalTests(sessionId, new ReportLocalTestsRequest("local-host", List.of(passed), secondId)))
                .isZero();
        var regrouped = ReportLocalTestsRequest.batch("local-host", List.of(
                new ReportLocalTestsRequest.Delivery(secondId, passed), new ReportLocalTestsRequest.Delivery(thirdId, other)));
        assertThat(coordinator.reportLocalTests(sessionId, regrouped)).isOne();

        assertThat(store.listTestExecutions(sessionId)).extracting(TestExecutionRecord::id)
                .containsExactlyInAnyOrder(firstId, secondId, thirdId);
        assertThat(store.listTestExecutions(sessionId)).filteredOn(r -> r.id().equals(secondId)).singleElement()
                .satisfies(result -> {
                    assertThat(result.attempt()).isEqualTo(2);
                    assertThat(result.flaky()).isTrue();
                });
        assertThat(coordinator.findTestLog(sessionId, firstId)).hasValueSatisfying(log ->
                assertThat(log.chunks()).containsExactlyElementsOf(output.chunks()));
        List<CoordinatorEvent> history = new ArrayList<>();
        store.replayEvents(sessionId, 0, 0, history::add);
        assertThat(history).filteredOn(event -> event.type().equals("test.event"))
                .extracting(event -> event.data().get("testName")).containsExactly("retries", "retries", "other");
        assertThat(history).allSatisfy(event ->
                assertThat(DistributionJson.toJson(event)).doesNotContain("local failure output"));

        var otherSession = newSession(1);
        assertThatThrownBy(() -> coordinator.reportLocalTests(otherSession, batch))
                .isInstanceOf(IllegalStateException.class);
        assertThat(store.listTestExecutions(otherSession)).isEmpty();
        var otherSource = ReportLocalTestsRequest.batch("local-fallback", batch.deliveries());
        assertThatThrownBy(() -> coordinator.reportLocalTests(sessionId, otherSource))
                .isInstanceOf(IllegalStateException.class);
        assertThat(store.listTestExecutions(sessionId)).hasSize(3);
    }

    @Test
    void reconcilesSingleLocalResultAfterCommitThrows() {
        var fault = useCommittedLocalResultFailureStore();
        String session = newSession(1);
        var request = new ReportLocalTestsRequest("local-host", List.of(localResultFixture(session)),
                "0000000000000000001-00000000-0000-0000-0000-000000000001");
        fault.failSingle = true;

        assertThatThrownBy(() -> coordinator.reportLocalTests(session, request)).hasMessage("Simulated lost commit response");
        assertThat(store.listTestExecutions(session)).hasSize(1);
        assertThat(coordinator.getSessionDetail(session).orElseThrow().session().passedTests()).isZero();

        assertThat(coordinator.reportLocalTests(session, request)).isZero();
        assertThat(coordinator.getSessionDetail(session).orElseThrow().session().passedTests()).isEqualTo(1);
        assertThat(coordinator.reportLocalTests(session, request)).isZero();
        assertThat(coordinator.completeSession(session, new CompleteSessionRequest(0, 0, 0, 0L)).passedTests())
                .isEqualTo(1);
        assertThat(store.listTestExecutions(session)).hasSize(1);
    }

    @Test
    void restoresRunningSummaryWhenRetryFollowsACoordinatorRestart() {
        var fault = useCommittedLocalResultFailureStore();
        String session = newSession(1);
        var request = new ReportLocalTestsRequest("local-host", List.of(localResultFixture(session)),
                "0000000000000000001-00000000-0000-0000-0000-000000000001");
        fault.failSingle = true;
        assertThatThrownBy(() -> coordinator.reportLocalTests(session, request)).hasMessage("Simulated lost commit response");
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder().build(), store, new CoordinatorEventStreamHub(store));

        assertThat(coordinator.reportLocalTests(session, request)).isZero();
        assertThat(coordinator.getSessionDetail(session).orElseThrow().session().passedTests()).isEqualTo(1);
        assertThat(store.listTestExecutions(session)).hasSize(1);
    }

    @Test
    void reconcilesCommittedLocalBatchBeforeComputingAttemptsForNewResults() {
        var fault = useCommittedLocalResultFailureStore();
        String session = newSession(1);
        String passId = "0000000000000000001-00000000-0000-0000-0000-000000000001";
        String failureId = "0000000000000000002-00000000-0000-0000-0000-000000000002";
        String recoveryId = "0000000000000000003-00000000-0000-0000-0000-000000000003";
        var passed = localResultFixture(session);
        var failed = new WorkerTestEventPayload("local", session, 1, "retry", "pkg.Tests", "retry",
                TestOutcomeStatus.FAILED, 4L, "boom", null, List.of());
        var recovered = new WorkerTestEventPayload("local", session, 1, "retry", "pkg.Tests", "retry",
                TestOutcomeStatus.PASSED, 3L, null, null, List.of());
        var original = ReportLocalTestsRequest.batch("local-host", List.of(
                new ReportLocalTestsRequest.Delivery(passId, passed), new ReportLocalTestsRequest.Delivery(failureId, failed)));
        fault.failBatch = true;

        assertThatThrownBy(() -> coordinator.reportLocalTests(session, original)).hasMessage("Simulated lost commit response");
        assertThat(store.listTestExecutions(session)).hasSize(2);
        assertThat(coordinator.getSessionDetail(session).orElseThrow().session().totalTests()).isZero();

        var retry = ReportLocalTestsRequest.batch("local-host", List.of(
                new ReportLocalTestsRequest.Delivery(recoveryId, recovered),
                new ReportLocalTestsRequest.Delivery(failureId, failed), new ReportLocalTestsRequest.Delivery(passId, passed)));
        assertThat(coordinator.reportLocalTests(session, retry)).isEqualTo(1);
        assertThat(coordinator.reportLocalTests(session, retry)).isZero();
        assertThat(coordinator.getSessionDetail(session).orElseThrow().session().passedTests()).isEqualTo(2);
        var finished = coordinator.completeSession(session, new CompleteSessionRequest(0, 0, 0, 0L));
        assertThat(finished.passedTests()).isEqualTo(2);
        assertThat(finished.failedTests()).isZero();
        assertThat(store.listTestExecutions(session)).hasSize(3)
                .filteredOn(result -> recoveryId.equals(result.id())).singleElement().satisfies(result -> {
                    assertThat(result.attempt()).isEqualTo(2);
                    assertThat(result.flaky()).isTrue();
                });
    }

    @Test
    void recoversFullLegacyTestNamesInCommittedLocalBatch() {
        var fault = useCommittedLocalResultFailureStore();
        String session = newSession(1);
        String prefix = "shared display name ".repeat(30);
        String first = prefix + "first";
        String second = prefix + "second";
        var batch = ReportLocalTestsRequest.batch("local-host", List.of(
                new ReportLocalTestsRequest.Delivery("0000000000000000001-00000000-0000-0000-0000-000000000001",
                        namedLocalResult(session, first, TestOutcomeStatus.FAILED)),
                new ReportLocalTestsRequest.Delivery("0000000000000000002-00000000-0000-0000-0000-000000000002",
                        namedLocalResult(session, second, TestOutcomeStatus.FAILED))));
        fault.failBatch = true;
        assertThatThrownBy(() -> coordinator.reportLocalTests(session, batch)).hasMessage("Simulated lost commit response");
        assertThat(coordinator.reportLocalTests(session, batch)).isZero();
        assertThat(coordinator.getSessionDetail(session).orElseThrow().session().failedTests()).isEqualTo(2);

        assertThat(coordinator.reportLocalTests(session, new ReportLocalTestsRequest("local-host",
                List.of(namedLocalResult(session, first, TestOutcomeStatus.PASSED))))).isEqualTo(1);
        var attempts = store.listTestExecutions(session);
        assertThat(attempts).hasSize(3).filteredOn(result -> result.status() == TestOutcomeStatus.PASSED)
                .singleElement().satisfies(result -> {
                    assertThat(result.attempt()).isEqualTo(2);
                    assertThat(result.flaky()).isTrue();
                });
        var finished = coordinator.completeSession(session, new CompleteSessionRequest(0, 0, 0, 0L));
        assertThat(finished.totalTests()).isEqualTo(2);
        assertThat(finished.passedTests()).isEqualTo(1);
        assertThat(finished.failedTests()).isEqualTo(1);
    }

    @Test
    void recoversFullLegacyTestNameFromAcknowledgedResultAfterRestart() {
        String session = newSession(1);
        String name = "long display name ".repeat(35);
        assertThat(coordinator.reportLocalTests(session, new ReportLocalTestsRequest("local-host",
                List.of(namedLocalResult(session, name, TestOutcomeStatus.FAILED))))).isEqualTo(1);
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder().build(), store, new CoordinatorEventStreamHub(store));

        assertThat(coordinator.reportLocalTests(session, new ReportLocalTestsRequest("local-host",
                List.of(namedLocalResult(session, name, TestOutcomeStatus.PASSED))))).isEqualTo(1);
        assertThat(store.listTestExecutions(session)).filteredOn(result -> result.status() == TestOutcomeStatus.PASSED)
                .singleElement().satisfies(result -> {
                    assertThat(result.attempt()).isEqualTo(2);
                    assertThat(result.flaky()).isTrue();
                });
        var finished = coordinator.completeSession(session, new CompleteSessionRequest(0, 0, 0, 0L));
        assertThat(finished.totalTests()).isEqualTo(1);
        assertThat(finished.passedTests()).isEqualTo(1);
        assertThat(finished.failedTests()).isZero();
    }

    @Test
    void countsRemoteFailureAndLocalRetryWithLongLegacyNameAsOneTestAfterRestart() {
        String sessionId = newSession(1);
        String name = "legacy remotely executed display name ".repeat(20).substring(0, 600);
        submit(sessionId, "work", List.of(), List.of(), false, unit("pkg.Test"));
        Worker worker = register("connection", "worker-a", Map.of());
        var assignment = worker.lastAssignment();
        var failed = new WorkerTestEventPayload(assignment.partitionId(), sessionId, assignment.attempt(),
                "pkg.Test", "pkg.Test", name, TestOutcomeStatus.FAILED, 4L, "boom", null, List.of());
        worker.send(WorkerWsMessage.TEST_EVENT, DistributionJson.convert(failed, Map.class));
        worker.complete(assignment, assignment.attempt(), List.of());

        var passed = new WorkerTestEventPayload("local", sessionId, 1, "pkg.Test", "pkg.Test", name,
                TestOutcomeStatus.PASSED, 2L, null, null, List.of());
        assertThat(coordinator.reportLocalTests(sessionId, new ReportLocalTestsRequest("local-host", List.of(passed))))
                .isEqualTo(1);
        assertThat(coordinator.getSessionDetail(sessionId).orElseThrow().session().failedTests()).isZero();
        assertThat(store.listTestExecutions(sessionId)).filteredOn(row -> "local".equals(row.partitionId()))
                .singleElement().satisfies(row -> {
                    assertThat(row.attempt()).isEqualTo(2);
                    assertThat(row.flaky()).isTrue();
                });

        coordinator = newCoordinator(DistributionCoordinatorConfig.builder().build(), store, new CoordinatorEventStreamHub(store));
        var finished = coordinator.completeSession(sessionId, new CompleteSessionRequest(0, 0, 0, 0L));
        assertThat(finished.totalTests()).isEqualTo(1);
        assertThat(finished.passedTests()).isEqualTo(1);
        assertThat(finished.failedTests()).isZero();
        assertThat(finished.status()).isEqualTo(SessionStatus.PASSED);
    }

    private static WorkerTestEventPayload namedLocalResult(String session, String name, TestOutcomeStatus status) {
        return new WorkerTestEventPayload("local", session, 1, "test", "pkg.Tests", name, status, 5L, null, null, List.of());
    }

    private static WorkerTestEventPayload localResultFixture(String session) {
        return new WorkerTestEventPayload("local", session, 1, "test", "pkg.Tests", "test",
                TestOutcomeStatus.PASSED, 5L, null, null, List.of());
    }

    private CommittedLocalResultFailureStore useCommittedLocalResultFailureStore() {
        var fault = new CommittedLocalResultFailureStore();
        fault.initialize();
        store = fault;
        hub = new CoordinatorEventStreamHub(store);
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder().build(), store, hub);
        return fault;
    }

    private static final class CommittedLocalResultFailureStore extends JdbcDistributionStore {
        private boolean failSingle;
        private boolean failBatch;

        CommittedLocalResultFailureStore() {
            super(newDatabaseUrl(), username(), password());
        }

        @Override
        public long appendEvent(CoordinatorEvent event, String deliveryId, TestExecutionRecord result,
                                List<PartitionRecord> partitions, FailureOutput output) {
            long sequence = super.appendEvent(event, deliveryId, result, partitions, output);
            if (deliveryId != null && "local".equals(event.partitionId()) && failSingle) {
                failSingle = false;
                throw new IllegalStateException("Simulated lost commit response");
            }
            return sequence;
        }

        @Override
        public List<Long> appendLocalTestEvents(List<TestEventWrite> events) {
            List<Long> sequences = super.appendLocalTestEvents(events);
            if (failBatch) {
                failBatch = false;
                throw new IllegalStateException("Simulated lost commit response");
            }
            return sequences;
        }
    }

    @Test
    void shouldPreservePartitionSizeCapForDeclaredOutputs() {
        assertFastUnitsScheduled(6, List.of("target/docs"), 12, 2);
    }

    @Test
    void availableWorkersUsesOnlyDistinctIdleMatchingWorkers() {
        Map<String, String> docker = Map.of("docker", "true");
        register("busy", "busy", docker);
        var unit = new WorkUnitSpec("busy", "Busy", null, null, docker, 100L);
        submit(newSession(0), "busy", List.of(), List.of(), false, unit);

        register("first", "first", docker);
        register("duplicate", "first", docker);
        register("second", "second", docker);
        register("incompatible", "other", Map.of());
        String session = coordinator.createSession(
                new CreateSessionRequest("citrus", "main", "abc", List.of(), 0, 0)).sessionId();
        var units = IntStream.range(0, 24)
                .mapToObj(i -> new WorkUnitSpec("unit" + i, "Class" + i, null, null, docker, 100L))
                .toList();
        coordinator.submitWork(session, withRunner(new SubmitWorkRequest("available", "module", List.of(), Map.of(),
                units, 0, 0, List.of(), List.of(), false, PartitionPolicy.AVAILABLE_WORKERS, "target", null, 0, null)));

        assertThat(store.listPartitions(session)).hasSize(2)
                .allSatisfy(partition -> assertThat(partition.workUnits()).hasSize(12));
    }

    @Test
    void shouldCapWavesByDistinctEligibleOnlineWorkersIncludingBusyWorkers() {
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder()
                .defaultMaxPartitionSize(2)
                .minPartitionDurationMs(0L)
                .maxWavesPerWorker(2)
                .build(), store, hub);
        Map<String, String> docker = Map.of("docker", "true");
        Worker busy = register("docker-one", "worker-one", docker);
        String busySession = newSession(0);
        submit(busySession, "sub-busy", List.of(), List.of(), false,
                new WorkUnitSpec("pkg.BusyTest", "pkg.BusyTest", null, null, docker, 1_000L));
        assertThat(busy.assignments()).hasSize(1);

        register("docker-two", "worker-two", docker);
        register("docker-duplicate", "worker-two", docker);
        register("docker-draining", "worker-three", docker).send(WorkerWsMessage.WORKER_DRAINING, Map.of());
        register("no-docker", "worker-four", Map.of());

        String sessionId = coordinator.createSession(
                new CreateSessionRequest("citrus", "main", "abc", List.of(), 0, 0)).sessionId();
        WorkUnitSpec[] units = IntStream.range(0, 12).mapToObj(i -> {
            String key = "pkg.DockerTest" + i;
            return new WorkUnitSpec(key, key, null, null, docker, 1_000L);
        }).toArray(WorkUnitSpec[]::new);
        submit(sessionId, "sub-docker", List.of(), List.of(), false, units);

        assertThat(store.listPartitions(sessionId)).hasSize(4)
                .allSatisfy(partition -> assertThat(partition.workUnits()).hasSize(3));
    }

    @Test
    void shouldResolveAdaptiveSettingsThroughCoordinatorConfigBuilder() {
        String property = DistributionCoordinatorConfig.MIN_PARTITION_DURATION_MS_PROPERTY;
        String previous = System.getProperty(property);
        try {
            System.setProperty(property, "4500");
            assertThat(DistributionCoordinatorConfig.builder().build().minPartitionDurationMs()).isEqualTo(4_500L);
            assertThat(DistributionCoordinatorConfig.fromSettings().minPartitionDurationMs()).isEqualTo(4_500L);
            DistributionCoordinatorConfig disabled = DistributionCoordinatorConfig.builder()
                    .minPartitionDurationMs(-1L).maxWavesPerWorker(-1).build();
            assertThat(disabled.minPartitionDurationMs()).isZero();
            assertThat(disabled.maxWavesPerWorker()).isZero();
        } finally {
            if (previous == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previous);
            }
        }
    }

    private void assertFastUnitsScheduled(int requestedSize, List<String> outputs, int unitCount, int expectedPartitions) {
        String sessionId = coordinator.createSession(
                new CreateSessionRequest("citrus", "main", "abc", List.of(), requestedSize, 1)).sessionId();
        register("one", "worker-one", WORKSPACE_CAPS);
        register("two", "worker-two", WORKSPACE_CAPS);

        WorkUnitSpec[] units = IntStream.range(0, unitCount).mapToObj(i -> {
            WorkUnitSpec unit = unit("pkg.FastTest" + i);
            store.saveTestExecution(new TestExecutionRecord("historical-" + i, "history", "part", "worker",
                    unit.key(), unit.className(), "test", TestOutcomeStatus.PASSED, 200L, 1,
                    false, null, null, List.of(), 1L));
            return unit;
        }).toArray(WorkUnitSpec[]::new);
        submit(sessionId, "sub-fast", List.of(), outputs, false, units);

        assertThat(store.listPartitions(sessionId)).hasSize(expectedPartitions);
    }

    @Test
    void shouldGateWorkspacePartitionsOnCapabilityAndForwardWorkspaceFields() {
        String sessionId = newSession(1);
        Worker legacy = register("legacy", "worker-legacy", Map.of());

        ArtifactRef blob = new ArtifactRef("resources.zip", "d".repeat(64), ArtifactKind.DIRECTORY_ZIP, 10L);
        List<WorkspaceFileSet> inputs = List.of(new WorkspaceFileSet("src/test/resources", blob));
        submit(sessionId, "sub-ws", inputs, List.of("target/docs"), false, unit("ws.A"));
        assertThat(legacy.assignments()).as("pre-workspace worker must not receive workspace partitions").isEmpty();
        assertThat(store.listPartitions(sessionId)).singleElement()
                .satisfies(p -> assertThat(p.requiredCapabilities()).containsEntry(DistributionSettings.WORKSPACE_CAPABILITY_KEY, "true"));

        Worker modern = register("modern", "worker-modern", WORKSPACE_CAPS);
        PartitionAssignPayload assign = modern.lastAssignment();
        assertThat(assign.attempt()).isEqualTo(1);
        assertThat(assign.inputArtifacts()).isEqualTo(inputs);
        assertThat(assign.outputPaths()).containsExactly("target/docs");
        assertThat(assign.workingDirectory()).isEqualTo("target");

        submit(sessionId, "sub-fork-only", List.of(), List.of(), true, unit("fork.B"));
        assertThat(legacy.assignments()).as("fork=true alone also requires a workspace worker").isEmpty();

        submit(sessionId, "sub-plain", List.of(), List.of(), false, unit("plain.C"));
        assertThat(legacy.assignments()).singleElement()
                .satisfies(a -> assertThat(a.workUnits()).extracting(WorkUnitSpec::key).containsExactly("plain.C"));
    }

    @Test
    void assignmentCarriesTheSubmittedRunner() {
        String sessionId = newSession(1);
        Worker worker = register("conn-1", "worker-1", Map.of());
        RunnerBundle runner = runnerBundle();

        submitWithRunner(sessionId, runner);

        assertThat(worker.lastAssignment().runner()).isEqualTo(runner);
    }

    @Test
    void assignmentAfterACoordinatorRestartCarriesTheRunner() {
        String sessionId = newSession(1);
        register("conn-1", "worker-1", Map.of());
        RunnerBundle runner = runnerBundle();
        submitWithRunner(sessionId, runner);

        restart();
        Worker recovered = register("conn-2", "worker-1", Map.of());

        assertThat(recovered.lastAssignment().attempt()).isEqualTo(2);
        assertThat(recovered.lastAssignment().runner()).isEqualTo(runner);
    }

    private static final Map<String, String> CONTRACT_1 = Map.of(RunnerContract.capability(1), "true");
    private static final Map<String, String> CONTRACT_2 = Map.of(RunnerContract.capability(2), "true");

    @Test
    void refusesABuildWhoseRunnerNoConnectedWorkerCanStart() {
        register("conn-1", "worker-1", CONTRACT_2);
        String session = newSession(1);

        assertThatThrownBy(() -> demand(session, "work", CONTRACT_1)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("RUNNER_CONTRACT_MISMATCH: this build's test runner needs contract 1, the workers support contract 2. "
                        + "Upgrade Test Distribution in the build.");

        register("conn-2", "worker-2", Map.of(RunnerContract.capability(3), "true"));
        assertThatThrownBy(() -> demand(session, "work", CONTRACT_1)).hasMessage(RunnerContract.mismatch(1, List.of(2, 3)));
        assertThat(store.listPartitions(session)).isEmpty();
    }

    @Test
    void refusesABuildWhenThePoolsWorkersSupportNoRunnerContract() {
        useControlledClock(false);
        var pool = coordinator.createAgentPool("Local", JDK, true, "");
        joinPool("old", pool, JDK);
        String session = newSession(1);
        var requirements = new java.util.HashMap<>(JDK);
        requirements.putAll(CONTRACT_1);

        assertThatThrownBy(() -> demand(session, "work", requirements))
                .hasMessage("RUNNER_CONTRACT_MISMATCH: this build's test runner needs contract 1, the workers support none. "
                        + "Upgrade the workers.");
    }

    @Test
    void givesTheWorkToTheConnectedWorkerThatCanStartItsRunner() {
        Worker newer = register("conn-1", "worker-1", CONTRACT_2);
        Worker matching = register("conn-2", "worker-2", CONTRACT_1);

        demand(newSession(1), "work", CONTRACT_1);

        assertThat(matching.assignments()).hasSize(1);
        assertThat(newer.assignments()).isEmpty();
    }

    @Test
    void waitsWhenNoConnectedWorkerCouldRunTheWorkAnyway() {
        String session = newSession(1);
        demand(session, "nobody", CONTRACT_1);

        // This worker lacks another capability too, so its contracts say nothing about the build.
        Worker other = register("conn-1", "worker-1", Map.of("jdk", "21", RunnerContract.capability(2), "true"));
        demand(session, "newer-java", Map.of("jdk", ">=25", RunnerContract.capability(1), "true"));

        assertThat(store.listPartitions(session)).hasSize(2).allMatch(partition -> partition.state() == PartitionState.PENDING);
        assertThat(other.assignments()).isEmpty();
    }

    @Test
    void drainingWorkersSayNothingAboutTheRunnerContract() {
        String session = newSession(1);
        register("conn-1", "worker-1", CONTRACT_2);
        coordinator.drainWorker("worker-1");
        demand(session, "waits", CONTRACT_1);
        assertThat(partition(session).state()).isEqualTo(PartitionState.PENDING);

        register("conn-2", "worker-2", CONTRACT_1);
        coordinator.drainWorker("worker-2");
        register("conn-3", "worker-3", CONTRACT_2);
        assertThatThrownBy(() -> demand(session, "refused", CONTRACT_1)).hasMessage(RunnerContract.mismatch(1, List.of(2)));
    }

    @Test
    void aWorkerThatIsStillStoppingACancelledPartitionCanStartTheRunnerLater() {
        register("conn-1", "worker-1", CONTRACT_1);
        String cancelled = newSession(1);
        demand(cancelled, "cancelled", CONTRACT_1);
        coordinator.abortSession(cancelled, "stop");
        register("conn-2", "worker-2", CONTRACT_2);

        String session = newSession(1);
        demand(session, "work", CONTRACT_1);

        assertThat(partition(session).state()).isEqualTo(PartitionState.PENDING);
    }

    @Test
    void workersOfAnOnDemandSessionSayNothingAboutOtherBuilds() {
        String onDemand = newSession(1);
        var binding = reserveTwoSlotWorker(onDemand);
        var worker = new Worker("bound");
        coordinator.registerBoundWorker("bound", binding, new WorkerRegisterPayload("bound", "host", "1", "pool", null,
                CONTRACT_2, null, false, null, "r", onDemand, "credential",
                RegistrationKeyCrypto.generateSecret().sha256Hex()), worker.received::add, () -> {});
        assertThat(worker.messagesOfType(WorkerWsMessage.WORKER_REGISTERED)).hasSize(1);

        String session = newSession(1);
        demand(session, "work", CONTRACT_1);

        assertThat(partition(session).state()).isEqualTo(PartitionState.PENDING);
    }

    @Test
    void anOnDemandBuildGoesOnWhenOnlyItsSecondWorkerLacksTheRunnerContract() {
        String session = newSession(1);
        var key = AgentPoolRegistry.issueKey("pool", "", 1);
        store.insertAgentPool(new AgentPoolRecord("pool", "Managed", Map.of(), 1, 1, 1), key.stored(),
                new JdbcWorkerReservationStore.Configuration("example-provider", Map.of(), Map.of(), 2, 600_000));
        long now = fixtureClock.get();
        var ledger = store.workerReservations();
        ledger.bindSession(session, "pool", 1, "launcher", "verifier", now + 60_000, now);
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder().clock(fixtureClock::get)
                .poolUseGrants(Map.of("pool", Set.of("launcher"))).build(), store, hub);
        demand(session, "one", CONTRACT_1);
        demand(session, "two", CONTRACT_1);

        List<Worker> workers = new ArrayList<>();
        for (var capabilities : List.of(CONTRACT_1, CONTRACT_2)) {
            String name = "w" + workers.size();
            store.provisioningAudit().open(name, "pool", session, "launcher", "DEMAND", now);
            assertThat(ledger.reserve(name, session, name, "ACCEPTED", Map.of(), now)).isTrue();
            assertThat(ledger.claimDispatch(name, now)).isTrue();
            ledger.observe(name, "queued-" + name, new WorkerReservation.Result(WorkerReservation.State.QUEUED, name, "",
                    Instant.ofEpochMilli(now)));
            assertThat(ledger.authorizeRegistration(name, "pool", name, "1", SessionService.digest(name), now + 60_000, now)).isTrue();
            var worker = new Worker(name);
            coordinator.registerBoundWorker(name, new SessionCoordinator.WorkerBinding("pool", key.stored().metadata().keyId()),
                    new WorkerRegisterPayload(name, "host", "1", "pool", null, capabilities, null, false, null, name, session, name,
                            RegistrationKeyCrypto.generateSecret().sha256Hex()), worker.received::add, () -> {});
            assertThat(worker.messagesOfType(WorkerWsMessage.WORKER_REGISTERED)).hasSize(1);
            workers.add(worker);
        }
        Worker matching = workers.getFirst();
        var first = matching.lastAssignment();
        matching.complete(first, first.attempt(), List.of());

        assertThat(matching.assignments()).hasSize(2);
        assertThat(workers.getLast().assignments()).isEmpty();
        assertThat(ledger.placement(session).closed()).isFalse();
    }

    @Test
    void aPoolScaledToZeroStillGrowsAfterTheRunnerContractChanged() {
        useControlledClock(false);
        var pool = scalingPool("A", 1, 0, 20);
        joinPool("old", pool, Map.of("jdk", "21"));
        coordinator.handleWorkerDisconnect("old");
        String session = newSession(1);

        demand(session, "work", Map.of("jdk", "21", RunnerContract.capability(1), "true"));

        assertThat(poolDemand(pool).wantedWorkers()).isEqualTo(1);
    }

    @Test
    void aPoolDoesNotGrowWhileItsNewestWorkerIsConnectedAndLacksTheRunnerContract() {
        useControlledClock(false);
        var pool = scalingPool("A", 1, 0, 20);
        demand(newSession(1), "work", Map.of("jdk", "21", RunnerContract.capability(1), "true"));

        joinPool("old", pool, Map.of("jdk", "21"));
        assertThat(poolDemand(pool).waitingPartitions()).isZero();

        coordinator.handleWorkerDisconnect("old");
        assertThat(poolDemand(pool).wantedWorkers()).isEqualTo(1);
    }

    /** Work as a coordinator from before builds sent their runner stored it. */
    private void saveWorkWithoutRunner(String session, String submission, PartitionState state) {
        boolean started = state != PartitionState.PENDING;
        var partition = new PartitionRecord("p-" + submission, session, started ? "old-worker" : null, state, 1, 100L,
                started ? 1L : 0L, state == PartitionState.COMPLETED ? 2L : 0L, Map.of(), List.of(unit(submission)));
        store.saveWorkSubmission(new DistributionStore.RecoverableWork(session,
                TestWork.submission(submission, "module", List.of(), Map.of(), List.of(unit(submission)), 0, 0),
                new SubmitWorkResponse(submission, 1, List.of(partition.partitionId()), 0, 0), 1), List.of(partition),
                new CoordinatorEvent(0, "work.submitted", session, null, null, 1L, Map.of()));
    }

    @ParameterizedTest
    @EnumSource(value = PartitionState.class, names = {"PENDING", "ASSIGNED", "RUNNING"})
    void restartEndsABuildWithUnfinishedWorkThatHasNoRunner(PartitionState state) {
        String old = newSession(1);
        saveWorkWithoutRunner(old, "old", state);
        demand(old, "new", Map.of());
        String other = newSession(1);
        demand(other, "other", Map.of());

        restart();
        Worker worker = register("conn", "worker", Map.of());

        var ended = store.findSession(old).orElseThrow();
        assertThat(ended.status()).isEqualTo(SessionStatus.ABORTED);
        assertThat(ended.failureReason())
                .isEqualTo("This build was started before the coordinator was upgraded. Run it again with the new version.");
        assertThat(store.listPartitions(old)).hasSize(2).allMatch(partition -> partition.state() == PartitionState.LOST);
        assertThat(lastEvent(old, "session.aborted").data()).containsEntry("reason", ended.failureReason());
        assertThat(worker.assignments()).extracting(PartitionAssignPayload::sessionId).containsExactly(other);
    }

    @Test
    void restartKeepsBuildsWhoseWorkWithoutARunnerIsFinished() {
        String running = newSession(1);
        saveWorkWithoutRunner(running, "old", PartitionState.COMPLETED);
        demand(running, "new", Map.of());
        String finished = newSession(1);
        saveWorkWithoutRunner(finished, "older", PartitionState.COMPLETED);
        var before = coordinator.completeSession(finished, new CompleteSessionRequest(0, 0, 0, 0L));

        restart();
        Worker worker = register("conn", "worker", Map.of());

        assertThat(store.findSession(finished)).contains(before);
        assertThat(store.findSession(running).orElseThrow().status()).isEqualTo(SessionStatus.RUNNING);
        assertThat(worker.lastAssignment().sessionId()).isEqualTo(running);
    }

    private static RunnerBundle runnerBundle() {
        return new RunnerBundle(1, List.of(new ArtifactRef("runner.jar", "a".repeat(64), ArtifactKind.JAR, 10L)),
                List.of(new ArtifactRef("library.jar", "b".repeat(64), ArtifactKind.JAR, 20L)));
    }

    private void submitWithRunner(String sessionId, RunnerBundle runner) {
        coordinator.submitWork(sessionId, new SubmitWorkRequest("sub-runner", "module", List.of(), Map.of(),
                List.of(unit("runner.A")), 0, 0, List.of(), List.of(), false, PartitionPolicy.LPT, "", null, 0, runner));
    }

    @Test
    void shouldAcceptCompletionWhilePartitionIsRunningAndPublishOutputArtifacts() {
        String sessionId = newSession(1);
        Worker worker = register("conn-1", "worker-1", WORKSPACE_CAPS);
        submit(sessionId, "sub-1", List.of(), List.of("target/docs"), false, unit("a.A"));
        PartitionAssignPayload assign = worker.lastAssignment();

        worker.send(WorkerWsMessage.PARTITION_STARTED, Map.of("partitionId", assign.partitionId(), "sessionId", sessionId));
        assertThat(partition(sessionId).state()).isEqualTo(PartitionState.RUNNING);

        WorkspaceFileSet docs = new WorkspaceFileSet("target/docs",
                new ArtifactRef("docs.zip", "e".repeat(64), ArtifactKind.DIRECTORY_ZIP, 20L));
        worker.complete(assign, assign.attempt(), List.of(docs));

        assertThat(partition(sessionId).state()).isEqualTo(PartitionState.COMPLETED);
        CoordinatorEvent completed = lastEvent(sessionId, "partition.completed");
        assertThat(completed.data()).containsEntry("attempt", 1).containsKey("outputArtifacts")
                .as("lets the launcher close each class test set once all its units reported")
                .containsEntry("workUnits", List.of("a.A"));
        assertThat(DistributionJson.toJson(completed.data().get("outputArtifacts"))).contains("target/docs", "e".repeat(64));
        assertThat(completed.data()).doesNotContainKeys("testLogs", "outputCapture");
    }

    @Test
    void partitionCompletedEventCarriesTestLogs() {
        String sessionId = newSession(1);
        Worker worker = register("conn-1", "worker-1", Map.of());
        submit(sessionId, "sub-1", List.of(), List.of(), false, unit("a.A"));
        PartitionAssignPayload assign = worker.lastAssignment();

        ArtifactRef logs = new ArtifactRef("test-logs.ndjson.gz", "f".repeat(64), ArtifactKind.REGULAR_FILE, 42L);
        worker.send(WorkerWsMessage.PARTITION_COMPLETED, DistributionJson.convert(new PartitionCompletedPayload(
                assign.partitionId(), assign.sessionId(), assign.attempt(), true, null, List.of(), null,
                logs, TestOutputState.CAPTURED), Map.class));

        CoordinatorEvent completed = lastEvent(sessionId, "partition.completed");
        assertThat(completed.data()).containsEntry("outputCapture", "CAPTURED").containsKey("testLogs");
        assertThat(DistributionJson.convert(completed.data().get("testLogs"), ArtifactRef.class)).isEqualTo(logs);
    }

    @Test
    void sessionFinishedListenerRunsAfterCompleteAbortAndDelete() {
        List<String> finished = new CopyOnWriteArrayList<>();
        coordinator.setSessionFinishedListener(finished::add);
        String completedSession = newSession(1);
        String abortedSession = newSession(1);
        String runningSession = newSession(1);

        coordinator.completeSession(completedSession, new CompleteSessionRequest(0, 0, 0, 0L));
        coordinator.abortSession(abortedSession, "stop");
        assertThat(finished).containsExactly(completedSession, abortedSession);

        assertThat(coordinator.isSessionRunning(runningSession)).isTrue();
        assertThat(coordinator.isSessionRunning(completedSession)).isFalse();
        assertThat(coordinator.isSessionRunning("sess-unknown")).isFalse();

        finished.clear();
        assertThat(coordinator.deleteSession(completedSession)).isEqualTo(SessionCoordinator.Deletion.DELETED);
        assertThat(coordinator.deleteSession(runningSession)).isEqualTo(SessionCoordinator.Deletion.ACTIVE);
        assertThat(finished).containsExactly(completedSession);
    }

    @Test
    void shouldCancelExpiredLeaseAndReassignOnlyAfterWorkerConfirmsItStopped() {
        AtomicLong clock = useControlledClock(false, LEASE_MS);
        String sessionId = newSession(2);
        Worker worker = register("conn-1", "worker-1", WORKSPACE_CAPS);
        submit(sessionId, "sub-1", List.of(), List.of("target/docs"), true, unit("a.A"));
        PartitionAssignPayload first = worker.lastAssignment();
        assertThat(first.attempt()).isEqualTo(1);

        clock.addAndGet(LEASE_MS * 2);
        coordinator.sweepExpiredLeases();

        assertThat(worker.messagesOfType(WorkerWsMessage.PARTITION_CANCEL)).singleElement()
                .satisfies(cancel -> assertThat(cancel.payload())
                        .containsEntry("partitionId", first.partitionId())
                        .containsEntry("attempt", 1));
        assertThat(worker.assignments()).as("a worker still running the cancelled attempt gets no new work").hasSize(1);
        assertThat(partition(sessionId).state()).isEqualTo(PartitionState.PENDING);

        worker.heartbeat(first.partitionId());
        assertThat(worker.assignments()).as("heartbeat still naming the cancelled partition").hasSize(1);

        WorkspaceFileSet stale = new WorkspaceFileSet("target/docs",
                new ArtifactRef("stale.zip", "1".repeat(64), ArtifactKind.DIRECTORY_ZIP, 1L));
        worker.testEvent(first, 1, "staleTest");
        worker.complete(first, 1, List.of(stale));
        assertThat(store.listTestExecutions(sessionId)).as("late attempt-1 test event is discarded").isEmpty();

        PartitionAssignPayload second = worker.lastAssignment();
        assertThat(second.partitionId()).isEqualTo(first.partitionId());
        assertThat(second.attempt()).as("the late completion confirms the worker stopped; it now gets the retry").isEqualTo(2);
        assertThat(partition(sessionId).state()).isEqualTo(PartitionState.ASSIGNED);

        worker.complete(first, 1, List.of(stale));
        assertThat(partition(sessionId).state()).as("a replayed attempt-1 completion is still discarded").isEqualTo(PartitionState.ASSIGNED);

        WorkspaceFileSet fresh = new WorkspaceFileSet("target/docs",
                new ArtifactRef("fresh.zip", "2".repeat(64), ArtifactKind.DIRECTORY_ZIP, 1L));
        worker.testEvent(second, 2, "freshTest");
        worker.complete(second, 2, List.of(fresh));
        assertThat(partition(sessionId).state()).isEqualTo(PartitionState.COMPLETED);
        assertThat(store.listTestExecutions(sessionId)).extracting(e -> e.testName()).containsExactly("freshTest");
        String published = DistributionJson.toJson(lastEvent(sessionId, "partition.completed").data());
        assertThat(published).contains("2".repeat(64)).doesNotContain("1".repeat(64));
    }

    @Test
    void shouldKeepFrozenWorkerOutOfDispatchUntilItReportsNoActivePartition() throws Exception {
        String sessionId = newSession(2);
        Worker frozen = register("conn-a", "worker-a", WORKSPACE_CAPS);
        submit(sessionId, "sub-1", List.of(), List.of(), true, unit("a.A"));
        PartitionAssignPayload first = frozen.lastAssignment();
        Worker healthy = register("conn-b", "worker-b", WORKSPACE_CAPS);

        expireLeases(healthy);

        assertThat(frozen.messagesOfType(WorkerWsMessage.PARTITION_CANCEL)).hasSize(1);
        assertThat(healthy.lastAssignment().attempt()).as("the retry goes to the healthy worker").isEqualTo(2);

        submit(sessionId, "sub-2", List.of(), List.of(), true, unit("b.B"));
        assertThat(frozen.assignments()).as("frozen worker absorbs no further partitions").hasSize(1);

        frozen.heartbeat(null);
        assertThat(frozen.assignments()).hasSize(2);
        assertThat(frozen.lastAssignment().workUnits()).extracting(WorkUnitSpec::key).containsExactly("b.B");
        assertThat(first.partitionId()).isNotEqualTo(frozen.lastAssignment().partitionId());
    }

    @Test
    void shouldSkipWorkersSilentForLongerThanTheLease() throws Exception {
        String sessionId = newSession(1);
        Worker silent = register("conn-1", "worker-1", Map.of());
        fixtureClock.addAndGet(LEASE_MS * 2);
        submit(sessionId, "sub-1", List.of(), List.of(), false, unit("a.A"));
        assertThat(silent.assignments()).isEmpty();

        silent.heartbeat(null);
        assertThat(silent.assignments()).hasSize(1);
    }

    @Test
    void shouldDispatchToAWorkerBackFromSilenceEvenWhenItsBatchCannotBeCommitted() {
        var failCommits = new AtomicBoolean();
        DistributionStore failing = (DistributionStore) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {DistributionStore.class}, (proxy, method, args) -> {
                    if (failCommits.get() && method.getName().equals("appendTestEvents")) {
                        throw new StoreUnavailableException("Database connection pool exhausted", null);
                    }
                    try {
                        return method.invoke(store, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder()
                .cacheDir(tempDir.resolve("cache"))
                .clock(fixtureClock::get)
                .leaseTimeoutMs(LEASE_MS)
                .build(), store, new CoordinatorEventStreamHub(failing));
        String sessionId = newSession(1);
        Worker worker = register("conn-1", "worker-1", WORKSPACE_CAPS);
        submit(sessionId, "sub-1", List.of(), List.of(), true, unit("a.A"));
        PartitionAssignPayload first = worker.lastAssignment();
        worker.complete(first, first.attempt(), List.of());
        fixtureClock.addAndGet(LEASE_MS * 2);
        submit(sessionId, "sub-2", List.of(), List.of(), true, unit("b.B"));
        assertThat(worker.assignments()).as("a silent worker gets no new work").hasSize(1);

        failCommits.set(true);
        // A durable result of the finished attempt, replayed from the worker's outbox.
        Map<?, ?> event = DistributionJson.convert(new WorkerTestEventPayload(first.partitionId(), sessionId,
                first.attempt(), "key", "pkg.Test", "late", TestOutcomeStatus.PASSED, 5L, null, null, List.of()), Map.class);
        assertThatThrownBy(() -> worker.send(WorkerWsMessage.TEST_EVENTS, Map.of(WorkerWsMessage.DELIVERY_ID,
                String.format("%019d", System.nanoTime()) + "-" + java.util.UUID.randomUUID(), "events", List.of(event))))
                .isInstanceOf(StoreUnavailableException.class);

        assertThat(worker.assignments()).as("the message brought the worker back, though its batch failed").hasSize(2);
        assertThat(worker.lastAssignment().workUnits()).extracting(WorkUnitSpec::key).containsExactly("b.B");
    }

    @Test
    void shouldIgnoreAllMessagesFromStalledConnectionAfterReassignment() throws Exception {
        String sessionId = newSession(2);
        Worker stalled = register("conn-a", "worker-a", WORKSPACE_CAPS);
        submit(sessionId, "sub-1", List.of(), List.of(), true, unit("a.A"));
        Worker healthy = register("conn-b", "worker-b", WORKSPACE_CAPS);
        assertThat(healthy.assignments()).isEmpty();

        expireLeases(healthy);

        assertThat(stalled.messagesOfType(WorkerWsMessage.PARTITION_CANCEL)).hasSize(1);
        PartitionAssignPayload second = healthy.lastAssignment();
        assertThat(second.attempt()).isEqualTo(2);

        // Forged current attempt from the stalled connection: wrong connection, so dropped.
        stalled.send(WorkerWsMessage.PARTITION_STARTED, Map.of("partitionId", second.partitionId(), "sessionId", sessionId,
                "attempt", 2));
        assertThat(partition(sessionId).workerId()).isEqualTo("worker-b");
        assertThat(partition(sessionId).state()).isEqualTo(PartitionState.ASSIGNED);
        stalled.testEvent(second, 2, "forged");
        stalled.complete(second, 2, List.of());
        assertThat(partition(sessionId).state()).isEqualTo(PartitionState.ASSIGNED);
        assertThat(store.listTestExecutions(sessionId)).isEmpty();

        // A stalled worker's heartbeat naming the partition must not keep the new attempt's lease alive.
        fixtureClock.addAndGet(LEASE_MS * 2);
        stalled.heartbeat(second.partitionId());
        coordinator.sweepExpiredLeases();
        assertThat(healthy.messagesOfType(WorkerWsMessage.PARTITION_CANCEL))
                .as("lease of attempt 2 expired despite the stalled worker's heartbeat")
                .hasSize(1);
    }

    @Test
    void shouldDropMessagesFromSameWorkerIdOnAnotherConnection() {
        String sessionId = newSession(1);
        Worker original = register("conn-1", "worker-1", Map.of());
        submit(sessionId, "sub-1", List.of(), List.of(), false, unit("a.A"));
        PartitionAssignPayload assign = original.lastAssignment();

        Worker reconnected = register("conn-2", "worker-1", Map.of());
        reconnected.complete(assign, 1, List.of());
        assertThat(partition(sessionId).state()).isEqualTo(PartitionState.ASSIGNED);

        original.complete(assign, 1, List.of());
        assertThat(partition(sessionId).state()).isEqualTo(PartitionState.COMPLETED);
    }

    @Test
    void shouldExposeInputPreparationOnlyForTheActiveAttemptAndKeepItOnCompletion() {
        String sessionId = newSession(1);
        Worker worker = register("conn-1", "worker-1", Map.of());
        submit(sessionId, "sub-1", List.of(), List.of(), false, unit("pkg.BaseTest"));
        var assign = worker.lastAssignment();
        var prep = new InputPreparation(100L, 290L, 50L);
        worker.send(WorkerWsMessage.PARTITION_INPUTS_READY, Map.of(
                "partitionId", assign.partitionId(), "attempt", 2, "inputPreparation", prep));
        assertThat(partition(sessionId).inputPreparation()).isNull();
        worker.send(WorkerWsMessage.PARTITION_INPUTS_READY, Map.of(
                "partitionId", assign.partitionId(), "attempt", 1, "inputPreparation", prep));
        assertThat(partition(sessionId).inputPreparation()).isEqualTo(prep);
        worker.complete(assign, 1, List.of());
        assertThat(partition(sessionId).inputPreparation()).isEqualTo(prep);
    }

    @Test
    void shouldKeepAssignedLeaseAliveWithHeartbeatsBeforeStartedAndRejectStaleStarted() {
        AtomicLong clock = useControlledClock(false, LEASE_MS);
        String sessionId = newSession(1);
        Worker worker = register("conn-1", "worker-1", Map.of());
        submit(sessionId, "sub-1", List.of(), List.of(), false, unit("a.A"));
        PartitionAssignPayload assign = worker.lastAssignment();

        for (int i = 0; i < 3; i++) {
            clock.addAndGet(LEASE_MS / 2);
            worker.heartbeat(assign.partitionId());
        }
        coordinator.sweepExpiredLeases();
        assertThat(worker.messagesOfType(WorkerWsMessage.PARTITION_CANCEL)).isEmpty();
        assertThat(partition(sessionId).state()).isEqualTo(PartitionState.ASSIGNED);

        worker.send(WorkerWsMessage.PARTITION_STARTED, Map.of("partitionId", assign.partitionId(), "sessionId", sessionId,
                "attempt", 7));
        assertThat(partition(sessionId).state()).as("STARTED for another attempt is discarded").isEqualTo(PartitionState.ASSIGNED);
        worker.send(WorkerWsMessage.PARTITION_STARTED, Map.of("partitionId", assign.partitionId(), "sessionId", sessionId,
                "attempt", 1));
        assertThat(partition(sessionId).state()).isEqualTo(PartitionState.RUNNING);
    }

    @Test
    void shouldAcceptAttemptZeroOnlyFromWorkerThatHeldNoEarlierAttempt() throws Exception {
        String sessionId = newSession(2);
        Worker stalled = register("conn-a", "worker-a", Map.of());
        submit(sessionId, "sub-1", List.of(), List.of(), false, unit("a.A"));
        PartitionAssignPayload first = stalled.lastAssignment();
        Worker other = register("conn-b", "worker-b", Map.of());

        expireLeases(other);
        PartitionAssignPayload retry = other.lastAssignment();
        assertThat(retry.attempt()).isEqualTo(2);

        stalled.complete(first, 0, List.of());
        assertThat(partition(sessionId).state()).isEqualTo(PartitionState.ASSIGNED);

        other.testEvent(retry, 0, "legacyTest");
        other.complete(retry, 0, List.of());
        assertThat(partition(sessionId).state())
                .as("worker-b never held an earlier attempt, so its attempt 0 can only mean attempt 2")
                .isEqualTo(PartitionState.COMPLETED);
        assertThat(store.listTestExecutions(sessionId)).singleElement()
                .satisfies(e -> assertThat(e.attempt()).as("stored with the coordinator's attempt").isEqualTo(2));
    }

    @Test
    void shouldNotTakeStaleAttemptZeroCompletionThatConfirmsCancellationAsTheRetryResult() throws Exception {
        String sessionId = newSession(2);
        Worker legacy = register("conn-1", "worker-1", Map.of());
        submit(sessionId, "sub-1", List.of(), List.of(), false, unit("a.A"));
        PartitionAssignPayload first = legacy.lastAssignment();

        expireLeases();
        legacy.complete(first, 0, List.of());

        PartitionAssignPayload retry = legacy.lastAssignment();
        assertThat(retry.attempt()).as("the stale completion confirmed the cancel, so the retry was dispatched").isEqualTo(2);
        assertThat(partition(sessionId).state()).as("but it was not taken as attempt 2's result").isEqualTo(PartitionState.ASSIGNED);

        legacy.complete(retry, 0, List.of());
        assertThat(partition(sessionId).state())
                .as("attempt 0 from a worker that held attempt 1 stays ambiguous (known limitation for pre-attempt workers)")
                .isEqualTo(PartitionState.ASSIGNED);
        legacy.complete(retry, 2, List.of());
        assertThat(partition(sessionId).state()).isEqualTo(PartitionState.COMPLETED);
    }

    @Test
    void shouldDropAttemptZeroFromSameWorkerReconnectedOnNewConnection() {
        String sessionId = newSession(2);
        Worker original = register("conn-1", "worker-1", Map.of());
        submit(sessionId, "sub-1", List.of(), List.of(), false, unit("a.A"));
        original.lastAssignment();
        coordinator.handleWorkerDisconnect("conn-1");

        Worker reconnected = register("conn-2", "worker-1", Map.of());
        PartitionAssignPayload retry = reconnected.lastAssignment();
        assertThat(retry.attempt()).isEqualTo(2);

        reconnected.testEvent(retry, 0, "fromOldRun");
        reconnected.complete(retry, 0, List.of());
        assertThat(partition(sessionId).state()).as("old run's attempt-0 completion on the new connection").isEqualTo(PartitionState.ASSIGNED);
        assertThat(store.listTestExecutions(sessionId)).isEmpty();

        reconnected.complete(retry, 2, List.of());
        assertThat(partition(sessionId).state()).isEqualTo(PartitionState.COMPLETED);
    }

    @Test
    void shouldSpreadConsecutiveSinglePartitionsAcrossIdleWorkers() {
        String sessionId = newSession(1);
        List<Worker> pool = List.of(
                register("conn-a", "worker-a", WORKSPACE_CAPS),
                register("conn-b", "worker-b", WORKSPACE_CAPS),
                register("conn-c", "worker-c", WORKSPACE_CAPS));

        java.util.Set<String> used = new java.util.LinkedHashSet<>();
        for (int i = 0; i < 3; i++) {
            // Like a reactor of small modules: each submits one partition and waits for it.
            String key = "m" + i + ".T";
            submit(sessionId, "sub-" + i, List.of(), List.of(), false, unit(key));
            Worker assigned = pool.stream().filter(w -> !w.assignments().isEmpty()
                            && w.lastAssignment().workUnits().getFirst().key().equals(key))
                    .findFirst().orElseThrow();
            used.add(assigned.connectionId);
            PartitionAssignPayload assign = assigned.lastAssignment();
            assigned.complete(assign, assign.attempt(), List.of());
        }

        assertThat(used).as("least recently used idle worker gets the next partition").hasSize(3);
    }

    @Test
    void shouldUseIdleWorkersBeforeGrantingOneOverflowSlotPerWorker() {
        var a = register("a", "worker-a", Map.of());
        var spare = new Worker("spare");
        var spareRegistration = new WorkerRegisterPayload("worker-a", "host", null, null, null, Map.of(), null, true);
        coordinator.registerWorker("spare", spareRegistration, spare.received::add);
        var b = register("b", "worker-b", Map.of());
        var session = newSession(1);
        var isolated = new WorkUnitSpec("A", "A", null, null, Map.of(), 100, List.of(), true);
        submit(session, "two", List.of(), List.of(), false, isolated, new WorkUnitSpec("B", "B", null, null, Map.of(), 100, List.of(), true));
        assertThat(a.assignments()).hasSize(1);
        assertThat(b.assignments()).hasSize(1);
        assertThat(spare.assignments()).isEmpty();

        submit(session, "isolated", List.of(), List.of(), false,
                new WorkUnitSpec("Z", "Z", null, null, Map.of(), 100, List.of(), true));
        assertThat(spare.assignments()).isEmpty();
        submit(session, "more", List.of(), List.of(), false, unit("C"), unit("D"));
        assertThat(spare.assignments()).hasSize(1);
        var duplicate = new Worker("spare-reconnect");
        coordinator.registerWorker(duplicate.connectionId, spareRegistration, duplicate.received::add);
        assertThat(duplicate.assignments()).isEmpty();
        assertThat(store.listPartitions(session)).filteredOn(p -> p.state() == PartitionState.PENDING).hasSize(2);
        assertThat(coordinator.listWorkers()).filteredOn(w -> w.workerId().equals("worker-a")).singleElement()
                .satisfies(w -> {
                    assertThat(w.connectedSlots()).isEqualTo(2);
                    assertThat(w.activePartitionIds()).hasSize(2);
                });
        b.complete(b.lastAssignment(), 1, List.of());
        assertThat(b.assignments()).hasSize(2);

        // Six addressable slots: both slots on A are occupied, while B and C each offer one.
        // B's overflow slot stays busy after its primary finishes. Either free slot can run measured work.
        var c = register("c", "worker-c", Map.of());
        var bOverflow = new Worker("b-overflow");
        var cOverflow = new Worker("c-overflow");
        coordinator.registerWorker("b-overflow", new WorkerRegisterPayload("worker-b", "host", null, null, null,
                Map.of(), null, true), bOverflow.received::add);
        coordinator.registerWorker("c-overflow", new WorkerRegisterPayload("worker-c", "host", null, null, null,
                Map.of(), null, true), cOverflow.received::add);
        submit(session, "fill", List.of(), List.of(), false, unit("X"), unit("Y"));
        b.complete(b.lastAssignment(), 1, List.of());
        if (!cOverflow.assignments().isEmpty()) {
            cOverflow.complete(cOverflow.lastAssignment(), 1, List.of());
        }
        var units = headroomUnits(12);
        store.saveSession(new BuildSessionRecord("paired-history", "paired", "main", "abc", SessionStatus.PASSED,
                1, 120_001, 12, 12, 0, 0, 0, 0, 120_000, 120_000), 0, "name:paired");
        store.savePartition(new PartitionRecord("paired-phase", "paired-history", "old", PartitionState.COMPLETED,
                1, 120_000, 1, 120_001, Map.of(), units, "paired-phase", false, "", List.of(), List.of(), List.of(), null));
        var shared = new CreateSessionRequest("paired", "main", "abc", List.of(), 0, 0, List.of(), null, "pair-group");
        var measured = coordinator.createSession(shared).sessionId();
        coordinator.createSession(shared);
        coordinator.submitWork(measured, withRunner(TestWork.submission("paired", "paired-phase", List.of(), Map.of(), units, 0, 0)));
        assertThat(store.listPartitions(measured)).hasSize(2).allMatch(p -> p.state() == PartitionState.ASSIGNED);
        assertThat(store.listPartitions(measured)).flatExtracting(PartitionRecord::workUnits)
                .extracting(WorkUnitSpec::key).containsExactlyInAnyOrderElementsOf(units.stream().map(WorkUnitSpec::key).toList());
    }

    @Test
    void recordsTheSlotThatRanEachPartition() {
        var first = register("first", "worker", Map.of());
        var second = new Worker("second");
        coordinator.registerWorker("second", new WorkerRegisterPayload("worker", "host", null, null, null,
                Map.of(), null, true), second.received::add);
        String sessionId = newSession(0);
        submit(sessionId, "a", List.of(), List.of(), false, unit("a.A"));
        submit(sessionId, "b", List.of(), List.of(), false, unit("b.B"));

        assertThat(store.listPartitions(sessionId)).extracting(PartitionRecord::partitionId, PartitionRecord::workerSlot)
                .containsExactlyInAnyOrder(tuple(first.lastAssignment().partitionId(), 1),
                        tuple(second.lastAssignment().partitionId(), 2));

        second.complete(second.lastAssignment(), 1, List.of());
        assertThat(store.listPartitions(sessionId)).filteredOn(p -> p.state() == PartitionState.COMPLETED)
                .singleElement().extracting(PartitionRecord::workerSlot).isEqualTo(2);
    }

    @Test
    void sessionDetailListsThePartitionsOfTheOtherShardsOfItsBuild() {
        register("conn", "worker", Map.of());
        String own = shard("core", "build-1");
        String sibling = shard("camel", "build-1");
        String unrelated = shard("core", "build-2");
        submit(sibling, "sibling", List.of(), List.of(), false, unit("a.A"));
        submit(own, "own", List.of(), List.of(), false, unit("b.B"));

        assertThat(coordinator.getSessionDetail(own).orElseThrow().otherShardPartitions()).singleElement().satisfies(other -> {
            assertThat(other.sessionId()).isEqualTo(sibling);
            assertThat(other.projectName()).isEqualTo("camel");
            assertThat(other.workerId()).isEqualTo("worker");
            assertThat(other.workerSlot()).isEqualTo(1);
            assertThat(other.startedAt()).isPositive();
        });
        // The own partition still waits for the worker, so it occupies no slot.
        assertThat(coordinator.getSessionDetail(sibling).orElseThrow().otherShardPartitions()).isEmpty();
        assertThat(coordinator.getSessionDetail(unrelated).orElseThrow().otherShardPartitions()).isEmpty();
        assertThat(coordinator.getSessionDetail(newSession(0)).orElseThrow().otherShardPartitions()).isEmpty();
    }

    private String shard(String name, String runGroup) {
        return coordinator.createSession(new CreateSessionRequest(name, "main", "abc", List.of(), 0, 0, List.of(), null, runGroup))
                .sessionId();
    }

    @Test
    void shouldPreferAnotherWorkerForRetry() {
        String sessionId = newSession(2);
        Worker original = register("conn-a1", "worker-a", Map.of());
        submit(sessionId, "sub-1", List.of(), List.of(), false, unit("a.A"));
        assertThat(original.lastAssignment().attempt()).isEqualTo(1);

        // Both an idle reconnection of worker-a and worker-b are eligible when the partition is requeued.
        Worker reconnected = register("conn-a2", "worker-a", Map.of());
        Worker other = register("conn-b", "worker-b", Map.of());
        coordinator.handleWorkerDisconnect("conn-a1");

        assertThat(other.assignments()).as("retry prefers a worker that did not run an earlier attempt").hasSize(1);
        assertThat(other.lastAssignment().attempt()).isEqualTo(2);
        assertThat(reconnected.assignments()).isEmpty();
    }

    @Test
    void drainWorkerStopsNewAssignmentsAndSendsDrainToEveryConnection() {
        Worker slot1 = register("c1", "w", Map.of());
        Worker slot2 = register("c2", "w", Map.of());
        assertThat(coordinator.drainWorker("w")).isPresent();
        assertThat(slot1.messagesOfType(WorkerWsMessage.WORKER_DRAIN)).hasSize(1);
        assertThat(slot2.messagesOfType(WorkerWsMessage.WORKER_DRAIN)).hasSize(1);

        String sessionId = newSession(1);
        submit(sessionId, "sub-1", List.of(), List.of(), false, unit("a.A"));
        assertThat(slot1.assignments()).isEmpty();
        assertThat(slot2.assignments()).isEmpty();
        assertThat(coordinator.listWorkers()).allSatisfy(w -> assertThat(w.state()).isEqualTo(WorkerState.DRAINING));
    }

    @Test
    void sendsDrainToBothSlotsWhenDrainEventPersistenceFails() {
        var failing = new JdbcDistributionStore(newDatabaseUrl(), username(), password()) {
            @Override
            public long appendEvent(CoordinatorEvent event, String deliveryId, TestExecutionRecord result,
                                    List<PartitionRecord> partitions) {
                if ("worker.draining".equals(event.type())) {
                    throw new IllegalStateException("drain event persistence failed");
                }
                return super.appendEvent(event, deliveryId, result, partitions);
            }
        };
        failing.initialize();
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder().build(), failing, new CoordinatorEventStreamHub(failing));
        var first = register("first", "runner", Map.of());
        var sibling = register("sibling", "runner", Map.of());
        assertThatThrownBy(() -> coordinator.drainWorker("runner")).hasMessage("drain event persistence failed");
        assertThat(first.messagesOfType(WorkerWsMessage.WORKER_DRAIN)).hasSize(1);
        assertThat(sibling.messagesOfType(WorkerWsMessage.WORKER_DRAIN)).hasSize(1);
        assertThat(coordinator.drainWorker("runner")).isPresent();
        assertThat(first.messagesOfType(WorkerWsMessage.WORKER_DRAIN)).hasSize(1);
        assertThat(sibling.messagesOfType(WorkerWsMessage.WORKER_DRAIN)).hasSize(1);
    }

    @Test
    void failedDrainDeliveryFencesTheSlotAndStillNotifiesItsSibling() {
        Worker first = new Worker("first");
        var firstDelivery = new java.util.concurrent.atomic.AtomicBoolean(true);
        coordinator.registerWorker("first", new WorkerRegisterPayload("runner", "host", Map.of()), message -> {
            if (WorkerWsMessage.WORKER_DRAIN.equals(message.type()) && firstDelivery.getAndSet(false)) {
                throw new IllegalStateException("delivery failed");
            }
            first.received.add(message);
        });
        var sibling = register("sibling", "runner", Map.of());
        assertThatThrownBy(() -> coordinator.drainWorker("runner")).hasMessage("delivery failed");
        assertThat(sibling.messagesOfType(WorkerWsMessage.WORKER_DRAIN)).hasSize(1);
        submit(newSession(0), "pending", List.of(), List.of(), false, unit("test"));
        assertThat(first.assignments()).isEmpty();
        assertThat(sibling.assignments()).isEmpty();
        coordinator.drainWorker("runner");
        assertThat(first.messagesOfType(WorkerWsMessage.WORKER_DRAIN)).hasSize(1);
        assertThat(sibling.messagesOfType(WorkerWsMessage.WORKER_DRAIN)).hasSize(1);
    }

    @Test
    void drainingAgainSendsNoSecondMessage() {
        Worker worker = register("c1", "w", Map.of());
        coordinator.drainWorker("w");
        assertThat(coordinator.drainWorker("w")).isPresent();
        assertThat(worker.messagesOfType(WorkerWsMessage.WORKER_DRAIN)).hasSize(1);
    }

    @Test
    void drainingAnUnknownWorkerReturnsEmpty() {
        assertThat(coordinator.drainWorker("nobody")).isEmpty();
    }

    @Test
    void shouldNotDispatchToSilentWorkerWhoseFirstMessageIsDraining() throws Exception {
        String sessionId = newSession(1);
        Worker worker = register("conn-1", "worker-1", Map.of());
        fixtureClock.addAndGet(LEASE_MS * 2);
        submit(sessionId, "sub-1", List.of(), List.of(), false, unit("a.A"));

        worker.send(WorkerWsMessage.WORKER_DRAINING, Map.of());
        assertThat(worker.assignments()).isEmpty();
    }

    @Test
    void shouldGateSubmissionsCarryingTheWorkspaceTokenAwayFromLegacyWorkers() {
        String sessionId = newSession(1);
        Worker legacy = register("legacy", "worker-legacy", Map.of());
        coordinator.submitWork(sessionId, withRunner(TestWork.submission("sub-token", "module", List.of(),
                Map.of("project.build.directory", DistributionSettings.WORKSPACE_TOKEN + "/target"),
                List.of(unit("t.T")), 0, 0)));
        assertThat(legacy.assignments()).as("an older worker cannot expand the token").isEmpty();

        Worker modern = register("modern", "worker-modern", WORKSPACE_CAPS);
        assertThat(modern.assignments()).hasSize(1);
    }

    @Test
    void shouldRecordTestEventsUnderThePartitionsOwnSession() {
        String sessionId = newSession(1);
        String otherSession = newSession(1);
        Worker worker = register("conn-1", "worker-1", Map.of());
        submit(sessionId, "sub-1", List.of(), List.of(), false, unit("a.A"));
        PartitionAssignPayload assign = worker.lastAssignment();

        worker.send(WorkerWsMessage.TEST_EVENT, DistributionJson.convert(new WorkerTestEventPayload(assign.partitionId(),
                otherSession, 1, "key", "pkg.Test", "spoofed", TestOutcomeStatus.PASSED, 5L, null, null, List.of()), Map.class));

        assertThat(store.listTestExecutions(otherSession)).isEmpty();
        assertThat(store.listTestExecutions(sessionId)).extracting(e -> e.testName()).containsExactly("spoofed");
    }

    @Test
    void shouldGateOutputsOnlySubmissionsAwayFromLegacyWorkers() {
        String sessionId = newSession(1);
        Worker legacy = register("legacy", "worker-legacy", Map.of());
        submit(sessionId, "sub-outputs", List.of(), List.of("target/docs"), false, unit("o.O"));
        assertThat(legacy.assignments()).isEmpty();
    }

    @Test
    void shouldScheduleSharedOutputsAndRejectConflictsWithoutSideEffects() {
        String sessionId = coordinator.createSession(new CreateSessionRequest(
                "citrus", "main", "abc", List.of(), 0, 1)).sessionId();
        coordinator.submitWork(sessionId, withRunner(new SubmitWorkRequest("sub-single", "m", List.of(), Map.of(),
                List.of(unit("a.A"), unit("b.B"), unit("c.C")), 0, 0, List.of(), List.of("target/shared"), false,
                PartitionPolicy.LPT, "", null, 0, null)));
        assertThat(store.listPartitions(sessionId)).singleElement()
                .satisfies(p -> assertThat(p.workUnits()).hasSize(3));

        String spreadSession = coordinator.createSession(new CreateSessionRequest(
                "spread", "main", "abc", List.of(), 0, 1)).sessionId();
        for (int i = 0; i < 3; i++) {
            register("output-" + i, "output-" + i, Map.of(DistributionSettings.WORKSPACE_CAPABILITY_KEY, "true"));
        }
        coordinator.submitWork(spreadSession, withRunner(new SubmitWorkRequest("spread-shared", "m", List.of(), Map.of(),
                List.of(unit("x.X"), unit("y.Y")), 0, 0, List.of(), List.of("target/shared"),
                false, PartitionPolicy.AVAILABLE_WORKERS, "", null, 0, null)));
        assertThat(store.listPartitions(spreadSession)).singleElement()
                .satisfies(p -> assertThat(p.workUnits()).hasSize(2));

        SubmitWorkRequest conflicting = withRunner(new SubmitWorkRequest("sub-conflict", "m", List.of(), Map.of(),
                List.of(new WorkUnitSpec("x", "pkg.X", null, null, Map.of("os", "linux"), 0L),
                        new WorkUnitSpec("y", "pkg.Y", null, null, Map.of("os", "windows"), 0L)),
                3, 4, List.of(), List.of("target/shared"), false, PartitionPolicy.LPT, "", null, 0, null));
        assertThatThrownBy(() -> coordinator.submitWork(sessionId, conflicting))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("os");
        assertThat(store.listPartitions(sessionId)).hasSize(1);
        assertThat(store.findWorkSubmission(sessionId, "sub-conflict")).isEmpty();
    }

    @Test
    void shouldKeepFailureReasonReportedWithFailedBuildCompletion() {
        String sessionId = coordinator.createSession(
                new CreateSessionRequest("citrus", "main", "abc", List.of(), 5, 1)).sessionId();

        BuildSessionRecord completed = coordinator.completeSession(sessionId, new CompleteSessionRequest(
                0, 0, 0, 0L, true, "orders: NoClassDefFoundError: com/acme/Orders"));

        assertThat(completed.status()).isEqualTo(SessionStatus.FAILED);
        assertThat(completed.failureReason())
                .isEqualTo("orders: NoClassDefFoundError: com/acme/Orders");
        assertThat(coordinator.getSessionDetail(sessionId).orElseThrow().session().failureReason())
                .isEqualTo(completed.failureReason());
    }

    @Test
    void shouldCountParameterizedInvocationsSharingADisplayNameSeparately() {
        String sessionId = coordinator.createSession(
                new CreateSessionRequest("citrus", "main", "abc", List.of(), 5, 1)).sessionId();
        String template = "[engine:junit-jupiter]/[class:a.A]/[test-template:p(int)]";
        coordinator.reportLocalTests(sessionId, new org.citrusframework.distribution.model.ReportLocalTestsRequest(
                "local-host", List.of(
                        new WorkerTestEventPayload("local", sessionId, 1, "a.A", "a.A", "value", TestOutcomeStatus.PASSED,
                                1L, null, null, List.of(), template + "/[test-template-invocation:#1]"),
                        new WorkerTestEventPayload("local", sessionId, 1, "a.A", "a.A", "value", TestOutcomeStatus.PASSED,
                                1L, null, null, List.of(), template + "/[test-template-invocation:#2]"))));

        BuildSessionRecord completed = coordinator.completeSession(sessionId, new CompleteSessionRequest(0, 0, 0, 0L));

        assertThat(completed.totalTests()).isEqualTo(2);
    }

    @Test
    void shouldKeepWorkUnitsApartEvenWhenTheyReportTheSameUniqueId() {
        String sessionId = coordinator.createSession(
                new CreateSessionRequest("citrus", "main", "abc", List.of(), 5, 1)).sessionId();
        // Each unit has its own JUnit run, which numbers its tests from 1.
        String sameId = "[engine:junit-jupiter]/[class:a.A]/[test-factory:f()]/[dynamic-test:#1]";
        coordinator.reportLocalTests(sessionId, new org.citrusframework.distribution.model.ReportLocalTestsRequest(
                "local-host", List.of(
                        new WorkerTestEventPayload("local", sessionId, 1, "a.A#f[s1]", "a.A", "s1", TestOutcomeStatus.FAILED,
                                1L, "boom", null, List.of(), sameId),
                        new WorkerTestEventPayload("local", sessionId, 1, "a.A#f[s2]", "a.A", "s2", TestOutcomeStatus.PASSED,
                                1L, null, null, List.of(), sameId))));

        BuildSessionRecord completed = coordinator.completeSession(sessionId, new CompleteSessionRequest(0, 0, 0, 0L));

        assertThat(completed.totalTests()).isEqualTo(2);
        assertThat(completed.failedTests()).isEqualTo(1);
        assertThat(completed.status()).isEqualTo(SessionStatus.FAILED);
        assertThat(coordinator.getSessionDetail(sessionId).orElseThrow().tests())
                .extracting(TestExecutionRecord::attempt, TestExecutionRecord::flaky).containsOnly(tuple(1, false));
    }

    @Test
    void shouldTreatAnOldRecordWithoutUniqueIdAndItsRetryWithOneAsTheSameTest() {
        String sessionId = coordinator.createSession(
                new CreateSessionRequest("citrus", "main", "abc", List.of(), 5, 1)).sessionId();
        coordinator.reportLocalTests(sessionId, new org.citrusframework.distribution.model.ReportLocalTestsRequest(
                "local-host", List.of(new WorkerTestEventPayload("local", sessionId, 1, "a.A", "a.A", "t()",
                        TestOutcomeStatus.FAILED, 1L, "boom", null, List.of()))));
        coordinator.reportLocalTests(sessionId, new org.citrusframework.distribution.model.ReportLocalTestsRequest(
                "local-host", List.of(new WorkerTestEventPayload("local", sessionId, 1, "a.A", "a.A", "t()",
                        TestOutcomeStatus.FAILED, 1L, "boom", null, List.of(), "[engine:junit-jupiter]/[class:a.A]/[method:t()]"))));
        coordinator.reportLocalTests(sessionId, new org.citrusframework.distribution.model.ReportLocalTestsRequest(
                "local-host", List.of(new WorkerTestEventPayload("local", sessionId, 1, "a.A", "a.A", "t()",
                        TestOutcomeStatus.PASSED, 1L, null, null, List.of(), "[engine:junit-jupiter]/[class:a.A]/[method:t()]"))));

        BuildSessionRecord completed = coordinator.completeSession(sessionId, new CompleteSessionRequest(0, 0, 0, 0L));

        assertThat(completed.totalTests()).isEqualTo(1);
        assertThat(completed.passedTests()).isEqualTo(1);
        assertThat(coordinator.getSessionDetail(sessionId).orElseThrow().tests())
                .filteredOn(TestExecutionRecord::flaky).hasSize(1);
    }

    @Test
    void shouldLetOnlyOneInvocationTakeOverAnOldRecordWithoutUniqueId() {
        String sessionId = coordinator.createSession(
                new CreateSessionRequest("citrus", "main", "abc", List.of(), 5, 1)).sessionId();
        String template = "[engine:junit-jupiter]/[class:a.A]/[test-template:p(int)]";
        coordinator.reportLocalTests(sessionId, new org.citrusframework.distribution.model.ReportLocalTestsRequest(
                "local-host", List.of(new WorkerTestEventPayload("local", sessionId, 1, "a.A", "a.A", "value",
                        TestOutcomeStatus.PASSED, 1L, null, null, List.of()))));
        coordinator.reportLocalTests(sessionId, new org.citrusframework.distribution.model.ReportLocalTestsRequest(
                "local-host", List.of(
                        new WorkerTestEventPayload("local", sessionId, 1, "a.A", "a.A", "value", TestOutcomeStatus.PASSED,
                                1L, null, null, List.of(), template + "/[test-template-invocation:#1]"),
                        new WorkerTestEventPayload("local", sessionId, 1, "a.A", "a.A", "value", TestOutcomeStatus.PASSED,
                                1L, null, null, List.of(), template + "/[test-template-invocation:#2]"))));

        BuildSessionRecord completed = coordinator.completeSession(sessionId, new CompleteSessionRequest(0, 0, 0, 0L));

        assertThat(completed.totalTests()).as("#1 continues the old record, #2 is a test of its own").isEqualTo(2);
    }

    @Test
    void shouldKeepTheFailedTestCountNextToAReportedReason() {
        String sessionId = coordinator.createSession(
                new CreateSessionRequest("citrus", "main", "abc", List.of(), 5, 1)).sessionId();

        BuildSessionRecord completed = coordinator.completeSession(sessionId, new CompleteSessionRequest(
                0, 2, 0, 0L, true, "Conflicting outputs for target/docs/a.txt"));

        assertThat(completed.failureReason()).isEqualTo("Conflicting outputs for target/docs/a.txt (2 test(s) failed)");
    }

    @Test
    void shouldExplainFailedBuildCompletionWithoutReportedReason() {
        String sessionId = coordinator.createSession(
                new CreateSessionRequest("citrus", "main", "abc", List.of(), 5, 1)).sessionId();

        BuildSessionRecord completed = coordinator.completeSession(sessionId, new CompleteSessionRequest(0, 0, 0, 0L, true));

        assertThat(completed.status()).isEqualTo(SessionStatus.FAILED);
        assertThat(completed.failureReason()).isNotBlank();
    }

    @Test
    void shouldNotRecordFailureReasonForPassedSession() {
        String sessionId = coordinator.createSession(
                new CreateSessionRequest("citrus", "main", "abc", List.of(), 5, 1)).sessionId();

        BuildSessionRecord completed = coordinator.completeSession(sessionId, new CompleteSessionRequest(
                0, 0, 0, 0L, false, "ignored"));

        assertThat(completed.status()).isEqualTo(SessionStatus.PASSED);
        assertThat(completed.failureReason()).isNull();
    }

    @Test
    void shouldRecordAbortReasonOnSession() {
        String sessionId = coordinator.createSession(
                new CreateSessionRequest("citrus", "main", "abc", List.of(), 5, 1)).sessionId();

        BuildSessionRecord aborted = coordinator.abortSession(sessionId, "Maven build interrupted");

        assertThat(aborted.status()).isEqualTo(SessionStatus.ABORTED);
        assertThat(aborted.failureReason()).isEqualTo("Maven build interrupted");
    }

    @Test
    void shouldPreserveEvictedAttemptRecordPersistWorkspaceMetadataAndComputeAccurateFlakyAndLiveTotals() {
        String sessionId = coordinator.createSession(
                new CreateSessionRequest("citrus", "main", "abc", List.of(), 5, 1)).sessionId();
        Worker worker1 = register("conn-w1", "worker-1", WORKSPACE_CAPS);

        ArtifactRef inputBlob = new ArtifactRef("res.zip", "a".repeat(64), ArtifactKind.DIRECTORY_ZIP, 12L);
        List<WorkspaceFileSet> inputs = List.of(new WorkspaceFileSet("src/test/resources", inputBlob));
        coordinator.submitWork(sessionId, withRunner(new SubmitWorkRequest(
                "sub-live",
                "citrus-http",
                List.of(),
                Map.of(),
                List.of(unit("pkg.A"), unit("pkg.B")),
                3,
                1,
                inputs,
                List.of("target/docs"),
                true,
                PartitionPolicy.LPT,
                "target", null, 0, null)));

        coordinator.flushWritesForTest();
        BuildSessionRecord liveAfterSubmit = store.findSession(sessionId).orElseThrow();
        assertThat(liveAfterSubmit.status()).isEqualTo(SessionStatus.RUNNING);
        assertThat(liveAfterSubmit.totalBlobs()).isEqualTo(4);
        assertThat(liveAfterSubmit.cachedBlobs()).isEqualTo(3);
        assertThat(liveAfterSubmit.totalTests()).isEqualTo(2);

        PartitionAssignPayload assign1 = worker1.lastAssignment();
        worker1.send(WorkerWsMessage.PARTITION_STARTED,
                Map.of("partitionId", assign1.partitionId(), "sessionId", sessionId, "attempt", 1));
        worker1.send(WorkerWsMessage.TEST_EVENT, DistributionJson.convert(new WorkerTestEventPayload(
                assign1.partitionId(), sessionId, 1, "pkg.A", "pkg.A", "testStable",
                TestOutcomeStatus.PASSED, 100L, null, null, List.of("httpClient")), Map.class));
        worker1.send(WorkerWsMessage.TEST_EVENT, DistributionJson.convert(new WorkerTestEventPayload(
                assign1.partitionId(), sessionId, 1, "pkg.B", "pkg.B", "testFlaky",
                TestOutcomeStatus.STARTED, 0L, null, null, List.of()), Map.class));

        coordinator.flushWritesForTest();
        BuildSessionRecord liveAfterFirstPass = store.findSession(sessionId).orElseThrow();
        assertThat(liveAfterFirstPass.passedTests()).isEqualTo(1);
        assertThat(liveAfterFirstPass.totalTests()).isEqualTo(2);

        coordinator.handleWorkerDisconnect("conn-w1");

        List<PartitionRecord> attemptsDuringRetry = store.listPartitions(sessionId);
        assertThat(attemptsDuringRetry).hasSize(2);
        assertThat(attemptsDuringRetry.get(0).attempt()).isEqualTo(1);
        assertThat(attemptsDuringRetry.get(0).state()).isEqualTo(PartitionState.LOST);
        assertThat(attemptsDuringRetry.get(0).workerId()).isEqualTo("worker-1");
        assertThat(attemptsDuringRetry.get(0).errorMessage()).contains("Worker disconnected");
        assertThat(attemptsDuringRetry.get(1).attempt()).isEqualTo(2);
        assertThat(attemptsDuringRetry.get(1).state()).isEqualTo(PartitionState.PENDING);

        Worker worker2 = register("conn-w2", "worker-2", WORKSPACE_CAPS);
        PartitionAssignPayload assign2 = worker2.lastAssignment();
        assertThat(assign2.attempt()).isEqualTo(2);

        worker2.send(WorkerWsMessage.PARTITION_STARTED,
                Map.of("partitionId", assign2.partitionId(), "sessionId", sessionId, "attempt", 2));
        worker2.send(WorkerWsMessage.TEST_EVENT, DistributionJson.convert(new WorkerTestEventPayload(
                assign2.partitionId(), sessionId, 2, "pkg.A", "pkg.A", "testStable",
                TestOutcomeStatus.PASSED, 110L, null, null, List.of("httpClient")), Map.class));
        worker2.send(WorkerWsMessage.TEST_EVENT, DistributionJson.convert(new WorkerTestEventPayload(
                assign2.partitionId(), sessionId, 2, "pkg.B", "pkg.B", "testFlaky",
                TestOutcomeStatus.PASSED, 190L, null, null, List.of("kafkaEndpoint")), Map.class));

        WorkspaceFileSet producedDoc = new WorkspaceFileSet(
                "target/docs",
                new ArtifactRef("docs.zip", "b".repeat(64), ArtifactKind.DIRECTORY_ZIP, 24L));
        worker2.complete(assign2, 2, List.of(producedDoc));

        PartitionRecord completedAttempt2 = partition(sessionId);
        assertThat(completedAttempt2.attempt()).isEqualTo(2);
        assertThat(completedAttempt2.state()).isEqualTo(PartitionState.COMPLETED);
        assertThat(completedAttempt2.moduleName()).isEqualTo("citrus-http");
        assertThat(completedAttempt2.forkWorkspace()).isTrue();
        assertThat(completedAttempt2.workingDirectory()).isEqualTo("target");
        assertThat(completedAttempt2.inputPaths()).containsExactly("src/test/resources");
        assertThat(completedAttempt2.outputPaths()).containsExactly("target/docs");
        assertThat(completedAttempt2.producedOutputs()).containsExactly("target/docs");

        List<TestExecutionRecord> allExecs = store.listTestExecutions(sessionId);
        TestExecutionRecord stableAttempt2 = allExecs.stream()
                .filter(e -> e.attempt() == 2 && "testStable".equals(e.testName()))
                .findFirst().orElseThrow();
        TestExecutionRecord flakyAttempt2 = allExecs.stream()
                .filter(e -> e.attempt() == 2 && "testFlaky".equals(e.testName()))
                .findFirst().orElseThrow();
        assertThat(stableAttempt2.flaky()).as("stable test passed on attempt 1 too").isFalse();
        assertThat(flakyAttempt2.flaky()).as("flaky test was interrupted when worker-1 disconnected").isTrue();

        BuildSessionRecord completed = coordinator.completeSession(sessionId, new CompleteSessionRequest(0, 0, 0, 0L));
        assertThat(completed.status()).isEqualTo(SessionStatus.PASSED);
        assertThat(completed.totalTests()).isEqualTo(2);
        assertThat(completed.passedTests()).isEqualTo(2);
        assertThat(completed.failedTests()).isZero();
        assertThat(completed.serialDurationMs()).isEqualTo(300L);
    }

    @Test
    void shouldPersistPartitionFailureReasonAndFailSessionWhenPartitionCrashesWithZeroTests() {
        String sessionId = newSession(0);
        Worker worker = register("conn-crash", "worker-crash", WORKSPACE_CAPS);
        submit(sessionId, "sub-crash", List.of(), List.of("target/docs"), false, unit("pkg.CrashIT"));
        PartitionAssignPayload assign = worker.lastAssignment();

        worker.send(WorkerWsMessage.PARTITION_COMPLETED, DistributionJson.convert(new PartitionCompletedPayload(
                assign.partitionId(),
                sessionId,
                1,
                false,
                "Undeclared write to shared working directory: dirty.tmp",
                List.of()), Map.class));

        PartitionRecord crashed = partition(sessionId);
        assertThat(crashed.state()).isEqualTo(PartitionState.FAILED);
        assertThat(crashed.errorMessage()).isEqualTo("Undeclared write to shared working directory: dirty.tmp");

        BuildSessionRecord completed = coordinator.completeSession(sessionId, new CompleteSessionRequest(0, 0, 0, 0L));
        assertThat(completed.status()).isEqualTo(SessionStatus.FAILED);
    }

    @Test
    void shouldEstimateFullClassFromLocalFallbackWithDifferentPerTestAttempts() {
        String testClass = "pkg.FallbackIT";
        String sessionId = newSession(0);
        Worker worker = register("conn-fallback", "worker-fallback", Map.of());
        submit(sessionId, "sub-fallback", List.of(), List.of(), false, unit(testClass));
        PartitionAssignPayload assignment = worker.lastAssignment();
        worker.send(WorkerWsMessage.TEST_EVENT, DistributionJson.convert(new WorkerTestEventPayload(
                assignment.partitionId(), sessionId, 1, testClass, testClass, "alpha", TestOutcomeStatus.PASSED,
                100L, null, null, List.of(), "alpha-id"), Map.class));
        coordinator.handleWorkerDisconnect("conn-fallback");
        assertThat(partition(sessionId).state()).isEqualTo(PartitionState.LOST);

        coordinator.reportLocalTests(sessionId, new ReportLocalTestsRequest("local-host", List.of(
                new WorkerTestEventPayload("local", sessionId, 1, testClass, testClass, "alpha", TestOutcomeStatus.PASSED,
                        300L, null, null, List.of(), "alpha-id"),
                new WorkerTestEventPayload("local", sessionId, 1, testClass, testClass, "beta", TestOutcomeStatus.PASSED,
                        700L, null, null, List.of(), "beta-id"))));
        assertThat(store.listTestExecutions(sessionId)).filteredOn(test -> "local".equals(test.partitionId()))
                .extracting(TestExecutionRecord::testName, TestExecutionRecord::attempt)
                .containsExactlyInAnyOrder(tuple("alpha", 2), tuple("beta", 1));
        assertThat(coordinator.findHistoricalDurations(List.of(testClass), 1)).containsEntry(testClass, 1_000L);
    }

    @Test
    void deletesTheWholeRunGroupOnlyAfterEveryShardFinishes() {
        String group = "sample / main #42";
        var request = new CreateSessionRequest("build", "main", "abc", List.of(), 0, 0, List.of(), null, group);
        String first = coordinator.createSession(request).sessionId();
        String second = coordinator.createSession(request).sessionId();
        String other = newSession(0);
        coordinator.abortSession(first, "finished");
        assertThat(coordinator.deleteRunGroup(group, null)).isEqualTo(SessionCoordinator.Deletion.ACTIVE);
        assertThat(store.findSession(first)).isPresent();
        coordinator.abortSession(second, "finished");
        assertThat(coordinator.previewRunGroup(group).resultCount()).isZero();
        store.saveTestExecution(new TestExecutionRecord("example", first, "p", "w", "k", "Example", "test",
                TestOutcomeStatus.PASSED, 5, 1, false, null, null, List.of(), 1, "test"));
        var preview = coordinator.previewRunGroup(group);
        assertThat(preview.shardCount()).isEqualTo(2);
        assertThat(preview.resultCount()).isEqualTo(1);
        assertThat(coordinator.deleteRunGroup(group, "2:0")).isEqualTo(SessionCoordinator.Deletion.CHANGED);
        assertThat(store.findSession(first)).isPresent();
        assertThat(coordinator.deleteRunGroup(group, "2:1")).isEqualTo(SessionCoordinator.Deletion.DELETED);
        assertThat(store.findSession(first)).isEmpty();
        assertThat(store.findSession(second)).isEmpty();
        assertThat(store.findSession(other)).isPresent();
        assertThat(coordinator.deleteRunGroup(group, null)).isEqualTo(SessionCoordinator.Deletion.MISSING);
    }

    @Test
    void deletingAShardGroupDoesNotBlockOtherCoordinatorCalls() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var slowStore = new JdbcDistributionStore(newDatabaseUrl(), username(), password()) {
            @Override
            public void deleteFinishedSessions(List<String> sessionIds, long now) {
                entered.countDown();
                try {
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                super.deleteFinishedSessions(sessionIds, now);
            }
        };
        slowStore.initialize();
        var slow = newCoordinator(DistributionCoordinatorConfig.builder()
                .cacheDir(tempDir.resolve("slow-cache")).clock(fixtureClock::get).leaseTimeoutMs(LEASE_MS).build(),
                slowStore, new CoordinatorEventStreamHub(slowStore));
        String group = "sample / main #43";
        var request = new CreateSessionRequest("build", "main", "abc", List.of(), 0, 0, List.of(), null, group);
        String finished = slow.createSession(request).sessionId();
        slow.abortSession(finished, "finished");

        var deletion = java.util.concurrent.CompletableFuture.supplyAsync(() -> slow.deleteRunGroup(group, null));
        String added;
        try {
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            // Other builds, including a new shard of the same group, use the coordinator while rows are deleted.
            added = java.util.concurrent.CompletableFuture.supplyAsync(() -> slow.createSession(request).sessionId())
                    .get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(java.util.concurrent.CompletableFuture.supplyAsync(slow::listAgentPools)
                    .get(5, java.util.concurrent.TimeUnit.SECONDS)).isEmpty();
            // The shard being deleted takes no new work and is not deleted twice.
            assertThatThrownBy(() -> slow.submitWork(finished, withRunner(TestWork.submission("late", "module", List.of(),
                    Map.of(), List.of(unit("pkg.LateIT")), 0, 0)))).isInstanceOf(IllegalArgumentException.class);
            assertThat(slow.deleteSession(finished)).isEqualTo(SessionCoordinator.Deletion.CHANGED);
            assertThat(deletion).isNotDone();
        } finally {
            release.countDown();
        }
        assertThat(deletion.get(10, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(SessionCoordinator.Deletion.DELETED);
        assertThat(slowStore.findSession(finished)).isEmpty();
        assertThat(slowStore.findSession(added)).isPresent();
        assertThat(slow.getSessionDetail(added)).isPresent();
        slowStore.close();
    }

    @Test
    void shouldRemoveOnlyFinishedSessionsAndOfflineWorkers() {
        String session = newSession(1);
        String other = newSession(1);
        Worker worker = register("connection", "worker-1", Map.of());
        submit(session, "submission", List.of(), List.of(), false, unit("pkg.RemoteIT"));
        var assignment = worker.lastAssignment();
        worker.send(WorkerWsMessage.TEST_EVENT, DistributionJson.convert(new WorkerTestEventPayload(
                assignment.partitionId(), session, 1, "pkg.RemoteIT", "pkg.RemoteIT", "test",
                TestOutcomeStatus.PASSED, 5L, null, null, List.of()), Map.class));

        assertThat(coordinator.deleteSession(session)).isEqualTo(SessionCoordinator.Deletion.ACTIVE);
        assertThat(coordinator.deleteWorker("worker-1")).isEqualTo(SessionCoordinator.Deletion.ACTIVE);
        coordinator.abortSession(session, "finished");
        coordinator.handleWorkerDisconnect("connection");
        assertThat(coordinator.deleteWorker("worker-1")).isEqualTo(SessionCoordinator.Deletion.DELETED);
        assertThat(store.listTestExecutions(session)).isNotEmpty();
        assertThat(partition(session).workerId()).isEqualTo("worker-1");
        assertThat(coordinator.deleteSession(session)).isEqualTo(SessionCoordinator.Deletion.DELETED);
        assertThat(coordinator.getSessionDetail(session)).isEmpty();
        assertThat(coordinator.getSessionDetail(other)).isPresent();
        assertThat(store.listPartitions(session)).isEmpty();
        assertThat(store.listTestExecutions(session)).isEmpty();
        assertThat(store.findWorkSubmission(session, "submission")).isEmpty();
        store.replayEvents(session, 0, 0, event -> { throw new AssertionError(event); });
        assertThat(coordinator.deleteSession(session)).isEqualTo(SessionCoordinator.Deletion.MISSING);
        assertThat(coordinator.deleteWorker("worker-1")).isEqualTo(SessionCoordinator.Deletion.MISSING);
    }

    @Test
    void shouldRecordLocalTestExecutionsAndAbortRunningSession() {
        String sessionId = newSession(1);
        Worker worker = register("conn-abort", "worker-abort", Map.of());
        submit(sessionId, "sub-abort", List.of(), List.of(), false, unit("pkg.RemoteIT"));
        PartitionAssignPayload assign = worker.lastAssignment();
        worker.send(WorkerWsMessage.PARTITION_STARTED,
                Map.of("partitionId", assign.partitionId(), "sessionId", sessionId, "attempt", 1));

        int savedLocal = coordinator.reportLocalTests(sessionId, new ReportLocalTestsRequest(
                "local-maven-host",
                List.of(new WorkerTestEventPayload(
                        "local", sessionId, 1, "pkg.LocalOnlyIT#shouldRunLocally",
                        "pkg.LocalOnlyIT", "shouldRunLocally", TestOutcomeStatus.PASSED,
                        75L, null, null, List.of("localHttpServer")))));
        assertThat(savedLocal).isEqualTo(1);
        coordinator.flushWritesForTest();
        assertThat(store.findSession(sessionId).orElseThrow().passedTests()).isEqualTo(1);

        BuildSessionRecord aborted = coordinator.abortSession(sessionId, "Cancelled by user");
        assertThat(aborted.status()).isEqualTo(SessionStatus.ABORTED);
        assertThat(worker.messagesOfType(WorkerWsMessage.PARTITION_CANCEL)).hasSize(1);
        assertThat(partition(sessionId).state()).isEqualTo(PartitionState.LOST);
        assertThat(partition(sessionId).errorMessage()).isEqualTo("Cancelled by user");
        assertThat(lastEvent(sessionId, "session.aborted").data()).containsEntry("status", "ABORTED");
    }

    @Test
    void staleCoordinatorCannotRequeueWorkAfterAnotherCoordinatorFinishedTheSession() {
        String session = newSession(1);
        var worker = register("conn", "ordinary", Map.of());
        submit(session, "lost", List.of(), List.of(), false, unit("a.Active"));
        var assignment = worker.lastAssignment();
        store.finishSession(new CoordinatorEvent(0, "session.completed", session, null, null, fixtureClock.get(), Map.of()),
                SessionStatus.FAILED, new SessionSummary(0, 0, 0, 0, 0, 0, 0, 1), "terminal");
        coordinator.handleWorkerDisconnect("conn");
        var replacement = register("new", "replacement", Map.of());
        assertThat(replacement.assignments()).isEmpty();
        assertThat(store.listPartitions(session)).singleElement().satisfies(p -> {
            assertThat(p.partitionId()).isEqualTo(assignment.partitionId());
            assertThat(p.state()).isEqualTo(PartitionState.LOST);
            assertThat(p.errorMessage()).isEqualTo("terminal");
        });
    }

    @Test
    void recordsJournaledCompletionAsStaleWhenAnotherCoordinatorFinishedTheSession() {
        String session = newSession(1);
        var worker = register("conn", "ordinary", Map.of());
        submit(session, "submitted", List.of(), List.of(), false, unit("a.Active"));
        var assignment = worker.lastAssignment();
        store.finishSession(new CoordinatorEvent(0, "session.completed", session, null, null, fixtureClock.get(), Map.of()),
                SessionStatus.FAILED, new SessionSummary(0, 0, 0, 0, 0, 0, 0, 1), "terminal");
        String deliveryId = "0000000000000000001-00000000-0000-4000-8000-000000000001";
        worker.send(WorkerWsMessage.PARTITION_COMPLETED, Map.of("partitionId", assignment.partitionId(),
                "sessionId", session, "attempt", 1, "success", true, WorkerWsMessage.DELIVERY_ID, deliveryId));

        assertThat(store.hasDelivery(deliveryId)).isTrue();
        assertThat(partition(session).state()).isEqualTo(PartitionState.LOST);
        List<CoordinatorEvent> events = new ArrayList<>();
        store.replayPartitionEvents(session, assignment.partitionId(), events::add);
        assertThat(events).extracting(CoordinatorEvent::type).contains("partition.stale-completion")
                .doesNotContain("partition.completed");
    }

    @Test
    void repeatsCleanupForStrandedAttemptsWithoutChangingTheDurableTerminalEvent() {
        String session = newSession(1);
        var first = coordinator.completeSession(session, new CompleteSessionRequest(0, 0, 0, 0, true, "original reason"));
        store.savePartition(new PartitionRecord("stranded", session, null, PartitionState.PENDING,
                2, 30, 0, 0, Map.of(), List.of(unit("a.Old"))));
        coordinator.abortSession(session, "retry with a different intent");
        var retry = store.findSession(session).orElseThrow();
        assertThat(retry.status()).isEqualTo(first.status());
        assertThat(retry.failureReason()).isEqualTo(first.failureReason());
        assertThat(partition(session).state()).isEqualTo(PartitionState.LOST);
        assertThat(partition(session).finishedAt()).isEqualTo(first.finishedAt());
        assertThat(partition(session).errorMessage()).isEqualTo(first.failureReason());
        List<CoordinatorEvent> events = new ArrayList<>();
        store.replayEvents(session, 0, 0, events::add);
        assertThat(events).filteredOn(e -> e.type().startsWith("session.") && !e.type().equals("session.created"))
                .extracting(CoordinatorEvent::type).containsExactly("session.completed");
    }

    @Test
    void completionRetryReconcilesLiveWorkerWhenTheTerminalCommitAlreadySucceeded() {
        String session = newSession(1);
        Worker worker = register("conn", "ordinary", Map.of());
        submit(session, "unseen", List.of(), List.of(), false, unit("a.Active"));
        var active = worker.lastAssignment();
        // Simulate loss of the commit acknowledgement before the coordinator could send the cancellation.
        var terminal = new CoordinatorEvent(0, "session.completed", session, null, null, fixtureClock.get(), Map.of());
        store.finishSession(terminal, SessionStatus.FAILED, new SessionSummary(0, 0, 0, 0, 0, 0, 0, 1), "original failure");

        var retry = coordinator.completeSession(session, new CompleteSessionRequest(0, 0, 0, 0, true, "retry"));
        assertThat(retry.failureReason()).isEqualTo("original failure");
        assertThat(worker.messagesOfType(WorkerWsMessage.PARTITION_CANCEL)).singleElement().satisfies(cancel ->
                assertThat(cancel.payload()).containsEntry("partitionId", active.partitionId()));
        List<CoordinatorEvent> events = new ArrayList<>();
        store.replayEvents(session, 0, 0, events::add);
        assertThat(events).filteredOn(e -> e.type().equals("session.completed")).hasSize(1);
        assertThat(store.listRecoverableWork()).isEmpty();
    }

    @Test
    void localReceiptRetryAfterUncertainTerminalCommitDoesNotAcceptNewResults() {
        String session = newSession(1);
        String firstId = "0000000000000000001-" + UUID.randomUUID();
        String lateId = "0000000000000000002-" + UUID.randomUUID();
        var result = namedLocalResult(session, "finished", TestOutcomeStatus.PASSED);
        var first = new ReportLocalTestsRequest("local-host", List.of(result), firstId);
        assertThat(coordinator.reportLocalTests(session, first)).isEqualTo(1);

        // The database committed completion while the coordinator still holds the old running runtime.
        var terminal = new CoordinatorEvent(0, "session.completed", session, null, null, fixtureClock.get(), Map.of());
        store.finishSession(terminal, SessionStatus.PASSED, new SessionSummary(1, 1, 0, 0, 0, 0, 5, 1), null);

        var late = new ReportLocalTestsRequest.Delivery(lateId, namedLocalResult(session, "late", TestOutcomeStatus.FAILED));
        var batch = ReportLocalTestsRequest.batch("local-host", List.of(new ReportLocalTestsRequest.Delivery(firstId, result), late));
        assertThatThrownBy(() -> coordinator.reportLocalTests(session, batch)).hasMessage("Run is closed");
        assertThat(coordinator.reportLocalTests(session, first)).isZero();
        assertThat(store.listTestExecutions(session)).extracting(TestExecutionRecord::id).containsExactly(firstId);
        assertThat(coordinator.getSessionDetail(session).orElseThrow().session().totalTests()).isEqualTo(1);
    }

    @Test
    void terminalCompletionFencesOutstandingSharedWorkerAndQueuedAttempts() {
        String session = newSession(1);
        String sibling = newSession(1);
        Worker worker = register("ordinary", "ordinary", Map.of());
        submit(session, "lost-receipt", List.of(), List.of(), false, unit("a.Active"));
        var active = worker.lastAssignment();
        worker.send(WorkerWsMessage.PARTITION_STARTED,
                Map.of("partitionId", active.partitionId(), "sessionId", session, "attempt", active.attempt()));
        submit(session, "queued", List.of(), List.of(), false, unit("a.Queued"));
        submit(sibling, "sibling", List.of(), List.of(), false, unit("a.Other"));
        var failed = new CompleteSessionRequest(0, 0, 0, 0, true, "Local launcher failed");

        assertThat(coordinator.completeSession(session, failed).status()).isEqualTo(SessionStatus.FAILED);
        assertThat(store.listPartitions(session)).hasSize(2).allSatisfy(attempt -> {
            assertThat(attempt.state()).isEqualTo(PartitionState.LOST);
            assertThat(attempt.finishedAt()).isPositive();
        });
        assertThat(worker.messagesOfType(WorkerWsMessage.PARTITION_CANCEL)).singleElement()
                .satisfies(cancel -> assertThat(cancel.payload()).containsEntry("partitionId", active.partitionId())
                        .containsEntry("attempt", active.attempt()));
        assertThat(coordinator.completeSession(session, failed).status()).isEqualTo(SessionStatus.FAILED);
        // If the cancel frame was lost, a heartbeat naming the old attempt must trigger another.
        worker.heartbeat(active.partitionId());
        assertThat(worker.messagesOfType(WorkerWsMessage.PARTITION_CANCEL)).hasSize(2);
        assertThat(worker.assignments()).hasSize(1);
        assertThat(partition(sibling).state()).isEqualTo(PartitionState.PENDING);
        worker.testEvent(active, active.attempt(), "late");
        worker.complete(active, active.attempt(), List.of());
        assertThat(store.listTestExecutions(session)).isEmpty();
        assertThat(worker.lastAssignment().sessionId()).isEqualTo(sibling);
        assertThat(store.listPartitions(session)).extracting(PartitionRecord::state).containsOnly(PartitionState.LOST);
        assertThat(store.listRecoverableWork()).extracting(DistributionStore.RecoverableWork::sessionId).containsOnly(sibling);
    }

    @Test
    void shouldMarkSessionFailedOnBuildExceptionWithoutInflatingFailedTestCount() {
        String sessionWithFailedTest = newSession(0);
        Worker worker = register("conn-bf", "worker-bf", Map.of());
        submit(sessionWithFailedTest, "sub-bf-1", List.of(), List.of(), false, unit("pkg.FailingIT"));
        PartitionAssignPayload assign1 = worker.lastAssignment();
        worker.send(WorkerWsMessage.TEST_EVENT, DistributionJson.convert(new WorkerTestEventPayload(
                assign1.partitionId(), sessionWithFailedTest, 1, "pkg.FailingIT",
                "pkg.FailingIT", "shouldFail", TestOutcomeStatus.FAILED, 90L, "boom", "trace", List.of()), Map.class));
        worker.send(WorkerWsMessage.PARTITION_COMPLETED, DistributionJson.convert(new PartitionCompletedPayload(
                assign1.partitionId(), sessionWithFailedTest, 1, true, null, List.of()), Map.class));

        BuildSessionRecord finished1 = coordinator.completeSession(
                sessionWithFailedTest, new CompleteSessionRequest(0, 0, 0, 0L, true));
        assertThat(finished1.status()).isEqualTo(SessionStatus.FAILED);
        assertThat(finished1.failedTests()).as("remote failure is not double-counted").isEqualTo(1);
        assertThat(finished1.totalTests()).isEqualTo(1);

        String sessionWithCompileError = newSession(0);
        BuildSessionRecord finished2 = coordinator.completeSession(
                sessionWithCompileError, new CompleteSessionRequest(0, 0, 0, 0L, true));
        assertThat(finished2.status()).isEqualTo(SessionStatus.FAILED);
        assertThat(finished2.failedTests()).as("no synthetic test failure invented").isZero();
    }

    @Test
    void shouldStoreWorkerCacheStatsOnRegisterAndKeepThemWhenAHeartbeatReportsNone() {
        WorkerCacheStats initial = new WorkerCacheStats(true, 100L, 2, 300L, 400L, 0L, false);
        WorkerCacheStats refreshed = new WorkerCacheStats(true, 100L, 3, 350L, 50L, 1L, true);
        Worker worker = new Worker("conn-cache");
        coordinator.registerWorker("conn-cache",
                new WorkerRegisterPayload("w-cache", "host", Map.of(), initial), worker.received::add);
        assertThat(storedStats("w-cache")).isEqualTo(initial);

        worker.heartbeat(null, refreshed);
        assertThat(storedStats("w-cache")).isEqualTo(refreshed);

        worker.heartbeat(null);
        assertThat(storedStats("w-cache")).as("heartbeat without stats keeps the previous ones").isEqualTo(refreshed);
        assertThat(coordinator.listWorkers()).singleElement().satisfies(w -> {
            assertThat(w.state()).isEqualTo(WorkerState.IDLE);
            assertThat(w.cacheStats()).isEqualTo(refreshed);
        });

        WorkerCacheStats recovered = new WorkerCacheStats(true, 100L, 3, 350L, 200L, 1L, false);
        worker.heartbeat(null, recovered);
        assertThat(coordinator.listWorkers()).singleElement().satisfies(w -> {
            assertThat(w.state()).isEqualTo(WorkerState.IDLE);
            assertThat(w.cacheStats()).isEqualTo(recovered);
        });

        worker.heartbeat(null, refreshed);
        coordinator.handleWorkerDisconnect("conn-cache");
        assertThat(coordinator.listWorkers()).singleElement().satisfies(w -> {
            assertThat(w.state()).isEqualTo(WorkerState.OFFLINE);
            assertThat(w.cacheStats()).isEqualTo(refreshed);
        });

        register("conn-legacy", "w-legacy", Map.of());
        assertThat(storedStats("w-legacy")).isNull();
    }

    @Test
    void finishingAnOrphanedSessionPreservesAReplacementWorkerAssignment() {
        try (var gated = useGatedStore()) {
            String session = newSession(1);
            long now = fixtureClock.get();
            var old = new WorkerRecord("shared", "old", Map.of(), WorkerState.BUSY, "old-part", now, now);
            gated.upsertWorker(old);
            gated.savePartition(new PartitionRecord("old-part", session, old.workerId(), PartitionState.RUNNING,
                    1, 200, now, 0, Map.of(), List.of(unit("Test"))));
            var successor = new WorkerRecord("shared", "new", Map.of(), WorkerState.BUSY, "next-part", now + 1, now + 1);
            WorkerRecord visibleBeforeFlush;
            gated.block();
            try {
                // Occupy the writer with an unrelated worker so the orphan reset remains queued.
                register("blocker", "blocker", Map.of());
                coordinator.completeSession(session, null);
                gated.upsertFromPeer(successor);
                visibleBeforeFlush = coordinator.listWorkers().stream().filter(w -> w.workerId().equals("shared"))
                        .findFirst().orElseThrow();
            } finally {
                gated.release();
            }
            coordinator.flushWritesForTest();
            assertThat(gated.listWorkers()).filteredOn(w -> w.workerId().equals("shared")).containsExactly(successor);
            assertThat(visibleBeforeFlush).isEqualTo(successor);
            List<CoordinatorEvent> journal = new ArrayList<>();
            gated.replayEvents(null, 0, 100, journal::add);
            assertThat(journal).noneMatch(e -> "worker.updated".equals(e.type()) && old.workerId().equals(e.workerId()));
        }
    }

    @Test
    void samePartitionOnANewWorkerRegistrationDoesNotMatchAnOrphanReset() {
        long now = fixtureClock.get();
        var previous = new WorkerRecord("worker", "host", Map.of(), WorkerState.BUSY, "partition", now, now);
        var reconnected = new WorkerRecord("worker", "host", Map.of(), WorkerState.BUSY, "partition", now, now + 1);
        store.upsertWorker(previous);
        store.upsertWorker(reconnected);

        assertThat(store.resetOrphanedWorker(previous, now + 2)).isFalse();
        assertThat(store.listWorkers()).containsExactly(reconnected);
    }

    @Test
    void shouldPreserveWorkerCacheStatsWhenAbortingASessionResetsAnOrphanedBusyWorker() {
        WorkerCacheStats stats = new WorkerCacheStats(true, 100L, 2, 300L, 400L, 6L, false);
        long now = fixtureClock.get();
        store.saveSession(new BuildSessionRecord(
                "sess-cache-abort", "citrus", "main", "deadbeef",
                SessionStatus.RUNNING, now - 5_000L, 0L,
                1, 0, 0, 0, 1, 1, 0L, 0L));
        store.upsertWorker(new WorkerRecord(
                "worker-cache-orphan", "host-1", "v1", "pool", "Original pool", Map.of(),
                WorkerState.BUSY, "part-cache-run", "Old > test", now, now, now - 10_000L, stats, List.of()));
        store.savePartition(new PartitionRecord(
                "part-cache-run", "sess-cache-abort", "worker-cache-orphan",
                PartitionState.RUNNING, 1, 2_000L, now - 3_000L, 0L,
                Map.of(), List.of(unit("pkg.CacheIT"))));

        coordinator.abortSession("sess-cache-abort", "Aborted from UI");

        coordinator.flushWritesForTest();
        assertThat(store.listWorkers()).singleElement().satisfies(w -> {
            assertThat(w.state()).isEqualTo(WorkerState.IDLE);
            assertThat(w.cacheStats()).isEqualTo(stats);
            assertThat(w.version()).isEqualTo("v1");
            assertThat(w.poolId()).isEqualTo("pool");
            assertThat(w.poolDisplayName()).isEqualTo("Original pool");
            assertThat(w.activeTestDisplay()).isNull();
        });
    }

    private WorkerCacheStats storedStats(String workerId) {
        coordinator.flushWritesForTest();
        return store.listWorkers().stream()
                .filter(w -> w.workerId().equals(workerId))
                .findFirst().orElseThrow().cacheStats();
    }

    @Test
    void shouldAbortPersistedRunningSessionAndMarkPersistedPartitionsLostAfterRehydration() {
        long now = fixtureClock.get();
        store.saveSession(new BuildSessionRecord(
                "sess-rehydrated-abort", "citrus", "main", "deadbeef",
                SessionStatus.RUNNING, now - 5_000L, 0L,
                2, 0, 0, 0, 10, 8, 0L, 0L));
        store.upsertWorker(new WorkerRecord(
                "worker-persisted-1", "host-1", Map.of(),
                WorkerState.BUSY, "part-persisted-run", now, now - 10_000L));
        store.savePartition(new PartitionRecord(
                "part-persisted-run", "sess-rehydrated-abort", "worker-persisted-1",
                PartitionState.RUNNING, 1, 2_000L, now - 3_000L, 0L,
                Map.of(), List.of(unit("pkg.PersistedIT"))));
        store.savePartition(new PartitionRecord(
                "part-persisted-pending", "sess-rehydrated-abort", null,
                PartitionState.PENDING, 1, 1_500L, 0L, 0L,
                Map.of(), List.of(unit("pkg.PendingIT"))));

        BuildSessionRecord aborted = coordinator.abortSession("sess-rehydrated-abort", "Aborted from UI");
        assertThat(aborted.status()).isEqualTo(SessionStatus.ABORTED);
        coordinator.flushWritesForTest();

        List<PartitionRecord> parts = store.listPartitions("sess-rehydrated-abort");
        assertThat(parts).hasSize(2);
        assertThat(parts).allSatisfy(p -> {
            assertThat(p.state()).isEqualTo(PartitionState.LOST);
            assertThat(p.errorMessage()).isEqualTo("Aborted from UI");
        });
        assertThat(store.listWorkers())
                .filteredOn(w -> "worker-persisted-1".equals(w.workerId()))
                .singleElement()
                .satisfies(w -> {
                    assertThat(w.state()).isEqualTo(WorkerState.IDLE);
                    assertThat(w.activePartitionId()).isNull();
                });
    }

    @Test
    void shouldSupersedeFailedRemoteAttemptOnLocalFallbackAcrossRehydrationAndReconcileMixedLocalCounts() {
        String sessionId = newSession(1);
        submit(sessionId, "sub-recover", List.of(), List.of(), false, unit("pkg.LostIT#testRecover"));

        Worker w1 = register("conn-rec-1", "w-rec-1", Map.of());
        PartitionAssignPayload a1 = w1.lastAssignment();
        w1.send(WorkerWsMessage.TEST_EVENT, DistributionJson.convert(new WorkerTestEventPayload(
                a1.partitionId(), sessionId, 1, "pkg.LostIT#testRecover", "pkg.LostIT", "testRecover",
                TestOutcomeStatus.FAILED, 120L, "Socket closed", "trace", List.of()), Map.class));
        coordinator.handleWorkerDisconnect("conn-rec-1");

        Worker w2 = register("conn-rec-2", "w-rec-2", Map.of());
        PartitionAssignPayload a2 = w2.lastAssignment();
        assertThat(a2.attempt()).isEqualTo(2);
        coordinator.handleWorkerDisconnect("conn-rec-2");

        coordinator.reportLocalTests(sessionId, new ReportLocalTestsRequest(
                "local-host",
                List.of(new WorkerTestEventPayload(
                        "local", sessionId, 1, "pkg.LostIT#testRecover", "pkg.LostIT", "testRecover",
                        TestOutcomeStatus.PASSED, 90L, null, null, List.of()))));

        SessionCoordinator rehydrated = newCoordinator(
                DistributionCoordinatorConfig.builder().cacheDir(tempDir.resolve("cache-rehydrated")).leaseTimeoutMs(LEASE_MS).build(),
                store,
                new CoordinatorEventStreamHub(store));
        BuildSessionRecord completed = rehydrated.completeSession(
                sessionId, new CompleteSessionRequest(2, 0, 0, 250L));

        assertThat(completed.status()).isEqualTo(SessionStatus.PASSED);
        assertThat(completed.failedTests()).isZero();
        assertThat(completed.passedTests()).isEqualTo(2);
        assertThat(completed.totalTests()).isEqualTo(2);
    }

    private static final Map<String, String> JDK = Map.of("jdk", "21");
    private static final Map<String, String> DOCKER = Map.of("jdk", "21", "docker", "true");

    private AtomicLong useControlledClock(boolean requirePool) {
        return useControlledClock(requirePool, 100_000_000L);
    }

    private AtomicLong useControlledClock(boolean requirePool, long leaseMs) {
        AtomicLong clock = new AtomicLong(10_000_000L);
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder().clock(clock::get)
                .requireAgentPool(requirePool).leaseTimeoutMs(leaseMs).build(), store, hub);
        return clock;
    }

    private Worker join(String name, String poolId, String secret, Map<String, String> caps) {
        Worker worker = new Worker(name);
        coordinator.registerWorker(name, new WorkerRegisterPayload(name, "host", "5.0", poolId, secret, caps, null),
                worker.received::add, () -> worker.closed = true);
        return worker;
    }

    /** The stored row once the coordinator's background status writes have landed. */
    private WorkerRecord row(String id) {
        coordinator.flushWritesForTest();
        return store.listWorkers().stream().filter(w -> id.equals(w.workerId())).findFirst().orElseThrow();
    }

    private void renew(Worker worker, String pool, String key) {
        worker.send(WorkerWsMessage.WORKER_RENEW, Map.of("workerId", worker.connectionId, "poolId", pool, "registrationKey", key));
    }

    @Test
    void upgradeBindsKeyAndRechecksRevocationBeforeCredentialIssuance() {
        var pool = coordinator.createAgentPool("TLS workers", JDK, true, null);
        String id = pool.pool().poolId();
        var key = pool.generatedKey();
        var binding = coordinator.verifyWorkerUpgrade(id, key.metadata().keyId(), key.secretKey());
        assertThat(binding).isPresent();
        assertThat(coordinator.verifyWorkerUpgrade("other", key.metadata().keyId(), key.secretKey())).isEmpty();
        assertThat(coordinator.verifyWorkerUpgrade(id, key.metadata().keyId(), "invalid")).isEmpty();
        var registration = new WorkerRegisterPayload("replica", "host", "5.0", id, null, JDK, null);
        var first = new java.util.ArrayList<WorkerWsMessage>();
        var second = new java.util.ArrayList<WorkerWsMessage>();
        coordinator.registerBoundWorker("first", binding.orElseThrow(), registration, first::add, () -> {});
        coordinator.registerBoundWorker("second", binding.orElseThrow(), registration, second::add, () -> {});
        assertThat(first.getFirst().payload().get("connectionCredential")).isInstanceOf(String.class)
                .isNotEqualTo(second.getFirst().payload().get("connectionCredential"));
        coordinator.revokeRegistrationKey(id, key.metadata().keyId());
        assertThat(coordinator.verifyWorkerUpgrade(id, key.metadata().keyId(), key.secretKey())).isEmpty();
        var late = new java.util.ArrayList<WorkerWsMessage>();
        var closed = new java.util.concurrent.atomic.AtomicBoolean();
        coordinator.registerBoundWorker("late", binding.orElseThrow(), registration, late::add, () -> closed.set(true));
        assertThat(closed.get()).isTrue();
        assertThat(late).extracting(WorkerWsMessage::type).containsExactly(WorkerWsMessage.WORKER_REJECTED);
    }

    @Test
    void anExpiredConnectionCannotRenewItsOldTransferCredential() {
        var clock = useControlledClock(true);
        var pool = coordinator.createAgentPool("renewal", JDK, true, null);
        var id = pool.pool().poolId();
        var key = pool.generatedKey();
        var binding = coordinator.verifyWorkerUpgrade(id, key.metadata().keyId(), key.secretKey()).orElseThrow();
        var worker = new Worker("replica");
        coordinator.registerBoundWorker("replica", binding, new WorkerRegisterPayload("replica", "host", JDK),
                worker.received::add, () -> worker.closed = true);
        clock.addAndGet(TimeUnit.MINUTES.toMillis(10));
        worker.send(WorkerWsMessage.WORKER_RENEW, Map.of("workerId", "replica", "poolId", id));
        assertThat(worker.closed).isTrue();
        assertThat(worker.messagesOfType(WorkerWsMessage.WORKER_RENEWED)).isEmpty();
    }

    @Test
    void durableResultsFromABoundWorkerRequireTheOriginalPoolAndKey() {
        var pool = coordinator.createAgentPool("assignments", JDK, true, null);
        var id = pool.pool().poolId();
        var first = pool.generatedKey();
        var second = coordinator.generateRegistrationKey(id, "different replica group").orElseThrow();
        var registration = new WorkerRegisterPayload("replica", "host", JDK);
        var assigned = new Worker("assigned");
        coordinator.registerBoundWorker(assigned.connectionId,
                coordinator.verifyWorkerUpgrade(id, first.metadata().keyId(), first.secretKey()).orElseThrow(),
                registration, assigned.received::add, () -> {});
        String session = newSession(1);
        demand(session, "assigned", JDK);
        var assignment = assigned.lastAssignment();
        assigned.complete(assignment, assignment.attempt(), List.of());
        var replacement = new Worker("replacement");
        coordinator.registerBoundWorker(replacement.connectionId,
                coordinator.verifyWorkerUpgrade(id, second.metadata().keyId(), second.secretKey()).orElseThrow(),
                registration, replacement.received::add, () -> {});
        var batch = passedBatch(assignment, "0000000000000000001-00000000-0000-0000-0000-000000000001", "late");
        replacement.send(WorkerWsMessage.TEST_EVENTS, batch);
        assertThat(store.listTestExecutions(session)).isEmpty();
        assigned.send(WorkerWsMessage.TEST_EVENTS, batch);
        assertThat(store.listTestExecutions(session)).hasSize(1);
    }

    @Test
    void rejectsWorkThatNoSelfManagedPoolOffersInsteadOfWaiting() {
        var pool = coordinator.createAgentPool("Local Docker", JDK, true, null);
        var key = pool.generatedKey();
        var reporting = new java.util.HashMap<>(JDK);
        reporting.put("docker", "true");
        var worker = new Worker("docker-worker");
        coordinator.registerBoundWorker(worker.connectionId,
                coordinator.verifyWorkerUpgrade(pool.pool().poolId(), key.metadata().keyId(), key.secretKey()).orElseThrow(),
                new WorkerRegisterPayload("docker-worker", "host", reporting), worker.received::add, () -> {});
        String session = newSession(1);

        // The worker reports docker, but its pool does not offer it, so no worker may take the work.
        assertThatThrownBy(() -> demand(session, "needs-docker", Map.of("docker", "true", "jdk", "21")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("UNSATISFIABLE_POOL_CAPABILITIES: no worker pool offers docker=true");
        assertThat(store.listPartitions(session)).isEmpty();
        assertThat(worker.assignments()).isEmpty();

        var declared = new java.util.HashMap<>(JDK);
        declared.put("docker", "true");
        coordinator.updateAgentPool(pool.pool().poolId(), "Local Docker", declared);
        demand(session, "needs-docker", Map.of("docker", "true", "jdk", "21"));
        assertThat(worker.assignments()).hasSize(1);
    }

    @Test
    void connectionTransfersStayWithTheirAssignedRunAndStopAtGraceDeadline() {
        var now = useControlledClock(true);
        var pool = coordinator.createAgentPool("assigned", JDK, true, null);
        var id = pool.pool().poolId();
        var key = pool.generatedKey();
        var binding = coordinator.verifyWorkerUpgrade(id, key.metadata().keyId(), key.secretKey()).orElseThrow();
        var worker = new Worker("first");
        coordinator.registerBoundWorker("first", binding, new WorkerRegisterPayload("one", "host", JDK),
                worker.received::add, () -> {});
        String token = (String) worker.received.getFirst().payload().get("connectionCredential");
        assertThatThrownBy(() -> coordinator.workerTransfer(token, "POST", "/api/v1/cache/missing"))
                .isInstanceOf(org.citrusframework.distribution.store.JdbcBrowserSessionStore.Forbidden.class);
        var session = newSession(1);
        demand(session, "assigned", JDK);
        String digest = "a".repeat(64);
        String log = "/api/v1/sessions/" + session + "/test-log-blobs/" + digest;
        coordinator.workerTransfer(token, "PUT", log);
        assertThatThrownBy(() -> coordinator.workerTransfer(token, "PUT", log.replace(session, "other")))
                .isInstanceOf(org.citrusframework.distribution.store.JdbcBrowserSessionStore.Forbidden.class);
        assertThatThrownBy(() -> coordinator.workerTransfer(token, "GET", "/api/v1/cache/blobs/" + digest))
                .isInstanceOf(org.citrusframework.distribution.store.JdbcBrowserSessionStore.Forbidden.class);
        coordinator.revokeRegistrationKey(id, key.metadata().keyId());
        coordinator.workerTransfer(token, "PUT", log);
        now.addAndGet(3_600_000);
        assertThatThrownBy(() -> coordinator.workerTransfer(token, "PUT", log))
                .isInstanceOf(org.citrusframework.distribution.store.JdbcBrowserSessionStore.Unauthorized.class);
        var nextPool = coordinator.createAgentPool("live", JDK, true, null);
        var fresh = nextPool.generatedKey();
        var live = coordinator.verifyWorkerUpgrade(nextPool.pool().poolId(), fresh.metadata().keyId(), fresh.secretKey()).orElseThrow();
        var peer = new Worker("second");
        coordinator.registerBoundWorker("second", live, new WorkerRegisterPayload("two", "host", JDK), peer.received::add, () -> {});
        String peerToken = (String) peer.received.getFirst().payload().get("connectionCredential");
        var peerSession = newSession(1);
        demand(peerSession, "peer", JDK);
        String peerLog = log.replace(session, peerSession);
        coordinator.workerTransfer(peerToken, "PUT", peerLog);
        coordinator.handleWorkerDisconnect("second");
        assertThatThrownBy(() -> coordinator.workerTransfer(peerToken, "PUT", peerLog))
                .isInstanceOf(org.citrusframework.distribution.store.JdbcBrowserSessionStore.Unauthorized.class);
    }

    @Test
    void rejectsAWorkerThatSpeaksAnotherProtocol() {
        for (Integer protocol : new Integer[] {null, ProtocolVersion.WORKER + 1}) {
            String id = "old-" + protocol;
            var worker = new Worker(id);
            coordinator.registerWorker(id, new WorkerRegisterPayload(id, "host", "5.2.0", null, null, JDK, null, false,
                    null, null, null, null, null, protocol), worker.received::add, () -> worker.closed = true);

            assertRejected(worker, ProtocolVersion.MISMATCH_CODE);
            assertThat(worker.received.getFirst().payload().get("message").toString()).contains("version 5.2.0", "Upgrade the");
        }
        assertThat(coordinator.listWorkers()).isEmpty();
    }

    @Test
    void refusesAWorkerFromBeforeTheSeparateWorkerNumber() {
        var worker = new Worker("old");
        coordinator.registerWorker("old", new WorkerRegisterPayload("old", "host", "5.4.0", null, null, JDK, null, false,
                null, null, null, null, null, 2), worker.received::add, () -> worker.closed = true);

        assertRejected(worker, ProtocolVersion.MISMATCH_CODE);
        assertThat(worker.received.getFirst().payload().get("message").toString())
                .contains("coordinator uses protocol 3", "worker uses protocol 2").endsWith("Upgrade the worker.");
    }

    @Test
    void refusalCannotForgeLogLines() {
        var worker = new Worker("forger");
        coordinator.registerWorker("forger", new WorkerRegisterPayload("forger", "host", "5.4.0\nINFO forged", null, null,
                JDK, null, false, null, null, null, null, null, ProtocolVersion.WORKER + 1), worker.received::add,
                () -> worker.closed = true);

        assertRejected(worker, ProtocolVersion.MISMATCH_CODE);
        assertThat(worker.received.getFirst().payload().get("message").toString()).contains("5.4.0 INFO forged")
                .doesNotContain("\n");
    }

    @Test
    void tellsARegisteredWorkerItsProtocolNumber() {
        var worker = new Worker("current");
        coordinator.registerWorker("current", new WorkerRegisterPayload("current", "host", JDK), worker.received::add);

        assertThat(worker.messagesOfType(WorkerWsMessage.WORKER_REGISTERED)).singleElement()
                .satisfies(m -> assertThat(m.payload()).containsEntry("protocolVersion", ProtocolVersion.WORKER)
                        .containsEntry("version", ProtocolVersion.releaseVersion()));
    }

    private void assertRejected(Worker worker, String code) {
        assertThat(worker.messagesOfType(WorkerWsMessage.WORKER_REJECTED)).singleElement()
                .satisfies(m -> assertThat(m.payload()).containsEntry("code", code));
        assertThat(worker.closed).isTrue();
    }

    private void demand(String session, String id, Map<String, String> caps) {
        submit(session, id, List.of(), List.of(), false, new WorkUnitSpec(id, id, null, null, caps, 100L));
    }

    @Test
    void rejectsUnusableRegistrationWithoutChangingKeyUsage() {
        useControlledClock(true);
        var a = coordinator.createAgentPool("A", JDK, true, "first");
        var b = coordinator.createAgentPool("B", JDK, false, null);
        String id = a.pool().poolId();
        String secret = a.generatedKey().secretKey();
        assertThat(id).matches("[a-z0-9]{8}");
        assertThat(secret).matches("ctrk_[a-z0-9]{8}_[a-z0-9]{32}");
        assertRejected(join("none", null, null, JDK), "POOL_REQUIRED");
        assertRejected(join("missing", "unknown", secret, JDK), "POOL_NOT_FOUND");
        assertRejected(join("wrong", b.pool().poolId(), secret, JDK), "INVALID_REGISTRATION_KEY");
        assertRejected(join("no-cap", id, secret, Map.of()), "MISSING_POOL_CAPABILITIES");
        assertRejected(join("x".repeat(129), id, secret, JDK), "INVALID_WORKER_METADATA");
        coordinator.revokeRegistrationKey(id, a.generatedKey().metadata().keyId());
        assertRejected(join("revoked", id, secret, JDK), "REVOKED_REGISTRATION_KEY");
        assertThat(store.listWorkers()).isEmpty();
        assertThat(coordinator.listRegistrationKeys(id).orElseThrow()).singleElement()
                .satisfies(key -> assertThat(key.lastUsedAt()).isNull());
        var events = new java.util.ArrayList<CoordinatorEvent>();
        store.replayEvents(null, 0, 2000, events::add);
        assertThat(events).extracting(CoordinatorEvent::type).contains("pool.updated", "worker.rejected");
        assertThat(DistributionJson.toJson(events)).doesNotContain(secret, store.listRegistrationKeys(id).getFirst().keyHash());
    }

    @Test
    void sendsWorkerRejectionAndClosesWhenEventPersistenceFails() {
        var database = newDatabaseUrl();
        try (var failing = new JdbcDistributionStore(database, username(), password()) {
            @Override
            public long appendEvent(CoordinatorEvent event, String deliveryId, TestExecutionRecord result,
                                    List<PartitionRecord> partitions) {
                if ("worker.rejected".equals(event.type())) {
                    throw new IllegalStateException("Simulated rejection event write failure");
                }
                return super.appendEvent(event, deliveryId, result, partitions);
            }
        }) {
            failing.initialize();
            var config = DistributionCoordinatorConfig.builder().requireAgentPool(true).build();
            var rejecting = newCoordinator(config, failing, new CoordinatorEventStreamHub(failing));
            var worker = new Worker("rejected");
            assertThatThrownBy(() -> rejecting.registerWorker(worker.connectionId,
                    new WorkerRegisterPayload("worker", "host", JDK),
                    message -> {
                        assertThat(worker.closed).isFalse();
                        worker.received.add(message);
                    }, () -> worker.closed = true))
                    .isInstanceOf(IllegalStateException.class).hasMessage("Simulated rejection event write failure");
            assertRejected(worker, "POOL_REQUIRED");
        }
    }

    @Test
    void persistsWorkerRejectionWhenTheSocketWriteThrows() {
        useControlledClock(true);
        var worker = new Worker("rejected");
        assertThatThrownBy(() -> coordinator.registerWorker(worker.connectionId,
                new WorkerRegisterPayload("worker", "host", JDK),
                message -> { throw new IllegalStateException("Simulated socket write failure"); },
                () -> worker.closed = true))
                .isInstanceOf(IllegalStateException.class).hasMessage("Simulated socket write failure");
        assertThat(worker.closed).isTrue();
        var events = new java.util.ArrayList<CoordinatorEvent>();
        store.replayEvents(null, 0, 100, events::add);
        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.type()).isEqualTo("worker.rejected");
            assertThat(event.data()).containsEntry("code", "POOL_REQUIRED");
        });
    }

    @Test
    void honorsRevocationDeadlineAndReassignsActiveWorkOnRenewal() {
        var now = useControlledClock(false);
        var a = coordinator.createAgentPool("A", JDK, true, "key");
        String pool = a.pool().poolId();
        var generated = a.generatedKey();
        var worker = join("pooled", pool, generated.secretKey(), JDK);
        var second = join("second", pool, generated.secretKey(), JDK);
        var fallback = join("fallback", null, null, JDK);
        String session = newSession(2);
        demand(session, "first", JDK);
        now.incrementAndGet();
        coordinator.revokeRegistrationKey(pool, generated.metadata().keyId());
        long deadline = now.get() + 3_600_000L;
        assertThat(row("pooled").warnings()).singleElement().satisfies(w -> {
            assertThat(w.code()).isEqualTo(WorkerWarningCode.KEY_REVOKED);
            assertThat(w.disconnectAt()).isEqualTo(deadline);
        });
        coordinator.deleteAgentPool(pool);
        renew(worker, pool, generated.secretKey());
        assertRejected(worker, "REVOKED_REGISTRATION_KEY");
        assertThat(fallback.lastAssignment().attempt()).isEqualTo(2);
        now.set(deadline);
        coordinator.sweepExpiredLeases();
        assertRejected(second, "REVOKED_REGISTRATION_KEY");
        assertThat(row("second").state()).isEqualTo(WorkerState.OFFLINE);
    }

    @Test
    void preservesDriftDeadlineOnRenewalAndClearsOnlyWhenRequirementsRestored() {
        var now = useControlledClock(false);
        var a = coordinator.createAgentPool("A", JDK, true, null);
        String pool = a.pool().poolId();
        String key = a.generatedKey().secretKey();
        var worker = join("worker", pool, key, JDK);
        coordinator.updateAgentPool(pool, "renamed", DOCKER);
        var drift = row("worker").warnings().getFirst();
        assertThat(drift.code()).isEqualTo(WorkerWarningCode.POOL_CAPABILITY_MISMATCH);
        assertThat(drift.disconnectAt()).isEqualTo(now.get() + 14_400_000L);
        String session = newSession(1);
        demand(session, "docker", DOCKER);
        assertThat(worker.assignments()).isEmpty();
        demand(session, "java", JDK);
        assertThat(worker.assignments()).hasSize(1);
        now.set(drift.disconnectAt() - 1);
        renew(worker, pool, key);
        assertThat(worker.messagesOfType(WorkerWsMessage.WORKER_RENEWED)).hasSize(1);
        assertThat(row("worker").warnings()).containsExactly(drift);
        assertThat(coordinator.listRegistrationKeys(pool).orElseThrow().getFirst().lastUsedAt()).isEqualTo(now.get());
        coordinator.updateAgentPool(pool, "renamed again", DOCKER);
        assertThat(row("worker").warnings()).containsExactly(drift);
        coordinator.updateAgentPool(pool, "restored", JDK);
        assertThat(row("worker").warnings()).isEmpty();
        coordinator.updateAgentPool(pool, "drift", DOCKER);
        now.set(row("worker").warnings().getFirst().disconnectAt());
        renew(worker, pool, key);
        assertRejected(worker, "MISSING_POOL_CAPABILITIES");
    }

    @Test
    void keepsDeletedPoolWorkersOnExistingPartitionUntilDeadlineAndPreventsNewAssignments() {
        var now = useControlledClock(false);
        var a = coordinator.createAgentPool("A", JDK, true, null);
        String pool = a.pool().poolId();
        String key = a.generatedKey().secretKey();
        var worker = join("worker", pool, key, JDK);
        var other = join("other", pool, key, JDK);
        String session = newSession(1);
        demand(session, "first", JDK);
        var assigned = other.lastAssignment();
        coordinator.deleteAgentPool(pool);
        var warning = row("other").warnings().getFirst();
        assertThat(warning.code()).isEqualTo(WorkerWarningCode.POOL_DELETED);
        assertThat(warning.disconnectAt()).isEqualTo(now.get() + 14_400_000L);
        demand(session, "second", JDK);
        other.complete(assigned, assigned.attempt(), List.of());
        assertThat(other.assignments()).hasSize(1);
        assertThat(worker.assignments()).isEmpty();
        now.set(warning.disconnectAt() - 1);
        renew(other, pool, key);
        assertThat(other.messagesOfType(WorkerWsMessage.WORKER_RENEWED)).hasSize(1);
        assertThat(row("other").warnings()).containsExactly(warning);
        renew(worker, pool, "different-secret");
        assertRejected(worker, "INVALID_REGISTRATION_KEY");
        now.incrementAndGet();
        renew(other, pool, key);
        assertRejected(other, "POOL_NOT_FOUND");
        assertThat(lastEvent(null, "pool.deleted").data()).containsEntry("poolId", pool);
    }

    @Test
    void poolWithoutDeclaredCapabilitiesRunsForkedPartitionsButNotUndeclaredRequirements() {
        useControlledClock(false);
        var plain = coordinator.createAgentPool("plain", Map.of(), true, "");
        var worker = join("w", plain.pool().poolId(), plain.generatedKey().secretKey(),
                Map.of("jdk", "25", "docker", "true", "citrus.workspace.v1", "true", "citrus.workspace.jvm-layout.v1", "true"));
        String session = newSession(1);
        assertThatThrownBy(() -> demand(session, "docker", Map.of("jdk", ">=21", "docker", "true")))
                .as("docker is not declared by the pool")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("UNSATISFIABLE_POOL_CAPABILITIES: no worker pool offers docker=true");
        assertThat(worker.assignments()).isEmpty();
        demand(session, "forked", Map.of("jdk", ">=21", "citrus.workspace.jvm-layout.v1", "true"));
        assertThat(worker.lastAssignment().workUnits().getFirst().key()).isEqualTo("forked");
    }

    @Test
    void poolWorkersStillNeedTheJdkAPartitionRequires() {
        useControlledClock(false);
        var plain = coordinator.createAgentPool("plain", Map.of(), true, "");
        var worker = join("w", plain.pool().poolId(), plain.generatedKey().secretKey(), Map.of("jdk", "21"));
        String session = newSession(1);
        demand(session, "newer", Map.of("jdk", ">=25"));
        assertThat(worker.assignments()).isEmpty();
    }

    @Test
    void choosesByPoolPriorityThenFallsBackAndIgnoresWorkerOnlyCapabilities() {
        useControlledClock(false);
        var low = coordinator.createAgentPool("low", JDK, true, "");
        var high = coordinator.createAgentPool("high", JDK, true, "");
        coordinator.reorderAgentPools(List.of(high.pool().poolId(), low.pool().poolId()));
        var preferred = join("z", high.pool().poolId(), high.generatedKey().secretKey(), DOCKER);
        var next = join("y", low.pool().poolId(), low.generatedKey().secretKey(), JDK);
        var fallback = join("a", null, null, JDK);
        String session = newSession(1);
        // The preferred worker reports docker, but no pool declares it, so the work is refused instead of waiting.
        assertThatThrownBy(() -> demand(session, "docker", DOCKER))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("UNSATISFIABLE_POOL_CAPABILITIES: no worker pool offers docker=true");
        assertThat(preferred.assignments()).isEmpty();
        demand(session, "first", JDK);
        assertThat(preferred.lastAssignment().workUnits().getFirst().key()).isEqualTo("first");
        demand(session, "second", JDK);
        assertThat(next.lastAssignment().workUnits().getFirst().key()).isEqualTo("second");
        demand(session, "third", JDK);
        assertThat(fallback.lastAssignment().workUnits().getFirst().key()).isEqualTo("third");
        var sample = coordinator.sampleUsageNow();
        assertThat(sample.activeJobs()).hasSize(1).allSatisfy(j -> assertThat(j.activeSessionIds()).containsExactly(session));
        assertThat(coordinator.queryHistoricalUsage("1h", "").series().getLast().activeJobs()).isOne();
        assertThat(coordinator.queryHistoricalUsage("1h", "docker").series().getLast().connected()).isZero();
    }

    @Test
    void updatesLiveTestOnlyForCurrentAttemptAndPreservesMetadataOnRestart() {
        var now = useControlledClock(false);
        var pool = coordinator.createAgentPool("First", JDK, true, "");
        var worker = join("worker", pool.pool().poolId(), pool.generatedKey().secretKey(), JDK);
        String session = newSession(2);
        demand(session, "first", JDK);
        var assignment = worker.lastAssignment();
        var start = new WorkerTestEventPayload(assignment.partitionId(), session, 1, "key", "org.acme.OrderIT", "shouldCreate",
                TestOutcomeStatus.STARTED, 0L, null, null, List.of());
        now.incrementAndGet();
        worker.send(WorkerWsMessage.TEST_EVENT, DistributionJson.convert(start, Map.class));
        assertThat(row("worker").activeTestDisplay()).isEqualTo("OrderIT > shouldCreate");
        assertThat(row("worker").stateUpdatedAt()).isEqualTo(now.get());
        now.incrementAndGet();
        worker.complete(assignment, assignment.attempt(), List.of());
        assertThat(row("worker").activeTestDisplay()).isNull();
        assertThat(row("worker").stateUpdatedAt()).isEqualTo(now.get());
        demand(session, "second", JDK);
        @SuppressWarnings("unchecked")
        Map<String, Object> replay = DistributionJson.convert(start, Map.class);
        replay.put(WorkerWsMessage.DELIVERY_ID, "0000000000000000001-00000000-0000-0000-0000-000000000001");
        worker.send(WorkerWsMessage.TEST_EVENT, replay);
        assertThat(row("worker").activeTestDisplay()).isNull();
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder().clock(now::get).build(), store, hub);
        coordinator.restorePendingWork();
        var offline = row("worker");
        assertThat(offline.state()).isEqualTo(WorkerState.OFFLINE);
        assertThat(offline.activePartitionId()).isNull();
        assertThat(offline.version()).isEqualTo("5.0");
        assertThat(offline.poolId()).isEqualTo(pool.pool().poolId());
        assertThat(offline.poolDisplayName()).isEqualTo("First");
        assertThat(coordinator.listAgentPools()).singleElement().satisfies(p -> assertThat(p.connectedWorkers()).isZero());
    }

    @Test
    void countsDeletedPoolCapacityDuringGraceWithoutAllocatingNewDemandToIt() {
        useControlledClock(false);
        var old = coordinator.createAgentPool("Retired", JDK, true, null);
        var active = coordinator.createAgentPool("Current", JDK, true, null);
        join("old-worker", old.pool().poolId(), old.generatedKey().secretKey(), DOCKER);
        join("new-worker", active.pool().poolId(), active.generatedKey().secretKey(), JDK);
        var session = newSession(0);
        demand(session, "one", JDK);
        coordinator.deleteAgentPool(old.pool().poolId());
        demand(session, "two", JDK);
        coordinator.sampleUsageNow();
        var usage = coordinator.queryHistoricalUsage("1h", "jdk=21");
        assertThat(usage.series().getLast().connected()).isEqualTo(2);
        assertThat(usage.series().getLast().utilized()).isEqualTo(2);
        assertThat(usage.pools()).extracting(p -> p.displayName(), p -> p.points().getLast().desired())
                .containsExactly(tuple("Retired", 0), tuple("Current", 2));
        assertThat(coordinator.queryHistoricalUsage("1h", "docker").pools()).isEmpty();
    }

    @Test
    void aRenewalCannotSwitchWorkerPoolOrKeyOrTouchAnotherKeysUsage() {
        var now = useControlledClock(false);
        var first = coordinator.createAgentPool("First", JDK, true, null);
        var second = coordinator.createAgentPool("Second", JDK, true, null);
        String pool = first.pool().poolId();
        var unused = coordinator.generateRegistrationKey(pool, "second key").orElseThrow();
        var registered = join("worker", pool, first.generatedKey().secretKey(), JDK);
        long registeredAt = now.getAndIncrement();
        renew(registered, pool, unused.secretKey());
        assertRejected(registered, "INVALID_REGISTRATION_KEY");
        assertThat(store.findRegistrationKey(unused.metadata().keyId()).orElseThrow().metadata().lastUsedAt()).isNull();
        assertThat(store.findRegistrationKey(first.generatedKey().metadata().keyId()).orElseThrow().metadata().lastUsedAt())
                .isEqualTo(registeredAt);
        var reconnected = join("other", pool, first.generatedKey().secretKey(), JDK);
        renew(reconnected, second.pool().poolId(), second.generatedKey().secretKey());
        assertRejected(reconnected, "INVALID_REGISTRATION_KEY");
        assertThat(store.findRegistrationKey(second.generatedKey().metadata().keyId()).orElseThrow().metadata().lastUsedAt())
                .isNull();
        var third = join("third", pool, first.generatedKey().secretKey(), JDK);
        third.send(WorkerWsMessage.WORKER_RENEW, Map.of("workerId", "other", "poolId", pool,
                "registrationKey", first.generatedKey().secretKey()));
        assertRejected(third, "INVALID_REGISTRATION_KEY");
    }

    @Test
    void adaptiveSizingUsesPoolCapabilitiesAndIncludesBusyWorkers() {
        var now = new AtomicLong(500L);
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder().clock(now::get)
                .defaultMaxPartitionSize(2).minPartitionDurationMs(0).maxWavesPerWorker(2).build(), store, hub);
        var java = coordinator.createAgentPool("Java", JDK, true, null);
        var containers = coordinator.createAgentPool("Containers", DOCKER, true, null);
        join("hidden-docker", java.pool().poolId(), java.generatedKey().secretKey(), DOCKER);
        join("busy-docker", containers.pool().poolId(), containers.generatedKey().secretKey(), DOCKER);
        demand(newSession(0), "busy", DOCKER);
        String session = coordinator.createSession(new CreateSessionRequest("p", "main", "sha", List.of(), 0, 0)).sessionId();
        WorkUnitSpec[] units = IntStream.range(0, 12)
                .mapToObj(i -> new WorkUnitSpec("T" + i, "T" + i, null, null, DOCKER, 100L)).toArray(WorkUnitSpec[]::new);
        submit(session, "adaptive", List.of(), List.of(), false, units);
        assertThat(store.listPartitions(session)).hasSize(2)
                .allSatisfy(partition -> assertThat(partition.workUnits()).hasSize(6));
    }

    @Test
    void earlierCompletionCannotConfirmCancellationOfALaterAttempt() {
        var now = useControlledClock(false);
        var worker = join("worker", null, null, JDK);
        String session = newSession(3);
        demand(session, "work", JDK);
        var first = worker.lastAssignment();
        startTest(worker, first, "First", "one");
        now.addAndGet(100_000_001L);
        coordinator.sweepExpiredLeases();
        assertThat(row("worker").activeTestDisplay()).isNull();
        worker.complete(first, 1, List.of());
        var second = worker.lastAssignment();
        assertThat(second.attempt()).isEqualTo(2);
        startTest(worker, second, "Second", "two");
        assertThat(row("worker").activeTestDisplay()).isEqualTo("Second > two");
        now.addAndGet(100_000_001L);
        coordinator.sweepExpiredLeases();
        worker.complete(first, 1, List.of());
        assertThat(worker.assignments()).hasSize(2);
        worker.complete(second, 2, List.of());
        var third = worker.lastAssignment();
        assertThat(third.attempt()).isEqualTo(3);
        startTest(worker, third, "Third", "three");
        coordinator.handleWorkerDisconnect("worker");
        assertThat(row("worker").activeTestDisplay()).isNull();
        assertThat(row("worker").state()).isEqualTo(WorkerState.OFFLINE);
    }

    private void startTest(Worker worker, PartitionAssignPayload assignment, String className, String testName) {
        worker.send(WorkerWsMessage.TEST_EVENT, DistributionJson.convert(new WorkerTestEventPayload(assignment.partitionId(),
                assignment.sessionId(), assignment.attempt(), "key", className, testName, TestOutcomeStatus.STARTED,
                0L, null, null, List.of()), Map.class));
    }

    @Test
    void prefersTheHighestPriorityPoolEvenWhenItsWorkerAlreadyAttemptedThePartition() {
        useControlledClock(false);
        var pool = coordinator.createAgentPool("First", JDK, true, null);
        var original = join("worker", pool.pool().poolId(), pool.generatedKey().secretKey(), JDK);
        var session = newSession(2);
        demand(session, "first", JDK);
        var first = original.lastAssignment();
        startTest(original, first, "T", "one");
        var duplicate = new Worker("duplicate");
        coordinator.registerWorker(duplicate.connectionId, new WorkerRegisterPayload("worker", "host", "5.0",
                pool.pool().poolId(), pool.generatedKey().secretKey(), JDK, null), duplicate.received::add);
        var fallback = join("fallback", null, null, JDK);
        assertThat(row("worker").activeTestDisplay()).isEqualTo("T > one");
        assertThat(coordinator.getAgentPoolDetail(pool.pool().poolId()).orElseThrow().pool().connectedWorkers()).isOne();
        assertThat(coordinator.sampleUsageNow().pools().getFirst().connected()).isOne();
        coordinator.handleWorkerDisconnect("worker");
        assertThat(duplicate.lastAssignment().attempt()).isEqualTo(2);
        assertThat(fallback.assignments()).isEmpty();
        assertThat(row("worker").state()).isEqualTo(WorkerState.BUSY);
    }

    @Test
    void sweepRequeuesAnActiveWorkerAtTheOriginalRevocationDeadline() {
        var now = useControlledClock(false);
        var pool = coordinator.createAgentPool("A", JDK, true, null);
        var original = join("worker", pool.pool().poolId(), pool.generatedKey().secretKey(), JDK);
        var fallback = join("fallback", null, null, JDK);
        demand(newSession(2), "work", JDK);
        var assigned = original.lastAssignment();
        startTest(original, assigned, "T", "test");
        coordinator.revokeRegistrationKey(pool.pool().poolId(), pool.generatedKey().metadata().keyId());
        now.addAndGet(3_599_999);
        coordinator.revokeRegistrationKey(pool.pool().poolId(), pool.generatedKey().metadata().keyId());
        coordinator.sweepExpiredLeases();
        assertThat(original.closed).isFalse();
        now.incrementAndGet();
        coordinator.sweepExpiredLeases();
        assertRejected(original, "REVOKED_REGISTRATION_KEY");
        assertThat(row("worker").activeTestDisplay()).isNull();
        assertThat(row("worker").warnings()).isEmpty();
        assertThat(fallback.lastAssignment().attempt()).isEqualTo(2);
        assertThat(fallback.lastAssignment().partitionId()).isEqualTo(assigned.partitionId());
    }

    @Test
    void revokedKeyStopsNewAssignmentsImmediatelyWhileBusyWorkerFinishesItsPartition() {
        useControlledClock(false);
        var pool = coordinator.createAgentPool("A", JDK, true, null);
        String id = pool.pool().poolId();
        String secret = pool.generatedKey().secretKey();
        var busy = join("busy", id, secret, JDK);
        String running = newSession(1);
        demand(running, "running", JDK);
        var current = busy.lastAssignment();
        startTest(busy, current, "T", "running");
        var idle = join("idle", id, secret, JDK);

        coordinator.revokeRegistrationKey(id, pool.generatedKey().metadata().keyId());
        String queued = newSession(1);
        demand(queued, "queued", JDK);

        assertThat(idle.assignments()).isEmpty();
        assertThat(idle.closed).isFalse();
        assertThat(busy.closed).isFalse();
        assertThat(row("busy").activePartitionId()).isEqualTo(current.partitionId());
        var fallback = join("fallback", null, null, JDK);
        assertThat(fallback.lastAssignment().sessionId()).isEqualTo(queued);

        busy.complete(current, current.attempt(), List.of());
        assertThat(partition(running).state()).isEqualTo(PartitionState.COMPLETED);
        assertThat(busy.assignments()).containsExactly(current);
        assertThat(row("busy").activePartitionId()).isNull();
    }

    @Test
    void registersLegacyWorkersWithLargeCapabilityMapsAndMatchesTheirExactValues() {
        useControlledClock(false);
        var capabilities = Map.of("large", "x".repeat(5000), "variant", "exact");
        var worker = register("legacy", "legacy", capabilities);
        assertThat(worker.messagesOfType(WorkerWsMessage.WORKER_REGISTERED)).hasSize(1);
        assertThat(row("legacy").capabilities()).isEqualTo(capabilities);
        var session = newSession(0);
        demand(session, "wrong", Map.of("variant", "other"));
        demand(session, "right", Map.of("variant", "exact"));
        assertThat(worker.assignments()).singleElement().satisfies(
                assignment -> assertThat(assignment.workUnits().getFirst().key()).isEqualTo("right"));
        assertThat(coordinator.sampleUsageNow().unpooledWorkers().getFirst().capabilities()).isEqualTo(capabilities);
    }

    private static final class FailingWorkerProjectionStore extends JdbcDistributionStore {
        private volatile boolean failWorkerRow;
        private volatile boolean failWorkerEvent;

        FailingWorkerProjectionStore() {
            super(newDatabaseUrl(), username(), password());
        }

        @Override
        public void upsertWorker(WorkerRecord worker) {
            if (failWorkerRow) {
                failWorkerRow = false;
                throw new IllegalStateException("Simulated worker row failure");
            }
            super.upsertWorker(worker);
        }

        @Override
        public long appendEvent(CoordinatorEvent event, String deliveryId, TestExecutionRecord result,
                                List<PartitionRecord> partitions) {
            if (failWorkerEvent && "worker.updated".equals(event.type())) {
                failWorkerEvent = false;
                throw new IllegalStateException("Simulated worker event failure");
            }
            return super.appendEvent(event, deliveryId, result, partitions);
        }
    }

    private AtomicLong useProjectionStore(FailingWorkerProjectionStore failing) {
        failing.initialize();
        store = failing;
        hub = new CoordinatorEventStreamHub(store);
        return useControlledClock(false);
    }

    @Test
    void preservesDeletedPoolGraceForEveryConnectionWhenWorkerProjectionFails() {
        try (var failing = new FailingWorkerProjectionStore()) {
            var clock = useProjectionStore(failing);
            var pool = coordinator.createAgentPool("Retiring", JDK, true, null);
            String id = pool.pool().poolId();
            String key = pool.generatedKey().secretKey();
            var first = join("first", id, key, JDK);
            var second = join("second", id, key, JDK);
            failing.failWorkerRow = true;
            assertThat(coordinator.deleteAgentPool(id)).isTrue();
            long deadline = clock.get() + 14_400_000L;
            clock.set(deadline - 1);
            demand(newSession(0), "unassigned", JDK);
            for (Worker worker : List.of(first, second)) {
                renew(worker, id, key);
                assertThat(worker.messagesOfType(WorkerWsMessage.WORKER_RENEWED)).hasSize(1);
                worker.heartbeat(null);
                assertThat(row(worker.connectionId).warnings()).singleElement().satisfies(warning -> {
                    assertThat(warning.code()).isEqualTo(WorkerWarningCode.POOL_DELETED);
                    assertThat(warning.disconnectAt()).isEqualTo(deadline);
                });
                assertThat(worker.assignments()).isEmpty();
            }
            clock.set(deadline);
            coordinator.sweepExpiredLeases();
            assertRejected(first, "POOL_NOT_FOUND");
            assertRejected(second, "POOL_NOT_FOUND");
        }
    }

    @Test
    void appliesPoolEditsAndRevocationsToAllWorkersWhenTheirUpdateEventFails() {
        try (var failing = new FailingWorkerProjectionStore()) {
            var clock = useProjectionStore(failing);
            var pool = coordinator.createAgentPool("Pool", JDK, true, null);
            String id = pool.pool().poolId();
            String key = pool.generatedKey().secretKey();
            var first = join("first", id, key, JDK);
            var second = join("second", id, key, JDK);
            failing.failWorkerEvent = true;
            coordinator.updateAgentPool(id, "Renamed", DOCKER);
            for (Worker worker : List.of(first, second)) {
                worker.heartbeat(null);
                assertThat(row(worker.connectionId).warnings()).singleElement().satisfies(warning -> {
                    assertThat(warning.code()).isEqualTo(WorkerWarningCode.POOL_CAPABILITY_MISMATCH);
                    assertThat(warning.detectedAt()).isEqualTo(clock.get());
                });
            }
            failing.failWorkerRow = true;
            coordinator.revokeRegistrationKey(id, pool.generatedKey().metadata().keyId());
            for (Worker worker : List.of(first, second)) {
                worker.heartbeat(null);
                assertThat(row(worker.connectionId).warnings()).anySatisfy(warning -> {
                    assertThat(warning.code()).isEqualTo(WorkerWarningCode.KEY_REVOKED);
                    assertThat(warning.disconnectAt()).isEqualTo(clock.get() + 3_600_000L);
                });
            }
            clock.addAndGet(3_600_000L);
            coordinator.sweepExpiredLeases();
            assertRejected(first, "REVOKED_REGISTRATION_KEY");
            assertRejected(second, "REVOKED_REGISTRATION_KEY");
        }
    }

    @Test
    void dispatchesCommittedAssignmentAndRetriesItsWorkerUpdateInTheBackground() {
        try (var failing = new FailingWorkerProjectionStore()) {
            var clock = useProjectionStore(failing);
            var worker = join("worker", null, null, JDK);
            var session = newSession(0);
            coordinator.flushWritesForTest();
            failing.failWorkerEvent = true;
            demand(session, "only-attempt", JDK);
            var assignment = worker.lastAssignment();
            assertThat(partition(session).state()).isEqualTo(PartitionState.ASSIGNED);
            long assignedAt = row("worker").stateUpdatedAt();
            // The status writer retried the failed announcement without waiting for a heartbeat.
            assertThat(failing.failWorkerEvent).isFalse();
            assertThat(lastEvent(null, "worker.updated").data()).containsEntry("state", "BUSY");
            clock.incrementAndGet();
            worker.heartbeat(assignment.partitionId());
            assertThat(row("worker").stateUpdatedAt()).isEqualTo(assignedAt);
            assertThat(lastEvent(null, "worker.updated").data()).containsEntry("state", "BUSY");
            worker.complete(assignment, 1, List.of());
            assertThat(partition(session).state()).isEqualTo(PartitionState.COMPLETED);
            assertThat(worker.assignments()).hasSize(1);
        }
    }

    @Test
    void samplesLegacyUnpooledCapabilitiesContainingNullValues() {
        useControlledClock(false);
        var capabilities = new java.util.LinkedHashMap<String, String>();
        capabilities.put("jdk", "21");
        capabilities.put("gpu", null);
        register("legacy-connection", "legacy", capabilities);
        register("other-connection", "other", Map.of("gpu", "true"));

        var sample = coordinator.sampleUsageNow();
        assertThat(sample.unpooledWorkers()).hasSize(2);
        assertThat(sample.unpooledWorkers()).filteredOn(bucket -> bucket.capabilities().containsKey("jdk")).singleElement()
                .satisfies(bucket -> assertThat(bucket.capabilities()).containsEntry("gpu", null));
        assertThat(coordinator.queryHistoricalUsage("1h", "").series().getLast().connected()).isEqualTo(2);
        assertThat(coordinator.queryHistoricalUsage("1h", "jdk=21").series().getLast().connected()).isOne();
        assertThat(coordinator.queryHistoricalUsage("1h", "gpu").series().getLast().connected()).isOne();
    }

    @Test
    void acknowledgesResultAndRetriesTheWorkerStatusWhenItsWriteFails() {
        assertRecoveryAfter(FailedWrite.WORKER_STATUS);
    }

    @Test
    void acknowledgesResultAndRetriesTheRunningSummaryWhenItsWriteFails() {
        assertRecoveryAfter(FailedWrite.SESSION_SUMMARY);
    }

    private enum FailedWrite { WORKER_STATUS, SESSION_SUMMARY }

    private void assertRecoveryAfter(FailedWrite failure) {
        class FailingStore extends JdbcDistributionStore {
            volatile FailedWrite failNext;

            FailingStore() {
                super(newDatabaseUrl(), username(), password());
            }

            @Override
            public void upsertWorker(WorkerRecord worker) {
                failOnce(FailedWrite.WORKER_STATUS);
                super.upsertWorker(worker);
            }

            @Override
            public boolean updateRunningSessionSummary(String sessionId, SessionSummary summary) {
                failOnce(FailedWrite.SESSION_SUMMARY);
                return super.updateRunningSessionSummary(sessionId, summary);
            }

            private void failOnce(FailedWrite write) {
                if (failNext == write) {
                    failNext = null;
                    throw new IllegalStateException("Simulated write failure: " + write);
                }
            }
        }

        try (var failing = new FailingStore()) {
            failing.initialize();
            var config = DistributionCoordinatorConfig.builder().leaseTimeoutMs(60_000L).build();
            coordinator = newCoordinator(config, failing, new CoordinatorEventStreamHub(failing));
            var worker = join("worker", null, null, JDK);
            String session = newSession(1);
            demand(session, "partition", JDK);
            var assignment = worker.lastAssignment();
            startTest(worker, assignment, "Test", "remaining");
            startTest(worker, assignment, "Test", "one");
            coordinator.flushWritesForTest();
            assertThat(failing.listWorkers().getFirst().activeTestDisplay()).isEqualTo("Test > one");
            var failed = new WorkerTestEventPayload(assignment.partitionId(), session, assignment.attempt(), "key",
                    "Test", "one", TestOutcomeStatus.FAILED, 22L, "assertion failed", null, List.of());
            @SuppressWarnings("unchecked")
            Map<String, Object> payload = DistributionJson.convert(failed, Map.class);
            String delivery = "0000000000000000001-00000000-0000-0000-0000-000000000001";
            payload.put(WorkerWsMessage.DELIVERY_ID, delivery);
            failing.failNext = failure;
            // The status and summary writes are not part of recording the result, so their failure delays only them.
            worker.send(WorkerWsMessage.TEST_EVENT, payload);
            assertThat(failing.hasDelivery(delivery)).isTrue();
            assertThat(worker.messagesOfType(WorkerWsMessage.RESULT_ACK)).hasSize(1);
            assertThat(coordinator.listWorkers().getFirst().activeTestDisplay()).isEqualTo("Test > remaining");
            assertThat(coordinator.getSessionDetail(session).orElseThrow().session().failedTests()).isOne();

            coordinator.flushWritesForTest();
            assertThat(failing.failNext).as("the simulated failure happened").isNull();
            assertThat(failing.listWorkers().getFirst().activeTestDisplay()).isEqualTo("Test > remaining");
            assertThat(failing.findSession(session).orElseThrow().failedTests()).isOne();

            worker.send(WorkerWsMessage.TEST_EVENT, payload);
            assertThat(worker.messagesOfType(WorkerWsMessage.RESULT_ACK)).hasSize(2);
            assertThat(failing.listTestExecutions(session)).hasSize(1);
            worker.complete(assignment, assignment.attempt(), List.of());
            var summary = coordinator.completeSession(session, new CompleteSessionRequest(0, 0, 0, 0L));
            assertThat(summary.failedTests()).isOne();
            assertThat(summary.status()).isEqualTo(SessionStatus.FAILED);
        }
    }

    /** Blocks worker row writes while {@link #block()} is in effect. */
    private static final class GatedWorkerStore extends JdbcDistributionStore {
        private volatile java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(0);

        GatedWorkerStore() {
            super(newDatabaseUrl(), username(), password());
        }

        void block() {
            gate = new java.util.concurrent.CountDownLatch(1);
        }

        void release() {
            gate.countDown();
        }

        void upsertFromPeer(WorkerRecord worker) {
            super.upsertWorker(worker);
        }

        @Override
        public void upsertWorker(WorkerRecord worker) {
            try {
                if (!gate.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Worker write gate was never released");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            super.upsertWorker(worker);
        }
    }

    private GatedWorkerStore useGatedStore() {
        var gated = new GatedWorkerStore();
        gated.initialize();
        store = gated;
        hub = new CoordinatorEventStreamHub(store);
        useControlledClock(false);
        return gated;
    }

    @Test
    void shouldNotResurrectADeletedWorker() throws Exception {
        try (var gated = useGatedStore()) {
            join("worker", null, null, JDK);
            coordinator.handleWorkerDisconnect("worker");
            coordinator.flushWritesForTest();
            assertThat(row("worker").state()).isEqualTo(WorkerState.OFFLINE);

            gated.block();
            join("worker", null, null, JDK);
            coordinator.handleWorkerDisconnect("worker");
            var deletion = java.util.concurrent.CompletableFuture.supplyAsync(() -> coordinator.deleteWorker("worker"));
            try {
                gated.release();
                assertThat(deletion.get(30, java.util.concurrent.TimeUnit.SECONDS))
                        .isEqualTo(SessionCoordinator.Deletion.DELETED);
            } finally {
                gated.release();
            }
            coordinator.flushWritesForTest();
            assertThat(coordinator.listWorkers()).isEmpty();
            assertThat(gated.listWorkers()).isEmpty();
        }
    }

    @Test
    void shouldForgetWrittenWorkerRowsSoEphemeralWorkersDoNotAccumulate() {
        useControlledClock(false);
        for (int i = 0; i < 20; i++) {
            join("ephemeral-" + i, null, null, JDK);
            coordinator.handleWorkerDisconnect("ephemeral-" + i);
        }
        join("still-connected", null, null, JDK);
        coordinator.flushWritesForTest();

        // Every submitted row is in the store now, so nothing is kept in memory; live workers still show.
        assertThat(coordinator.unwrittenWorkerRowCount()).isZero();
        assertThat(coordinator.listWorkers()).hasSize(21)
                .filteredOn(worker -> worker.state() != WorkerState.OFFLINE)
                .extracting(WorkerRecord::workerId).containsExactly("still-connected");
    }

    @Test
    void independentPoolSlotOverrideIsAdvertisedAndFencesOverflowAssignments() {
        var pool = coordinator.createAgentPool("Local", Map.of(), 0, 1, true, "");
        String id = pool.pool().poolId();
        assertThat(store.findAgentPool(id).orElseThrow().maxSlotsPerWorker()).isOne();
        String key = pool.generatedKey().secretKey();
        var primary = join("runner", id, key, Map.of());
        var overflow = new Worker("overflow");
        coordinator.registerWorker("overflow", new WorkerRegisterPayload("runner", "host", "5.0", id, key,
                Map.of(), null, true), overflow.received::add);
        assertThat(primary.messagesOfType(WorkerWsMessage.WORKER_REGISTERED).getFirst().payload())
                .containsEntry("maxSlotsPerWorker", 1);
        var session = newSession(0);
        submit(session, "batch", List.of(), List.of(), false, unit("a"), unit("b"));
        assertThat(primary.assignments()).hasSize(1);
        assertThat(overflow.assignments()).isEmpty();
        coordinator.updateAgentPool(id, "Local", Map.of(), null, true, 2);
        assertThat(overflow.assignments()).hasSize(1);
        assertThat(store.findAgentPool(id).orElseThrow().maxSlotsPerWorker()).isEqualTo(2);
        var two = join("second", id, key, Map.of());
        assertThat(two.messagesOfType(WorkerWsMessage.WORKER_REGISTERED).getFirst().payload())
                .containsEntry("maxSlotsPerWorker", 2);
        coordinator.updateAgentPool(id, "Local", Map.of(), null, true, null);
        assertThat(store.findAgentPool(id).orElseThrow().maxSlotsPerWorker()).isNull();
        var legacy = join("third", id, key, Map.of());
        assertThat(legacy.messagesOfType(WorkerWsMessage.WORKER_REGISTERED).getFirst().payload())
                .doesNotContainKey("maxSlotsPerWorker");
    }

    @Test
    void readsRevisionStoredBeforeTheUpgrade() {
        var stored = DistributionJson.fromJson("""
                {"providerId":"github-actions","runnerProfile":"linux-jdk21","profileVersion":2,"capabilities":{"os":"linux","jdk":"21","citrus.workspace.v1":"true"},"settings":{"maxSlotsPerWorker":"2"},"maxConcurrentWorkers":3,"registrationTimeoutMs":600000,"testSandbox":{"docker":"isolated"}}
                """, JdbcWorkerReservationStore.Configuration.class);
        assertThat(stored.maxSlotsPerWorker()).isEqualTo(2);
        assertThat(stored.capabilities()).containsEntry("jdk", "21");
    }

    @Test
    void managedLptPlansTwoSlotsPerRunnerAndKeepsIsolatedGroupsAtRunnerWidth() {
        store.insertAgentPool(new AgentPoolRecord("pool", "Managed", Map.of(), 1, 1, 1), null,
                new JdbcWorkerReservationStore.Configuration("example-provider", Map.of(),
                        Map.of("maxSlotsPerWorker", "2"), 1, 600_000));
        String session = coordinator.createSession(new CreateSessionRequest("project", "main", "abc", List.of(), 0, 1)).sessionId();
        long now = fixtureClock.get();
        store.workerReservations().bindSession(session, "pool", 1, "launcher", "verifier", now + 60_000, now);
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder().clock(fixtureClock::get)
                .defaultMaxPartitionSize(1).maxWavesPerWorker(1).minPartitionDurationMs(1)
                .poolUseGrants(Map.of("pool", Set.of("launcher"))).build(), store, hub);

        for (boolean isolated : List.of(false, true)) {
            var units = IntStream.range(0, 4).mapToObj(i -> new WorkUnitSpec("test" + i, "Test" + i, null,
                    null, Map.of(), 100L, List.of(), isolated)).toList();
            var response = coordinator.submitWork(session, withRunner(TestWork.submission("batch-" + isolated, "module",
                    List.of(), Map.of(), units, 0, 0)));
            assertThat(response.partitionsCreated()).isEqualTo(isolated ? 1 : 2);
        }
    }

    @Test
    void operatorDrainSurvivesLateSlotAdmissionAndReconnectWithoutLiveSiblings() {
        String session = newSession(1);
        var binding = reserveTwoSlotWorker(session);
        var continuity = RegistrationKeyCrypto.generateSecret();
        var primary = new WorkerRegisterPayload("runner", "host", "1", "pool", null, Map.of(), null, false,
                null, "r", session, "credential", continuity.sha256Hex());
        var overflow = new WorkerRegisterPayload("runner", "host", "1", "pool", null, Map.of(), null, true,
                null, "r", session, "credential", continuity.sha256Hex());
        var first = new Worker("first");
        coordinator.registerBoundWorker("first", binding, primary, first.received::add, () -> {});
        submit(session, "module", List.of(), List.of(), false, unit("orders"), unit("payments"));
        var assignment = first.lastAssignment();
        assertThat(coordinator.drainWorker("runner")).isPresent();
        first.complete(assignment, assignment.attempt(), List.of());
        coordinator.handleWorkerDisconnect("first");

        var late = new Worker("late");
        coordinator.registerBoundWorker("late", binding, overflow, late.received::add, () -> {});
        assertThat(late.received).extracting(WorkerWsMessage::type)
                .containsExactly(WorkerWsMessage.WORKER_REGISTERED, WorkerWsMessage.WORKER_DRAIN);
        coordinator.handleWorkerDisconnect("late");
        var resumed = new Worker("resumed");
        coordinator.reconnectBoundWorker("resumed", binding, primary,
                new WorkerReconnectPayload("runner", session, "r", continuity.secretKey()), resumed.received::add, () -> {});
        assertThat(resumed.received).extracting(WorkerWsMessage::type)
                .containsExactly(WorkerWsMessage.WORKER_REGISTERED, WorkerWsMessage.WORKER_DRAIN);
        String delivery = "0000000000000000001-00000000-0000-0000-0000-000000000001";
        resumed.send(WorkerWsMessage.TEST_EVENTS, passedBatch(assignment, delivery, "completedDuringDrain"));
        assertThat(store.hasDelivery(delivery)).isTrue();
        assertThat(store.listPartitions(session)).extracting(PartitionRecord::state)
                .containsExactlyInAnyOrder(PartitionState.COMPLETED, PartitionState.PENDING);
    }

    @Test
    void idleEndpointsWorkerRunsOnlyAuthorizedCamelWorkAtPoolCapacity() throws Exception {
        verifySiblingPlacement();
    }

    @Test
    void borrowsAtCapacityWithEmbeddedStore() throws Exception {
        store = new JdbcDistributionStore("jdbc:hsqldb:mem:cross_shard", "SA", "");
        store.initialize();
        createdStores.add(store);
        hub = new CoordinatorEventStreamHub(store);
        verifySiblingPlacement();
    }

    /** Reports the sign-in token expiry the test sets, so the window cap can be exercised. */
    public static final class ExpiringIdentityProvisioner extends FakeWorkerProvisioner {
        static final AtomicLong TOKEN_EXPIRES_AT = new AtomicLong();

        @Override
        public java.util.Optional<Identity> verifyIdentity(WorkerReservation.Lookup lookup, String assertion) {
            return super.verifyIdentity(lookup, assertion).map(identity -> new Identity(identity.handle(),
                    identity.attempt(), Instant.ofEpochMilli(TOKEN_EXPIRES_AT.get())));
        }
    }

    @Test
    void identityReceiptCarriesOnlySessionCredentialAndSlots() throws Exception {
        var receipt = exchangeIdentity(fixtureClock.get() + 600_000).receipt();
        assertThat(receipt).containsOnlyKeys("sessionId", "registrationCredential", "maxSlotsPerWorker");
        assertThat(receipt).containsEntry("maxSlotsPerWorker", "1");
    }

    @Test
    void registrationCredentialLivesAMinuteOrUntilTheTokenExpires() throws Exception {
        long now = fixtureClock.get();
        assertThat(exchangeIdentity(now + 600_000).registrationExpiresAt()).isEqualTo(now + 60_000);
        assertThat(exchangeIdentity(now + 30_000).registrationExpiresAt()).isEqualTo(now + 30_000);
    }

    private record Exchanged(Map<String, String> receipt, long registrationExpiresAt) {}

    private Exchanged exchangeIdentity(long tokenExpiresAt) throws Exception {
        String url = newDatabaseUrl();
        var local = new JdbcDistributionStore(url, username(), password());
        local.initialize();
        var key = AgentPoolRegistry.issueKey("pool", "", 1);
        local.insertAgentPool(new AgentPoolRecord("pool", "Hosted", Map.of(), 1, 1, 1), key.stored(),
                new JdbcWorkerReservationStore.Configuration("fake", Map.of("os", "linux", "docker", "true", "team", "payments"),
                        Map.of("registrationKeyId", key.stored().metadata().keyId()), 1, 600_000));
        var services = java.nio.file.Files.createDirectories(tempDir.resolve("window-" + UUID.randomUUID()).resolve("META-INF/services"));
        java.nio.file.Files.writeString(services.resolve("org.citrusframework.distribution.provisioning.WorkerProvisioner"),
                ExpiringIdentityProvisioner.class.getName());
        ExpiringIdentityProvisioner.TOKEN_EXPIRES_AT.set(tokenExpiresAt);
        try (var loader = new java.net.URLClassLoader(new java.net.URL[]{services.getParent().getParent().toUri().toURL()},
                getClass().getClassLoader())) {
            var config = DistributionCoordinatorConfig.builder().clock(fixtureClock::get)
                    .poolUseGrants(Map.of("pool", Set.of("launcher"))).build();
            var exchanging = new SessionCoordinator(config, local, new CoordinatorEventStreamHub(local),
                    WorkerProvisionerRegistry.load(loader));
            createdCoordinators.add(exchanging);
            createdStores.add(local);
            String session = exchanging.createSession(new CreateSessionRequest("citrus", "main", "abc", List.of(), 1, 1)).sessionId();
            long now = fixtureClock.get();
            var ledger = local.workerReservations();
            ledger.bindSession(session, "pool", 1, "launcher", "verifier", now + 60_000, now);
            local.provisioningAudit().open("operation", "pool", session, "launcher", "DEMAND", now);
            assertThat(ledger.reserve("r", session, "operation", "ACCEPTED", Map.of(), now)).isTrue();
            assertThat(ledger.claimDispatch("r", now)).isTrue();
            ledger.observe("r", "queued", new WorkerReservation.Result(WorkerReservation.State.QUEUED, "job", "",
                    Instant.ofEpochMilli(now)));
            var receipt = exchanging.exchangeWorkerIdentity(new SessionCoordinator.WorkerBinding("pool", key.stored().metadata().keyId()),
                    "r", "test-identity-job");
            try (var conn = java.sql.DriverManager.getConnection(url, username(), password());
                 var stmt = conn.prepareStatement("SELECT registration_expires_at FROM dist_worker_reservations WHERE reservation_id='r'");
                 var rows = stmt.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return new Exchanged(receipt, rows.getLong(1));
            }
        }
    }

    private SessionCoordinator.WorkerBinding configureShardPools(int slots) throws Exception {
        var key = AgentPoolRegistry.issueKey("pool", "", 1);
        var configuration = new JdbcWorkerReservationStore.Configuration("fake", Map.of(), Map.of("maxSlotsPerWorker", Integer.toString(slots)), 1, 600_000);
        store.insertAgentPool(new AgentPoolRecord("pool", "Workers", Map.of(), 1, 1, 1), key.stored(), configuration);
        store.insertAgentPool(new AgentPoolRecord("second", "Other workers", Map.of(), 1, 1, 1), null, configuration);
        startShardCoordinator();
        return new SessionCoordinator.WorkerBinding("pool", key.stored().metadata().keyId());
    }

    private void startShardCoordinator() throws Exception {
        var services = java.nio.file.Files.createDirectories(tempDir.resolve("META-INF/services"));
        java.nio.file.Files.writeString(services.resolve("org.citrusframework.distribution.provisioning.WorkerProvisioner"),
                FakeWorkerProvisioner.class.getName());
        try (var loader = new java.net.URLClassLoader(new java.net.URL[]{tempDir.toUri().toURL()}, getClass().getClassLoader())) {
            var config = DistributionCoordinatorConfig.builder().clock(fixtureClock::get)
                    .poolUseGrants(Map.of("pool", Set.of("launcher", "other"), "second", Set.of("launcher"))).build();
            coordinator = new SessionCoordinator(config, store, hub, WorkerProvisionerRegistry.load(loader));
            createdCoordinators.add(coordinator);
        }
    }

    private void verifySiblingPlacement() throws Exception {
        var binding = configureShardPools(1);
        String secret = RegistrationKeyCrypto.generateSecret().secretKey();
        String endpoints = shard("endpoints", "group", "pool", "launcher", secret);
        String camel = shard("camel", "group", "pool", "launcher", secret);
        var ledger = store.workerReservations();
        long expiry = ledger.placement(camel).leaseUntil();
        for (String wrong : java.util.Arrays.asList(null, SessionCoordinator.ownerVerifier("A".repeat(43)))) {
            assertThatThrownBy(() -> ledger.resume(camel, "launcher", "replacement-owner", "pool", "camel", "abc",
                    expiry, 60_000, 30_000, wrong))
                    .isInstanceOf(org.citrusframework.distribution.store.JdbcBrowserSessionStore.Forbidden.class);
        }
        assertThat(ledger.resume(camel, "launcher", "replacement-owner", "pool", "camel", "abc", expiry,
                60_000, 30_000, SessionCoordinator.ownerVerifier(secret)).receipt().ownershipGeneration()).isEqualTo(2);
        long now = fixtureClock.get();
        store.provisioningAudit().open("operation", "pool", endpoints, "launcher", "DEMAND", now);
        assertThat(ledger.reserve("r", endpoints, "operation", "ACCEPTED", Map.of(), now)).isTrue();
        store.provisioningAudit().open("camel-operation", "pool", camel, "launcher", "DEMAND", now);
        assertThat(ledger.reserve("camel-r", camel, "camel-operation", "ACCEPTED", Map.of(), now)).isFalse();
        assertThat(ledger.claimDispatch("r", now)).isTrue();
        ledger.observe("r", "queued", new WorkerReservation.Result(WorkerReservation.State.QUEUED, "job", "",
                Instant.ofEpochMilli(now)));
        assertThat(ledger.authorizeRegistration("r", "pool", "job", "1", SessionService.digest("credential"),
                now + 60_000, now)).isTrue();
        var continuity = RegistrationKeyCrypto.generateSecret();
        var registration = new WorkerRegisterPayload("runner", "host", "1", "pool", null, Map.of(), null,
                false, null, "r", endpoints, "credential", continuity.sha256Hex());
        var worker = new Worker("primary");
        coordinator.registerBoundWorker("primary", binding, registration, worker.received::add, () -> {});
        for (String unrelated : List.of(shard("another build", "group", "pool", "launcher", "A".repeat(43)),
                shard("legacy", "group", "pool", "launcher", null), shard("different group", "other", "pool", "launcher", secret),
                shard("another pool", "group", "second", "launcher", secret), shard("another principal", "group", "pool", "other", secret))) {
            submit(unrelated, "foreign", List.of(), List.of(), false, unit("foreign"));
            assertThat(store.listPartitions(unrelated)).extracting(PartitionRecord::state).containsExactly(PartitionState.PENDING);
        }
        assertThat(worker.assignments()).isEmpty();
        assertThatThrownBy(() -> demand(camel, "incompatible", Map.of("gpu", "required")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("UNSATISFIABLE_POOL_CAPABILITIES: pool revision 1 cannot satisfy gpu=required (missing)");
        assertThat(worker.assignments()).isEmpty();
        for (String history : List.of(endpoints, camel)) {
            var legacy = new CoordinatorEvent(0, "partition.assigned", history, "legacy-" + history, "runner", now,
                    Map.of("attempt", 1, "poolId", "pool", "registrationKeyId", binding.keyId()));
            store.appendEvent(legacy, null, null, List.of());
            assertThat(store.hasAssignment(history, legacy.partitionId(), 1, "runner", "pool", binding.keyId(),
                    "r", false)).isEqualTo(history.equals(endpoints));
        }
        String earlyFinish = shard("early finish", "group", "pool", "launcher", secret);
        submit(earlyFinish, "short-build", List.of(), List.of(), false, unit("short"));
        var interrupted = worker.lastAssignment();
        coordinator.completeSession(earlyFinish, null);
        assertThat(store.listPartitions(earlyFinish)).extracting(PartitionRecord::state).containsExactly(PartitionState.LOST);
        assertThat(worker.messagesOfType(WorkerWsMessage.PARTITION_CANCEL)).hasSize(1);
        assertThat(ledger.requestRelease("r", now)).as("borrower completion preserves the execution hold").isFalse();
        assertThat(ledger.borrowedSlots()).containsEntry("r", new JdbcWorkerReservationStore.BorrowedSlots(1, false));
        submit(endpoints, "own-work", List.of(), List.of(), false, unit("endpoints"));
        assertThat(ledger.placement(endpoints).receipt().startupState().name()).isEqualTo("WAITING");
        worker.complete(interrupted, interrupted.attempt() + 1, List.of());
        worker.heartbeat(interrupted.partitionId());
        assertThat(worker.assignments()).hasSize(1);
        assertThat(ledger.requestRelease("r", now)).isFalse();
        worker.complete(interrupted, interrupted.attempt(), List.of());
        assertThat(ledger.placement(endpoints).receipt().startupState().name()).isEqualTo("READY");
        var lenderWork = worker.lastAssignment();
        assertThat(lenderWork.sessionId()).isEqualTo(endpoints);
        worker.complete(lenderWork, lenderWork.attempt(), List.of());

        String aborted = shard("abort", "group", "pool", "launcher", secret);
        submit(aborted, "abort-work", List.of(), List.of(), false, unit("abort"));
        var cancelled = worker.lastAssignment();
        coordinator.abortSession(aborted, "launcher cancelled");
        coordinator.handleWorkerDisconnect("primary");
        assertThat(ledger.requestRelease("r", now)).as("disconnect is not a cancellation acknowledgement").isFalse();
        coordinator.flushWritesForTest();
        startShardCoordinator();
        coordinator.restorePendingWork();
        assertThat(ledger.requestRelease("r", now)).as("coordinator restart preserves the execution hold").isFalse();
        worker = new Worker("restored");
        coordinator.reconnectBoundWorker("restored", binding, registration,
                new WorkerReconnectPayload("runner", endpoints, "r", continuity.secretKey()), worker.received::add, () -> {});
        assertThat(worker.messagesOfType(WorkerWsMessage.PARTITION_CANCEL)).singleElement()
                .satisfies(cancel -> assertThat(cancel.payload()).containsEntry("partitionId", cancelled.partitionId())
                        .containsEntry("attempt", cancelled.attempt()));
        assertThat(ledger.requestRelease("r", now)).isFalse();
        worker.heartbeat(null);
        assertThat(ledger.borrowedSlots()).doesNotContainKey("r");
        String late = "0000000000000000001-00000000-0000-0000-0000-000000000001";
        worker.send(WorkerWsMessage.TEST_EVENTS, passedBatch(interrupted, late, "closed"));
        assertThat(store.hasDelivery(late)).isFalse();
        submit(camel, "camel-tests", List.of(), List.of(), false, unit("camel"));
        var first = worker.lastAssignment();
        assertThat(first.sessionId()).isEqualTo(camel);
        assertThat(ledger.demand(ledger.placement(camel), now)).isEmpty();
        var replacement = new Worker("replacement");
        coordinator.reconnectBoundWorker("replacement", binding, registration,
                new WorkerReconnectPayload("runner", endpoints, "r", continuity.secretKey()), replacement.received::add, () -> {});
        var retry = replacement.lastAssignment();
        assertThat(retry.partitionId()).isEqualTo(first.partitionId());
        assertThat(retry.attempt()).isEqualTo(first.attempt() + 1);
        for (int i = 1; i < 10; i++) {
            submit(camel, "queued-" + i, List.of(), List.of(), false, unit("camel-" + i));
        }
        assertThat(store.listPartitions(camel)).filteredOn(p -> p.state() == PartitionState.PENDING).hasSize(9);
        coordinator.completeSession(endpoints, null);
        assertThat(ledger.requestRelease("r", now)).isFalse();
        replacement.send(WorkerWsMessage.TEST_EVENTS, passedBatch(first, late, "retried"));
        assertThat(store.hasDelivery(late)).isTrue();
        String token = (String) replacement.received.getFirst().payload().get("connectionCredential");
        String log = "/api/v1/sessions/" + camel + "/test-log-blobs/" + "a".repeat(64);
        assertThat(coordinator.workerTransfer(token, "PUT", log).sessionId()).isEqualTo(camel);
        assertThatThrownBy(() -> coordinator.workerTransfer(token, "PUT", log.replace(camel, endpoints)))
                .isInstanceOf(org.citrusframework.distribution.store.JdbcBrowserSessionStore.Forbidden.class);
        replacement.complete(retry, retry.attempt(), List.of());
        assertThat(store.listPartitions(camel)).extracting(PartitionRecord::state).contains(PartitionState.COMPLETED);
        assertThat(store.listPartitions(endpoints)).extracting(PartitionRecord::partitionId).containsExactly(lenderWork.partitionId());
        assertThat(ledger.requestRelease("r", now)).isFalse();
        fixtureClock.addAndGet(60_001);
        String expired = "0000000000000000002-00000000-0000-0000-0000-000000000002";
        replacement.send(WorkerWsMessage.TEST_EVENTS, passedBatch(retry, expired, "expired"));
        assertThat(store.hasDelivery(expired)).isFalse();
        assertThat(ledger.requestRelease("r", fixtureClock.get())).isTrue();
    }

    @Test
    void aBuildThatSelectsAnIndependentPoolIsToldToLeaveThePoolOut() throws Exception {
        configureShardPools(1);
        store.insertAgentPool(new AgentPoolRecord("local", "Local Docker", Map.of(), 1, 1, 1), null, null);
        startShardCoordinator();

        assertThatThrownBy(() -> shard("core", "group", "local", "launcher", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Worker pool Local Docker (local) is not an on-demand pool."
                        + " Start the build without a pool ID to use its connected workers.");
        for (String[] refused : new String[][]{{"unknown", "launcher"}, {"second", "other"}}) {
            assertThatThrownBy(() -> shard("core", "group", refused[0], refused[1], null))
                    .isInstanceOf(org.citrusframework.distribution.store.JdbcBrowserSessionStore.Forbidden.class);
        }
    }

    private String shard(String name, String group, String pool, String principal, String secret) {
        return coordinator.createSession(new CreateSessionRequest(name, "main", "abc", List.of(), 1, 1,
                        List.of(), null, group, pool, false, "local"), principal,
                RegistrationKeyCrypto.generateSecret().secretKey(), secret).sessionId();
    }

    private SessionCoordinator.WorkerBinding reserveTwoSlotWorker(String session) {
        var key = AgentPoolRegistry.issueKey("pool", "", 1);
        store.insertAgentPool(new AgentPoolRecord("pool", "Managed", Map.of(), 1, 1, 1), key.stored(),
                new JdbcWorkerReservationStore.Configuration("example-provider", Map.of(),
                        Map.of("maxSlotsPerWorker", "2"), 1, 600_000));
        long now = fixtureClock.get();
        var ledger = store.workerReservations();
        ledger.bindSession(session, "pool", 1, "launcher", "verifier", now + 60_000, now);
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder().clock(fixtureClock::get)
                .poolUseGrants(Map.of("pool", Set.of("launcher"))).build(), store, hub);
        store.provisioningAudit().open("operation", "pool", session, "launcher", "DEMAND", now);
        assertThat(ledger.reserve("r", session, "operation", "ACCEPTED", Map.of(), now)).isTrue();
        assertThat(ledger.claimDispatch("r", now)).isTrue();
        ledger.observe("r", "queued", new WorkerReservation.Result(WorkerReservation.State.QUEUED, "job", "",
                Instant.ofEpochMilli(now)));
        assertThat(ledger.authorizeRegistration("r", "pool", "job", "1", SessionService.digest("credential"),
                now + 60_000, now)).isTrue();
        return new SessionCoordinator.WorkerBinding("pool", key.stored().metadata().keyId());
    }

    @Test
    void isolatedManagedPartitionWaitsWhileSiblingRunsIsolatedWork() {
        String session = newSession(1);
        var binding = reserveTwoSlotWorker(session);
        var continuity = RegistrationKeyCrypto.generateSecret();
        var primary = new Worker("primary");
        var overflow = new Worker("overflow");
        for (var slot : List.of(primary, overflow)) {
            var registration = new WorkerRegisterPayload("runner", "host", "1", "pool", null, Map.of(), null,
                    slot == overflow, null, "r", session, "credential", continuity.sha256Hex());
            coordinator.registerBoundWorker(slot.connectionId, binding, registration, slot.received::add, () -> {});
        }
        submit(session, "first", List.of(), List.of(), false,
                new WorkUnitSpec("A", "A", null, null, Map.of(), 100, List.of(), true));
        var first = primary.lastAssignment();
        primary.send(WorkerWsMessage.PARTITION_STARTED, Map.of("sessionId", session,
                "partitionId", first.partitionId(), "attempt", first.attempt()));
        submit(session, "second", List.of(), List.of(), false,
                new WorkUnitSpec("B", "B", null, null, Map.of(), 100, List.of(), true));
        assertThat(store.listPartitions(session)).extracting(PartitionRecord::state)
                .containsExactlyInAnyOrder(PartitionState.RUNNING, PartitionState.PENDING);
        assertThat(overflow.assignments()).isEmpty();
        primary.complete(first, first.attempt(), List.of());
        assertThat(primary.lastAssignment().workUnits().getFirst().key()).isEqualTo("B");
    }

    private void reserveShardWorker(String lender) {
        long now = fixtureClock.get();
        var ledger = store.workerReservations();
        store.provisioningAudit().open("operation", "pool", lender, "launcher", "DEMAND", now);
        assertThat(ledger.reserve("r", lender, "operation", "ACCEPTED", Map.of(), now)).isTrue();
        assertThat(ledger.claimDispatch("r", now)).isTrue();
        ledger.observe("r", "queued", new WorkerReservation.Result(WorkerReservation.State.QUEUED, "job", "",
                Instant.ofEpochMilli(now)));
        assertThat(ledger.authorizeRegistration("r", "pool", "job", "1", SessionService.digest("credential"),
                now + 60_000, now)).isTrue();
    }

    @Test
    void deletionPreservesCancelledIsolatedBorrowedWorkUntilAcknowledged() throws Exception {
        var binding = configureShardPools(2);
        String secret = RegistrationKeyCrypto.generateSecret().secretKey();
        String lender = shard("endpoints", "group", "pool", "launcher", secret);
        String borrower = shard("camel", "group", "pool", "launcher", secret);
        for (int i = 0; i < 9; i++) {
            coordinator.completeSession(shard("finished-" + i, "group", "pool", "launcher", secret), null);
        }
        reserveShardWorker(lender);
        var worker = new Worker("primary");
        var registration = new WorkerRegisterPayload("runner", "host", "1", "pool", null, Map.of(), null,
                false, null, "r", lender, "credential", RegistrationKeyCrypto.generateSecret().sha256Hex());
        coordinator.registerBoundWorker("primary", binding, registration, worker.received::add, () -> {});
        submit(borrower, "isolated", List.of(), List.of(), false,
                new WorkUnitSpec("A", "A", null, null, Map.of(), 100, List.of(), true));
        var assigned = worker.lastAssignment();
        coordinator.abortSession(borrower, "cancelled");
        assertThatThrownBy(() -> coordinator.deleteSession(borrower)).isInstanceOf(JdbcAccountStore.Conflict.class);
        coordinator.completeSession(lender, null);
        assertThatThrownBy(() -> coordinator.deleteSession(lender)).isInstanceOf(JdbcAccountStore.Conflict.class);
        assertThatThrownBy(() -> coordinator.deleteRunGroup("group", null)).isInstanceOf(JdbcAccountStore.Conflict.class);
        assertThat(store.findRunGroupMembers("group")).hasSize(11);
        var ledger = store.workerReservations();
        assertThat(ledger.borrowedSlots()).containsEntry("r", new JdbcWorkerReservationStore.BorrowedSlots(1, true));
        worker.complete(assigned, assigned.attempt(), List.of());
        assertThat(ledger.borrowedSlots()).doesNotContainKey("r");
        assertThat(coordinator.deleteRunGroup("group", null)).isEqualTo(SessionCoordinator.Deletion.DELETED);
        assertThat(store.findRunGroupMembers("group")).isEmpty();
    }

    @Test
    void keepsJournalReplayAvailableWhileBothShardsAreOpen() throws Exception {
        var binding = configureShardPools(1);
        String secret = RegistrationKeyCrypto.generateSecret().secretKey();
        String lender = shard("endpoints", "group", "pool", "launcher", secret);
        String borrower = shard("camel", "group", "pool", "launcher", secret);
        reserveShardWorker(lender);
        var primary = new Worker("primary");
        var registration = new WorkerRegisterPayload("runner", "host", "1", "pool", null, Map.of(), null, false,
                null, "r", lender, "credential", RegistrationKeyCrypto.generateSecret().sha256Hex());
        coordinator.registerBoundWorker("primary", binding, registration, primary.received::add, () -> {});
        submit(borrower, "work", List.of(), List.of(), false, unit("camel"));
        var assignment = primary.lastAssignment();
        primary.complete(assignment, assignment.attempt(), List.of());
        fixtureClock.addAndGet(60_001);
        String delivery = "0000000000000000001-00000000-0000-0000-0000-000000000001";
        primary.send(WorkerWsMessage.TEST_EVENTS, passedBatch(assignment, delivery, "journaled"));
        assertThat(store.hasDelivery(delivery)).isTrue();
        coordinator.completeSession(lender, null);
        assertThat(store.workerReservations().requestRelease("r", fixtureClock.get())).isTrue();
    }

    @Test
    void recoversBorrowedJournalOnItsOriginalSlotAfterLenderCloses() throws Exception {
        verifyBorrowedJournalRecovery(PartitionState.LOST);
    }

    @Test
    void recoversCompletedBorrowAfterLenderClosesUntilBorrowerFinishes() throws Exception {
        verifyBorrowedJournalRecovery(PartitionState.COMPLETED);
    }

    @Test
    void recoversFailedBorrowWhenLenderClosesAfterCompletion() throws Exception {
        verifyBorrowedJournalRecovery(PartitionState.FAILED);
    }

    private void verifyBorrowedJournalRecovery(PartitionState state) throws Exception {
        var binding = configureShardPools(2);
        String secret = RegistrationKeyCrypto.generateSecret().secretKey();
        String lender = shard("endpoints", "group", "pool", "launcher", secret);
        String borrower = shard("camel", "group", "pool", "launcher", secret);
        long now = fixtureClock.get();
        var ledger = store.workerReservations();
        reserveShardWorker(lender);

        var continuity = RegistrationKeyCrypto.generateSecret();
        var primary = new WorkerRegisterPayload("runner", "host", "1", "pool", null, Map.of(), null, false,
                null, "r", lender, "credential", continuity.sha256Hex());
        var overflow = new WorkerRegisterPayload("runner", "host", "1", "pool", null, Map.of(), null, true,
                null, "r", lender, "credential", continuity.sha256Hex());
        var original = new Worker("primary");
        coordinator.registerBoundWorker("primary", binding, primary, original.received::add, () -> {});
        var otherSlot = new Worker("overflow");
        coordinator.registerBoundWorker("overflow", binding, overflow, otherSlot.received::add, () -> {});
        coordinator.handleWorkerDisconnect("overflow");
        submit(borrower, "work", List.of(), List.of(), false, unit("camel"));
        var assignment = original.lastAssignment();
        if (state == PartitionState.FAILED) {
            original.send(WorkerWsMessage.PARTITION_COMPLETED, DistributionJson.convert(new PartitionCompletedPayload(
                    assignment.partitionId(), borrower, assignment.attempt(), false, "test failure", List.of()), Map.class));
            fixtureClock.addAndGet(10_000);
        }
        coordinator.completeSession(lender, null);
        assertThatThrownBy(() -> coordinator.deleteSession(lender)).isInstanceOf(JdbcAccountStore.Conflict.class);
        if (state == PartitionState.COMPLETED) {
            original.complete(assignment, assignment.attempt(), List.of());
        }
        coordinator.handleWorkerDisconnect("primary");
        assertThat(store.listPartitions(borrower)).anyMatch(p -> p.partitionId().equals(assignment.partitionId())
                && p.attempt() == assignment.attempt() && p.state() == state);
        assertThat(ledger.requestRelease("r", fixtureClock.get())).isFalse();
        assertThatThrownBy(() -> coordinator.deleteSession(lender)).as("borrowed journal recovery")
                .isInstanceOf(JdbcAccountStore.Conflict.class);

        var resume = new WorkerReconnectPayload("runner", lender, "r", continuity.secretKey());
        var rejected = new Worker("rejected");
        coordinator.registerBoundWorker("rejected", binding, primary, rejected.received::add, () -> rejected.closed = true);
        assertRejected(rejected, "INVALID_REGISTRATION_KEY");
        var parked = new Worker("parked");
        coordinator.reconnectBoundWorker("parked", binding, overflow, resume, parked.received::add, () -> {});
        assertThat(parked.received).extracting(WorkerWsMessage::type).containsExactly(WorkerWsMessage.WORKER_REGISTERED);
        var resumed = new Worker("resumed");
        coordinator.reconnectBoundWorker("resumed", binding, primary, resume, resumed.received::add, () -> {});
        assertThat(resumed.received).extracting(WorkerWsMessage::type).containsExactly(WorkerWsMessage.WORKER_REGISTERED);
        String delivery = "0000000000000000001-00000000-0000-0000-0000-000000000001";
        parked.send(WorkerWsMessage.TEST_EVENTS, passedBatch(assignment, delivery, "wrong slot"));
        assertThat(store.hasDelivery(delivery)).isFalse();
        assertThat(parked.messagesOfType(WorkerWsMessage.RESULT_ACK)).isEmpty();
        assertThat(parked.assignments()).isEmpty();
        resumed.send(WorkerWsMessage.TEST_EVENTS, passedBatch(assignment, delivery, "journaled"));
        assertThat(store.hasDelivery(delivery)).isTrue();
        assertThat(store.listTestExecutions(borrower)).extracting(TestExecutionRecord::testName).containsExactly("journaled");
        assertThat(store.listTestExecutions(lender)).isEmpty();
        assertThat(resumed.messagesOfType(WorkerWsMessage.RESULT_ACK)).hasSize(1);
        assertThat(resumed.assignments()).isEmpty();

        if (state == PartitionState.COMPLETED) {
            coordinator.completeSession(borrower, null);
        } else {
            fixtureClock.set(now + 60_001);
        }
        String expired = "0000000000000000002-00000000-0000-0000-0000-000000000002";
        resumed.send(WorkerWsMessage.TEST_EVENTS, passedBatch(assignment, expired, "expired"));
        assertThat(store.hasDelivery(expired)).isFalse();
        coordinator.handleWorkerDisconnect("resumed");
        coordinator.reconnectBoundWorker("rejected", binding, primary, resume, rejected.received::add, () -> {});
        assertThat(rejected.messagesOfType(WorkerWsMessage.WORKER_REJECTED)).hasSize(2);
        assertThat(ledger.requestRelease("r", fixtureClock.get())).isTrue();
        assertThat(coordinator.deleteSession(lender)).isEqualTo(SessionCoordinator.Deletion.DELETED);
    }

    @Test
    void managedSlotsRunDistinctModulesAndReconnectAndDrainIndependently() {
        String session = newSession(1);
        var binding = reserveTwoSlotWorker(session);
        var continuity = RegistrationKeyCrypto.generateSecret();
        var primary = new Worker("primary");
        var overflow = new Worker("overflow");
        var reg = new WorkerRegisterPayload("runner", "host", "1", "pool", null, Map.of(), null, true,
                null, "r", session, "credential", continuity.sha256Hex());
        coordinator.registerBoundWorker("overflow", binding, reg, overflow.received::add, () -> overflow.closed = true);
        coordinator.registerBoundWorker("primary", binding,
                new WorkerRegisterPayload("runner", "host", "1", "pool", null, Map.of(), null, false,
                        null, "r", session, "credential", continuity.sha256Hex()),
                primary.received::add, () -> primary.closed = true);
        for (String module : List.of("orders", "payments")) {
            coordinator.submitWork(session, withRunner(TestWork.submission(module, module, List.of(), Map.of(),
                    List.of(unit(module + ".ServiceIT")), 0, 0)));
        }
        var first = primary.lastAssignment();
        var second = overflow.lastAssignment();
        assertThat(first.partitionId()).isNotEqualTo(second.partitionId());
        assertThat(coordinator.listWorkers()).singleElement().satisfies(worker -> {
            assertThat(worker.connectedSlots()).isEqualTo(2);
            assertThat(worker.activePartitionIds()).containsExactlyInAnyOrder(first.partitionId(), second.partitionId());
        });

        var replacement = new Worker("replacement");
        coordinator.reconnectBoundWorker("replacement", binding, reg,
                new WorkerReconnectPayload("runner", session, "r", continuity.secretKey()), replacement.received::add,
                () -> replacement.closed = true);
        assertThat(overflow.closed).isTrue();
        assertThat(primary.closed).isFalse();
        var retry = replacement.lastAssignment();
        assertThat(retry.partitionId()).isEqualTo(second.partitionId());
        assertThat(retry.attempt()).isEqualTo(second.attempt() + 1);

        String delivery = "0000000000000000001-00000000-0000-0000-0000-000000000001";
        var pendingReport = passedBatch(second, delivery, "paymentsRetried");
        primary.send(WorkerWsMessage.TEST_EVENTS, pendingReport);
        assertThat(store.hasDelivery(delivery)).isFalse();
        replacement.send(WorkerWsMessage.TEST_EVENTS, pendingReport);
        assertThat(store.hasDelivery(delivery)).isTrue();

        coordinator.drainWorker("runner");
        assertThat(primary.messagesOfType(WorkerWsMessage.WORKER_DRAIN)).hasSize(1);
        assertThat(replacement.messagesOfType(WorkerWsMessage.WORKER_DRAIN)).hasSize(1);
        primary.complete(first, first.attempt(), List.of());
        replacement.complete(retry, retry.attempt(), List.of());
        assertThat(store.listPartitions(session)).extracting(PartitionRecord::partitionId, PartitionRecord::attempt,
                        PartitionRecord::state).containsExactlyInAnyOrder(
                tuple(first.partitionId(), first.attempt(), PartitionState.COMPLETED),
                tuple(second.partitionId(), second.attempt(), PartitionState.LOST),
                tuple(retry.partitionId(), retry.attempt(), PartitionState.COMPLETED));
        assertThat(coordinator.listWorkers()).singleElement().satisfies(worker ->
                assertThat(worker.state()).isEqualTo(WorkerState.DRAINING));
    }

    @Test
    void retainsTerminationWhileReconnectAndDisconnectWritesArePending() {
        verifyTerminationWithPendingWrites(true);
    }

    @Test
    void reportsTerminationBeforeTheFirstWorkerRowIsWritten() {
        verifyTerminationWithPendingWrites(false);
    }

    private void verifyTerminationWithPendingWrites(boolean reconnect) {
        try (var gated = useGatedStore()) {
            var key = AgentPoolRegistry.issueKey("pool", "", 1);
            gated.insertAgentPool(new AgentPoolRecord("pool", "Hosted", Map.of(), 1, 1, 1), key.stored(),
                    new JdbcWorkerReservationStore.Configuration("github-actions", Map.of(), Map.of(), 1, 600_000));
            var clock = useControlledClock(false);
            long start = clock.get();
            String session = newSession(1);
            var ledger = gated.workerReservations();
            ledger.bindSession(session, "pool", 1, "launcher", "verifier", start + 60_000, start);
            gated.provisioningAudit().open("operation", "pool", session, "launcher", "DEMAND", start);
            assertThat(ledger.reserve("r", session, "operation", "ACCEPTED", Map.of(), start)).isTrue();
            assertThat(ledger.claimDispatch("r", start)).isTrue();
            ledger.observe("r", "queued", new WorkerReservation.Result(WorkerReservation.State.QUEUED, "job", "", Instant.ofEpochMilli(start)));
            assertThat(ledger.authorizeRegistration("r", "pool", "job", "1", SessionService.digest("credential"),
                    start + 60_000, start)).isTrue();
            var continuity = RegistrationKeyCrypto.generateSecret();
            var registration = new WorkerRegisterPayload("worker-r", "host", "1", "pool", null, Map.of(),
                    null, false, null, "r", session, "credential", continuity.sha256Hex());
            var binding = new SessionCoordinator.WorkerBinding("pool", key.stored().metadata().keyId());
            var first = new Worker("first");
            if (!reconnect) gated.block();
            try {
                coordinator.registerBoundWorker("first", binding, registration, first.received::add, () -> {});
                assertThat(first.received).extracting(WorkerWsMessage::type).contains(WorkerWsMessage.WORKER_REGISTERED);
                String connection = "first";
                if (reconnect) {
                    coordinator.handleWorkerDisconnect("first");
                    coordinator.flushWritesForTest();
                    gated.block();
                    clock.incrementAndGet();
                    connection = "second";
                    var second = new Worker(connection);
                    coordinator.reconnectBoundWorker(connection, binding, registration,
                            new WorkerReconnectPayload("worker-r", session, "r", continuity.secretKey()), second.received::add, () -> {});
                    assertThat(second.received).extracting(WorkerWsMessage::type).contains(WorkerWsMessage.WORKER_REGISTERED);
                }
                ledger.observe("r", "finished", new WorkerReservation.Result(WorkerReservation.State.TERMINAL,
                        "job", "", Instant.ofEpochMilli(clock.get())));
                coordinator.handleWorkerDisconnect(connection);
                if (reconnect) {
                    assertThat(gated.listWorkers().getFirst().registeredAt()).isEqualTo(start);
                } else {
                    assertThat(gated.listWorkers()).isEmpty();
                }
                assertThat(coordinator.listWorkers()).singleElement().satisfies(worker -> {
                    assertThat(worker.registeredAt()).isEqualTo(clock.get());
                    assertThat(worker.state()).isEqualTo(WorkerState.OFFLINE);
                    assertThat(worker.reservationTerminated()).isTrue();
                });
            } finally {
                gated.release();
                coordinator.flushWritesForTest();
            }
        }
    }

    @Test
    void shouldListTheLatestWorkerStateBeforeItIsWritten() {
        try (var gated = useGatedStore()) {
            join("first", null, null, JDK);
            coordinator.flushWritesForTest();

            gated.block();
            try {
                coordinator.handleWorkerDisconnect("first");
                join("second", null, null, JDK);

                assertThat(gated.listWorkers()).singleElement()
                        .satisfies(worker -> assertThat(worker.state()).isEqualTo(WorkerState.IDLE));
                assertThat(coordinator.listWorkers())
                        .extracting(WorkerRecord::workerId, WorkerRecord::state)
                        .containsExactly(tuple("first", WorkerState.OFFLINE), tuple("second", WorkerState.IDLE));
            } finally {
                gated.release();
            }
            coordinator.flushWritesForTest();
            assertThat(gated.listWorkers())
                    .extracting(WorkerRecord::workerId, WorkerRecord::state)
                    .containsExactlyInAnyOrder(tuple("first", WorkerState.OFFLINE), tuple("second", WorkerState.IDLE));
        }
    }

    /**
     * Holds {@link #appendTestEvents} after it committed while {@link #blockAppends()} is in effect, and makes two
     * delivery pre-checks meet while {@link #raceDeliveryChecks()} is in effect.
     */
    private static final class GatedEventStore extends JdbcDistributionStore {
        private volatile CountDownLatch appendEntered = new CountDownLatch(0);
        private volatile CountDownLatch appendRelease = new CountDownLatch(0);
        private volatile CyclicBarrier deliveryRace;
        private final AtomicInteger racedDeliveryChecks = new AtomicInteger();

        GatedEventStore() {
            super(newDatabaseUrl(), username(), password());
        }

        void blockAppends() {
            appendEntered = new CountDownLatch(1);
            appendRelease = new CountDownLatch(1);
        }

        boolean awaitAppendCommitted() throws InterruptedException {
            return appendEntered.await(10, TimeUnit.SECONDS);
        }

        void releaseAppends() {
            appendRelease.countDown();
        }

        void raceDeliveryChecks() {
            deliveryRace = new CyclicBarrier(2);
        }

        int racedDeliveryChecks() {
            return racedDeliveryChecks.get();
        }

        @Override
        public List<Long> appendTestEvents(String deliveryId, List<TestEventWrite> events) {
            List<Long> sequences = super.appendTestEvents(deliveryId, events);
            appendEntered.countDown();
            try {
                if (!appendRelease.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Test event append gate was never released");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return sequences;
        }

        @Override
        public boolean hasDelivery(String deliveryId) {
            boolean delivered = super.hasDelivery(deliveryId);
            CyclicBarrier race = deliveryRace;
            if (race != null) {
                try {
                    race.await(2, TimeUnit.SECONDS);
                    racedDeliveryChecks.incrementAndGet();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (BrokenBarrierException | TimeoutException e) {
                    // The other check never arrived while this one was pending; carry on unraced.
                }
            }
            return delivered;
        }
    }

    private GatedEventStore useGatedEventStore() {
        var gated = new GatedEventStore();
        gated.initialize();
        store = gated;
        hub = new CoordinatorEventStreamHub(store);
        useControlledClock(false);
        return gated;
    }

    private static Map<String, Object> passedBatch(PartitionAssignPayload assignment, String deliveryId,
                                                   String... testNames) {
        var events = java.util.Arrays.stream(testNames).map(name -> new WorkerTestEventPayload(
                assignment.partitionId(), assignment.sessionId(), assignment.attempt(), "key", "pkg.Test", name,
                TestOutcomeStatus.PASSED, 5L, null, null, List.of())).toList();
        return Map.of("events", events, WorkerWsMessage.DELIVERY_ID, deliveryId);
    }

    @Test
    void shouldCountResultsCommittedBeforeCompletion() throws Exception {
        try (var gated = useGatedEventStore()) {
            String session = newSession(1);
            submit(session, "work", List.of(), List.of(), false, unit("pkg.Test"));
            Worker worker = register("connection", "worker-a", Map.of());
            var batch = passedBatch(worker.lastAssignment(),
                    "0000000000000000001-00000000-0000-0000-0000-000000000001", "one", "two");

            gated.blockAppends();
            try {
                var sending = CompletableFuture.runAsync(() -> worker.send(WorkerWsMessage.TEST_EVENTS, batch));
                assertThat(gated.awaitAppendCommitted()).as("the batch committed").isTrue();
                var completing = CompletableFuture.supplyAsync(() ->
                        coordinator.completeSession(session, new CompleteSessionRequest(0, 0, 0, 0L)));
                Thread.sleep(200);
                gated.releaseAppends();

                sending.get(10, TimeUnit.SECONDS);
                var finished = completing.get(10, TimeUnit.SECONDS);
                assertThat(finished.passedTests()).isEqualTo(2);
                assertThat(finished.totalTests()).isEqualTo(2);
            } finally {
                gated.releaseAppends();
            }
        }
    }

    @Test
    void shouldAckADuplicateDeliveryRacingOnTwoConnections() throws Exception {
        try (var gated = useGatedEventStore()) {
            String session = newSession(1);
            submit(session, "work", List.of(), List.of(), false, unit("pkg.Test"));
            Worker first = register("first-connection", "worker-a", Map.of());
            Worker second = register("second-connection", "worker-a", Map.of());
            var batch = passedBatch(first.lastAssignment(),
                    "0000000000000000001-00000000-0000-0000-0000-000000000002", "one", "two");

            gated.raceDeliveryChecks();
            var start = new CountDownLatch(1);
            var deliveries = java.util.stream.Stream.of(first, second).map(worker -> CompletableFuture.runAsync(() -> {
                try {
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Never started");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                worker.send(WorkerWsMessage.TEST_EVENTS, batch);
            })).toList();
            start.countDown();
            for (var delivery : deliveries) {
                delivery.get(10, TimeUnit.SECONDS);
            }

            assertThat(gated.racedDeliveryChecks()).as("both deliveries passed the pre-check together").isEqualTo(2);
            assertThat(first.messagesOfType(WorkerWsMessage.RESULT_ACK)).hasSize(1);
            assertThat(second.messagesOfType(WorkerWsMessage.RESULT_ACK)).hasSize(1);
            assertThat(gated.listTestExecutions(session)).extracting(TestExecutionRecord::testName)
                    .containsExactlyInAnyOrder("one", "two");
            var summary = coordinator.getSessionDetail(session).orElseThrow().session();
            assertThat(summary.passedTests()).isEqualTo(2);
        }
    }

    @Test
    void shouldHandleOtherWorkersWhileATestBatchIsBeingWritten() throws Exception {
        try (var gated = useGatedEventStore()) {
            String session = newSession(1);
            submit(session, "work", List.of(), List.of(), false, unit("pkg.Test"));
            Worker writing = register("writing", "worker-a", Map.of());
            Worker other = register("other", "worker-b", Map.of());
            var batch = passedBatch(writing.lastAssignment(),
                    "0000000000000000001-00000000-0000-0000-0000-000000000003", "one");

            gated.blockAppends();
            try {
                var sending = CompletableFuture.runAsync(() -> writing.send(WorkerWsMessage.TEST_EVENTS, batch));
                assertThat(gated.awaitAppendCommitted()).as("the batch committed").isTrue();

                CompletableFuture.runAsync(() -> other.heartbeat(null)).get(1, TimeUnit.SECONDS);

                gated.releaseAppends();
                sending.get(10, TimeUnit.SECONDS);
                assertThat(writing.messagesOfType(WorkerWsMessage.RESULT_ACK)).hasSize(1);
            } finally {
                gated.releaseAppends();
            }
        }
    }

    @Test
    void reportsDemandOfAnIndependentPool() {
        useControlledClock(false);
        var pool = scalingPool("A", 1, 1, 20);
        String id = pool.pool().poolId();
        joinPool("worker", pool, Map.of());
        String session = newSession(1);
        for (String work : List.of("one", "two", "three")) {
            demand(session, work, Map.of());
        }

        assertThat(poolDemand(pool)).isEqualTo(new PoolDemand(id, 2, 1, 1, 1, 1, 3, 1, 20));
    }

    @Test
    void drainingWorkerIsNotCountedAsBusy() {
        useControlledClock(false);
        var pool = scalingPool("A", 1, 0, 20);
        joinPool("worker", pool, Map.of());
        demand(newSession(1), "running", Map.of());
        coordinator.drainWorker("worker");

        assertThat(poolDemand(pool)).isEqualTo(new PoolDemand(pool.pool().poolId(), 0, 1, 0, 0, 1, 0, 0, 20));
    }

    @Test
    void reconnectedWorkerCountsOnce() {
        useControlledClock(false);
        var pool = scalingPool("A", 1, 0, 20);
        joinPool("worker", pool, Map.of());
        String session = newSession(1);
        demand(session, "running", Map.of());
        connect("reconnected", "worker", pool, false);
        demand(session, "waiting", Map.of());

        assertThat(poolDemand(pool)).isEqualTo(new PoolDemand(pool.pool().poolId(), 1, 1, 1, 1, 1, 2, 0, 20));
    }

    @Test
    void secondSlotCountsAsSpareOnlyWhileItMayTakeWork() {
        useControlledClock(false);
        var pool = scalingPool("A", 2, 0, 20);
        joinPool("worker", pool, Map.of());
        connect("overflow", "worker", pool, true);
        String session = newSession(1);
        submit(session, "running", List.of(), List.of(), false, isolatedUnit("running"));
        submit(session, "isolated", List.of(), List.of(), false, isolatedUnit("isolated"));
        assertThat(poolDemand(pool)).as("isolated work needs another worker, not the free slot")
                .isEqualTo(new PoolDemand(pool.pool().poolId(), 1, 1, 1, 1, 2, 2, 0, 20));

        String other = newSession(1);
        coordinator.abortSession(session, "stop");
        assertThat(poolDemand(pool).busyWorkers()).as("a worker still stopping its partition is busy").isEqualTo(1);
        demand(other, "waiting", Map.of());
        assertThat(poolDemand(pool).wantedWorkers()).as("the second slot takes no work until the first has stopped").isEqualTo(2);
    }

    @Test
    void slotsOfAWorkerWithARevokedKeyAreNotSpare() {
        useControlledClock(false);
        var pool = scalingPool("A", 2, 0, 20);
        joinPool("worker", pool, Map.of());
        connect("overflow", "worker", pool, true);
        String session = newSession(1);
        demand(session, "running", Map.of());
        coordinator.revokeRegistrationKey(pool.pool().poolId(), pool.generatedKey().metadata().keyId());
        demand(session, "waiting", Map.of());

        assertThat(poolDemand(pool)).isEqualTo(new PoolDemand(pool.pool().poolId(), 1, 1, 1, 1, 2, 2, 0, 20));
    }

    @Test
    void secondSlotIsNotSpareWhenThePoolAllowsOne() {
        useControlledClock(false);
        var pool = scalingPool("A", 1, 0, 20);
        joinPool("worker", pool, Map.of());
        connect("overflow", "worker", pool, true);
        String session = newSession(1);
        demand(session, "running", Map.of());
        demand(session, "waiting", Map.of());

        assertThat(poolDemand(pool)).isEqualTo(new PoolDemand(pool.pool().poolId(), 1, 1, 1, 1, 1, 2, 0, 20));
    }

    @Test
    void headroomBatchesAskForWorkersInsteadOfHeldBackSecondSlots() {
        var pool = headroomPool(2, HEADROOM_UNITS, true);
        String id = pool.pool().poolId();
        coordinator.updateAgentPool(id, "Headroom", Map.of(), 2, true, 2, limits -> new WorkerLimits(0, 20));
        Worker first = joinPool("w1", pool, Map.of());
        connect("w1-overflow", "w1", pool, true);
        joinPool("w2", pool, Map.of());
        connect("w2-overflow", "w2", pool, true);
        String session = coordinator.createSession(new CreateSessionRequest("loan", "main", "abc", List.of(), 0, 1)).sessionId();
        coordinator.submitWork(session, withRunner(TestWork.submission("phase", "phase", List.of(), Map.of(), headroomUnits(HEADROOM_UNITS), 0, 0)));

        // 2 busy + ceil(2 waiting / 2 slots): neither second slot may take a headroom batch yet.
        assertThat(poolDemand(pool)).isEqualTo(new PoolDemand(id, 2, 2, 2, 2, 2, 3, 0, 20));

        Worker third = joinPool("w3", pool, Map.of());
        connect("w3-overflow", "w3", pool, true);
        assertThat(third.assignments()).hasSize(1);
        // 3 busy + ceil(1 / 2): the batch left over is held back from the third worker's second slot too.
        assertThat(poolDemand(pool)).isEqualTo(new PoolDemand(id, 1, 3, 3, 3, 2, 4, 0, 20));

        first.complete(first.lastAssignment(), 1, List.of());
        assertThat(poolDemand(pool)).as("the first worker took the last batch")
                .isEqualTo(new PoolDemand(id, 0, 3, 3, 3, 2, 3, 0, 20));
    }

    @Test
    void heldBackHeadroomBatchesStayWaitingAfterARestart() {
        var pool = headroomPool(2, HEADROOM_UNITS, true);
        String id = pool.pool().poolId();
        coordinator.updateAgentPool(id, "Headroom", Map.of(), 2, true, 2, limits -> new WorkerLimits(0, 20));
        joinPool("w1", pool, Map.of());
        joinPool("w2", pool, Map.of());
        String session = coordinator.createSession(new CreateSessionRequest("loan", "main", "abc", List.of(), 0, 1)).sessionId();
        coordinator.submitWork(session, withRunner(TestWork.submission("phase", "phase", List.of(), Map.of(), headroomUnits(HEADROOM_UNITS), 0, 0)));
        restart();

        // No worker is back yet: all four batches wait, two per worker.
        assertThat(poolDemand(pool)).isEqualTo(new PoolDemand(id, 4, 0, 0, 0, 2, 2, 0, 20));

        joinPool("w1", pool, Map.of());
        joinPool("w2", pool, Map.of());
        connect("w1-overflow", "w1", pool, true);
        connect("w2-overflow", "w2", pool, true);

        // The extra batches stay held back from the free second slots: 2 busy + ceil(2 waiting / 2 slots).
        assertThat(poolDemand(pool)).isEqualTo(new PoolDemand(id, 2, 2, 2, 2, 2, 3, 0, 20));
    }

    @Test
    void workHeldBackFromAnIdleWorkerCountsForTheFirstPoolThatCanGrow() {
        var first = headroomPool(0, 6, true);
        coordinator.updateAgentPool(first.pool().poolId(), "Headroom", Map.of(), 0, false, null,
                limits -> new WorkerLimits(0, 20));
        var second = scalingPool("B", 1, 0, 20);
        String other = coordinator.createSession(new CreateSessionRequest("other", "main", "abc", List.of(), 0, 1)).sessionId();
        joinPool("busy", second, Map.of());
        coordinator.submitWork(other, withRunner(TestWork.submission("other", "other", List.of(), Map.of(), List.of(unit("pkg.OtherIT")), 0, 0)));
        List<Worker> idle = IntStream.range(0, 3).mapToObj(i -> joinPool("idle-" + i, second, Map.of())).toList();

        // The sibling shard keeps one idle worker reserved, so the phase starts on two and lends one more batch.
        var request = new CreateSessionRequest("loan", "main", "abc", List.of(), 0, 1, List.of(), null, "shards");
        String loaning = coordinator.createSession(request).sessionId();
        coordinator.createSession(request);
        coordinator.submitWork(loaning, withRunner(TestWork.submission("phase", "phase", List.of(), Map.of(), headroomUnits(6), 0, 0)));
        assertThat(idle).filteredOn(worker -> worker.assignments().isEmpty()).hasSize(1);

        assertThat(poolDemand(first)).isEqualTo(new PoolDemand(first.pool().poolId(), 1, 0, 0, 0, 1, 1, 0, 20));
        assertThat(poolDemand(second)).isEqualTo(new PoolDemand(second.pool().poolId(), 0, 3, 4, 3, 1, 3, 0, 20));
    }

    @Test
    void secondSlotStillStoppingACancelledPartitionIsNotSpare() {
        useControlledClock(false);
        var pool = scalingPool("A", 2, 0, 20);
        joinPool("worker", pool, Map.of());
        connect("overflow", "worker", pool, true);
        String staying = newSession(1);
        demand(staying, "first", Map.of());
        String stopped = newSession(1);
        demand(stopped, "second", Map.of());
        coordinator.abortSession(stopped, "stop");
        demand(staying, "waiting", Map.of());

        // 1 busy + ceil(1 waiting / 2 slots): the second slot takes nothing until its partition has stopped.
        assertThat(poolDemand(pool)).isEqualTo(new PoolDemand(pool.pool().poolId(), 1, 1, 1, 1, 2, 2, 0, 20));
    }

    @Test
    void abortedBuildLeavesNoWaitingWork() {
        useControlledClock(false);
        var pool = scalingPool("A", 1, 1, 20);
        String session = newSession(1);
        for (String work : List.of("one", "two", "three")) {
            demand(session, work, Map.of());
        }
        assertThat(poolDemand(pool).wantedWorkers()).isEqualTo(3);

        coordinator.abortSession(session, "stop");

        assertThat(poolDemand(pool)).isEqualTo(new PoolDemand(pool.pool().poolId(), 0, 0, 0, 0, 1, 1, 1, 20));
    }

    @Test
    void lostWorkerAndRestartTurnRunningWorkIntoWaitingWork() {
        useControlledClock(false);
        var pool = scalingPool("A", 1, 0, 20);
        var requeued = new PoolDemand(pool.pool().poolId(), 1, 0, 0, 0, 1, 1, 0, 20);
        joinPool("worker", pool, Map.of());
        String lost = newSession(1);
        demand(lost, "lost", Map.of());
        assertThat(poolDemand(pool).runningPartitions()).isEqualTo(1);
        coordinator.handleWorkerDisconnect("worker");
        assertThat(poolDemand(pool)).isEqualTo(requeued);
        coordinator.abortSession(lost, "done");

        joinPool("worker", pool, Map.of());
        demand(newSession(1), "interrupted", Map.of());
        assertThat(poolDemand(pool).runningPartitions()).isEqualTo(1);
        restart();
        assertThat(poolDemand(pool)).isEqualTo(requeued);
    }

    @Test
    void remembersTheJavaVersionAfterThePoolScalesToZero() {
        useControlledClock(false);
        var a = scalingPool("A", 1, 0, 20);
        var b = scalingPool("B", 1, 0, 20);
        demand(newSession(1), "work", JDK);
        assertThat(poolDemand(a).waitingPartitions()).as("a pool without worker history is assumed to match").isEqualTo(1);

        joinPool("old-java", a, Map.of("jdk", "17"));
        coordinator.handleWorkerDisconnect("old-java");
        assertThat(poolDemand(a).waitingPartitions()).isZero();
        assertThat(poolDemand(b).waitingPartitions()).isEqualTo(1);

        restart();
        assertThat(poolDemand(a).waitingPartitions()).isZero();
        assertThat(poolDemand(b).waitingPartitions()).isEqualTo(1);
    }

    @Test
    void savingAnEmptyPoolForgetsItsLastWorker() {
        var pool = scalingPool("A", 1, 0, 20);
        joinPool("old-java", pool, Map.of("jdk", "17"));
        coordinator.handleWorkerDisconnect("old-java");
        demand(newSession(1), "work", JDK);
        assertThat(poolDemand(pool).wantedWorkers()).as("the last worker could not run the work").isZero();

        fixtureClock.incrementAndGet();
        save(pool);
        assertThat(poolDemand(pool).wantedWorkers()).isEqualTo(1);
        restartOnFixtureClock();
        assertThat(poolDemand(pool).wantedWorkers()).as("a restart does not bring the old worker back").isEqualTo(1);

        fixtureClock.incrementAndGet();
        joinPool("still-old", pool, Map.of("jdk", "17"));
        coordinator.handleWorkerDisconnect("still-old");
        assertThat(poolDemand(pool).wantedWorkers()).as("a worker that joined after the save counts").isZero();
        restartOnFixtureClock();
        assertThat(poolDemand(pool).wantedWorkers()).isZero();
    }

    @Test
    void savingAPoolKeepsWhatItsNewestConnectedWorkerReported() {
        var pool = scalingPool("A", 1, 0, 20);
        joinPool("new-java", pool, Map.of("jdk", "21"));
        fixtureClock.incrementAndGet();
        joinPool("old-java", pool, Map.of("jdk", "17"));
        coordinator.handleWorkerDisconnect("new-java");
        demand(newSession(1), "work", JDK);

        save(pool);
        assertThat(poolDemand(pool).waitingPartitions()).as("the connected worker cannot run the work").isZero();

        fixtureClock.incrementAndGet();
        joinPool("newer-java", pool, Map.of("jdk", "21"));
        coordinator.handleWorkerDisconnect("newer-java");
        save(pool);
        assertThat(poolDemand(pool).waitingPartitions()).as("only the older worker is still connected").isZero();
    }

    @Test
    void savingAPoolForgetsAConnectedWorkerThatNoLongerMeetsItsCapabilities() {
        var pool = coordinator.createAgentPool("A", Map.of("jdk", "17"), 0, 1, new WorkerLimits(0, 20), true, "");
        joinPool("old-java", pool, Map.of("jdk", "17"));
        demand(newSession(1), "work", JDK);
        assertThat(poolDemand(pool).wantedWorkers()).isZero();

        fixtureClock.incrementAndGet();
        coordinator.updateAgentPool(pool.pool().poolId(), "A", JDK);
        assertThat(poolDemand(pool).wantedWorkers()).as("no new worker can run Java 17").isEqualTo(1);

        coordinator.handleWorkerDisconnect("old-java");
        assertThat(poolDemand(pool).wantedWorkers()).as("the old worker has left").isEqualTo(1);
        restartOnFixtureClock();
        assertThat(poolDemand(pool).wantedWorkers()).isEqualTo(1);
    }

    @Test
    void forgetsAnOldWorkerThatReconnectedLastWhenItDisconnects() {
        assertNewerWorkerIsRememberedAfter(old -> coordinator.handleWorkerDisconnect("old-java"));
    }

    @Test
    void forgetsAnOldWorkerThatReconnectedLastWhenItStartsDraining() {
        assertNewerWorkerIsRememberedAfter(old -> old.send(WorkerWsMessage.WORKER_DRAINING, Map.of()));
    }

    @Test
    void forgetsAnOldWorkerThatReconnectedLastWhenAnOperatorDrainsIt() {
        assertNewerWorkerIsRememberedAfter(old -> coordinator.drainWorker("old-java"));
    }

    private void assertNewerWorkerIsRememberedAfter(Consumer<Worker> departure) {
        var pool = scalingPool("A", 1, 0, 20);
        joinPool("new-java", pool, JDK);
        fixtureClock.incrementAndGet();
        Worker old = joinPool("old-java", pool, Map.of("jdk", "17"));
        String session = newSession(1);
        demand(session, "running", JDK);
        demand(session, "waiting", JDK);

        fixtureClock.incrementAndGet();
        departure.accept(old);
        assertThat(poolDemand(pool).wantedWorkers()).as("one busy, one more for the waiting work").isEqualTo(2);

        coordinator.handleWorkerDisconnect("old-java");
        coordinator.handleWorkerDisconnect("new-java");
        assertThat(poolDemand(pool).wantedWorkers()).as("the last worker to stay ran the right version").isEqualTo(2);
    }

    @Test
    void workersOfADeletedPoolLeaveWithoutError() {
        var pool = scalingPool("A", 1, 0, 20);
        joinPool("first", pool, JDK);
        joinPool("second", pool, JDK);

        coordinator.deleteAgentPool(pool.pool().poolId());
        coordinator.handleWorkerDisconnect("first");
        coordinator.handleWorkerDisconnect("second");

        assertThat(coordinator.poolDemand(pool.pool().poolId())).isEmpty();
    }

    private void save(SessionCoordinator.CreatedAgentPool pool) {
        coordinator.updateAgentPool(pool.pool().poolId(), pool.pool().displayName(), Map.of());
    }

    @Test
    void leavesOutBuildsThatSelectedAnOnDemandPool() throws Exception {
        configureShardPools(1);
        var pool = scalingPool("Independent", 1, 0, 20);
        String session = shard("build", "group", "pool", "launcher", RegistrationKeyCrypto.generateSecret().secretKey());
        demand(session, "work", Map.of());
        assertThat(partition(session).state()).isEqualTo(PartitionState.PENDING);

        assertThat(poolDemand(pool).waitingPartitions()).isZero();
        assertThat(poolDemand(pool).wantedWorkers()).isZero();
    }

    @Test
    void refusesDemandWithoutLimitsOrForOnDemandPools() throws Exception {
        configureShardPools(1);
        var unlimited = coordinator.createAgentPool("Unlimited", Map.of(), true, "");

        assertThatThrownBy(() -> coordinator.poolDemand("pool")).isInstanceOf(JdbcAccountStore.Conflict.class)
                .hasMessage("On-demand pools start their own workers and have no demand to read");
        assertThatThrownBy(() -> poolDemand(unlimited)).isInstanceOf(JdbcAccountStore.Conflict.class)
                .hasMessage("Set minimum and maximum workers on this pool first");
        assertThat(coordinator.poolDemand("unknown")).isEmpty();
    }

    private SessionCoordinator.CreatedAgentPool scalingPool(String name, int slots, int min, int max) {
        return coordinator.createAgentPool(name, Map.of(), 0, slots, new WorkerLimits(min, max), true, "");
    }

    private Worker joinPool(String name, SessionCoordinator.CreatedAgentPool pool, Map<String, String> caps) {
        return join(name, pool.pool().poolId(), pool.generatedKey().secretKey(), caps);
    }

    /** Opens another connection for a worker, either for its second slot or as a reconnect of the first. */
    private void connect(String connectionId, String workerId, SessionCoordinator.CreatedAgentPool pool, boolean overflow) {
        var connection = new Worker(connectionId);
        coordinator.registerWorker(connectionId, new WorkerRegisterPayload(workerId, "host", "5.0", pool.pool().poolId(),
                pool.generatedKey().secretKey(), Map.of(), null, overflow), connection.received::add);
    }

    private PoolDemand poolDemand(SessionCoordinator.CreatedAgentPool pool) {
        return coordinator.poolDemand(pool.pool().poolId()).orElseThrow();
    }

    /** Replaces the coordinator by a new one that restores its state from the same store. */
    private void restart() {
        coordinator.flushWritesForTest();
        useControlledClock(false);
        coordinator.restorePendingWork();
    }

    /** Like {@link #restart()}, but time goes on instead of starting again. */
    private void restartOnFixtureClock() {
        coordinator.flushWritesForTest();
        coordinator = newCoordinator(DistributionCoordinatorConfig.builder().clock(fixtureClock::get)
                .leaseTimeoutMs(LEASE_MS).build(), store, hub);
        coordinator.restorePendingWork();
    }

    private static WorkUnitSpec isolatedUnit(String key) {
        return new WorkUnitSpec(key, key, null, null, Map.of(), 100L, List.of(), true);
    }

    private String newSession(int maxRetries) {
        return coordinator.createSession(new CreateSessionRequest("citrus", "main", "abc", List.of(), 1, maxRetries)).sessionId();
    }

    /** What the build sends when it repeats failed tests: new work for the failed tests only. */
    private void submitRerun(String sessionId, String submissionId, int rerun, WorkUnitSpec... units) {
        coordinator.submitWork(sessionId, withRunner(new SubmitWorkRequest(submissionId, "module", List.of(), Map.of(),
                List.of(units), 0, 0, List.of(), List.of(), false, PartitionPolicy.LPT, "target", null, rerun, null)));
    }

    private static WorkerTestEventPayload methodResult(PartitionAssignPayload assignment, String unit, String method,
                                                       TestOutcomeStatus status) {
        return new WorkerTestEventPayload(assignment.partitionId(), assignment.sessionId(), assignment.attempt(), unit,
                "pkg.Test", method, status, 5L, status == TestOutcomeStatus.FAILED ? "boom" : null, null, List.of(),
                "[engine:junit-jupiter]/[class:pkg.Test]/[method:" + method + "()]");
    }

    private static void send(Worker worker, WorkerTestEventPayload event) {
        worker.send(WorkerWsMessage.TEST_EVENT, DistributionJson.convert(event, Map.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rerunOnAWorkerRecoversTheFailedTest(boolean restart) {
        String session = newSession(1);
        submit(session, "first", List.of(), List.of(), false, unit("pkg.Test"));
        Worker worker = register("connection", "worker-a", Map.of());
        var first = worker.lastAssignment();
        send(worker, methodResult(first, "pkg.Test", "stable", TestOutcomeStatus.PASSED));
        send(worker, methodResult(first, "pkg.Test", "flaky", TestOutcomeStatus.FAILED));
        worker.complete(first, first.attempt(), List.of());

        submitRerun(session, "second", 1, unit("pkg.Test#flaky()"));
        if (restart) {
            coordinator = newCoordinator(DistributionCoordinatorConfig.builder().build(), store, new CoordinatorEventStreamHub(store));
            coordinator.restorePendingWork();
            worker = register("connection-2", "worker-a", Map.of());
        }
        var second = worker.lastAssignment();
        assertThat(second.partitionId()).isNotEqualTo(first.partitionId());
        send(worker, methodResult(second, "pkg.Test#flaky()", "flaky", TestOutcomeStatus.PASSED));
        worker.complete(second, second.attempt(), List.of());

        var running = coordinator.getSessionDetail(session).orElseThrow().session();
        assertThat(running.totalTests()).as("a rerun adds no tests").isEqualTo(2);
        var finished = coordinator.completeSession(session, new CompleteSessionRequest(0, 0, 0, 0L));
        assertThat(finished.status()).isEqualTo(SessionStatus.PASSED);
        assertThat(finished.passedTests()).isEqualTo(2);
        assertThat(finished.failedTests()).isZero();
        assertThat(store.listTestExecutions(session)).filteredOn(TestExecutionRecord::flaky).singleElement()
                .satisfies(result -> {
                    assertThat(result.testName()).isEqualTo("flaky");
                    assertThat(result.workUnitKey()).isEqualTo("pkg.Test");
                    assertThat(result.rerun()).isEqualTo(1);
                    assertThat(result.partitionId()).isEqualTo(second.partitionId());
                    assertThat(result.attempt()).as("attempt of its partition").isEqualTo(second.attempt());
                });
    }

    private static Map<String, Object> unreadableBatch(PartitionAssignPayload assignment, String delivery) {
        return Map.of(WorkerWsMessage.DELIVERY_ID, delivery, "events", List.of(
                DistributionJson.convert(methodResult(assignment, "pkg.Test", "readable", TestOutcomeStatus.PASSED), Map.class),
                Map.of("partitionId", assignment.partitionId(), "sessionId", assignment.sessionId(),
                        "attempt", assignment.attempt(), "status", "FUTURE_STATUS")));
    }

    @Test
    void unreadableEventReplayedAfterAReconnectIsAcknowledgedAndLeavesTheNextAttemptAlone() {
        String session = newSession(1);
        submit(session, "work", List.of(), List.of(), false, unit("pkg.Test"));
        var first = register("before", "worker-a", WORKSPACE_CAPS).lastAssignment();
        coordinator.handleWorkerDisconnect("before");
        assertThat(store.listPartitions(session)).filteredOn(p -> p.attempt() == first.attempt())
                .extracting(PartitionRecord::state).containsExactly(PartitionState.LOST);
        Worker worker = register("after", "worker-a", WORKSPACE_CAPS);
        var second = worker.lastAssignment();
        assertThat(second.attempt()).isEqualTo(first.attempt() + 1);

        worker.send(WorkerWsMessage.TEST_EVENTS, unreadableBatch(first, "0000000000000000001-00000000-0000-0000-0000-000000000001"));
        worker.complete(second, second.attempt(), List.of());

        assertThat(worker.messagesOfType(WorkerWsMessage.RESULT_ACK)).hasSize(1);
        assertThat(store.listTestExecutions(session)).extracting(TestExecutionRecord::testName).containsExactly("readable");
        assertThat(partition(session).state()).isEqualTo(PartitionState.COMPLETED);
    }

    @Test
    void unreadableEventFailsThePartitionEvenWhenItsNeighboursAreNotStoredYet() {
        var failCommits = new java.util.concurrent.atomic.AtomicBoolean(true);
        var failing = new JdbcDistributionStore(newDatabaseUrl(), username(), password()) {
            @Override
            public List<Long> appendTestEvents(String deliveryId, List<TestEventWrite> events) {
                if (failCommits.get()) {
                    throw new IllegalStateException("database unavailable");
                }
                return super.appendTestEvents(deliveryId, events);
            }
        };
        failing.initialize();
        store = failing;
        hub = new CoordinatorEventStreamHub(store);
        useControlledClock(false);
        String session = newSession(1);
        submit(session, "work", List.of(), List.of(), false, unit("pkg.Test"));
        Worker worker = register("connection", "worker-a", Map.of());
        var assignment = worker.lastAssignment();
        var batch = unreadableBatch(assignment, "0000000000000000001-00000000-0000-0000-0000-000000000001");
        assertThatThrownBy(() -> worker.send(WorkerWsMessage.TEST_EVENTS, batch)).hasMessage("database unavailable");
        assertThat(worker.messagesOfType(WorkerWsMessage.RESULT_ACK)).isEmpty();

        worker.complete(assignment, assignment.attempt(), List.of());
        failCommits.set(false);
        worker.send(WorkerWsMessage.TEST_EVENTS, batch);

        assertThat(partition(session).state()).isEqualTo(PartitionState.FAILED);
        assertThat(partition(session).errorMessage()).isEqualTo("The test runner reported a result that the coordinator cannot read.");
        assertThat(store.listTestExecutions(session)).extracting(TestExecutionRecord::testName).containsExactly("readable");
        assertThat(worker.messagesOfType(WorkerWsMessage.RESULT_ACK)).hasSize(1);
    }

    @Test
    void unreadableEventForAPartitionThatTheWorkerDoesNotHoldChangesNothing() {
        String session = newSession(1);
        submit(session, "work", List.of(), List.of(), false, unit("pkg.Test"));
        Worker holder = register("holder", "worker-a", WORKSPACE_CAPS);
        Worker other = register("other", "worker-b", WORKSPACE_CAPS);
        var assignment = holder.lastAssignment();

        other.send(WorkerWsMessage.TEST_EVENTS, unreadableBatch(assignment, "0000000000000000001-00000000-0000-0000-0000-000000000001"));
        holder.complete(assignment, assignment.attempt(), List.of());

        assertThat(other.messagesOfType(WorkerWsMessage.RESULT_ACK)).isEmpty();
        assertThat(store.listTestExecutions(session)).isEmpty();
        assertThat(partition(session).state()).isEqualTo(PartitionState.COMPLETED);
    }

    @Test
    void rerunResultThatArrivesAfterTheSessionFinishedStaysARerun() {
        String session = newSession(1);
        submit(session, "first", List.of(), List.of(), false, unit("pkg.Test"));
        Worker worker = register("connection", "worker-a", WORKSPACE_CAPS);
        var first = worker.lastAssignment();
        send(worker, methodResult(first, "pkg.Test", "flaky", TestOutcomeStatus.FAILED));
        worker.complete(first, first.attempt(), List.of());
        submitRerun(session, "second", 1, unit("pkg.Test#flaky()"));
        var second = worker.lastAssignment();
        worker.complete(second, second.attempt(), List.of());
        coordinator.completeSession(session, new CompleteSessionRequest(0, 0, 0, 0L));

        worker.send(WorkerWsMessage.TEST_EVENTS, Map.of(WorkerWsMessage.DELIVERY_ID,
                String.format("%019d", System.nanoTime()) + "-" + java.util.UUID.randomUUID(), "events",
                List.of(DistributionJson.convert(methodResult(second, "pkg.Test#flaky()", "flaky", TestOutcomeStatus.PASSED), Map.class))));

        assertThat(store.listTestExecutions(session)).filteredOn(result -> result.partitionId().equals(second.partitionId()))
                .singleElement().satisfies(result -> {
                    assertThat(result.rerun()).isEqualTo(1);
                    assertThat(result.workUnitKey()).as("the test it repeats").isEqualTo("pkg.Test");
                    assertThat(result.flaky()).isTrue();
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rerunLostOnTheWorkerCanFinishLocally(boolean restart) {
        String session = newSession(0);
        submit(session, "first", List.of(), List.of(), false, unit("pkg.Test"));
        Worker worker = register("connection", "worker-a", Map.of());
        var first = worker.lastAssignment();
        send(worker, methodResult(first, "pkg.Test", "flaky", TestOutcomeStatus.FAILED));
        worker.complete(first, first.attempt(), List.of());
        submitRerun(session, "second", 1, unit("pkg.Test#flaky()"));
        var second = worker.lastAssignment();
        coordinator.handleWorkerDisconnect("connection");
        assertThat(store.listPartitions(session)).filteredOn(p -> p.partitionId().equals(second.partitionId()))
                .singleElement().satisfies(p -> assertThat(p.state()).isEqualTo(PartitionState.LOST));

        var local = methodResult(second, "pkg.Test#flaky()", "flaky", TestOutcomeStatus.PASSED).withRerun(1);
        assertThat(coordinator.reportLocalTests(session, new ReportLocalTestsRequest("local-fallback", List.of(local)))).isOne();
        if (restart) {
            coordinator = newCoordinator(DistributionCoordinatorConfig.builder().build(), store, new CoordinatorEventStreamHub(store));
            coordinator.restorePendingWork();
        }

        var finished = coordinator.completeSession(session, new CompleteSessionRequest(0, 0, 0, 0L));
        assertThat(finished.status()).isEqualTo(SessionStatus.PASSED);
        assertThat(finished.totalTests()).isEqualTo(1);
        assertThat(store.listTestExecutions(session)).filteredOn(TestExecutionRecord::flaky).singleElement()
                .satisfies(result -> assertThat(result.workUnitKey()).isEqualTo("pkg.Test"));
    }

    @Test
    void localBatchKeepsFirstRunAndRerunTogether() {
        String session = newSession(1);
        var failed = new WorkerTestEventPayload("local", session, 1, "pkg.Test", "pkg.Test", "flaky",
                TestOutcomeStatus.FAILED, 4L, "boom", null, List.of(), "[class:pkg.Test]/[method:flaky()]");
        var passed = new WorkerTestEventPayload("local", session, 1, "pkg.Test#flaky()", "pkg.Test", "flaky",
                TestOutcomeStatus.PASSED, 3L, null, null, List.of(), "[class:pkg.Test]/[method:flaky()]").withRerun(1);

        assertThat(coordinator.reportLocalTests(session, ReportLocalTestsRequest.batch("local-host", List.of(
                new ReportLocalTestsRequest.Delivery("0000000000000000001-00000000-0000-0000-0000-000000000001", failed),
                new ReportLocalTestsRequest.Delivery("0000000000000000002-00000000-0000-0000-0000-000000000002", passed)))))
                .isEqualTo(2);

        var finished = coordinator.completeSession(session, new CompleteSessionRequest(0, 0, 0, 0L));
        assertThat(finished.status()).isEqualTo(SessionStatus.PASSED);
        assertThat(finished.totalTests()).isEqualTo(1);
        assertThat(store.listTestExecutions(session)).filteredOn(TestExecutionRecord::flaky).singleElement()
                .satisfies(result -> assertThat(result.rerun()).isEqualTo(1));
    }

    private void submit(String sessionId, String submissionId, List<WorkspaceFileSet> inputs, List<String> outputs,
                        boolean fork, WorkUnitSpec... units) {
        coordinator.submitWork(sessionId, withRunner(new SubmitWorkRequest(submissionId, "module", List.of(), Map.of(),
                List.of(units), 0, 0, inputs, outputs, fork, PartitionPolicy.LPT, "target", null, 0, null)));
    }

    /**
     * Lets every lease expire, keeps {@code liveWorkers} alive with an idle heartbeat, then sweeps.
     */
    private void expireLeases(Worker... liveWorkers) throws InterruptedException {
        fixtureClock.addAndGet(LEASE_MS * 2);
        for (Worker live : liveWorkers) {
            live.heartbeat(null);
        }
        coordinator.sweepExpiredLeases();
    }

    private PartitionRecord partition(String sessionId) {
        return store.listPartitions(sessionId).getLast();
    }

    private CoordinatorEvent lastEvent(String sessionId, String type) {
        List<CoordinatorEvent> matching = new java.util.ArrayList<>();
        store.replayEvents(sessionId, 0, 2000, event -> {
            if (event.type().equals(type)) {
                matching.add(event);
            }
        });
        assertThat(matching).as("events of type %s", type).isNotEmpty();
        return matching.getLast();
    }

    private static WorkUnitSpec unit(String key) {
        return new WorkUnitSpec(key, key, null, null, Map.of(), 100L);
    }

    private Worker register(String connectionId, String workerId, Map<String, String> capabilities) {
        Worker worker = new Worker(connectionId);
        coordinator.registerWorker(connectionId, new WorkerRegisterPayload(workerId, "host", capabilities), worker.received::add);
        return worker;
    }

    private final class Worker {
        private boolean closed;
        private final String connectionId;
        private final List<WorkerWsMessage> received = new CopyOnWriteArrayList<>();

        private Worker(String connectionId) {
            this.connectionId = connectionId;
        }

        List<WorkerWsMessage> messagesOfType(String type) {
            return received.stream().filter(m -> m.type().equals(type)).toList();
        }

        List<PartitionAssignPayload> assignments() {
            return messagesOfType(WorkerWsMessage.PARTITION_ASSIGN).stream()
                    .map(m -> DistributionJson.convert(m.payload(), PartitionAssignPayload.class))
                    .toList();
        }

        PartitionAssignPayload lastAssignment() {
            List<PartitionAssignPayload> assignments = assignments();
            assertThat(assignments).as("assignments on %s", connectionId).isNotEmpty();
            return assignments.getLast();
        }

        @SuppressWarnings("unchecked")
        void send(String type, Map<?, ?> payload) {
            coordinator.handleWorkerMessage(connectionId, new WorkerWsMessage(type, (Map<String, Object>) payload));
        }

        void heartbeat(String activePartitionId) {
            heartbeat(activePartitionId, null);
        }

        void heartbeat(String activePartitionId, WorkerCacheStats cacheStats) {
            send(WorkerWsMessage.WORKER_HEARTBEAT, DistributionJson.convert(
                    new WorkerHeartbeatPayload(connectionId, activePartitionId, cacheStats), Map.class));
        }

        void testEvent(PartitionAssignPayload assign, int attempt, String testName) {
            send(WorkerWsMessage.TEST_EVENT, DistributionJson.convert(new WorkerTestEventPayload(assign.partitionId(),
                    assign.sessionId(), attempt, "key", "pkg.Test", testName, TestOutcomeStatus.PASSED, 5L,
                    null, null, List.of()), Map.class));
        }

        void complete(PartitionAssignPayload assign, int attempt, List<WorkspaceFileSet> outputs) {
            send(WorkerWsMessage.PARTITION_COMPLETED, DistributionJson.convert(new PartitionCompletedPayload(
                    assign.partitionId(), assign.sessionId(), attempt, true, null, outputs), Map.class));
        }
    }
}
