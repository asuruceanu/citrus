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
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import org.citrusframework.distribution.config.ProtocolVersion;
import org.citrusframework.distribution.config.RunnerContract;
import org.citrusframework.distribution.TestExecutionIdentity;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.model.InputPreparation;
import org.citrusframework.distribution.model.AgentPoolRecord;
import org.citrusframework.distribution.model.AgentPoolSummary;
import org.citrusframework.distribution.model.ArtifactRef;
import org.citrusframework.distribution.model.BuildSessionRecord;
import org.citrusframework.distribution.model.BuildSessionResponse;
import org.citrusframework.distribution.model.CompleteSessionRequest;
import org.citrusframework.distribution.model.CoordinatorEvent;
import org.citrusframework.distribution.model.CreateSessionRequest;
import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.GeneratedRegistrationKey;
import org.citrusframework.distribution.model.HistoricalUsageResponse;
import org.citrusframework.distribution.model.PartitionAssignPayload;
import org.citrusframework.distribution.model.PartitionCompletedPayload;
import org.citrusframework.distribution.model.PartitionTiming;
import org.citrusframework.distribution.model.PartitionPolicy;
import org.citrusframework.distribution.model.PartitionRecord;
import org.citrusframework.distribution.model.PartitionState;
import org.citrusframework.distribution.model.PoolDemand;
import org.citrusframework.distribution.model.RegistrationKeyRecord;
import org.citrusframework.distribution.model.ReportLocalTestsRequest;
import org.citrusframework.distribution.model.RunnerBundle;
import org.citrusframework.distribution.model.SessionDetailResponse;
import org.citrusframework.distribution.model.SessionStatus;
import org.citrusframework.distribution.model.SessionSummary;
import org.citrusframework.distribution.model.SubmitWorkRequest;
import org.citrusframework.distribution.model.SubmitWorkResponse;
import org.citrusframework.distribution.model.TestExecutionRecord;
import org.citrusframework.distribution.model.TestHistoryRun;
import org.citrusframework.distribution.model.TestHistorySummary;
import org.citrusframework.distribution.model.TestLogRecord;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.UsageSampleRecord;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerCacheStats;
import org.citrusframework.distribution.model.WorkerHeartbeatPayload;
import org.citrusframework.distribution.model.WorkerRecord;
import org.citrusframework.distribution.model.WorkerRegisterPayload;
import org.citrusframework.distribution.model.WorkerRenewPayload;
import org.citrusframework.distribution.model.WorkerState;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.citrusframework.distribution.model.WorkerWarning;
import org.citrusframework.distribution.model.WorkerWarningCode;
import org.citrusframework.distribution.model.WorkerWsMessage;
import org.citrusframework.distribution.model.WorkspaceChange;
import org.citrusframework.distribution.model.WorkspaceFileSet;
import org.citrusframework.distribution.scheduler.CapabilityMatcher;
import org.citrusframework.distribution.scheduler.LptPartitionScheduler;
import org.citrusframework.distribution.store.JdbcBrowserSessionStore;
import org.citrusframework.distribution.store.DistributionStore.RecoverableWork;
import org.citrusframework.distribution.store.DistributionStore;
import org.citrusframework.distribution.store.JdbcAccountStore;
import org.citrusframework.distribution.store.DuplicateDeliveryException;
import org.citrusframework.distribution.store.StoredRegistrationKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.core.JacksonException;

/**
 * Thread-safe coordinator for build sessions, LPT partition scheduling, worker matching, and fault recovery.
 */
public final class SessionCoordinator {

    private static final Logger LOG = LoggerFactory.getLogger(SessionCoordinator.class);
    /** How long finishing a session waits for test result batches that are being written. */
    private static final long PENDING_RESULTS_WAIT_MS = 30_000L;
    private static final String UNREADABLE_RESULT = "The test runner reported a result that the coordinator cannot read.";
    private static final String STARTED_BEFORE_UPGRADE =
            "This build was started before the coordinator was upgraded. Run it again with the new version.";

    private final DistributionCoordinatorConfig config;
    private final DistributionStore store;
    private final AgentPoolRegistry pools;
    final WorkerProvisionerRegistry providers;
    final WorkerProvisioningService provisioning;

    DistributionStore store() {
        return store;
    }

    private final CoordinatorEventStreamHub eventHub;
    private final LptPartitionScheduler scheduler = new LptPartitionScheduler();

    private final Map<String, SessionRuntime> sessions = new ConcurrentHashMap<>();
    private final Map<String, PartitionRuntime> partitions = new ConcurrentHashMap<>();
    private final Map<String, WorkerConnection> workers = new ConcurrentHashMap<>();
    private final Map<String, List<WorkerConnection>> connectionsByWorker = new HashMap<>();
    /**
     * What the newest worker of each independent pool reported about its own runtime, by pool ID. When that worker
     * leaves, the newest one that stays takes its place. The last one is kept after it leaves, so the pool's demand
     * stays the same when it scales to zero. Saving the pool forgets workers that have left or no longer meet its
     * capabilities, because its next workers may run another Java version.
     */
    private final Map<String, Map<String, String>> reportedByPool = new HashMap<>();
    /** Finished sessions whose rows are being deleted outside the coordinator lock. */
    private final Set<String> deletingSessions = new HashSet<>();
    private long assignmentSequence;
    /** Told the id of each session that completed, aborted or was deleted; see {@link #setSessionFinishedListener}. */
    private volatile Consumer<String> sessionFinishedListener = sessionId -> { };

    /** An orphan reset carries the observed BUSY row. Ordinary updates carry the new row. */
    private record WorkerUpdate(WorkerRecord row, boolean publish, boolean resetOrphan) {}

    /*
     * Worker status and running summaries are UI telemetry written off the coordinator lock. The write functions use
     * only the store and the event hub, never this coordinator's monitor, so flushing them under that monitor is safe.
     */
    private final LatestValueWriter<WorkerUpdate> workerWriter;
    private final LatestValueWriter<SessionSummary> summaryWriter;
    /**
     * The newest worker row submitted for each worker and not yet written. It is what the store would hold if writes
     * were synchronous. Put under this monitor before submitting; the writer removes exactly the row it wrote, without
     * this monitor. Readers snapshot it before reading the store and prefer the snapshot, so they never see a row
     * older than the coordinator's state at the snapshot: a row missing from the snapshot was already written.
     */
    private final Map<String, WorkerRecord> latestWorkerRows = new ConcurrentHashMap<>();
    /** The newest running summary per session not yet written; handled like {@link #latestWorkerRows}. */
    private final Map<String, SessionSummary> latestRunningSummaries = new ConcurrentHashMap<>();

    public SessionCoordinator(DistributionCoordinatorConfig config, DistributionStore store, CoordinatorEventStreamHub eventHub) {
        this(config, store, eventHub, WorkerProvisionerRegistry.load());
    }

    SessionCoordinator(DistributionCoordinatorConfig config, DistributionStore store, CoordinatorEventStreamHub eventHub,
                       WorkerProvisionerRegistry providers) {
        this.providers = providers;
        this.provisioning = new WorkerProvisioningService(store.workerReservations(), providers::require,
                config.poolUsePolicy(), config.clock(), config.sessionAbandonmentGraceMs(), this::drainReservation);
        this.config = config;
        this.store = store;
        this.eventHub = eventHub;
        this.pools = new AgentPoolRegistry(store);
        this.workerWriter = new LatestValueWriter<>("coordinator-worker-writer", this::writeWorker,
                (older, newer) -> new WorkerUpdate(newer.row(), older.publish() || newer.publish(), newer.resetOrphan()));
        this.summaryWriter = new LatestValueWriter<>("coordinator-summary-writer", this::writeRunningSummary);
    }

    /** Runs on the writer thread. Must not take this coordinator's monitor. */
    private void writeWorker(String workerId, WorkerUpdate update) {
        WorkerRecord row = update.row();
        if (update.resetOrphan()) {
            if (store.resetOrphanedWorker(row, now())) {
                eventHub.publish("worker.updated", null, null, workerId, Map.of("state", WorkerState.IDLE.name()));
            }
            return;
        }
        store.upsertWorker(row);
        if (update.publish()) {
            eventHub.publish("worker.updated", null, row.activePartitionId(), workerId, Map.of("state", row.state().name()));
        }
        // Readers now find this row in the store. A newer row submitted meanwhile is a different value and stays.
        latestWorkerRows.remove(workerId, row);
    }

    /** Runs on the writer thread. Must not take this coordinator's monitor. */
    private void writeRunningSummary(String sessionId, SessionSummary summary) {
        if (!store.updateRunningSessionSummary(sessionId, summary)) {
            LOG.debug("Skipped the running summary of session {}: it is no longer running", sessionId);
        }
        latestRunningSummaries.remove(sessionId, summary);
    }

    /** Worker rows submitted but not yet written; for tests that check the overlay does not grow with churn. */
    int unwrittenWorkerRowCount() {
        return latestWorkerRows.size();
    }

    /**
     * Sets the callback told the id of every session that completed or aborted (after the commit) or was deleted
     * (after its rows were deleted). It may be called under this coordinator's monitor, so it must only hand the work
     * off, never do IO itself or take other locks.
     */
    void setSessionFinishedListener(Consumer<String> listener) {
        this.sessionFinishedListener = listener != null ? listener : sessionId -> { };
    }

    private void notifySessionFinished(String sessionId) {
        try {
            sessionFinishedListener.accept(sessionId);
        } catch (RuntimeException e) {
            LOG.warn("Session finished listener failed for session {}", sessionId, e);
        }
    }

    /** Whether the store holds {@code sessionId} as running. Reads the store without this coordinator's monitor. */
    boolean isSessionRunning(String sessionId) {
        return store.isSessionRunning(sessionId);
    }

    /** Writes the pending worker rows and running summaries, then stops the writers. Call before closing the store. */
    public void close() {
        workerWriter.close();
        summaryWriter.close();
    }

    /** Result batches of {@code sessionId} counted but not yet settled; for tests. */
    synchronized int pendingResultBatches(String sessionId) {
        SessionRuntime session = sessions.get(sessionId);
        return session == null ? 0 : session.pendingResultBatches;
    }

    /** The coordinator's current record of {@code partitionId}, or {@code null}; for tests. */
    synchronized PartitionRecord partitionRecord(String partitionId) {
        PartitionRuntime pr = partitions.get(partitionId);
        return pr == null ? null : pr.record;
    }

    /** Lets tests check stored worker rows and running summaries right after a message. */
    void flushWritesForTest() {
        workerWriter.flush();
        summaryWriter.flush();
    }

    synchronized void restorePendingWork() {
        // Ordered by registration time, so the newest worker of each pool is remembered.
        for (WorkerRecord worker : store.listWorkers()) {
            AgentPoolRecord pool = worker.poolId() == null ? null : pools.get(worker.poolId());
            // Workers that registered before the pool was last changed are forgotten, as they were at that change.
            if (pool != null && worker.registeredAt() >= pool.updatedAt()) {
                rememberReported(pool, worker.capabilities());
            }
            if (worker.state() != WorkerState.OFFLINE || worker.activePartitionId() != null
                    || worker.activeTestDisplay() != null || !worker.warnings().isEmpty()) {
                resetPersistedWorker(worker, WorkerState.OFFLINE);
            }
        }
        Map<String, Set<String>> previousWorkers = new HashMap<>();
        Map<String, Map<String, PartitionRecord>> latest = new HashMap<>();
        List<PartitionRuntime> interrupted = new ArrayList<>();
        List<RecoverableWork> reruns = new ArrayList<>();
        for (RecoverableWork work : endBuildsWithoutRunner(store.listRecoverableWork())) {
            if (work.request().rerun() > 0) {
                reruns.add(work);
            }
            Map<String, PartitionRecord> records = latest.computeIfAbsent(work.sessionId(), sessionId -> {
                Map<String, PartitionRecord> byId = new HashMap<>();
                for (PartitionRecord record : store.listPartitions(sessionId)) {
                    if (record.state() == PartitionState.LOST && record.workerId() != null) {
                        previousWorkers.computeIfAbsent(record.partitionId(), id -> new HashSet<>()).add(record.workerId());
                    }
                    byId.merge(record.partitionId(), record, (a, b) -> a.attempt() > b.attempt() ? a : b);
                }
                return byId;
            });
            for (String partitionId : work.response().partitionIds()) {
                PartitionRecord record = records.get(partitionId);
                if (record == null || !isUnfinished(record.state())) {
                    continue;
                }
                PartitionRuntime runtime = new PartitionRuntime(record, work.request(), work.maxRetries());
                runtime.retriesUsed = Math.max(0, record.attempt() - 1);
                runtime.lastAssignedWorkerId = record.workerId();
                runtime.earlierAttemptWorkerIds.addAll(previousWorkers.getOrDefault(partitionId, Set.of()));
                partitions.put(partitionId, runtime);
                if (record.state() != PartitionState.PENDING) {
                    interrupted.add(runtime);
                }
            }
        }
        latest.keySet().forEach(this::getOrRehydrateSession);
        for (RecoverableWork work : reruns) {
            SessionRuntime session = getOrRehydrateSession(work.sessionId());
            if (session != null) {
                session.restoreRerun(work);
            }
        }
        latest.keySet().forEach(this::restoreLendingPreferences);
        for (PartitionRuntime runtime : interrupted) {
            restoreInFlightTests(runtime);
            requeueOrLosePartition(runtime, runtime.record.workerId(), "Coordinator restarted during execution");
        }
    }

    /**
     * Ends the builds with unfinished work that came without a test runner, because no worker can start it. Returns the
     * work of all other builds. Runs before any work is restored, so no worker gets such work in between.
     */
    private List<RecoverableWork> endBuildsWithoutRunner(List<RecoverableWork> recoverable) {
        Set<String> ended = new HashSet<>();
        for (RecoverableWork work : recoverable) {
            String sessionId = work.sessionId();
            if (!namesRunner(work.request()) && !ended.contains(sessionId) && hasUnfinishedPartition(work)) {
                LOG.warn("Ending session {}: its unfinished work names no test runner", sessionId);
                abortSession(sessionId, STARTED_BEFORE_UPGRADE);
                ended.add(sessionId);
            }
        }
        return recoverable.stream().filter(work -> !ended.contains(work.sessionId())).toList();
    }

    private boolean hasUnfinishedPartition(RecoverableWork work) {
        return store.listPartitions(work.sessionId()).stream()
                .anyMatch(partition -> isUnfinished(partition.state()) && work.response().partitionIds().contains(partition.partitionId()));
    }

    private static boolean isUnfinished(PartitionState state) {
        return state == PartitionState.PENDING || state == PartitionState.ASSIGNED || state == PartitionState.RUNNING;
    }

    private static boolean namesRunner(SubmitWorkRequest request) {
        var runner = request.runner();
        return runner != null && runner.contract() >= 1 && !runner.artifacts().isEmpty();
    }

    /**
     * Reattaches the stored lending preferences of queued extra batches. Initial batches that already finished are
     * not restored, so a preference whose initial batches all finished no longer restricts placement. Assignments
     * after the restart count as made after submission.
     */
    private void restoreLendingPreferences(String sessionId) {
        Map<List<String>, Loan> loans = new HashMap<>();
        for (DistributionStore.LendingPreference preference : store.listLendingPreferences(sessionId)) {
            PartitionRuntime batch = partitions.get(preference.partitionId());
            if (batch == null) {
                continue;
            }
            Loan loan = loans.computeIfAbsent(preference.initialPartitionIds(), ids -> {
                List<PartitionRuntime> initial = ids.stream().map(partitions::get).filter(Objects::nonNull).toList();
                return initial.isEmpty() ? null : new Loan(assignmentSequence, Set.copyOf(preference.busyWorkerIds()), null, initial);
            });
            batch.loan = loan;
        }
    }

    private void restoreInFlightTests(PartitionRuntime runtime) {
        PartitionRecord partition = runtime.record;
        SessionRuntime session = getOrRehydrateSession(partition.sessionId());
        store.replayPartitionEvents(partition.sessionId(), partition.partitionId(), event -> {
            if ("test.event".equals(event.type()) && partition.partitionId().equals(event.partitionId())
                    && intField(event.data(), "attempt") == partition.attempt()) {
                WorkerTestEventPayload test = DistributionJson.convert(event.data(), WorkerTestEventPayload.class);
                String workUnitKey = session.results.workUnitKey(test.workUnitKey(), test.uniqueId(),
                        session.rerunOf(partition.partitionId()));
                String key = session.results.key(workUnitKey, test.className(), test.testName(), test.uniqueId());
                if (test.status() == TestOutcomeStatus.STARTED) {
                    runtime.inFlightTestKeys.add(key);
                } else {
                    runtime.inFlightTestKeys.remove(key);
                }
            }
        });
    }

    public synchronized BuildSessionResponse createSession(CreateSessionRequest request) {
        return createSession(request, null);
    }

    synchronized BuildSessionResponse createSession(CreateSessionRequest request, String owner) {
        return createSession(request, owner, null);
    }

    synchronized BuildSessionResponse createSession(CreateSessionRequest request, String owner, String ownershipToken) {
        return createSession(request, owner, ownershipToken, null);
    }

    synchronized BuildSessionResponse createSession(CreateSessionRequest request, String owner, String ownershipToken, String buildToken) {
        String sessionId = "sess-" + UUID.randomUUID().toString().substring(0, 12);
        long now = now();
        int maxPartSize = request.maxPartitionSize() > 0 ? request.maxPartitionSize() : config.defaultMaxPartitionSize();
        int maxRetries = request.maxRetries() >= 0 ? request.maxRetries() : config.defaultMaxRetries();

        BuildSessionRecord record = new BuildSessionRecord(
                sessionId,
                request.projectName() != null ? request.projectName() : "citrus-project",
                request.gitBranch(),
                request.gitCommit(),
                SessionStatus.RUNNING,
                now,
                0L,
                0, 0, 0, 0, 0, 0, 0L, 0L, null, List.of(), request.runGroup(), null, request.submissionOrigin(), request.mavenSubmission()
        );
        String historyScope = DistributionSettings.historyScope(request.projectKey(), record.projectName());
        AgentPoolRecord selected = null;
        if (request.poolId() != null) {
            selected = pools.get(request.poolId());
            if (selected != null && selected.provisioningRevision() == null) {
                throw new IllegalArgumentException("Worker pool " + selected.displayName() + " (" + selected.poolId()
                        + ") is not an on-demand pool. Start the build without a pool ID to use its connected workers.");
            }
            config.poolUsePolicy().require(request.poolId(), owner);
            if (selected == null) {
                throw new IllegalArgumentException("Select a configured on-demand worker pool");
            }
            var binding = store.workerReservations().configuration(selected.poolId(), selected.provisioningRevision());
            providers.require(binding.providerId());
            store.createManagedSession(record, request.maxPartitionSize(), historyScope, maxRetries, owner,
                    new DistributionStore.SessionBinding(selected.poolId(), selected.provisioningRevision(),
                            ownerVerifier(ownershipToken), now + config.sessionLeaseMs(), Boolean.TRUE.equals(request.prewarm()),
                            buildToken == null ? null : ownerVerifier(buildToken)));
        } else if (Boolean.TRUE.equals(request.prewarm())) {
            throw new IllegalArgumentException("Worker prewarm requires a selected pool");
        } else if (owner == null) {
            store.saveSession(record, request.maxPartitionSize(), historyScope, maxRetries);
        } else {
            store.createOwnedSession(record, request.maxPartitionSize(), historyScope, maxRetries, owner);
        }
        store.saveChangedFiles(sessionId, request.changedFiles(), request.workspaceChanges());

        var runtime = new SessionRuntime(record, maxPartSize, maxRetries, request.maxPartitionSize(), historyScope);
        runtime.selectedPoolId = selected == null ? null : selected.poolId();
        sessions.put(sessionId, runtime);
        eventHub.publish("session.created", sessionId, null, null, Map.of(
                "projectName", record.projectName(),
                "status", record.status().name()));
        return new BuildSessionResponse(sessionId, SessionStatus.RUNNING, selected == null ? null : provisioning.receipt(sessionId),
                selected == null ? null : config.sessionLeaseMs());
    }

    static String ownerVerifier(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43,128}")) {
            throw new JdbcBrowserSessionStore.Forbidden();
        }
        return org.citrusframework.distribution.auth.SessionService.digest(token);
    }

    /**
     * Records a submission and schedules its partitions. History reads run between two short critical sections so
     * that worker messages, dispatch and lease sweeps are not blocked while the store scans previous partitions.
     */
    public SubmitWorkResponse submitWork(String sessionId, SubmitWorkRequest request) {
        return submitWork(sessionId, request, () -> {});
    }

    SubmitWorkResponse submitWork(String sessionId, SubmitWorkRequest request, Runnable verifyInputs) {
        return submitWork(sessionId, request, () -> {}, verifyInputs);
    }

    SubmitWorkResponse submitWork(String sessionId, SubmitWorkRequest request, Runnable verifyOwner, Runnable verifyInputs) {
        List<WorkUnitSpec> units;
        String historyScope;
        boolean measureWidth;
        synchronized (this) {
            verifyOwner.run();
            SessionRuntime session = requireSession(sessionId);
            units = submittedUnits(request);
            if (!units.isEmpty() && !namesRunner(request)) {
                throw new IllegalArgumentException(
                        "This submission names no test runner. Upgrade Test Distribution in the build.");
            }
            Optional<SubmitWorkResponse> persisted = store.findWorkSubmission(sessionId, request.submissionId());
            if (persisted.isPresent()) {
                return persisted.get();
            }
            historyScope = session.historyScope;
            measureWidth = session.requestedMaxPartitionSize <= 0 && request.outputPaths().isEmpty()
                    && request.partitionPolicy() == PartitionPolicy.LPT && config.minPartitionDurationMs() > 0;
        }

        Map<String, Long> historicalDurations = store.findHistoricalDurationsMs(
                units.stream().map(WorkUnitSpec::key).toList(), 10, historyScope);
        Map<Map<String, String>, OptionalLong> measuredWalls = new HashMap<>();
        if (measureWidth) {
            Map<Map<String, String>, List<WorkUnitSpec>> groups = new LinkedHashMap<>();
            units.forEach(unit -> groups.computeIfAbsent(unit.requiredCapabilities(), k -> new ArrayList<>()).add(unit));
            groups.forEach((capabilities, group) -> {
                if (group.size() > 1) {
                    measuredWalls.put(capabilities, store.recentPartitionWallMs(historyScope, request.moduleName(),
                            request.forkWorkspace(), request.workingDirectory(), group));
                }
            });
        }

        synchronized (this) {
            SessionRuntime session = requireSession(sessionId);
            verifyOwner.run();
            // A concurrent retry of the same submission may have been recorded while history was read.
            Optional<SubmitWorkResponse> persisted = store.findWorkSubmission(sessionId, request.submissionId());
            if (persisted.isPresent()) {
                return persisted.get();
            }
            if (session.record.status() != SessionStatus.RUNNING) {
                throw new org.citrusframework.distribution.store.JdbcAccountStore.Conflict("Run is closed");
            }
            verifyInputs.run();
            return scheduleSubmission(sessionId, session, request, units, historicalDurations, measuredWalls);
        }
    }

    private SessionRuntime requireSession(String sessionId) {
        SessionRuntime session = getOrRehydrateSession(sessionId);
        if (session == null) {
            throw new IllegalArgumentException("Unknown sessionId: " + sessionId);
        }
        return session;
    }

    private static List<WorkUnitSpec> submittedUnits(SubmitWorkRequest request) {
        // Pre-workspace workers cannot materialize inputs, return outputs or expand the workspace token that hosts
        // put into forwarded system properties.
        boolean needsWorkspace = request.forkWorkspace()
                || !request.inputArtifacts().isEmpty()
                || !request.outputPaths().isEmpty()
                || (request.systemProperties() != null && request.systemProperties().values().stream()
                        .anyMatch(value -> value != null && value.contains(DistributionSettings.WORKSPACE_TOKEN)));
        List<WorkUnitSpec> units = request.workUnits() != null ? request.workUnits() : List.of();
        if (needsWorkspace) {
            units = units.stream().map(SessionCoordinator::requireWorkspaceCapability).toList();
        }
        return units;
    }

    private SubmitWorkResponse scheduleSubmission(String sessionId, SessionRuntime session, SubmitWorkRequest request,
            List<WorkUnitSpec> units, Map<String, Long> historicalDurations,
            Map<Map<String, String>, OptionalLong> measuredWalls) {
        boolean adaptive = session.requestedMaxPartitionSize <= 0 && request.outputPaths().isEmpty();

        var selectedPool = session.selectedPoolId == null ? null : pools.get(session.selectedPoolId);
        if (session.selectedPoolId != null && selectedPool == null) throw new IllegalStateException("Selected worker pool unavailable");
        boolean spread = request.partitionPolicy() == PartitionPolicy.AVAILABLE_WORKERS;
        int partitionSize = spread && session.requestedMaxPartitionSize <= 0
                ? Integer.MAX_VALUE : session.maxPartitionSize;

        Map<Map<String, String>, Integer> initialWidths = new HashMap<>();
        Set<String> busyWorkers = new HashSet<>();
        Set<String> connectedAtSubmission = new HashSet<>();
        for (WorkerConnection conn : workers.values()) {
            if (!Objects.equals(conn.boundSession, session.selectedPoolId == null ? null : sessionId)) continue;
            connectedAtSubmission.add(conn.workerId);
            if (slotOccupied(conn)) {
                busyWorkers.add(conn.workerId);
            }
        }

        ToIntFunction<Map<String, String>> capacity = spread ? this::countAvailableWorkers : this::countEligibleOnlineWorkers;
        if (selectedPool != null) {
            var placement = store.workerReservations().placement(sessionId);
            config.poolUsePolicy().require(placement.receipt().poolId(), placement.launcherId());
            placement.requireCapabilities(units.stream().map(WorkUnitSpec::requiredCapabilities).distinct().toList());
            int runnerLimit = selectedPool.maxConcurrentWorkers();
            long slotLimit = (long) runnerLimit * placement.config().maxSlotsPerWorker();
            Set<Map<String, String>> isolatedGroups = new HashSet<>();
            for (WorkUnitSpec unit : units) {
                if (unit.isolated()) {
                    isolatedGroups.add(unit.requiredCapabilities() == null ? Map.of() : unit.requiredCapabilities());
                }
            }
            capacity = caps -> isolatedGroups.contains(caps) ? runnerLimit : (int) Math.min(Integer.MAX_VALUE, slotLimit);
        } else {
            var groups = units.stream().map(WorkUnitSpec::requiredCapabilities).distinct().toList();
            requireOfferingPool(groups);
            requireRunnerContract(groups);
        }

        // Validate shared workspace requirements before recording the submission.
        List<PartitionRecord> scheduled = session.requestedMaxPartitionSize <= 0 && !request.outputPaths().isEmpty()
                ? scheduler.scheduleSharedOutputs(sessionId, units, historicalDurations, config.defaultDurationMs())
                : scheduler.schedule(
                sessionId,
                units,
                historicalDurations,
                config.defaultDurationMs(),
                partitionSize,
                request.partitionPolicy(),
                adaptive ? config.minPartitionDurationMs() : 0L,
                adaptive ? config.maxWavesPerWorker() : 0,
                capacity,
                session.selectedPoolId == null && adaptive && request.partitionPolicy() == PartitionPolicy.LPT && config.minPartitionDurationMs() > 0
                        ? group -> measuredLptWidth(session,
                        measuredWalls.getOrDefault(group.getFirst().requiredCapabilities(), OptionalLong.empty()),
                        group, initialWidths, busyWorkers) : null);

        session.cachedBlobs += Math.max(0, request.cachedBlobs());
        session.uploadedBlobs += Math.max(0, request.uploadedBlobs());
        List<String> inputPaths = request.inputArtifacts().stream()
                .map(WorkspaceFileSet::relativePath)
                .toList();

        List<String> partitionIds = new ArrayList<>(scheduled.size());
        List<PartitionRuntime> runtimes = new ArrayList<>();
        for (PartitionRecord part : scheduled) {
            PartitionRecord enriched = new PartitionRecord(
                    part.partitionId(),
                    part.sessionId(),
                    part.workerId(),
                    part.state(),
                    part.attempt(),
                    part.estimatedDurationMs(),
                    part.startedAt(),
                    part.finishedAt(),
                    part.requiredCapabilities(),
                    part.workUnits(),
                    request.moduleName(),
                    request.forkWorkspace(),
                    request.workingDirectory(),
                    inputPaths,
                    request.outputPaths(),
                    List.of(),
                    null
            );
            PartitionRuntime runtime = new PartitionRuntime(
                    enriched, request, session.maxRetries);
            runtimes.add(runtime);
            partitionIds.add(enriched.partitionId());
        }
        for (var entry : initialWidths.entrySet()) {
            var group = runtimes.stream().filter(runtime ->
                    entry.getKey().equals(runtime.record.requiredCapabilities())).toList();
            int initial = entry.getValue();
            if (initial < group.size()) {
                Loan loan = new Loan(assignmentSequence, busyWorkers, connectedAtSubmission, group.subList(0, initial));
                group.subList(initial, group.size()).forEach(runtime -> runtime.loan = loan);
            }
        }
        SubmitWorkResponse response = new SubmitWorkResponse(
                request.submissionId(),
                scheduled.size(),
                partitionIds,
                request.cachedBlobs(),
                request.uploadedBlobs(), 0L, now()
        );
        List<DistributionStore.LendingPreference> lendingPreferences = runtimes.stream()
                .filter(runtime -> runtime.loan != null)
                .map(runtime -> runtime.loan.preference(runtime.record))
                .toList();
        long cursor = eventHub.publishSubmission(new RecoverableWork(sessionId, request, response, session.maxRetries),
                runtimes.stream().map(runtime -> runtime.record).toList(), lendingPreferences, Map.of(
                        "moduleName", request.moduleName() != null ? request.moduleName() : "",
                        "eligibleWorker", session.selectedPoolId != null && workers.values().stream().anyMatch(w ->
                                sessionId.equals(w.boundSession) && eligible(w, Map.of(), now())),
                        "partitionsCreated", scheduled.size(),
                        "workUnits", units.size(),
                        "cachedBlobs", request.cachedBlobs(),
                        "uploadedBlobs", request.uploadedBlobs()));
        session.addSubmission(request, partitionIds);
        for (PartitionRuntime runtime : runtimes) {
            partitions.put(runtime.record.partitionId(), runtime);
            session.partitionIds.add(runtime.record.partitionId());
        }
        refreshRunningSessionSummary(session);

        dispatchPendingPartitions();
        return response.withAfterSequence(cursor);
    }

    public synchronized int reportLocalTests(String sessionId, ReportLocalTestsRequest request) {
        SessionRuntime session = getOrRehydrateSession(sessionId);
        if (session == null) {
            throw new IllegalArgumentException("Unknown sessionId: " + sessionId);
        }
        if (request == null) {
            return 0;
        }
        int recorded = recordLocalTests(session, request);
        // A result of a rerun is stored under the work unit it repeats. A lost partition names its own work units.
        Stream.concat(request.executions().stream(), request.deliveries().stream().map(ReportLocalTestsRequest.Delivery::execution))
                .filter(test -> test.status() != null && test.status() != TestOutcomeStatus.STARTED)
                .map(WorkerTestEventPayload::workUnitKey)
                .filter(key -> key != null && !key.isBlank())
                .forEach(session.locallyExecutedWorkUnitKeys::add);
        return recorded;
    }

    private int recordLocalTests(SessionRuntime session, ReportLocalTestsRequest request) {
        String sessionId = session.record.sessionId();
        if (request.batch()) {
            return reportLocalTestBatch(session, request);
        }
        if (request.executions().isEmpty()) {
            return 0;
        }
        String workerId = request.workerId();
        String deliveryId = request.deliveryId();
        if (!request.deliveries().isEmpty()
                || deliveryId != null && (!validDeliveryId(deliveryId) || request.executions().size() != 1)) {
            throw new IllegalArgumentException("A local result delivery must contain one test and a valid delivery ID");
        }
        List<WorkerTestEventPayload> completed = request.executions().stream()
                .filter(evt -> evt.status() != null && evt.status() != TestOutcomeStatus.STARTED)
                .toList();
        if (completed.isEmpty()) {
            return 0;
        }
        if (deliveryId == null) {
            requireRunningLocalResultSession(session);
        } else if (reconcileLocalDeliveries(session, workerId, List.of(deliveryId)).contains(deliveryId)) {
            return 0;
        }
        int recorded = 0;
        for (WorkerTestEventPayload evt : completed) {
            var write = prepareLocalTestEvent(sessionId, workerId, evt,
                    deliveryId == null ? UUID.randomUUID().toString() : deliveryId, session.results);
            eventHub.publish("test.event", sessionId, "local", workerId, write.event().data(),
                    write.result().id(), write.result(), List.of(), write.output());
            recordLocalTest(session, write.result());
            recorded++;
        }
        if (recorded > 0) {
            refreshRunningSessionSummary(session);
        }
        return recorded;
    }

    private int reportLocalTestBatch(SessionRuntime session, ReportLocalTestsRequest request) {
        var deliveries = request.deliveries();
        if (!request.executions().isEmpty() || deliveries.isEmpty()
                || deliveries.size() > ReportLocalTestsRequest.MAX_BATCH_EVENTS
                || deliveries.stream().anyMatch(entry -> !validDeliveryId(entry.id()) || entry.execution() == null
                        || entry.execution().status() == null || entry.execution().status() == TestOutcomeStatus.STARTED)) {
            throw new IllegalArgumentException("A local result batch requires delivery IDs and completed tests");
        }
        List<String> ids = deliveries.stream().map(ReportLocalTestsRequest.Delivery::id).toList();
        if (new HashSet<>(ids).size() != ids.size()) {
            throw new IllegalArgumentException("Delivery IDs must be distinct within a local result batch");
        }
        String sessionId = session.record.sessionId();
        String worker = request.workerId();
        Set<String> delivered = reconcileLocalDeliveries(session, worker, ids);
        SessionTestResults pending = session.results.pending();
        List<DistributionStore.TestEventWrite> writes = new ArrayList<>();
        for (var delivery : deliveries) {
            String id = delivery.id();
            if (delivered.contains(id)) {
                continue;
            }
            var write = prepareLocalTestEvent(sessionId, worker, delivery.execution(), id, pending);
            pending.record(write.result());
            writes.add(write);
        }
        if (!writes.isEmpty()) {
            eventHub.publishLocalTestEvents(writes);
            writes.forEach(write -> recordLocalTest(session, write.result()));
            refreshRunningSessionSummary(session);
        }
        return writes.size();
    }

    private DistributionStore.TestEventWrite prepareLocalTestEvent(
            String sessionId, String workerId, WorkerTestEventPayload evt, String id, SessionTestResults results) {
        String workUnitKey = results.workUnitKey(evt.workUnitKey(), evt.uniqueId(), evt.rerun());
        String key = results.key(workUnitKey, evt.className(), evt.testName(), evt.uniqueId());
        int attempt = results.nextAttempt(key, evt.rerun());
        boolean flaky = results.flaky(key, evt.uniqueId(), evt.status(), attempt, evt.rerun());
        long timestamp = now();
        var result = new TestExecutionRecord(id, sessionId, "local", workerId, workUnitKey, evt.className(),
                evt.testName(), evt.status(), evt.durationMs(), attempt, flaky, evt.errorMessage(), evt.stackTrace(),
                evt.endpoints() != null ? evt.endpoints() : List.of(), timestamp, evt.uniqueId(), evt.rerun());
        // Captured output is saved separately and stays out of history and broadcasts.
        @SuppressWarnings("unchecked")
        Map<String, Object> data = DistributionJson.convert(evt.withoutOutput(), Map.class);
        data.put("sessionId", sessionId);
        data.put("partitionId", "local");
        var event = new CoordinatorEvent(0, "test.event", sessionId, "local", workerId, timestamp, data);
        return new DistributionStore.TestEventWrite(event, result, failureOutputOf(evt));
    }

    /**
     * A store failure can leave the delivery committed without advancing the live summary. Apply its stored result
     * before acknowledging the delivery or using the current summary to number a new attempt.
     */
    private Set<String> reconcileLocalDeliveries(SessionRuntime session, String workerId, List<String> ids) {
        List<TestExecutionRecord> receipts = store.findLocalDeliveries(session.record.sessionId(), workerId, ids);
        Set<String> delivered = new HashSet<>();
        receipts.forEach(result -> delivered.add(result.id()));
        if (delivered.size() < ids.size()) {
            // Validate the entire delivery before applying any part of a mixed batch.
            requireRunningLocalResultSession(session);
        } else if (receipts.stream().allMatch(result -> session.appliedLocalResults.contains(result.id()))
                || !acceptsLocalTestResults(session)) {
            // A terminal session can acknowledge receipts, but its summary is already frozen.
            return delivered;
        }
        boolean changed = false;
        for (var receipt : receipts) {
            changed |= recordLocalTest(session, receipt);
        }
        if (changed) {
            refreshRunningSessionSummary(session);
        }
        return delivered;
    }

    private void requireRunningLocalResultSession(SessionRuntime session) {
        if (!acceptsLocalTestResults(session)) {
            throw new JdbcAccountStore.Conflict("Run is closed");
        }
    }

    private boolean acceptsLocalTestResults(SessionRuntime session) {
        // Completion and result delivery hold this coordinator's monitor. Check durable status as well in case
        // completion committed but its acknowledgement failed before discarding the cached running session.
        return session.record.status() == SessionStatus.RUNNING && isSessionRunning(session.record.sessionId());
    }

    private static boolean recordLocalTest(SessionRuntime session, TestExecutionRecord result) {
        if (session.appliedLocalResults.contains(result.id())) {
            return false;
        }
        session.results.record(result);
        if (result.workUnitKey() != null && !result.workUnitKey().isBlank()) {
            session.locallyExecutedWorkUnitKeys.add(result.workUnitKey());
        }
        session.reportedLocalTestCount++;
        session.appliedLocalResults.add(result.id());
        return true;
    }

    void reconcileProvisioning() {
        provisioning.reconcile();
        long cutoff = now() - config.sessionAbandonmentGraceMs();
        for (String id : store.workerReservations().abandoned(cutoff)) {
            synchronized (this) {
                var placement = store.workerReservations().placement(id);
                if (placement.closed() && placement.leaseUntil() <= cutoff) abortSession(id, "LAUNCHER_LEASE_EXPIRED");
            }
        }
    }

    /**
     * Marks a running session aborted and its unfinished partitions lost in one transaction, including the
     * cancellation holds for borrowed slots. Workers receive cancellation only after the transaction commits.
     */
    public BuildSessionRecord abortSession(String sessionId, String reason) {
        return abortSession(sessionId, reason, () -> {});
    }

    synchronized BuildSessionRecord abortSession(String sessionId, String reason, Runnable verifyOwner) {
        SessionRuntime session = sessionToFinish(sessionId);
        verifyOwner.run();
        if (session.record.status() != SessionStatus.RUNNING) {
            eventHub.reconcileFinishedSession(sessionId);
            return session.record;
        }
        String abortReason = (reason != null && !reason.isBlank()) ? reason : "Session aborted";
        long now = now();

        SessionSummary summary = computeSessionSummary(session, null, now);
        return finishSession(session, store.listPartitions(sessionId), "session.aborted", now, SessionStatus.ABORTED, summary, abortReason, Map.of(
                "status", SessionStatus.ABORTED.name(),
                "reason", abortReason,
                "totalTests", summary.totalTests(),
                "passedTests", summary.passedTests(),
                "failedTests", summary.failedTests(),
                "skippedTests", summary.skippedTests(),
                "wallDurationMs", summary.wallDurationMs()
        ));
    }

    public BuildSessionRecord completeSession(String sessionId, CompleteSessionRequest request) {
        return completeSession(sessionId, request, () -> {});
    }

    synchronized BuildSessionRecord completeSession(String sessionId, CompleteSessionRequest request, Runnable verifyOwner) {
        SessionRuntime session = sessionToFinish(sessionId);
        verifyOwner.run();
        if (session.record.status() != SessionStatus.RUNNING) {
            eventHub.reconcileFinishedSession(sessionId);
            return session.record;
        }

        long finishedAt = now();
        SessionSummary summary = computeSessionSummary(session, request, finishedAt);

        List<PartitionRecord> attempts = store.listPartitions(sessionId);
        Map<String, PartitionRecord> latestPartitions = new LinkedHashMap<>();
        for (PartitionRecord part : attempts) {
            PartitionRecord prev = latestPartitions.get(part.partitionId());
            if (prev == null || part.attempt() >= prev.attempt()) {
                latestPartitions.put(part.partitionId(), part);
            }
        }

        boolean unrecoveredPartitionFailure = false;
        for (PartitionRecord latest : latestPartitions.values()) {
            if (latest.state() == PartitionState.FAILED) {
                unrecoveredPartitionFailure = true;
                break;
            }
            if (latest.state() != PartitionState.COMPLETED) {
                boolean recoveredLocally = !latest.workUnits().isEmpty()
                        && latest.workUnits().stream().allMatch(u -> session.locallyExecutedWorkUnitKeys.contains(u.key()));
                if (!recoveredLocally) {
                    unrecoveredPartitionFailure = true;
                    break;
                }
            }
        }

        var placement = provisioning.receipt(sessionId);
        String startupFailure = placement == null ? null : placement.failureReason();
        boolean buildFailed = startupFailure != null || request != null && request.buildFailed();
        SessionStatus finalStatus = (summary.failedTests() > 0 || unrecoveredPartitionFailure || buildFailed)
                ? SessionStatus.FAILED
                : SessionStatus.PASSED;
        String failureReason = finalStatus == SessionStatus.FAILED
                ? (startupFailure != null ? startupFailure : describeFailure(request, summary, unrecoveredPartitionFailure))
                : null;
        return finishSession(session, attempts, "session.completed", finishedAt, finalStatus, summary, failureReason, Map.of(
                "status", finalStatus.name(),
                "totalTests", summary.totalTests(),
                "passedTests", summary.passedTests(),
                "failedTests", summary.failedTests(),
                "skippedTests", summary.skippedTests(),
                "serialDurationMs", summary.serialDurationMs(),
                "wallDurationMs", summary.wallDurationMs()
        ));
    }

    private BuildSessionRecord finishSession(SessionRuntime session, List<PartitionRecord> attempts, String event,
                                             long finishedAt, SessionStatus status, SessionSummary summary,
                                             String reason, Map<String, Object> details) {
        String sessionId = session.record.sessionId();
        Map<String, String> orphanedAssignments = new HashMap<>();
        for (PartitionRecord attempt : attempts) {
            if ((attempt.state() == PartitionState.ASSIGNED || attempt.state() == PartitionState.RUNNING)
                    && attempt.workerId() != null && !connectionsByWorker.containsKey(attempt.workerId())) {
                orphanedAssignments.put(attempt.partitionId(), attempt.workerId());
            }
        }
        // Only a session with disconnected, persisted attempts needs the worker projections.
        List<WorkerRecord> orphanedWorkers = orphanedAssignments.isEmpty() ? List.of()
                : store.listWorkers().stream()
                        .filter(worker -> worker.state() == WorkerState.BUSY && worker.activePartitionId() != null
                                && worker.workerId().equals(orphanedAssignments.get(worker.activePartitionId()))
                                && !connectionsByWorker.containsKey(worker.workerId())
                                && !latestWorkerRows.containsKey(worker.workerId()))
                        .toList();

        // Closing admission and ending all unfinished attempts commit together. Keep the live runtime intact
        // if that transaction fails; only a committed finish may interrupt a worker or drop queued work.
        eventHub.finishSession(event, sessionId, finishedAt, status, summary, reason, details, List.of());
        discardSessionRuntime(session);
        // A conditional reset must not shadow a newer assignment while it waits for the writer.
        orphanedWorkers.forEach(worker -> workerWriter.submit(worker.workerId(), new WorkerUpdate(worker, true, true)));
        notifySessionFinished(sessionId);
        if (status == SessionStatus.ABORTED) dispatchPendingPartitions();
        return store.findSession(sessionId).orElse(session.record);
    }

    private void discardSessionRuntime(SessionRuntime session) {
        String sessionId = session.record.sessionId();
        // The first commit may already have marked every database row LOST while its response was lost.
        // Use this coordinator's live connections to find workers that still need the cancellation.
        List<PartitionRuntime> cancellations = session.partitionIds.stream().map(partitions::get)
                .filter(Objects::nonNull).filter(p -> p.activeConnectionId != null).toList();
        discardRunningSummary(sessionId);
        sessions.remove(sessionId);
        session.partitionIds.forEach(partitions::remove);
        cancellations.forEach(this::releaseStalledWorker);
    }

    private boolean publishPartitionTransition(String type, String workerId, Map<String, Object> data, String deliveryId,
                                               List<PartitionRecord> attempts) {
        PartitionRecord attempt = attempts.getFirst();
        String sessionId = attempt.sessionId();
        var event = eventHub.publish(type, sessionId, attempt.partitionId(), workerId, data, deliveryId, null, attempts);
        if (event.sequence() > 0) return true;

        // Another coordinator finished this session while this one still held its old assignments.
        eventHub.reconcileFinishedSession(sessionId);
        SessionRuntime session = sessions.get(sessionId);
        if (session != null) {
            discardSessionRuntime(session);
            notifySessionFinished(sessionId);
        }
        return false;
    }

    private static String describeFailure(CompleteSessionRequest request, SessionSummary summary,
                                          boolean unrecoveredPartitionFailure) {
        if (request != null && request.failureReason() != null && !request.failureReason().isBlank()) {
            return summary.failedTests() > 0
                    ? request.failureReason() + " (" + summary.failedTests() + " test(s) failed)"
                    : request.failureReason();
        }
        if (unrecoveredPartitionFailure) {
            return "A partition did not complete and was not recovered locally";
        }
        if (summary.failedTests() > 0) {
            return summary.failedTests() + " test(s) failed";
        }
        return "Build failed outside distributed test execution (no reason reported by the launcher)";
    }

    public int observedWorkUnitPeak(String sessionId, String partitionId, int attempt) {
        Map<String, Set<String>> active = new HashMap<>();
        int[] peak = {0};
        store.replayPartitionEvents(sessionId, partitionId, event -> {
            if (!partitionId.equals(event.partitionId()) || !"test.event".equals(event.type())) {
                return;
            }
            var data = event.data();
            if (!(data.get("attempt") instanceof Number number) || number.intValue() != attempt
                    || !(data.get("workUnitKey") instanceof String unit) || unit.isBlank()) {
                return;
            }
            String test = TestExecutionIdentity.key(unit, (String) data.get("className"),
                    (String) data.get("testName"), (String) data.get("uniqueId"));
            if ("STARTED".equals(data.get("status"))) {
                active.computeIfAbsent(unit, ignored -> new HashSet<>()).add(test);
                peak[0] = Math.max(peak[0], active.size());
            } else if (active.containsKey(unit)) {
                Set<String> tests = active.get(unit);
                tests.remove(test);
                if (tests.isEmpty()) {
                    active.remove(unit);
                }
            }
        });
        return peak[0];
    }

    public Optional<SessionDetailResponse> getSessionDetail(String sessionId) {
        SessionSummary unwritten = latestRunningSummaries.get(sessionId);
        return store.findSession(sessionId).map(session -> withRunningSummary(session, unwritten)).map(session -> {
            List<WorkspaceChange> changes = store.findWorkspaceChanges(sessionId);
            return new SessionDetailResponse(session, changes.stream().map(WorkspaceChange::path).toList(),
                    store.listPartitions(sessionId), store.listTestExecutions(sessionId), changes,
                    provisioning.receipt(sessionId), store.firstSubmittedAt(sessionId),
                    session.runGroup() == null ? List.of() : store.listOtherShardPartitions(session.runGroup(), sessionId));
        });
    }

    public List<BuildSessionRecord> listSessions(int limit) {
        return listSessions(limit, false);
    }

    public List<BuildSessionRecord> listSessions(int limit, boolean completeGroups) {
        Map<String, SessionSummary> unwritten = Map.copyOf(latestRunningSummaries);
        return store.listSessions(limit, completeGroups).stream()
                .map(session -> withRunningSummary(session, unwritten.get(session.sessionId()))).toList();
    }

    /**
     * Overlays a running summary not yet written, taken before the row was read. A summary missing from that snapshot
     * was already written, so the result is never older than the coordinator's state at the snapshot.
     */
    private static BuildSessionRecord withRunningSummary(BuildSessionRecord session, SessionSummary summary) {
        if (summary == null || session.status() != SessionStatus.RUNNING) {
            return session;
        }
        return new BuildSessionRecord(session.sessionId(), session.projectName(), session.gitBranch(),
                session.gitCommit(), session.status(), session.startedAt(), session.finishedAt(), summary.totalTests(),
                summary.passedTests(), summary.failedTests(), summary.skippedTests(), summary.totalBlobs(),
                summary.cachedBlobs(), summary.serialDurationMs(), summary.wallDurationMs(), session.failureReason(),
                session.modules(), session.runGroup(), session.executionCounts(), session.submissionOrigin(), session.mavenSubmission());
    }

    enum Deletion { DELETED, MISSING, ACTIVE, CHANGED }

    Deletion deleteSession(String sessionId) {
        var session = store.findSession(sessionId);
        if (session.isEmpty()) {
            return Deletion.MISSING;
        }
        if (session.get().status() == SessionStatus.RUNNING) {
            return Deletion.ACTIVE;
        }
        return deleteFinished(List.of(sessionId), Map.of("sessionId", sessionId));
    }

    record RunGroupPreview(int shardCount, long resultCount, boolean running) {
        static RunGroupPreview from(Map<String, DistributionStore.RunGroupMember> members) {
            return new RunGroupPreview(members.size(),
                    members.values().stream().mapToLong(DistributionStore.RunGroupMember::results).sum(),
                    members.values().stream().anyMatch(m -> m.status() == SessionStatus.RUNNING));
        }
    }

    private Map<String, DistributionStore.RunGroupMember> runGroupMembers(String runGroup) {
        if (runGroup == null || runGroup.isBlank()) {
            throw new IllegalArgumentException("A shard group name is required");
        }
        return store.findRunGroupMembers(runGroup);
    }

    RunGroupPreview previewRunGroup(String runGroup) {
        return RunGroupPreview.from(runGroupMembers(runGroup));
    }

    /**
     * Deletes a finished shard group in one transaction outside the coordinator lock.
     * A conflict preserves the entire group.
     */
    Deletion deleteRunGroup(String runGroup, String expectedCounts) {
        var members = runGroupMembers(runGroup);
        if (members.isEmpty()) {
            return Deletion.MISSING;
        }
        var preview = RunGroupPreview.from(members);
        if (preview.running()) {
            return Deletion.ACTIVE;
        }
        if (expectedCounts != null && !expectedCounts.equals(preview.shardCount() + ":" + preview.resultCount())) {
            return Deletion.CHANGED;
        }
        // A shard created in this group meanwhile is not a member read above, so it is kept.
        return deleteFinished(List.copyOf(members.keySet()), Map.of("runGroup", runGroup));
    }

    private Deletion deleteFinished(List<String> sessionIds, Map<String, Object> eventData) {
        synchronized (this) {
            for (String sessionId : sessionIds) {
                SessionRuntime runtime = sessions.get(sessionId);
                if (runtime != null && runtime.record.status() == SessionStatus.RUNNING) {
                    return Deletion.ACTIVE;
                }
                if (deletingSessions.contains(sessionId)) {
                    return Deletion.CHANGED;
                }
            }
            // Requests for these sessions now see them as unknown and cannot rehydrate them from the store.
            deletingSessions.addAll(sessionIds);
        }
        try {
            store.deleteFinishedSessions(sessionIds, now());
            synchronized (this) {
                sessionIds.forEach(sessions::remove);
                Set<String> ids = Set.copyOf(sessionIds);
                partitions.values().removeIf(p -> ids.contains(p.record.sessionId()));
            }
        } finally {
            synchronized (this) {
                sessionIds.forEach(deletingSessions::remove);
            }
        }
        sessionIds.forEach(this::notifySessionFinished);
        eventHub.publish("session.deleted", null, null, null, eventData);
        return Deletion.DELETED;
    }

    private synchronized void drainReservation(String reservationId) {
        sendDrain(workers.values().stream().filter(conn -> reservationId.equals(conn.reservationId)).toList());
    }

    private void sendDrain(List<WorkerConnection> connections) {
        RuntimeException failure = null;
        for (WorkerConnection conn : connections) {
            if (conn.state == WorkerState.OFFLINE || (conn.state == WorkerState.DRAINING && !conn.drainDeliveryPending)) {
                continue;
            }
            try {
                // A failed status publication must not prevent the worker from receiving the command.
                conn.drainDeliveryPending = true;
                conn.sender.accept(new WorkerWsMessage(WorkerWsMessage.WORKER_DRAIN, Map.of("workerId", conn.workerId)));
                conn.drainDeliveryPending = false;
                markDraining(conn);
            } catch (RuntimeException e) {
                startDraining(conn);
                if (failure == null) failure = e;
            }
        }
        if (failure != null) throw failure;
    }

    private void startDraining(WorkerConnection conn) {
        conn.state = WorkerState.DRAINING;
        rememberNewestStayingWorker(conn.poolId());
    }

    private void markDraining(WorkerConnection conn) {
        startDraining(conn);
        persistWorker(conn);
        eventHub.publish("worker.draining", null, conn.activePartitionId, conn.workerId, Map.of());
    }

    /**
     * Operator-initiated drain: stops new assignments to every connection of the worker and tells it to finish up.
     * Empty when the worker has no live connection.
     */
    public synchronized Optional<Map<String, Object>> drainWorker(String workerId) {
        var connections = connectionsByWorker.get(workerId);
        if (connections == null) {
            return Optional.empty();
        }
        var connected = List.copyOf(connections);
        connected.stream().map(conn -> conn.reservationId).filter(Objects::nonNull).distinct()
                .forEach(store.workerReservations()::drainWorkerReservation);
        sendDrain(connected);
        return Optional.of(Map.of("workerId", workerId, "draining", true));
    }

    synchronized Deletion deleteWorker(String workerId) {
        if (connectionsByWorker.containsKey(workerId)) {
            return Deletion.ACTIVE;
        }
        // Submissions happen only under this monitor, so after the flush no status write can recreate the row.
        workerWriter.flush(workerId);
        if (!store.deleteOfflineWorker(workerId)) {
            return store.listWorkers().stream().anyMatch(worker -> workerId.equals(worker.workerId()))
                    ? Deletion.ACTIVE : Deletion.MISSING;
        }
        latestWorkerRows.remove(workerId);
        eventHub.publish("worker.deleted", null, null, workerId, Map.of());
        return Deletion.DELETED;
    }

    public List<WorkerRecord> listWorkers() {
        // Snapshot the unwritten rows before reading the store; see latestWorkerRows. Store I/O stays outside the monitor.
        Map<String, WorkerRecord> unwritten = Map.copyOf(latestWorkerRows);
        List<WorkerRecord> rows = currentWorkerRows(unwritten, store.listWorkers());
        rows = store.withReservationStatus(rows);
        synchronized (this) {
            return rows.stream().map(worker -> {
                var connections = connectionsByWorker.get(worker.workerId());
                if (connections == null) {
                    return worker;
                }
                int slots = (int) connections.stream().map(conn -> conn.overflowSlot).distinct().count();
                var active = connections.stream().map(conn -> conn.activePartitionId).filter(Objects::nonNull).toList();
                return worker.withSlots(slots, active);
            }).toList();
        }
    }

    /**
     * Overlays unwritten worker rows, snapshot from {@link #latestWorkerRows} before {@code stored} was read, on the
     * stored rows, adding workers not written yet.
     */
    private static List<WorkerRecord> currentWorkerRows(Map<String, WorkerRecord> unwritten, List<WorkerRecord> stored) {
        Map<String, WorkerRecord> rows = new LinkedHashMap<>();
        stored.forEach(row -> rows.put(row.workerId(), row));
        rows.putAll(unwritten);
        List<WorkerRecord> merged = new ArrayList<>(rows.values());
        merged.sort(Comparator.comparingLong(WorkerRecord::registeredAt));
        return merged;
    }

    /** Summaries of the failed tests' output saved for the session; empty for an unknown session. */
    public List<TestLogRecord> listTestLogs(String sessionId) {
        return store.listTestLogs(sessionId);
    }

    /** A failed test's saved output, by the id of its test execution record. */
    public Optional<TestLogRecord> findTestLog(String sessionId, String executionId) {
        return store.findTestLog(sessionId, executionId);
    }

    /** Only a failed test's output is saved, whatever its state, so the UI can say why there is no text. */
    private static FailureOutput failureOutputOf(WorkerTestEventPayload event) {
        return event.status() == TestOutcomeStatus.FAILED ? event.output() : null;
    }

    public List<TestHistorySummary> listTestHistory(int limit) {
        return store.listTestHistory(limit);
    }

    public List<TestHistoryRun> listTestHistoryRuns(String scope, String workUnitKey, String className,
                                                   String testName, int limit) {
        return store.listTestHistoryRuns(scope, workUnitKey, className, testName, limit);
    }

    public Map<String, Long> findHistoricalDurations(List<String> testKeys, int limit) {
        return findHistoricalDurations(testKeys, limit, null);
    }

    public Map<String, Long> findHistoricalDurations(List<String> testKeys, int limit, String historyScope) {
        if (testKeys == null || testKeys.isEmpty()) {
            return Map.of();
        }
        List<String> keys = testKeys.stream()
                .filter(Objects::nonNull)
                .filter(key -> !key.isBlank())
                .distinct()
                .toList();
        int recentLimit = limit <= 0 ? 10 : Math.min(limit, 100);
        return store.findHistoricalDurationsMs(keys, recentLimit, historyScope);
    }

    public UsageSampleRecord sampleUsageNow() {
        long now;
        UsageSampleRecord sample;
        synchronized (this) {
            var snapshot = new UsageSampleBuilder(pools.ordered());
            for (var connections : connectionsByWorker.values()) {
                WorkerConnection worker = displayedWorker(connections);
                snapshot.addWorker(worker.pool, worker.capabilities, worker.utilized());
            }
            for (PartitionRuntime partition : partitions.values()) {
                var owner = sessions.get(partition.record.sessionId());
                snapshot.addPartition(partition.record, owner == null ? null : owner.selectedPoolId);
            }
            now = now();
            sample = snapshot.build(now);
        }
        store.recordUsageSample(sample, now - config.usageRetentionMs());
        return sample;
    }

    public HistoricalUsageResponse queryHistoricalUsage(String window, String filterCsv) {
        String selected = window == null ? "1h" : window;
        long now = now();
        long from = HistoricalUsageAggregator.window(selected).from(now);
        var filter = DistributionSettings.parseStrictCapabilitiesCsv(filterCsv);
        List<AgentPoolRecord> current;
        synchronized (this) {
            current = pools.ordered();
        }
        return HistoricalUsageAggregator.aggregate(selected, now, filter, store.listUsageSamples(from, now), current);
    }

    public record CreatedAgentPool(AgentPoolSummary pool, GeneratedRegistrationKey generatedKey) {
    }

    public record AgentPoolDetail(AgentPoolSummary pool, List<RegistrationKeyRecord> registrationKeys) {
    }

    public synchronized List<AgentPoolSummary> listAgentPools() {
        return pools.ordered().stream().map(this::summarize).toList();
    }

    public Optional<AgentPoolDetail> getAgentPoolDetail(String poolId) {
        AgentPoolSummary live;
        synchronized (this) {
            AgentPoolRecord pool = pools.get(poolId);
            if (pool == null) {
                return Optional.empty();
            }
            // Connection counts come from in-memory state; key counts are filled in after the store read.
            live = summarize(pool, List.of());
        }
        var keys = keyMetadata(poolId);
        int activeKeys = (int) keys.stream().filter(k -> k.revokedAt() == null).count();
        var summary = new AgentPoolSummary(live.poolId(), live.displayName(), live.capabilities(), live.priorityOrder(),
                live.connectedWorkers(), live.busyWorkers(), live.idleWorkers(), activeKeys, live.createdAt(), live.updatedAt(),
                live.splitAheadWorkers(), live.provisioningRevision(), live.maxConcurrentWorkers(), live.providerId(), live.maxSlotsPerWorker(),
                live.minWorkers(), live.maxWorkers());
        return Optional.of(new AgentPoolDetail(summary, keys));
    }

    private AgentPoolSummary summarize(AgentPoolRecord pool) {
        return summarize(pool, keyMetadata(pool.poolId()));
    }

    private AgentPoolSummary summarize(AgentPoolRecord pool, List<RegistrationKeyRecord> keys) {
        int connected = 0;
        int busy = 0;
        int idle = 0;
        for (var connections : connectionsByWorker.values()) {
            WorkerConnection worker = displayedWorker(connections);
            if (worker.inPool(pool.poolId())) {
                connected++;
                if (worker.utilized()) {
                    busy++;
                }
                if (worker.state == WorkerState.IDLE) {
                    idle++;
                }
            }
        }
        int activeKeys = (int) keys.stream().filter(k -> k.revokedAt() == null).count();
        return new AgentPoolSummary(pool.poolId(), pool.displayName(), pool.capabilities(), pool.priorityOrder(),
                connected, busy, idle, activeKeys, pool.createdAt(), pool.updatedAt(), pool.splitAheadWorkers(), pool.provisioningRevision(), pool.maxConcurrentWorkers(), pool.providerId(), pool.maxSlotsPerWorker(),
                pool.minWorkers(), pool.maxWorkers());
    }

    /**
     * How many workers an independent pool needs right now; empty for an unknown pool.
     *
     * @throws JdbcAccountStore.Conflict if the pool is on-demand or has no worker limits
     */
    synchronized Optional<PoolDemand> poolDemand(String poolId) {
        AgentPoolRecord requested = pools.get(poolId);
        if (requested == null) {
            return Optional.empty();
        }
        if (requested.provisioningRevision() != null) {
            throw new JdbcAccountStore.Conflict("On-demand pools start their own workers and have no demand to read");
        }
        if (requested.minWorkers() == null || requested.maxWorkers() == null) {
            throw new JdbcAccountStore.Conflict("Set minimum and maximum workers on this pool first");
        }
        // Waiting work is shared out among all independent pools, so the answer for one needs all of them.
        long now = now();
        // Sorted by worker ID, so the result does not depend on map order.
        var connectedWorkers = new TreeMap<>(connectionsByWorker).values();
        List<PoolDemandCalculator.Pool> independent = pools.ordered().stream()
                .filter(pool -> pool.provisioningRevision() == null).map(pool -> demandInput(pool, connectedWorkers, now)).toList();
        // The batches of one loan are held back from the same workers. Compare loans by identity: they hold long lists.
        Map<Loan, Set<String>> heldBack = new IdentityHashMap<>();
        List<PoolDemandCalculator.Waiting> waiting = new ArrayList<>();
        for (PartitionRuntime partition : partitions.values()) {
            var session = sessions.get(partition.record.sessionId());
            if (partition.record.state() == PartitionState.PENDING && session != null && session.selectedPoolId == null) {
                Set<String> heldBackFrom = partition.loan == null ? Set.of()
                        : heldBack.computeIfAbsent(partition.loan, loan -> heldBackFrom(loan, connectedWorkers, now));
                waiting.add(new PoolDemandCalculator.Waiting(partition.record.requiredCapabilities(), partition.isolated,
                        heldBackFrom));
            }
        }
        return Optional.of(PoolDemandCalculator.calculate(independent, waiting).get(poolId));
    }

    private PoolDemandCalculator.Pool demandInput(AgentPoolRecord pool,
            Collection<List<WorkerConnection>> connectedWorkers, long now) {
        int running = 0;
        var reported = reportedByPool.get(pool.poolId());
        boolean newestIsConnected = false;
        List<PoolDemandCalculator.Worker> available = new ArrayList<>();
        for (var connections : connectedWorkers) {
            if (!displayedWorker(connections).inPool(pool.poolId())) {
                continue;
            }
            running += (int) connections.stream().filter(conn -> conn.activePartitionId != null).count();
            if (connections.stream().noneMatch(conn -> conn.state == WorkerState.DRAINING)) {
                newestIsConnected |= connections.stream()
                        .anyMatch(conn -> CapabilityMatcher.builtIns(conn.capabilities).equals(reported));
                available.add(new PoolDemandCalculator.Worker(connections.getFirst().workerId,
                        connections.stream().anyMatch(SessionCoordinator::slotOccupied), !allowsIsolatedWork(connections),
                        freeSlots(connections, now),
                        requirements -> connections.stream().anyMatch(conn -> eligible(conn, requirements, now))));
            }
        }
        return new PoolDemandCalculator.Pool(pool, reported, newestIsConnected, running, available);
    }

    /** IDs of workers that could take other work now, but not the batches of this loan. */
    private Set<String> heldBackFrom(Loan loan, Collection<List<WorkerConnection>> connectedWorkers, long now) {
        if (!loan.unfinished()) {
            return Set.of();
        }
        Set<String> workerIds = new HashSet<>();
        for (var connections : connectedWorkers) {
            var free = connections.stream().filter(conn -> available(conn, Map.of(), now)).toList();
            if (!free.isEmpty() && free.stream().noneMatch(conn -> loan.admits(conn, connections))) {
                workerIds.add(free.getFirst().workerId);
            }
        }
        return workerIds;
    }

    /** Slots of one worker that could take more work now, counting a reconnected slot once. */
    private int freeSlots(List<WorkerConnection> connections, long now) {
        if (connections.stream().noneMatch(conn -> !conn.overflowSlot && available(conn, Map.of(), now))) {
            return connections.stream().anyMatch(conn -> conn.overflowSlot && available(conn, Map.of(), now)) ? 1 : 0;
        }
        // The second slot opens once the free first slot has work, so an idle worker offers both.
        boolean second = connections.stream().anyMatch(conn -> conn.overflowSlot && eligible(conn, Map.of(), now))
                && connections.stream().noneMatch(conn -> conn.overflowSlot && slotOccupied(conn));
        return second ? 2 : 1;
    }

    private void rememberReported(AgentPoolRecord pool, Map<String, String> capabilities) {
        if (pool != null && pool.provisioningRevision() == null) {
            reportedByPool.put(pool.poolId(), CapabilityMatcher.builtIns(capabilities));
        }
    }

    /** Keeps only what the pool's newest staying worker reported; without one, a new worker is assumed to match. */
    private void forgetDepartedWorkers(AgentPoolRecord pool) {
        reportedByPool.remove(pool.poolId());
        rememberNewestStayingWorker(pool.poolId());
    }

    /**
     * Remembers the pool's newest worker that is neither draining nor short of a capability the pool declares, since
     * no new worker could join like that one. Without such a worker, what is remembered stays as it is.
     */
    private void rememberNewestStayingWorker(String poolId) {
        AgentPoolRecord pool = poolId == null ? null : pools.get(poolId);
        if (pool == null) {
            return;
        }
        workersInPool(poolId).stream()
                .filter(conn -> conn.state != WorkerState.DRAINING
                        && CapabilityMatcher.matches(pool.capabilities(), conn.capabilities))
                .max(Comparator.comparingLong(conn -> conn.connectedAt))
                .ifPresent(conn -> rememberReported(pool, conn.capabilities));
    }

    synchronized CreatedAgentPool createManagedPool(String name, Map<String, String> capabilities, int headroom,
            org.citrusframework.distribution.store.JdbcWorkerReservationStore.Configuration binding) {
        var pool = pools.newPool(name, capabilities, headroom, null, WorkerLimits.NONE, now());
        store.insertAgentPool(pool, null, binding);
        pools.reload();
        poolUpdated(pool.poolId());
        return new CreatedAgentPool(summarize(pools.get(pool.poolId())), null);
    }

    /**
     * The capabilities the pool declares in the database, {@code null} for an unknown pool. A save that omits
     * capabilities keeps these. They are read from committed state rather than the in-memory registry, which can lag
     * behind a committed save whose refresh failed, so a retry cannot restore a superseded declaration.
     */
    synchronized Map<String, String> poolCapabilities(String id) {
        return store.findAgentPool(id).map(AgentPoolRecord::capabilities).orElse(null);
    }

    synchronized long configurePool(String id, long expectedRevision, org.citrusframework.distribution.store.JdbcWorkerReservationStore.Configuration binding) {
        var pool = pools.get(id);
        if (pool == null) throw new IllegalArgumentException("Unknown worker pool: " + id);
        if (pool.provisioningRevision() == null || !binding.providerId().equals(pool.providerId())) {
            throw new JdbcAccountStore.Conflict("Create a new pool to use a different worker source.");
        }
        CapabilityMatcher.validateCapabilities(binding.capabilities());
        long revision = store.workerReservations().configurePool(id, expectedRevision, binding, now());
        pools.reload();
        poolUpdated(id);
        return revision;
    }

    public synchronized CreatedAgentPool createAgentPool(String displayName, Map<String, String> capabilities,
                                                         boolean generateKey, String keyDescription) {
        return createAgentPool(displayName, capabilities, 0, generateKey, keyDescription);
    }

    public synchronized CreatedAgentPool createAgentPool(String displayName, Map<String, String> capabilities,
                                                         int splitAheadWorkers, boolean generateKey,
                                                         String keyDescription) {
        return createAgentPool(displayName, capabilities, splitAheadWorkers, null, generateKey, keyDescription);
    }

    synchronized CreatedAgentPool createAgentPool(String displayName, Map<String, String> capabilities,
                                                  int splitAheadWorkers, Integer maxSlotsPerWorker,
                                                  boolean generateKey, String keyDescription) {
        return createAgentPool(displayName, capabilities, splitAheadWorkers, maxSlotsPerWorker, WorkerLimits.NONE,
                generateKey, keyDescription);
    }

    synchronized CreatedAgentPool createAgentPool(String displayName, Map<String, String> capabilities,
                                                  int splitAheadWorkers, Integer maxSlotsPerWorker, WorkerLimits limits,
                                                  boolean generateKey, String keyDescription) {
        long now = now();
        AgentPoolRecord pool = pools.newPool(displayName, capabilities, splitAheadWorkers, maxSlotsPerWorker, limits, now);
        var key = generateKey ? AgentPoolRegistry.issueKey(pool.poolId(), keyDescription, now) : null;
        pools.insert(pool, key);
        poolUpdated(pool.poolId());
        return new CreatedAgentPool(summarize(pool), key == null ? null : key.generated());
    }

    synchronized CreatedAgentPool createDelegatedPool(String name, Map<String,String> capabilities, int headroom,
                                                      Integer maxSlotsPerWorker, WorkerLimits limits, String bearer, org.citrusframework.distribution.store.JdbcProvisionerStore grants) {
        var proposed = pools.newPool(name,capabilities,headroom,maxSlotsPerWorker,limits,now());
        String id = grants.bind(bearer,proposed);
        pools.reload();
        poolUpdated(id);
        return new CreatedAgentPool(summarize(pools.get(id)),null);
    }

    public Optional<AgentPoolSummary> updateAgentPool(String poolId, String displayName,
                                                      Map<String, String> capabilities) {
        return updateAgentPool(poolId, displayName, capabilities, null);
    }

    public synchronized Optional<AgentPoolSummary> updateAgentPool(String poolId, String displayName,
                                                                    Map<String, String> capabilities,
                                                                    Integer splitAheadWorkers) {
        return updateAgentPool(poolId, displayName, capabilities, splitAheadWorkers, false, null);
    }

    synchronized Optional<AgentPoolSummary> updateAgentPool(String poolId, String displayName,
            Map<String, String> capabilities, Integer splitAheadWorkers, boolean setSlots, Integer maxSlotsPerWorker) {
        return updateAgentPool(poolId, displayName, capabilities, splitAheadWorkers, setSlots, maxSlotsPerWorker,
                UnaryOperator.identity());
    }

    synchronized Optional<AgentPoolSummary> updateAgentPool(String poolId, String displayName,
            Map<String, String> capabilities, Integer splitAheadWorkers, boolean setSlots, Integer maxSlotsPerWorker,
            UnaryOperator<WorkerLimits> limits) {
        AgentPoolRecord previous = pools.get(poolId);
        if (previous == null) {
            return Optional.empty();
        }
        long now = now();
        if (previous.provisioningRevision() != null && capabilities != null
                && !capabilities.equals(previous.capabilities())) {
            throw new IllegalArgumentException("Edit an on-demand pool's capabilities in its provisioning settings");
        }
        if (previous.provisioningRevision() != null && maxSlotsPerWorker != null) {
            throw new IllegalArgumentException("Set managed worker slots in the provisioning configuration");
        }
        // Applied to the current values here, under the lock, so concurrent edits cannot combine into one limit.
        WorkerLimits updatedLimits = limits.apply(new WorkerLimits(previous.minWorkers(), previous.maxWorkers()));
        if (previous.provisioningRevision() != null) {
            updatedLimits.requireNoneForOnDemandPool();
        }
        AgentPoolRecord updated = pools.update(previous, displayName, capabilities, splitAheadWorkers,
                setSlots ? maxSlotsPerWorker : previous.maxSlotsPerWorker(), updatedLimits, now);
        var affected = workersInPool(poolId);
        for (WorkerConnection conn : affected) {
            if (conn.expiredWarning(now) == null) {
                conn.pool = updated;
                if (CapabilityMatcher.matches(updated.capabilities(), conn.capabilities)) {
                    conn.warnings.remove(WorkerWarningCode.POOL_CAPABILITY_MISMATCH);
                } else {
                    conn.warn(WorkerWarningCode.POOL_CAPABILITY_MISMATCH, "Worker no longer meets pool capabilities",
                            now, config.poolDriftGraceMs());
                }
            }
        }
        for (WorkerConnection conn : affected) {
            if (!expireWarning(conn, now)) {
                persistWorker(conn);
            }
        }
        forgetDepartedWorkers(updated);
        poolUpdated(poolId);
        dispatchPendingPartitions();
        return Optional.of(summarize(updated));
    }

    public synchronized boolean deleteAgentPool(String poolId) {
        if (!pools.delete(poolId)) {
            return false;
        }
        reportedByPool.remove(poolId);
        long now = now();
        var affected = workersInPool(poolId);
        affected.forEach(conn -> conn.warn(WorkerWarningCode.POOL_DELETED, "Agent pool was deleted",
                now, config.poolDriftGraceMs()));
        affected.forEach(this::persistWorker);
        eventHub.publish("pool.deleted", null, null, null, Map.of("poolId", poolId));
        return true;
    }

    public synchronized List<AgentPoolSummary> reorderAgentPools(List<String> orderedPoolIds) {
        pools.reorder(orderedPoolIds, now());
        for (WorkerConnection conn : workers.values()) {
            if (conn.pool != null && pools.get(conn.pool.poolId()) != null) {
                conn.pool = pools.get(conn.pool.poolId());
            }
        }
        orderedPoolIds.forEach(this::poolUpdated);
        dispatchPendingPartitions();
        return listAgentPools();
    }

    private void poolUpdated(String poolId) {
        eventHub.publish("pool.updated", null, null, null, Map.of("poolId", poolId));
    }

    public synchronized Optional<GeneratedRegistrationKey> generateRegistrationKey(String poolId, String description) {
        if (pools.get(poolId) == null) {
            return Optional.empty();
        }
        var key = AgentPoolRegistry.issueKey(poolId, description, now());
        store.insertRegistrationKey(key.stored());
        poolUpdated(poolId);
        return Optional.of(key.generated());
    }

    private List<RegistrationKeyRecord> keyMetadata(String poolId) {
        return store.listRegistrationKeys(poolId).stream().map(StoredRegistrationKey::metadata).toList();
    }

    public Optional<List<RegistrationKeyRecord>> listRegistrationKeys(String poolId) {
        AgentPoolRecord pool;
        synchronized (this) {
            pool = pools.get(poolId);
        }
        return Optional.ofNullable(pool).map(p -> keyMetadata(p.poolId()));
    }

    public synchronized Optional<RegistrationKeyRecord> revokeRegistrationKey(String poolId, String keyId) {
        if (!store.revokeRegistrationKey(poolId, keyId, now())) {
            return Optional.empty();
        }
        var key = store.findRegistrationKey(keyId).orElseThrow().metadata();
        var affected = workersInPool(poolId).stream().filter(conn -> conn.key.metadata().keyId().equals(keyId)).toList();
        affected.forEach(conn -> conn.warn(WorkerWarningCode.KEY_REVOKED, "Registration key was revoked",
                key.revokedAt(), config.keyRevocationGraceMs()));
        affected.forEach(this::persistWorker);
        poolUpdated(poolId);
        return Optional.of(key);
    }

    private List<WorkerConnection> workersInPool(String poolId) {
        return workers.values().stream().filter(conn -> conn.inPool(poolId)).toList();
    }

    private long now() {
        return config.clock().getAsLong();
    }

    public void registerWorker(String connectionId, WorkerRegisterPayload payload, Consumer<WorkerWsMessage> sender) {
        registerWorker(connectionId, payload, sender, () -> { });
    }

    public synchronized void registerWorker(String connectionId, WorkerRegisterPayload payload,
                                            Consumer<WorkerWsMessage> sender, Runnable closer) {
        register(connectionId, null, payload, sender, closer);
    }

    record WorkerBinding(String poolId, String keyId) {}

    synchronized Optional<WorkerBinding> verifyWorkerUpgrade(String poolId, String keyId, String secret) {
        if (poolId == null || keyId == null || secret == null || pools.get(poolId) == null) {
            return Optional.empty();
        }
        return store.findRegistrationKey(keyId)
                .filter(k -> poolId.equals(k.metadata().poolId()) && k.metadata().revokedAt() == null)
                .filter(k -> RegistrationKeyCrypto.verifySecret(secret, k.keyHash()))
                .map(k -> new WorkerBinding(poolId, keyId));
    }

    Map<String, String> exchangeWorkerIdentity(WorkerBinding binding, String reservationId, String assertion) {
        var ledger = store.workerReservations();
        var slot = ledger.outstanding().stream().filter(s -> s.reservation().reservationId().equals(reservationId)
                && s.reservation().poolId().equals(binding.poolId()) && s.dispatchClaimed() && !s.releaseRequested()
                && binding.keyId().equals(s.reservation().settings().get("registrationKeyId")))
                .findFirst().orElseThrow(JdbcBrowserSessionStore.Forbidden::new);
        var lookup = new org.citrusframework.distribution.provisioning.WorkerReservation.Lookup(slot.reservation(), slot.handle());
        ledger.handshake(reservationId, false, now());
        var identity = providers.require(slot.providerId()).verifyIdentity(lookup, assertion).orElseThrow(() -> {
            ledger.handshake(reservationId, true, now());
            return new JdbcBrowserSessionStore.Forbidden();
        });
        var secret = RegistrationKeyCrypto.generateSecret().secretKey();
        long now = now();
        if (!ledger.authorizeRegistration(reservationId, binding.poolId(), identity.handle(), identity.attempt(),
                org.citrusframework.distribution.auth.SessionService.digest(secret),
                Math.min(now + 60_000, identity.expiresAt().toEpochMilli()), now)) throw new JdbcBrowserSessionStore.Forbidden();
        return Map.of("sessionId", slot.reservation().sessionId(), "registrationCredential", secret,
                "maxSlotsPerWorker", slot.reservation().settings().getOrDefault("maxSlotsPerWorker", "1"));
    }

    synchronized void reconnectBoundWorker(String connectionId, WorkerBinding binding, WorkerRegisterPayload reg,
            org.citrusframework.distribution.model.WorkerReconnectPayload resume, Consumer<WorkerWsMessage> sender, Runnable closer) {
        if (resume == null || reg == null || resume.reconnectSecret() == null || reg.reconnectVerifier() == null
                || !reg.reconnectVerifier().matches("[0-9a-f]{64}") || !RegistrationKeyCrypto.verifySecret(resume.reconnectSecret(), reg.reconnectVerifier())
                || !Objects.equals(resume.reservationId(), reg.reservationId()) || !Objects.equals(resume.sessionId(), reg.sessionId())
                || !Objects.equals(resume.workerId(), reg.workerId()) || !binding.poolId().equals(reg.poolId())) {
            reject(null, sender, closer, RegistrationFailure.INVALID_REGISTRATION_KEY);
            return;
        }
        register(connectionId, binding, reg, sender, closer, true);
    }

    synchronized void registerBoundWorker(String connectionId, WorkerBinding binding, WorkerRegisterPayload payload,
                                         Consumer<WorkerWsMessage> sender, Runnable closer) {
        if (payload.registrationKey() != null || (payload.poolId() != null && !binding.poolId().equals(payload.poolId()))) {
            reject(payload.workerId(), sender, closer, RegistrationFailure.INVALID_REGISTRATION_KEY);
            return;
        }
        register(connectionId, binding, payload, sender, closer);
    }

    private void register(String connectionId, WorkerBinding binding, WorkerRegisterPayload payload,
                          Consumer<WorkerWsMessage> sender, Runnable closer) {
        register(connectionId, binding, payload, sender, closer, false);
    }

    private void register(String connectionId, WorkerBinding binding, WorkerRegisterPayload payload,
                          Consumer<WorkerWsMessage> sender, Runnable closer, boolean reconnect) {
        String workerId = payload.workerId() != null && !payload.workerId().isBlank()
                ? payload.workerId()
                : "worker-" + connectionId.substring(0, Math.min(8, connectionId.length()));
        if (workers.containsKey(connectionId)) {
            terminate(workers.get(connectionId), RegistrationFailure.ALREADY_REGISTERED);
            return;
        }
        if (workerId.length() > 128 || (payload.host() != null && payload.host().length() > 255)) {
            reject(workerId, sender, closer, RegistrationFailure.INVALID_WORKER_METADATA);
            return;
        }
        if (!ProtocolVersion.matchesWorker(payload.protocolVersion())) {
            // Checked first: nothing else in the message can be trusted from a part speaking another protocol.
            String message = ProtocolVersion.mismatch(Integer.toString(ProtocolVersion.WORKER), ProtocolVersion.releaseVersion(),
                    "worker", Objects.toString(payload.protocolVersion(), null), payload.version());
            LOG.warn("Refused worker {}: {}", workerId.replaceAll("[\\p{Cc}\\p{Zl}\\p{Zp}]", " "), message);
            if (binding != null && payload.reservationId() != null) {
                // The build waiting for this worker learns the reason now, not at its startup timeout.
                store.workerReservations().refuseProtocol(binding.poolId(), payload, now());
            }
            reject(workerId, sender, closer, ProtocolVersion.MISMATCH_CODE, message);
            return;
        }
        String poolId = binding == null ? payload.poolId() : binding.poolId();
        AgentPoolRecord pool = null;
        StoredRegistrationKey key = null;
        RegistrationFailure failure = null;
        if (poolId == null || poolId.isBlank()) {
            if (config.requireAgentPool()) {
                failure = RegistrationFailure.POOL_REQUIRED;
            }
        } else if ((pool = pools.get(poolId)) == null) {
            failure = RegistrationFailure.POOL_NOT_FOUND;
        } else {
            key = binding != null ? store.findRegistrationKey(binding.keyId())
                    .filter(k -> poolId.equals(k.metadata().poolId())).orElse(null) : store.listRegistrationKeys(poolId).stream()
                    .filter(k -> RegistrationKeyCrypto.verifySecret(payload.registrationKey(), k.keyHash()))
                    .findFirst().orElse(null);
            if (key == null) {
                failure = RegistrationFailure.INVALID_REGISTRATION_KEY;
            } else if (key.metadata().revokedAt() != null) {
                failure = RegistrationFailure.REVOKED_REGISTRATION_KEY;
            } else if (pool.provisioningRevision() == null && !CapabilityMatcher.matches(pool.capabilities(), payload.capabilities())) {
                failure = RegistrationFailure.MISSING_POOL_CAPABILITIES;
            }
        }
        boolean managed = pool != null && pool.provisioningRevision() != null;
        if ((managed && (binding == null || payload.reservationId() == null))
                || (!managed && (payload.reservationId() != null || payload.sessionId() != null))) {
            failure = RegistrationFailure.INVALID_REGISTRATION_KEY;
        }
        if (failure != null) {
            reject(workerId, sender, closer, failure);
            return;
        }
        var conn = new WorkerConnection(connectionId, workerId, payload, pool, key, now(), sender, closer);
        if (managed) {
            var placement = store.workerReservations().placement(payload.sessionId());
            if (placement == null || !binding.keyId().equals(placement.config().settings().getOrDefault("registrationKeyId", binding.keyId()))) {
                reject(workerId, sender, closer, RegistrationFailure.INVALID_REGISTRATION_KEY);
                return;
            }
            var ledger = store.workerReservations();
            var admission = reconnect ? ledger.reconnect(poolId, payload, payload.reconnectVerifier(), now()) : null;
            if (admission == null) admission = ledger.register(poolId, payload, now());
            if (admission == null) {
                reject(workerId, sender, closer, RegistrationFailure.INVALID_REGISTRATION_KEY);
                return;
            }
            conn.boundSession = payload.sessionId();
            conn.reservationId = payload.reservationId();
            conn.origin = admission.providerId();
            conn.generation = admission.generation();
            conn.recoveryOnly = admission.recoveryOnly();
            if (admission.draining()) {
                conn.state = WorkerState.DRAINING;
            }
            for (var old : List.copyOf(workers.values())) {
                if (!conn.reservationId.equals(old.reservationId)) {
                    continue;
                }
                if (old.state == WorkerState.DRAINING) {
                    conn.state = WorkerState.DRAINING;
                }
                if (conn.overflowSlot == old.overflowSlot) {
                    old.closer.run();
                    handleWorkerDisconnect(old.connectionId);
                }
            }
        } else if ("local".equals(payload.origin())) {
            conn.origin = "local";
        }
        workers.put(connectionId, conn);
        connectionsByWorker.computeIfAbsent(workerId, id -> new ArrayList<>()).add(conn);
        try {
            persistWorker(conn);
            if (key != null) {
                store.touchRegistrationKeyUsage(key.metadata().keyId(), conn.connectedAt, workerId);
                poolUpdated(poolId);
            }
        } catch (RuntimeException e) {
            handleWorkerDisconnect(connectionId);
            throw e;
        }
        rememberReported(pool, conn.capabilities);
        // Capabilities: event batches, and captured output in test events and test log blob uploads.
        Map<String, Object> acknowledgement = pool == null
                ? Map.of("workerId", workerId, WorkerWsMessage.TEST_EVENTS, true, WorkerWsMessage.TEST_OUTPUT, true)
                : Map.of("workerId", workerId, "poolId", pool.poolId(), WorkerWsMessage.TEST_EVENTS, true,
                        WorkerWsMessage.TEST_OUTPUT, true);
        if (pool != null && !managed && pool.maxSlotsPerWorker() != null) {
            acknowledgement = new LinkedHashMap<>(acknowledgement);
            acknowledgement.put("maxSlotsPerWorker", pool.maxSlotsPerWorker());
        }
        if (binding != null) {
            acknowledgement = new LinkedHashMap<>(acknowledgement);
            var secret = RegistrationKeyCrypto.generateSecret();
            conn.transferHash = secret.sha256Hex();
            conn.transferExpiry = now() + TRANSFER_LIFETIME_MS;
            if (managed) acknowledgement.put("generation", conn.generation);
            acknowledgement.put("connectionCredential", "ctdw_" + connectionId + "." + secret.secretKey());
        }
        acknowledgement = new LinkedHashMap<>(acknowledgement);
        acknowledgement.put("protocolVersion", ProtocolVersion.WORKER);
        acknowledgement.put("version", ProtocolVersion.releaseVersion());
        sender.accept(new WorkerWsMessage(WorkerWsMessage.WORKER_REGISTERED, acknowledgement));
        if (managed && reconnect) {
            var cancelled = store.workerReservations().borrowedCancellation(conn.reservationId, conn.overflowSlot);
            if (cancelled != null) {
                conn.cancelledSessionId = cancelled.sessionId();
                conn.cancelledPartitionId = cancelled.partitionId();
                conn.cancelledAttempt = cancelled.attempt();
                if (conn.state == WorkerState.IDLE) conn.state = WorkerState.BUSY;
                persistWorker(conn);
                sendPartitionCancel(conn);
            }
        }
        if (conn.state == WorkerState.DRAINING) {
            conn.drainDeliveryPending = true;
            sendDrain(List.of(conn));
        }
        eventHub.publish("worker.registered", null, null, workerId, Map.of("host", conn.host,
                "capabilities", conn.capabilities));
        dispatchPendingPartitions();
    }

    record Transfer(String connectionId, String sessionId, String partitionId, int attempt) {}

    synchronized Transfer workerTransfer(String token, String method, String path) {
        int split = token.indexOf('.');
        WorkerConnection conn = split > 5 && token.startsWith("ctdw_") ? workers.get(token.substring(5, split)) : null;
        if (conn == null || conn.transferHash == null || !RegistrationKeyCrypto.verifySecret(token.substring(split + 1), conn.transferHash)
                || now() >= conn.transferExpiry || conn.expiredWarning(now()) != null) {
            throw new JdbcBrowserSessionStore.Unauthorized();
        }
        PartitionRuntime partition = conn.activePartitionId == null ? null : partitions.get(conn.activePartitionId);
        if (partition == null || !conn.connectionId.equals(partition.activeConnectionId)) {
            throw new JdbcBrowserSessionStore.Forbidden();
        }
        var transfer = new Transfer(conn.connectionId, partition.record.sessionId(), partition.record.partitionId(), partition.record.attempt());
        if (method.equals("POST") && path.equals("/api/v1/cache/missing")) return transfer;
        String digest = path.substring(path.lastIndexOf('/') + 1);
        if (digest.matches("[0-9a-f]{64}")) {
            if (method.equals("PUT") && path.equals("/api/v1/sessions/" + transfer.sessionId() + "/test-log-blobs/" + digest)) {
                return transfer;
            }
            if (path.equals("/api/v1/cache/blobs/" + digest)) {
                if (method.equals("PUT") && transfer.equals(conn.outputAssignment) && conn.declaredOutputs.contains(digest)) {
                    return transfer;
                }
                if (method.equals("GET") && partition.needsFile(digest)) {
                    return transfer;
                }
            }
        }
        throw new JdbcBrowserSessionStore.Forbidden();
    }

    synchronized void checkTransfer(Transfer transfer) {
        WorkerConnection conn = workers.get(transfer.connectionId());
        if (conn == null || now() >= conn.transferExpiry || conn.expiredWarning(now()) != null) {
            throw new JdbcBrowserSessionStore.Unauthorized();
        }
        var partition = partitions.get(transfer.partitionId());
        if (!transfer.partitionId().equals(conn.activePartitionId) || partition == null ||
                !transfer.connectionId().equals(partition.activeConnectionId) || partition.record.attempt() != transfer.attempt()) {
            throw new JdbcBrowserSessionStore.Forbidden();
        }
    }

    synchronized List<String> declareWorkerOutputs(Transfer transfer, List<String> digests) {
        checkTransfer(transfer);
        WorkerConnection conn = workers.get(transfer.connectionId());
        digests.forEach(org.citrusframework.distribution.cache.BlobCacheDirectory::validateDigest);
        if (!transfer.equals(conn.outputAssignment)) {
            conn.outputAssignment = transfer;
            conn.declaredOutputs.clear();
        }
        conn.declaredOutputs.addAll(digests);
        // A worker must supply the bytes even when an unrelated run has cached the same digest.
        return digests;
    }

    private void renew(WorkerConnection conn, WorkerRenewPayload renewal) {
        boolean identityMatches = renewal != null && conn.workerId.equals(renewal.workerId())
                && Objects.equals(conn.poolId(), renewal.poolId());
        if (!identityMatches || (conn.transferHash != null ? renewal.registrationKey() != null : !conn.matchesRenewalKey(renewal.registrationKey()))) {
            terminate(conn, RegistrationFailure.INVALID_REGISTRATION_KEY);
            return;
        }
        if (conn.transferHash != null && conn.warnings.containsKey(WorkerWarningCode.KEY_REVOKED)
                && conn.activePartitionId != null && conn.expiredWarning(now()) == null) {
            conn.transferExpiry = Math.min(now() + TRANSFER_LIFETIME_MS,
                    conn.warnings.get(WorkerWarningCode.KEY_REVOKED).disconnectAt());
            return;
        }
        if (conn.warnings.containsKey(WorkerWarningCode.KEY_REVOKED)) {
            terminate(conn, RegistrationFailure.REVOKED_REGISTRATION_KEY);
            return;
        }
        if (conn.key != null && !conn.warnings.containsKey(WorkerWarningCode.POOL_DELETED)) {
            var current = store.findRegistrationKey(conn.key.metadata().keyId());
            if (current.isEmpty() || !current.get().metadata().poolId().equals(conn.poolId())) {
                terminate(conn, RegistrationFailure.INVALID_REGISTRATION_KEY);
                return;
            }
            if (current.get().metadata().revokedAt() != null) {
                terminate(conn, RegistrationFailure.REVOKED_REGISTRATION_KEY);
                return;
            }
            store.touchRegistrationKeyUsage(conn.key.metadata().keyId(), now(), conn.workerId);
            poolUpdated(conn.poolId());
        }
        conn.transferExpiry = now() + TRANSFER_LIFETIME_MS;
        conn.sender.accept(new WorkerWsMessage(WorkerWsMessage.WORKER_RENEWED, Map.of("workerId", conn.workerId)));
    }

    private enum RegistrationFailure {
        POOL_REQUIRED("An agent pool is required"),
        POOL_NOT_FOUND("Agent pool does not exist"),
        INVALID_REGISTRATION_KEY("Invalid registration credentials"),
        REVOKED_REGISTRATION_KEY("Registration key was revoked"),
        MISSING_POOL_CAPABILITIES("Worker does not meet mandatory pool capabilities"),
        INVALID_WORKER_METADATA("Worker identity or host exceeds the supported length"),
        ALREADY_REGISTERED("Connection is already registered");

        private final String message;

        RegistrationFailure(String message) {
            this.message = message;
        }
    }

    private void reject(String workerId, Consumer<WorkerWsMessage> sender, Runnable closer, RegistrationFailure failure) {
        reject(workerId, sender, closer, failure.name(), failure.message);
    }

    private void reject(String workerId, Consumer<WorkerWsMessage> sender, Runnable closer, String code, String message) {
        Map<String, Object> data = Map.of("code", code, "message", message);
        try {
            sender.accept(new WorkerWsMessage(WorkerWsMessage.WORKER_REJECTED, data));
        } finally {
            try {
                closer.run();
            } finally {
                eventHub.publish("worker.rejected", null, null, workerId, data);
            }
        }
    }

    private void terminate(WorkerConnection conn, RegistrationFailure failure) {
        try {
            reject(conn.workerId, conn.sender, conn.closer, failure);
        } finally {
            handleWorkerDisconnect(conn.connectionId);
        }
    }

    private boolean expireWarning(WorkerConnection conn, long now) {
        WorkerWarning warning = conn.expiredWarning(now);
        if (warning == null) {
            return false;
        }
        var failure = switch (warning.code()) {
            case KEY_REVOKED -> RegistrationFailure.REVOKED_REGISTRATION_KEY;
            case POOL_DELETED -> RegistrationFailure.POOL_NOT_FOUND;
            case POOL_CAPABILITY_MISMATCH -> RegistrationFailure.MISSING_POOL_CAPABILITIES;
        };
        terminate(conn, failure);
        return true;
    }

    public void handleWorkerMessage(String connectionId, WorkerWsMessage message) {
        if (WorkerWsMessage.TEST_EVENT.equals(message.type()) || WorkerWsMessage.TEST_EVENTS.equals(message.type())) {
            handleTestEvents(connectionId, message);
            return;
        }
        synchronized (this) {
            Arrival arrival = arrive(connectionId);
            if (arrival == null) {
                return;
            }
            processWorkerMessage(arrival.conn(), message);
            dispatchIfEligibleAgain(arrival);
        }
    }

    /** How a worker stood just before its message arrived. */
    private record Arrival(WorkerConnection conn, boolean wasSilent, boolean wasCancelling) {
    }

    /**
     * Records a message's arrival on {@code connectionId}. Call under this monitor. Returns {@code null} when the
     * message must be dropped: the connection is gone, or it was terminated for an expired warning.
     */
    private Arrival arrive(String connectionId) {
        WorkerConnection conn = workers.get(connectionId);
        if (conn == null) {
            return null;
        }
        long receivedAt = now();
        if (conn.transferHash != null && receivedAt >= conn.transferExpiry) {
            try {
                conn.closer.run();
            } finally {
                handleWorkerDisconnect(connectionId);
            }
            return null;
        }
        if (expireWarning(conn, receivedAt)) {
            return null;
        }
        boolean wasSilent = conn.lastHeartbeatAt < receivedAt - config.leaseTimeoutMs();
        boolean wasCancelling = conn.cancelledPartitionId != null;
        conn.lastHeartbeatAt = receivedAt;
        return new Arrival(conn, wasSilent, wasCancelling);
    }

    /**
     * Dispatch only after the message is fully handled, so a message that makes the worker eligible again (back
     * within the liveness window, or confirming a cancellation) is never itself taken as part of new work. Call under
     * this monitor.
     */
    private void dispatchIfEligibleAgain(Arrival arrival) {
        if (arrival.wasSilent() || (arrival.wasCancelling() && arrival.conn().cancelledPartitionId == null)) {
            dispatchPendingPartitions();
        }
    }

    private void processWorkerMessage(WorkerConnection conn, WorkerWsMessage message) {
        switch (message.type()) {
            case WorkerWsMessage.WORKER_RENEW -> renew(conn, DistributionJson.convert(message.payload(), WorkerRenewPayload.class));
            case WorkerWsMessage.WORKER_HEARTBEAT -> {
                WorkerHeartbeatPayload hb = DistributionJson.convert(message.payload(), WorkerHeartbeatPayload.class);
                if (hb != null && hb.cacheStats() != null) {
                    conn.cacheStats = hb.cacheStats();
                }
                if (hb != null && conn.cancelledPartitionId != null) {
                    if (!conn.cancelledPartitionId.equals(hb.activePartitionId())) {
                        confirmCancellation(conn);
                    } else {
                        // The previous cancel may have been lost. The slot stays fenced until it confirms it stopped.
                        sendPartitionCancel(conn);
                    }
                }
                if (hb != null && hb.activePartitionId() != null) {
                    PartitionRuntime pr = partitions.get(hb.activePartitionId());
                    if (isActiveOn(pr, conn)) {
                        pr.lastProgressAt = now();
                    }
                }
                persistWorker(conn);
            }
            case WorkerWsMessage.WORKER_DRAINING -> {
                markDraining(conn);
            }
            case WorkerWsMessage.PARTITION_STARTED -> {
                String partitionId = stringField(message.payload(), "partitionId");
                PartitionRuntime pr = partitionId != null ? partitions.get(partitionId) : null;
                int startedAttempt = intField(message.payload(), "attempt");
                if (!acceptsAttempt(pr, conn, startedAttempt) || pr.record.state() != PartitionState.ASSIGNED) {
                    LOG.warn("Discarding {} for partition {} from worker {} (connection {}): not the active assignment",
                            message.type(), partitionId, conn.workerId, conn.connectionId);
                } else {
                    long now = now();
                    PartitionRecord running = pr.buildRecord(
                            conn.workerId,
                            PartitionState.RUNNING,
                            pr.record.attempt(),
                            pr.record.startedAt() > 0L ? pr.record.startedAt() : now,
                            0L,
                            pr.record.producedOutputs(),
                            null
                    );
                    // Commit first: if it fails the partition stays ASSIGNED, as stored, and the attempt stays live.
                    if (!publishPartitionTransition("partition.started", conn.workerId, Map.of("attempt", running.attempt()),
                            null, List.of(running))) return;
                    pr.lastProgressAt = now;
                    pr.record = running;
                }
            }
            case WorkerWsMessage.PARTITION_INPUTS_READY -> {
                String partitionId = stringField(message.payload(), "partitionId");
                PartitionRuntime pr = partitionId == null ? null : partitions.get(partitionId);
                if (acceptsAttempt(pr, conn, intField(message.payload(), "attempt"))) {
                    InputPreparation ready = DistributionJson.convert(message.payload().get("inputPreparation"), InputPreparation.class);
                    if (ready != null && ready.startedAt() > 0 && ready.readyAt() >= ready.startedAt() && ready.waitMs() >= 0) {
                        InputPreparation previous = pr.inputPreparation;
                        pr.inputPreparation = ready;
                        PartitionRecord prepared;
                        try {
                            prepared = pr.buildRecord(conn.workerId, pr.record.state(), pr.record.attempt(),
                                    pr.record.startedAt(), 0, pr.record.producedOutputs(), null);
                            if (!publishPartitionTransition(WorkerWsMessage.PARTITION_INPUTS_READY, conn.workerId,
                                    Map.of("attempt", prepared.attempt()), null, List.of(prepared))) return;
                        } catch (RuntimeException e) {
                            pr.inputPreparation = previous;
                            throw e;
                        }
                        pr.record = prepared;
                    }
                }
            }
            case WorkerWsMessage.PARTITION_COMPLETED -> handleCompletion(conn, message.payload());
            default -> LOG.debug("Ignoring unknown worker message type {}", message.type());
        }
    }

    /**
     * Records a worker's test events in three phases, so the event and result transaction, the coordinator's most
     * frequent write, commits without holding this monitor:
     * <ol>
     *   <li>under this monitor: the arrival, validation, and building the rows; a batch carrying results counts
     *       towards {@link SessionRuntime#pendingResultBatches}, which session completion waits for;</li>
     *   <li>without this monitor: the commit. A racing delivery of the same batch on another connection fails on
     *       the unique delivery index and is acknowledged;</li>
     *   <li>under this monitor: the in-memory effects, the in-flight tests only while the attempt is still live.</li>
     * </ol>
     * Messages of one connection are handled one at a time, so a later message of the same worker never overtakes
     * these phases.
     */
    private void handleTestEvents(String connectionId, WorkerWsMessage message) {
        String deliveryId = stringField(message.payload(), WorkerWsMessage.DELIVERY_ID);
        // Only short-circuits a redelivery; the unique delivery index is what rejects a racing one.
        boolean delivered = deliveryId != null && validDeliveryId(deliveryId) && store.hasDelivery(deliveryId);
        Arrival arrival;
        TestEventBatch batch;
        synchronized (this) {
            arrival = arrive(connectionId);
            if (arrival == null) {
                return;
            }
            batch = prepareTestEvents(arrival.conn(), message, deliveryId, delivered);
            if (batch == null) {
                dispatchIfEligibleAgain(arrival);
                return;
            }
        }
        try {
            eventHub.publishTestEvents(deliveryId, batch.writes());
        } catch (RuntimeException | Error failure) {
            synchronized (this) {
                settle(batch);
                if (failure instanceof DuplicateDeliveryException) {
                    acknowledgeResult(arrival.conn(), deliveryId);
                    dispatchIfEligibleAgain(arrival);
                    return;
                }
                // The arrival still made the worker eligible again, whether or not its batch committed.
                try {
                    dispatchIfEligibleAgain(arrival);
                } catch (RuntimeException dispatchFailure) {
                    failure.addSuppressed(dispatchFailure);
                }
            }
            // Unacknowledged, so the worker resends the batch.
            throw failure;
        }
        synchronized (this) {
            applyTestEvents(arrival.conn(), batch);
            dispatchIfEligibleAgain(arrival);
        }
    }

    /**
     * The rows of one test-event message, and what applying them needs once they committed. {@code runtime} is the
     * partition that was live for the message when it was prepared, or {@code null}.
     */
    private record TestEventBatch(String deliveryId, List<WorkerTestEventPayload> events, List<String> keys,
                                  List<DistributionStore.TestEventWrite> writes, PartitionRuntime runtime,
                                  String partitionId, int attempt, SessionRuntime session, boolean countsResults) {
    }

    /** The partition attempt that a test event names. */
    private record TestEventSource(String partitionId, String sessionId, int attempt) {

        @SuppressWarnings("unchecked")
        static TestEventSource of(Map<?, ?> fields) {
            Map<String, Object> event = (Map<String, Object>) fields;
            return new TestEventSource(stringField(event, "partitionId"), stringField(event, "sessionId"), intField(event, "attempt"));
        }
    }

    /** Phase 1 of {@link #handleTestEvents}. Call under this monitor. Returns {@code null} when nothing is written. */
    private TestEventBatch prepareTestEvents(WorkerConnection conn, WorkerWsMessage message, String deliveryId,
                                             boolean delivered) {
        Map<String, Object> payload = message.payload();
        if (deliveryId != null) {
            if (!validDeliveryId(deliveryId)) {
                return null;
            }
            if (delivered) {
                acknowledgeResult(conn, deliveryId);
                return null;
            }
        }
        List<?> received;
        if (WorkerWsMessage.TEST_EVENTS.equals(message.type())) {
            if (deliveryId == null) {
                return null;
            }
            if (!(payload.get("events") instanceof List<?> entries)
                    || entries.isEmpty() || entries.size() > WorkerWsMessage.MAX_BATCH_EVENTS) {
                rejectTestEvents(conn, deliveryId, "empty, malformed or larger than "
                        + WorkerWsMessage.MAX_BATCH_EVENTS + " events");
                return null;
            }
            received = entries;
        } else {
            received = List.of(payload);
        }
        List<WorkerTestEventPayload> events = new ArrayList<>(received.size());
        Set<TestEventSource> sources = new HashSet<>();
        boolean valid = true;
        for (Object entry : received) {
            try {
                var event = DistributionJson.convert(entry, WorkerTestEventPayload.class);
                valid &= event != null && event.status() != null;
                if (valid) {
                    sources.add(new TestEventSource(event.partitionId(), event.sessionId(), event.attempt()));
                    events.add(event);
                }
            } catch (JacksonException unreadable) {
                // A newer test runner can send values that this release does not know.
                valid &= entry instanceof Map;
                if (entry instanceof Map<?, ?> fields) {
                    sources.add(TestEventSource.of(fields));
                }
            }
        }
        if (!valid || sources.size() != 1) {
            if (deliveryId != null) {
                rejectTestEvents(conn, deliveryId, "events without a status or for more than one partition attempt");
            }
            return null;
        }
        var evt = sources.iterator().next();
        int unreadable = received.size() - events.size();
        PartitionRuntime runtime = partitions.get(evt.partitionId());
        boolean live = acceptsAttempt(runtime, conn, evt.attempt());
        PartitionRecord record = live ? runtime.record : null;
        if (record == null && deliveryId != null && evt.sessionId() != null) {
            // A durable worker result can arrive after the coordinator requeued that attempt.
            record = store.listPartitions(evt.sessionId()).stream()
                    .filter(p -> p.partitionId().equals(evt.partitionId()) && p.attempt() == evt.attempt()
                            && mayReplay(conn, p, evt.attempt()))
                    .findFirst().orElse(null);
        }
        if (record == null) {
            return null;
        }
        if (live) {
            runtime.lastProgressAt = now();
        }
        if (unreadable > 0) {
            LOG.warn("Worker {} sent {} test event(s) that cannot be read for partition {} attempt {}", conn.workerId,
                    unreadable, record.partitionId(), record.attempt());
            if (live) {
                // Set before the other events are stored, so the completion cannot pass if that fails.
                runtime.unreadableResultAttempt = record.attempt();
            }
            if (events.isEmpty()) {
                if (deliveryId != null) {
                    acknowledgeResult(conn, deliveryId);
                }
                return null;
            }
        }
        boolean running = live || store.findSession(record.sessionId()).map(s -> s.status() == SessionStatus.RUNNING).orElse(false);
        SessionRuntime session = running ? getOrRehydrateSession(record.sessionId()) : null;
        var writes = new ArrayList<DistributionStore.TestEventWrite>(events.size());
        var keys = new ArrayList<String>(events.size());
        int rerun = session == null ? store.findRerun(record.sessionId(), record.partitionId())
                : session.rerunOf(record.partitionId());
        // Without a running session, a late result of a rerun still belongs to the stored test that it repeats.
        SessionTestResults results = session != null ? session.results : rerun > 0 ? storedResults(record.sessionId()) : null;
        for (var event : events) {
            String workUnitKey = results == null ? event.workUnitKey()
                    : results.workUnitKey(event.workUnitKey(), event.uniqueId(), rerun);
            String key = results != null ? results.key(workUnitKey, event.className(), event.testName(), event.uniqueId())
                    : TestExecutionIdentity.key(workUnitKey, event.className(), event.testName(), event.uniqueId());
            keys.add(key);
            TestExecutionRecord result = null;
            if (event.status() != TestOutcomeStatus.STARTED) {
                boolean flaky = results != null
                        && results.flaky(key, event.uniqueId(), event.status(), record.attempt(), rerun);
                String id = deliveryId == null ? UUID.randomUUID().toString() : deliveryId;
                if (events.size() > 1) {
                    id += "-" + writes.size();
                }
                result = new TestExecutionRecord(id, record.sessionId(), record.partitionId(), conn.workerId,
                        workUnitKey, event.className(), event.testName(), event.status(), event.durationMs(),
                        record.attempt(), flaky, event.errorMessage(), event.stackTrace(),
                        event.endpoints() == null ? List.of() : event.endpoints(), now(), event.uniqueId(), rerun);
            }
            // The output is saved in its own table, never in the event history or the result row.
            @SuppressWarnings("unchecked")
            Map<String, Object> data = DistributionJson.convert(event.withoutOutput(), Map.class);
            data.put("sessionId", record.sessionId());
            data.put("partitionId", record.partitionId());
            var entry = new CoordinatorEvent(0, WorkerWsMessage.TEST_EVENT, record.sessionId(), record.partitionId(),
                    conn.workerId, now(), data);
            writes.add(new DistributionStore.TestEventWrite(entry, result, result == null ? null : failureOutputOf(event)));
        }
        boolean countsResults = session != null && writes.stream().anyMatch(write -> write.result() != null);
        if (countsResults) {
            session.pendingResultBatches++;
        }
        return new TestEventBatch(deliveryId, events, keys, writes, live ? runtime : null, evt.partitionId(),
                evt.attempt(), session, countsResults);
    }

    private SessionTestResults storedResults(String sessionId) {
        SessionTestResults results = new SessionTestResults();
        store.listTestExecutionsForRecovery(sessionId).forEach(results::record);
        return results;
    }

    /** Phase 3 of {@link #handleTestEvents}, once the batch committed. Call under this monitor. */
    private void applyTestEvents(WorkerConnection conn, TestEventBatch batch) {
        PartitionRuntime runtime = batch.runtime();
        // The attempt may have been requeued, cancelled or aborted while the batch was being written.
        boolean live = runtime != null && partitions.get(batch.partitionId()) == runtime
                && acceptsAttempt(runtime, conn, batch.attempt());
        SessionRuntime session = batch.session();
        boolean summaryChanged = false;
        try {
            for (int i = 0; i < batch.events().size(); i++) {
                var event = batch.events().get(i);
                String key = batch.keys().get(i);
                if (live) {
                    if (event.status() == TestOutcomeStatus.STARTED) {
                        runtime.inFlightTestKeys.add(key);
                        conn.activeTests.putLast(key, testDisplay(event));
                    } else {
                        runtime.inFlightTestKeys.remove(key);
                        conn.activeTests.remove(key);
                    }
                }
                var result = batch.writes().get(i).result();
                if (result != null && session != null) {
                    session.results.record(result);
                    summaryChanged = true;
                }
            }
        } finally {
            settle(batch);
        }
        // A session that finished meanwhile (its completion stopped waiting) must not get a running summary again.
        if (summaryChanged && sessions.get(session.record.sessionId()) == session) {
            refreshRunningSessionSummary(session);
        }
        if (live) {
            persistWorker(conn);
        }
        if (batch.deliveryId() != null) {
            acknowledgeResult(conn, batch.deliveryId());
        }
    }

    /** Ends a batch's count towards its session's pending results. Call under this monitor. */
    private void settle(TestEventBatch batch) {
        if (batch.countsResults()) {
            batch.session().pendingResultBatches--;
            notifyAll();
        }
    }

    /**
     * Waits, releasing this monitor, until every test result batch counted for {@code session} has committed and
     * been applied, so the finished summary counts every result committed before completion. Call under this monitor.
     */
    private void awaitPendingResultBatches(SessionRuntime session) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PENDING_RESULTS_WAIT_MS);
        while (session.pendingResultBatches > 0) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remainingMs <= 0) {
                LOG.warn("Finishing session {} while {} test result batch(es) are still being written; their results "
                        + "are stored but not counted in its summary", session.record.sessionId(),
                        session.pendingResultBatches);
                return;
            }
            try {
                wait(remainingMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LOG.warn("Interrupted while session {} waited for {} test result batch(es); finishing without them",
                        session.record.sessionId(), session.pendingResultBatches);
                return;
            }
        }
    }

    /**
     * The session to finish: unknown sessions fail, and a running one first waits for its pending result batches.
     * The wait releases this monitor, so the session is looked up again afterwards: another call may have finished
     * it meanwhile. Call under this monitor.
     */
    private SessionRuntime sessionToFinish(String sessionId) {
        SessionRuntime session = getOrRehydrateSession(sessionId);
        if (session != null && session.record.status() == SessionStatus.RUNNING && session.pendingResultBatches > 0) {
            awaitPendingResultBatches(session);
            session = getOrRehydrateSession(sessionId);
        }
        if (session == null) {
            throw new IllegalArgumentException("Unknown sessionId: " + sessionId);
        }
        return session;
    }

    /**
     * Acknowledges a delivery that can never be recorded so the worker drops it from its journal instead of resending
     * it on every reconnect.
     */
    private void rejectTestEvents(WorkerConnection conn, String deliveryId, String reason) {
        LOG.warn("Rejecting test event delivery {} from worker {} (connection {}): {}", deliveryId, conn.workerId,
                conn.connectionId, reason);
        acknowledgeResult(conn, deliveryId);
    }

    private static String testDisplay(WorkerTestEventPayload event) {
        String className = event.className();
        if (className == null || className.isBlank()) {
            return event.testName();
        }
        String simpleName = className.substring(className.lastIndexOf('.') + 1);
        return event.testName() == null || event.testName().isBlank()
                ? simpleName : simpleName + " > " + event.testName();
    }

    private void handleCompletion(WorkerConnection conn, Map<String, Object> payload) {
        PartitionCompletedPayload done = DistributionJson.convert(payload, PartitionCompletedPayload.class);
        if (done == null) {
            return;
        }
        String deliveryId = stringField(payload, WorkerWsMessage.DELIVERY_ID);
        if (deliveryId != null) {
            if (!validDeliveryId(deliveryId)) {
                return;
            }
            if (store.hasDelivery(deliveryId)) {
                acknowledgeResult(conn, deliveryId);
                return;
            }
        }
        PartitionRuntime runtime = partitions.get(done.partitionId());
        boolean accepted = acceptsAttempt(runtime, conn, done.attempt());
        boolean completed = accepted && completePartition(conn, countingUnreadableResults(runtime, done), deliveryId);
        if (done.partitionId() != null && done.partitionId().equals(conn.cancelledPartitionId)
                && (conn.reservationId == null || Objects.equals(done.sessionId(), conn.cancelledSessionId))
                && (done.attempt() == conn.cancelledAttempt || (done.attempt() == 0 && conn.allowLegacyCancelAck))) {
            confirmCancellation(conn);
        }
        if (!completed) {
            if (deliveryId == null || done.sessionId() == null || store.listPartitions(done.sessionId()).stream()
                    .noneMatch(p -> p.partitionId().equals(done.partitionId()) && p.attempt() == done.attempt()
                            && mayReplay(conn, p, done.attempt()))) return;
            // Retain the completion for diagnostics without replacing a newer or terminal attempt.
            eventHub.publish("partition.stale-completion", done.sessionId(), done.partitionId(), conn.workerId,
                    payload, deliveryId, null, List.of());
        }
        if (deliveryId != null) {
            acknowledgeResult(conn, deliveryId);
        }
    }

    /** The completion as reported, or a failed one when a result of the attempt is missing: that can be a failed test. */
    private static PartitionCompletedPayload countingUnreadableResults(PartitionRuntime runtime, PartitionCompletedPayload done) {
        if (!done.success() || runtime.unreadableResultAttempt != runtime.record.attempt()) {
            return done;
        }
        return new PartitionCompletedPayload(done.partitionId(), done.sessionId(), done.attempt(), false, UNREADABLE_RESULT,
                List.of(), done.inputPreparation(), done.testLogs(), done.outputCapture(), done.timing());
    }

    /** A restarted worker may flush its result journal for attempts originally assigned through its pool key. */
    private boolean mayReplay(WorkerConnection conn, PartitionRecord partition, int attempt) {
        if (!conn.workerId.equals(partition.workerId())) return false;
        if (conn.boundSession != null && !conn.boundSession.equals(partition.sessionId())
                && !store.workerReservations().mayReplayBorrowedAttempt(conn.reservationId, conn.overflowSlot,
                        partition.partitionId(), attempt, now())) return false;
        if (conn.boundSession != null && !store.workerReservations().mayReport(conn.reservationId, conn.boundSession,
                conn.workerId, conn.generation, conn.overflowSlot, partition.sessionId())) return false;
        if (conn.transferHash == null) return true;
        if (!conn.warnings.isEmpty()) return false;
        return store.hasAssignment(partition.sessionId(), partition.partitionId(), attempt, conn.workerId,
                conn.poolId(), conn.key.metadata().keyId(), conn.reservationId, conn.overflowSlot);
    }

    private static boolean validDeliveryId(String id) {
        return id != null && id.matches("[0-9]{19}-[a-f0-9-]{36}");
    }

    private void acknowledgeResult(WorkerConnection conn, String deliveryId) {
        conn.sender.accept(new WorkerWsMessage(WorkerWsMessage.RESULT_ACK, Map.of(WorkerWsMessage.DELIVERY_ID, deliveryId)));
    }

    public synchronized void handleWorkerDisconnect(String connectionId) {
        WorkerConnection conn = workers.remove(connectionId);
        if (conn == null) {
            return;
        }
        var remaining = connectionsByWorker.get(conn.workerId);
        remaining.remove(conn);
        if (remaining.isEmpty()) {
            connectionsByWorker.remove(conn.workerId);
        }
        rememberNewestStayingWorker(conn.poolId());
        conn.state = WorkerState.OFFLINE;
        conn.warnings.clear();
        String inFlightPartitionId = conn.activePartitionId;
        conn.activePartitionId = null;
        persistWorker(conn);

        if (remaining.isEmpty()) {
            eventHub.publish("worker.offline", null, inFlightPartitionId, conn.workerId, Map.of());
        }

        if (inFlightPartitionId != null) {
            PartitionRuntime pr = partitions.get(inFlightPartitionId);
            if (pr != null && pr.record.state() != PartitionState.COMPLETED && pr.record.state() != PartitionState.LOST) {
                requeueOrLosePartition(pr, conn.workerId, "Worker disconnected during execution");
            }
        }
        dispatchPendingPartitions();
    }

    public synchronized void sweepExpiredLeases() {
        long now = now();
        for (WorkerConnection conn : List.copyOf(workers.values())) {
            expireWarning(conn, now);
        }
        long cutoff = now - config.leaseTimeoutMs();
        for (PartitionRuntime pr : partitions.values()) {
            if ((pr.record.state() == PartitionState.ASSIGNED || pr.record.state() == PartitionState.RUNNING)
                    && pr.lastProgressAt < cutoff) {
                String stalledWorkerId = pr.record.workerId();
                WorkerConnection stalled = pr.activeConnectionId != null ? workers.get(pr.activeConnectionId) : null;
                int stalledAttempt = pr.record.attempt();
                // Cancel only once the requeue committed. If it fails, nothing changed and the next sweep retries.
                boolean cancelBorrowed = stalled != null && stalled.boundSession != null && !stalled.boundSession.equals(pr.record.sessionId());
                if (requeueOrLosePartition(pr, stalledWorkerId, "Worker heartbeat lease expired", cancelBorrowed)) {
                    releaseStalledWorker(pr, stalled, stalledAttempt);
                }
            }
        }
        dispatchPendingPartitions();
    }

    private boolean completePartition(WorkerConnection conn, PartitionCompletedPayload done, String deliveryId) {
        PartitionRuntime pr = partitions.get(done.partitionId());
        if (pr != null) {
            PartitionState endState = done.success() ? PartitionState.COMPLETED : PartitionState.FAILED;
            long now = now();
            long started = pr.record.startedAt() > 0L ? pr.record.startedAt() : now;
            List<String> producedOutputs = done.outputArtifacts().stream()
                    .map(WorkspaceFileSet::relativePath)
                    .toList();
            InputPreparation previousPreparation = pr.inputPreparation;
            if (done.inputPreparation() != null) {
                pr.inputPreparation = done.inputPreparation();
            }
            PartitionRecord finished = pr.buildRecord(
                    conn.workerId,
                    endState,
                    pr.record.attempt(),
                    started,
                    now,
                    producedOutputs,
                    done.errorMessage(), done.timing()
            );
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("state", endState.name());
            data.put("attempt", finished.attempt());
            data.put("workUnits", finished.workUnits().stream().map(WorkUnitSpec::key).toList());
            if (done.errorMessage() != null) {
                data.put("errorMessage", done.errorMessage());
            }
            if (!done.outputArtifacts().isEmpty()) {
                data.put("outputArtifacts", done.outputArtifacts());
            }
            if (done.testLogs() != null) {
                data.put("testLogs", done.testLogs());
            }
            if (done.outputCapture() != null) {
                data.put("outputCapture", done.outputCapture().name());
            }
            try {
                if (!publishPartitionTransition("partition.completed", conn.workerId, data, deliveryId, List.of(finished))) return false;
            } catch (RuntimeException e) {
                // Nothing committed and nothing acknowledged: the attempt stays live, so the completion the worker
                // resends is accepted instead of being treated as stale.
                pr.inputPreparation = previousPreparation;
                throw e;
            }
            pr.activeConnectionId = null;
            pr.inFlightTestKeys.clear();
            pr.record = finished;
        }

        if (done.partitionId().equals(conn.activePartitionId)) {
            conn.activePartitionId = null;
        }
        if (conn.state != WorkerState.DRAINING && conn.state != WorkerState.OFFLINE) {
            conn.state = WorkerState.IDLE;
        }
        persistWorker(conn);
        dispatchPendingPartitions();
        return true;
    }

    /**
     * Ends the partition's current attempt: requeues it while retries remain, otherwise marks it lost. The change is
     * committed before any in-memory state changes, so a failed commit leaves the attempt exactly as stored.
     */
    private void requeueOrLosePartition(PartitionRuntime pr, String previousWorkerId, String reason) {
        requeueOrLosePartition(pr, previousWorkerId, reason, false);
    }

    private boolean requeueOrLosePartition(PartitionRuntime pr, String previousWorkerId, String reason, boolean cancelBorrowed) {
        SessionRuntime session = getOrRehydrateSession(pr.record.sessionId());
        List<String> interrupted = List.copyOf(pr.inFlightTestKeys);
        long now = now();
        long startedAt = pr.record.startedAt() > 0L ? pr.record.startedAt() : now;
        PartitionRecord ended = pr.buildRecord(
                previousWorkerId,
                PartitionState.LOST,
                pr.record.attempt(),
                startedAt,
                now,
                pr.record.producedOutputs(),
                reason
        );
        boolean requeue = pr.retriesUsed < pr.maxRetries;
        PartitionRecord next = ended;
        // Building a record for another attempt drops the input preparation, so keep it until the commit succeeds.
        InputPreparation preparation = pr.inputPreparation;
        try {
            if (requeue) {
                int nextAttempt = pr.retriesUsed + 2;
                next = pr.buildRecord(null, PartitionState.PENDING, nextAttempt, 0L, 0L, List.of(), null);
                if (!publishPartitionTransition("partition.requeued", previousWorkerId, Map.of(
                        "reason", reason,
                        "retriesUsed", pr.retriesUsed + 1,
                        "maxRetries", pr.maxRetries,
                        "nextAttempt", nextAttempt,
                        "attempt", ended.attempt(),
                        "cancelBorrowedAttempt", cancelBorrowed,
                        "interruptedTestKeys", interrupted
                ), null, List.of(ended, next))) return false;
            } else {
                if (!publishPartitionTransition("partition.lost", previousWorkerId, Map.of(
                        "reason", reason,
                        "attempt", ended.attempt(),
                        "workUnits", ended.workUnits().stream().map(WorkUnitSpec::key).toList(),
                        "cancelBorrowedAttempt", cancelBorrowed,
                        "interruptedTestKeys", interrupted
                ), null, List.of(ended))) return false;
            }
        } catch (RuntimeException e) {
            pr.inputPreparation = preparation;
            throw e;
        }
        if (requeue) {
            pr.retriesUsed++;
        }
        pr.record = next;
        pr.activeConnectionId = null;
        if (session != null) {
            session.results.addInterrupted(interrupted);
        }
        pr.inFlightTestKeys.clear();
        return true;
    }

    private void dispatchPendingPartitions() {
        List<PartitionRuntime> pending = partitions.values().stream()
                .filter(p -> p.record.state() == PartitionState.PENDING)
                .sorted(Comparator.comparing((PartitionRuntime p) -> p.loan != null)
                        .thenComparing(Comparator.comparingLong((PartitionRuntime p) -> p.record.estimatedDurationMs()).reversed()))
                .toList();

        for (PartitionRuntime pr : pending) {
            if (pr.lastAssignedWorkerId != null) {
                pr.earlierAttemptWorkerIds.add(pr.lastAssignedWorkerId);
            }
            WorkerConnection matchingWorker = findIdleMatchingWorker(pr,
                    pr.earlierAttemptWorkerIds);
            if (matchingWorker == null) {
                continue;
            }
            boolean borrowed = matchingWorker.boundSession != null && !matchingWorker.boundSession.equals(pr.record.sessionId());
            int nextAttempt = pr.retriesUsed + 1;
            long now = now();
            pr.lastProgressAt = now;
            pr.assignmentOrigin = matchingWorker.origin;
            pr.assignmentSlot = matchingWorker.overflowSlot ? 2 : 1;
            var assignment = pr.buildRecord(
                    matchingWorker.workerId,
                    PartitionState.ASSIGNED,
                    nextAttempt,
                    now,
                    0L,
                    List.of(),
                    null
            );
            Map<String, Object> assigned = new LinkedHashMap<>();
            assigned.put("attempt", nextAttempt);
            assigned.put("workUnits", pr.record.workUnits().size());
            if (matchingWorker.transferHash != null) {
                assigned.put("poolId", matchingWorker.poolId());
                assigned.put("registrationKeyId", matchingWorker.key.metadata().keyId());
                if (matchingWorker.reservationId != null) {
                    assigned.put("reservationId", matchingWorker.reservationId);
                    assigned.put("overflowSlot", matchingWorker.overflowSlot);
                }
            }
            if (borrowed) {
                if (!store.workerReservations().assignBorrowed(matchingWorker.boundSession, matchingWorker.reservationId,
                        matchingWorker.generation, matchingWorker.overflowSlot, assignment, assigned, now)) continue;
            } else if (!publishPartitionTransition("partition.assigned", matchingWorker.workerId, assigned, null, List.of(assignment))) {
                continue;
            }
            pr.record = assignment;
            pr.lastAssignedWorkerId = matchingWorker.workerId;

            matchingWorker.state = WorkerState.BUSY;
            matchingWorker.lastAssignedAt = ++assignmentSequence;
            matchingWorker.activePartitionId = pr.record.partitionId();
            pr.activeConnectionId = matchingWorker.connectionId;
            persistWorker(matchingWorker);

            PartitionAssignPayload assignPayload = new PartitionAssignPayload(
                    pr.record.partitionId(),
                    pr.record.sessionId(),
                    nextAttempt,
                    pr.classpathArtifacts,
                    pr.systemProperties,
                    pr.record.workUnits(),
                    pr.inputArtifacts,
                    pr.outputPaths,
                    pr.workingDirectory, pr.moduleName, pr.runner
            );
            @SuppressWarnings("unchecked")
            Map<String, Object> payloadMap = DistributionJson.convert(assignPayload, Map.class);
            matchingWorker.sender.accept(new WorkerWsMessage(WorkerWsMessage.PARTITION_ASSIGN, payloadMap));

        }
    }

    /**
     * True when {@code pr} is currently assigned to (or running on) the worker behind {@code conn}.
     */
    private static boolean isActiveOn(PartitionRuntime pr, WorkerConnection conn) {
        return pr != null
                && (pr.record.state() == PartitionState.ASSIGNED || pr.record.state() == PartitionState.RUNNING)
                && conn.connectionId.equals(pr.activeConnectionId);
    }

    /**
     * Fence for test events and completions: the partition must be active on this exact connection and the payload
     * must report the current attempt. Attempt {@code 0} (a sender that does not report attempts) is only accepted
     * from a worker that never held an earlier attempt of this partition: from any such worker it can only mean the
     * current attempt, whereas a worker that held an earlier attempt — even after reconnecting on a new connection —
     * may still be reporting that earlier run.
     */
    private static boolean acceptsAttempt(PartitionRuntime pr, WorkerConnection conn, int payloadAttempt) {
        if (!isActiveOn(pr, conn)) {
            return false;
        }
        return payloadAttempt == pr.record.attempt()
                || (payloadAttempt == 0 && !pr.earlierAttemptWorkerIds.contains(conn.workerId));
    }

    /**
     * Tells the worker holding an expired lease to stop (best effort) and detaches it from the partition. The worker
     * stays out of dispatch until it confirms the cancelled attempt has ended — by reporting a completion for that
     * partition (discarded, since the attempt is stale) or a heartbeat no longer naming it — because a worker whose
     * lease expired is usually frozen or still running the attempt.
     */
    private void releaseStalledWorker(PartitionRuntime pr) {
        releaseStalledWorker(pr, pr.activeConnectionId != null ? workers.get(pr.activeConnectionId) : null,
                pr.record.attempt());
    }

    /** Cancels {@code attempt} of {@code pr} on {@code stalled}, the connection that was running it, if still open. */
    private void releaseStalledWorker(PartitionRuntime pr, WorkerConnection stalled, int attempt) {
        if (stalled == null || workers.get(stalled.connectionId) != stalled) {
            return;
        }
        if (pr.record.partitionId().equals(stalled.activePartitionId)) {
            stalled.activePartitionId = null;
        }
        stalled.cancelledSessionId = pr.record.sessionId();
        stalled.cancelledPartitionId = pr.record.partitionId();
        stalled.cancelledAttempt = attempt;
        stalled.allowLegacyCancelAck = (stalled.boundSession == null || stalled.boundSession.equals(stalled.cancelledSessionId))
                && !pr.earlierAttemptWorkerIds.contains(stalled.workerId);
        sendPartitionCancel(stalled);
        persistWorker(stalled);
    }

    private void sendPartitionCancel(WorkerConnection worker) {
        try {
            worker.sender.accept(new WorkerWsMessage(WorkerWsMessage.PARTITION_CANCEL, Map.of(
                    "partitionId", worker.cancelledPartitionId, "sessionId", worker.cancelledSessionId,
                    "attempt", worker.cancelledAttempt)));
        } catch (RuntimeException e) {
            LOG.debug("Failed to send {} to worker {}", WorkerWsMessage.PARTITION_CANCEL, worker.workerId, e);
        }
    }

    /**
     * The worker reported that its cancelled attempt has ended: make it eligible for new work again. Dispatch happens
     * once the confirming message has been handled (see {@link #handleWorkerMessage(String, WorkerWsMessage)}).
     */
    private void confirmCancellation(WorkerConnection conn) {
        String partition = conn.cancelledPartitionId;
        conn.cancelledPartitionId = null;
        if (conn.reservationId != null) {
            try {
                long now = now();
                store.workerReservations().confirmCancellation(conn.reservationId, conn.boundSession, conn.overflowSlot,
                        conn.generation, partition, conn.cancelledAttempt, eligible(conn, Map.of(), now), now);
            } catch (RuntimeException e) {
                conn.cancelledPartitionId = partition;
                throw e;
            }
        }
        conn.cancelledSessionId = null;
        if (conn.state == WorkerState.BUSY && conn.activePartitionId == null) {
            conn.state = WorkerState.IDLE;
        }
        persistWorker(conn);
    }

    private static WorkUnitSpec requireWorkspaceCapability(WorkUnitSpec unit) {
        Map<String, String> capabilities = new LinkedHashMap<>();
        if (unit.requiredCapabilities() != null) {
            capabilities.putAll(unit.requiredCapabilities());
        }
        capabilities.put(DistributionSettings.WORKSPACE_CAPABILITY_KEY, "true");
        return new WorkUnitSpec(unit.key(), unit.className(), unit.methodName(), unit.testFactoryShard(),
                capabilities, unit.estimatedDurationMs(), unit.enclosingClassNames(), unit.isolated());
    }

    private boolean eligible(WorkerConnection conn, Map<String, String> requirements, long now) {
        return conn.cancelledPartitionId == null && staysEligible(conn, requirements, now);
    }

    /** Whether the worker may run such work now, or as soon as it has stopped a cancelled partition. */
    private boolean staysEligible(WorkerConnection conn, Map<String, String> requirements, long now) {
        AgentPoolRecord current = conn.pool == null ? null : pools.get(conn.poolId());
        return !conn.recoveryOnly && (conn.state == WorkerState.IDLE || conn.state == WorkerState.BUSY)
                && !(conn.overflowSlot && current != null && Integer.valueOf(1).equals(current.maxSlotsPerWorker()))
                && !conn.warnings.containsKey(WorkerWarningCode.POOL_DELETED)
                // A revoked key stops new work at once; the grace period only lets a busy worker finish its partition.
                && !conn.warnings.containsKey(WorkerWarningCode.KEY_REVOKED)
                && (conn.transferHash == null || now < conn.transferExpiry)
                && conn.lastHeartbeatAt >= now - config.leaseTimeoutMs()
                && conn.expiredWarning(now) == null
                && (conn.pool == null || (current != null && (current.provisioningRevision() != null || CapabilityMatcher.matchesPool(requirements, current.capabilities()))))
                && CapabilityMatcher.matches(requirements, conn.capabilities);
    }

    private int measuredLptWidth(SessionRuntime session, OptionalLong wall, List<WorkUnitSpec> group,
            Map<Map<String, String>, Integer> initialWidths, Set<String> busyWorkers) {
        if (wall.isEmpty()) {
            // Keep the first run together to measure this phase before adding JVM forks.
            return 1;
        }
        var requirements = group.getFirst().requiredCapabilities();
        int free = countAvailableWorkers(requirements);
        long wallMs = wall.getAsLong();
        long minDuration = config.minPartitionDurationMs();
        int useful = (int) Math.max(1L, Math.min(free, wallMs / minDuration));
        String runGroup = session.record.runGroup();
        if (runGroup == null || useful == 1) {
            return planLoanBatches(group, useful, wallMs, initialWidths, busyWorkers);
        }
        var siblings = sessions.values().stream()
                .filter(other -> other != session && other.record.status() == SessionStatus.RUNNING
                        && runGroup.equals(other.record.runGroup())).toList();
        if (siblings.isEmpty()) {
            return planLoanBatches(group, useful, wallMs, initialWidths, busyWorkers);
        }

        // Shards already using a slot have their reservation. Keep one opportunity for every other sibling.
        Set<String> served = new HashSet<>();
        for (WorkerConnection worker : workers.values()) {
            PartitionRuntime active = worker.activePartitionId == null ? null : partitions.get(worker.activePartitionId);
            if (active != null) {
                served.add(active.record.sessionId());
            }
        }
        int reserved = (int) siblings.stream().filter(other -> !served.contains(other.record.sessionId())).count();
        int fair = Math.max(1, Math.min(useful, countEligibleOnlineWorkers(requirements) / (1 + siblings.size())));
        int limit = Math.min(useful, Math.max(fair, free - reserved));
        // The pool is shared even when a sibling is between Maven phases. A shorter shard may
        // borrow capacity, but leave the longer shards room for their next submissions.
        if (limit > fair) {
            long timestamp = now();
            long remaining = estimatedRemainingMs(session, timestamp);
            if (remaining > 0) {
                double groupRemaining = remaining;
                long longestSibling = 0;
                for (SessionRuntime sibling : siblings) {
                    long other = estimatedRemainingMs(sibling, timestamp);
                    groupRemaining += other > 0 ? other : remaining;
                    longestSibling = Math.max(longestSibling, other);
                }
                if (longestSibling > remaining && longestSibling - remaining > minDuration) {
                    int capacity = countEligibleOnlineWorkers(requirements);
                    int share = (int) Math.ceil(capacity * (remaining / groupRemaining));
                    limit = Math.min(limit, Math.max(fair, share));
                }
            }
        }
        int initial = LptPartitionScheduler.borrowedWidth(group, fair, limit, wallMs, minDuration);
        return planLoanBatches(group, initial, wallMs, initialWidths, busyWorkers);
    }

    private int planLoanBatches(List<WorkUnitSpec> group, int initial, long wallMs,
            Map<Map<String, String>, Integer> initialWidths, Set<String> busyWorkers) {
        var requirements = group.getFirst().requiredCapabilities();
        // Workers a pool may still add are planned as extra batches, so a newcomer finds work in a running phase.
        int headroom = splitAheadHeadroom(requirements);
        if (busyWorkers.isEmpty() && headroom == 0) {
            return initial;
        }
        long timestamp = now();
        int idleWorkers = 0;
        int lenders = 0;
        boolean isolationRequired = group.stream().anyMatch(WorkUnitSpec::isolated);
        for (var slots : connectionsByWorker.values()) {
            boolean ready = slots.stream().anyMatch(slot -> available(slot, requirements, timestamp))
                    && (!isolationRequired || allowsIsolatedWork(slots));
            if (!busyWorkers.contains(slots.getFirst().workerId)) {
                if (ready) {
                    idleWorkers++;
                }
            } else if (ready || (slots.size() == 1 && !slots.getFirst().overflowSlot
                    && eligible(slots.getFirst(), requirements, timestamp))) {
                // A single-slot worker can lend its next turn. Paired workers lend a usable slot now.
                lenders++;
            }
        }
        int width = Math.max(initial, Math.min(initial, idleWorkers) + lenders);
        int limit = Math.min(countEligibleOnlineWorkers(requirements), width) + headroom;
        int planned = LptPartitionScheduler.borrowedWidth(group, initial, limit, wallMs, config.minPartitionDurationMs());
        if (planned > initial) {
            initialWidths.put(requirements, initial);
        }
        return planned;
    }

    /**
     * Rejects work that no self-managed pool offers, so the build fails at once instead of waiting until it times out.
     * A worker takes work only when its pool declares the requirements, so a worker reporting a capability its pool
     * does not declare cannot help. A connected worker without a pool can. A coordinator with no pools keeps waiting,
     * because a worker without a pool may still join.
     */
    private void requireOfferingPool(Collection<Map<String, String>> groups) {
        var selfManaged = pools.ordered().stream().filter(pool -> pool.provisioningRevision() == null).toList();
        if (selfManaged.isEmpty() && !config.requireAgentPool()) {
            return;
        }
        for (var requirements : groups) {
            var required = requirements == null ? Map.<String, String>of() : requirements;
            boolean offered = selfManaged.stream().anyMatch(pool -> CapabilityMatcher.matchesPool(required, pool.capabilities()))
                    || workers.values().stream().anyMatch(conn -> conn.pool == null && CapabilityMatcher.matches(required, conn.capabilities));
            if (offered) {
                continue;
            }
            var missing = new TreeSet<String>();
            required.forEach((key, value) -> {
                var single = Collections.singletonMap(key, value);
                if (selfManaged.stream().noneMatch(pool -> CapabilityMatcher.matchesPool(single, pool.capabilities()))) {
                    missing.add(key + "=" + value);
                }
            });
            if (missing.isEmpty()) {
                // Each requirement is offered by some pool, but no single pool offers all of them.
                required.forEach((key, value) -> missing.add(key + "=" + value));
                throw new IllegalArgumentException("UNSATISFIABLE_POOL_CAPABILITIES: no worker pool offers "
                        + String.join(", ", missing) + " together");
            }
            throw new IllegalArgumentException("UNSATISFIABLE_POOL_CAPABILITIES: no worker pool offers "
                    + String.join(", ", missing));
        }
    }

    /**
     * Rejects work whose test runner none of the connected workers can start, although they could run it otherwise.
     * When no such worker is connected the work waits, because the next worker may support the contract.
     */
    private void requireRunnerContract(Collection<Map<String, String>> groups) {
        long now = now();
        for (var requirements : groups) {
            var required = RunnerContract.supportedBy(requirements == null ? Map.of() : requirements);
            if (required.isEmpty()) {
                continue;
            }
            var others = CapabilityMatcher.withoutRunnerContract(requirements);
            var candidates = workers.values().stream()
                    .filter(conn -> conn.boundSession == null && staysEligible(conn, others, now)).toList();
            if (!candidates.isEmpty() && candidates.stream().noneMatch(conn -> staysEligible(conn, requirements, now))) {
                throw new IllegalArgumentException(RunnerContract.mismatch(required.last(), candidates.stream()
                        .flatMap(conn -> RunnerContract.supportedBy(conn.capabilities).stream()).toList()));
            }
        }
    }

    /** Workers that pools able to run these requirements may still add, as set by their split-ahead headroom. */
    private int splitAheadHeadroom(Map<String, String> requirements) {
        return pools.ordered().stream().filter(pool -> pool.provisioningRevision() == null)
                .filter(pool -> CapabilityMatcher.matchesPool(requirements, pool.capabilities()))
                .mapToInt(AgentPoolRecord::splitAheadWorkers)
                .sum();
    }

    private long estimatedRemainingMs(SessionRuntime session, long timestamp) {
        if (session.previousShardWallMs < 0) {
            session.previousShardWallMs = store.recentShardWallMs(session.historyScope, session.record.projectName()).orElse(0);
        }
        if (session.previousShardWallMs == 0) {
            return 0;
        }
        return Math.max(1L, session.previousShardWallMs - Math.max(0L, timestamp - session.record.startedAt()));
    }

    private int countEligibleOnlineWorkers(Map<String, String> requirements) {
        long now = now();
        return (int) workers.values().stream().filter(conn -> conn.boundSession == null && eligible(conn, requirements, now))
                .map(conn -> conn.workerId).distinct().count();
    }

    private int countAvailableWorkers(Map<String, String> requirements) {
        long now = now();
        return (int) workers.values().stream().filter(conn -> conn.boundSession == null && available(conn, requirements, now))
                .map(conn -> conn.workerId).distinct().count();
    }

    private boolean available(WorkerConnection conn, Map<String, String> requirements, long now) {
        return conn.state == WorkerState.IDLE && conn.activePartitionId == null
                && eligible(conn, requirements, now) && slotAvailable(conn, requirements, now);
    }

    private WorkerConnection findIdleMatchingWorker(PartitionRuntime partition, Set<String> preferAvoiding) {
        long now = now();
        return workers.values().stream()
                .filter(conn -> available(conn, partition.record.requiredCapabilities(), now))
                .filter(conn -> canPlace(partition, conn))
                .min(Comparator.comparing((WorkerConnection conn) -> connectionsByWorker.get(conn.workerId)
                                .stream().anyMatch(SessionCoordinator::slotOccupied))
                        .thenComparingInt(conn -> conn.pool == null
                                ? Integer.MAX_VALUE : conn.pool.priorityOrder())
                        .thenComparing(conn -> preferAvoiding.contains(conn.workerId))
                        .thenComparingLong(conn -> conn.lastAssignedAt)
                        .thenComparing(conn -> conn.workerId)
                        .thenComparing(conn -> conn.connectionId))
                .orElse(null);
    }

    private boolean canPlace(PartitionRuntime partition, WorkerConnection candidate) {
        var session = sessions.get(partition.record.sessionId());
        if (session == null || (session.selectedPoolId == null) != (candidate.boundSession == null)) return false;
        if (candidate.boundSession != null) {
            if (!session.selectedPoolId.equals(candidate.poolId())) return false;
            var ledger = store.workerReservations();
            if (!session.record.sessionId().equals(candidate.boundSession)) {
                if (session.record.runGroup() == null) return false;
                String principal = ledger.siblingLauncher(session.record.sessionId(), candidate.boundSession, now());
                if (!config.poolUsePolicy().allows(session.selectedPoolId, principal)) return false;
            }
            if (!ledger.assignable(candidate.reservationId, candidate.boundSession, candidate.workerId,
                    candidate.generation, candidate.overflowSlot)) return false;
        }
        var siblings = connectionsByWorker.get(candidate.workerId);
        if (partition.isolated && !allowsIsolatedWork(siblings)) {
            return false;
        }
        return partition.loan == null || !partition.loan.unfinished() || partition.loan.admits(candidate, siblings);
    }

    /**
     * @param connectedAtSubmission workers connected when the loan was created; {@code null} when unknown
     *                              (restored from the store), in which case newcomers are not admitted
     */
    private record Loan(long sequence, Set<String> busyAtSubmission, Set<String> connectedAtSubmission,
                        List<PartitionRuntime> initial) {

        /** Whether an initial batch is still to finish. Until then the loan restricts where its batches may run. */
        private boolean unfinished() {
            return initial.stream().anyMatch(batch -> batch.record.state() == PartitionState.PENDING
                    || batch.record.state() == PartitionState.ASSIGNED || batch.record.state() == PartitionState.RUNNING);
        }

        /**
         * Whether an unfinished loan lets its batches run on this connection. Initial batches have dispatch priority.
         * Lend a compatible second slot on a worker that was already busy, while preserving idle workers reserved for
         * other shards.
         *
         * @param siblings all connections of the candidate's worker
         */
        private boolean admits(WorkerConnection candidate, List<WorkerConnection> siblings) {
            if (busyAtSubmission.contains(candidate.workerId)) {
                return true;
            }
            return siblings.stream().noneMatch(SessionCoordinator::slotOccupied)
                    && (candidate.lastAssignedAt > sequence
                        || (connectedAtSubmission != null && !connectedAtSubmission.contains(candidate.workerId)));
        }

        private DistributionStore.LendingPreference preference(PartitionRecord batch) {
            return new DistributionStore.LendingPreference(batch.partitionId(), batch.sessionId(),
                    initial.stream().map(runtime -> runtime.record.partitionId()).toList(),
                    busyAtSubmission.stream().sorted().toList());
        }
    }

    private boolean allowsIsolatedWork(List<WorkerConnection> slots) {
        return slots.stream().filter(SessionCoordinator::slotOccupied).noneMatch(slot -> {
            String id = slot.activePartitionId != null ? slot.activePartitionId : slot.cancelledPartitionId;
            var active = partitions.get(id);
            return active == null || active.isolated;
        });
    }

    private static boolean slotOccupied(WorkerConnection conn) {
        return conn.activePartitionId != null || conn.cancelledPartitionId != null;
    }

    private boolean slotAvailable(WorkerConnection candidate, Map<String, String> requirements, long now) {
        boolean primaryBusy = false;
        for (WorkerConnection sibling : connectionsByWorker.get(candidate.workerId)) {
            if (!slotOccupied(sibling)) {
                continue;
            }
            // Reconnecting the same slot must never create additional execution capacity.
            if (sibling.overflowSlot == candidate.overflowSlot) {
                return false;
            }
            if (!sibling.overflowSlot && sibling.activePartitionId != null
                    && sibling.host.equals(candidate.host) && Objects.equals(sibling.poolId(), candidate.poolId())
                    && Objects.equals(sibling.reservationId, candidate.reservationId)
                    && eligible(sibling, requirements, now)) {
                primaryBusy = true;
            }
        }
        return !candidate.overflowSlot || primaryBusy;
    }

    /** A reconnected idle socket must not hide another socket still executing under this worker ID. */
    private static WorkerConnection displayedWorker(List<WorkerConnection> connections) {
        for (WorkerConnection conn : connections.reversed()) {
            if (conn.activePartitionId != null) {
                return conn;
            }
        }
        return connections.getLast();
    }

    private void persistWorker(WorkerConnection conn) {
        if (conn.activePartitionId == null) {
            conn.activeTests.clear();
        }
        String display = conn.activeTests.isEmpty() ? null : conn.activeTests.lastEntry().getValue();
        WorkerRecord old = conn.lastPersisted;
        boolean stateChanged = old == null || old.state() != conn.state
                || !Objects.equals(old.activePartitionId(), conn.activePartitionId)
                || !Objects.equals(old.activeTestDisplay(), display);
        if (stateChanged) {
            conn.stateUpdatedAt = now();
        }
        var row = new WorkerRecord(conn.workerId, conn.host, conn.version, conn.poolId(),
                conn.pool == null ? null : conn.pool.displayName(), conn.capabilities, conn.state, conn.activePartitionId,
                display, conn.stateUpdatedAt, conn.lastHeartbeatAt, conn.connectedAt, conn.cacheStats,
                List.copyOf(conn.warnings.values()), 0, null, conn.origin);
        var connections = connectionsByWorker.get(conn.workerId);
        WorkerConnection displayed = connections == null ? conn : displayedWorker(connections);
        WorkerRecord visible = displayed == conn ? row : displayed.lastPersisted;
        conn.lastPersisted = row;
        boolean publish = stateChanged || !Objects.equals(old.poolDisplayName(), row.poolDisplayName())
                || !old.warnings().equals(row.warnings()) || !Objects.equals(old.cacheStats(), row.cacheStats());
        // The writer retries a failed upsert or announcement with the newest row.
        submitWorkerRow(visible, publish);
    }

    private void resetPersistedWorker(WorkerRecord worker, WorkerState state) {
        submitWorkerRow(new WorkerRecord(worker.workerId(), worker.host(), worker.version(), worker.poolId(),
                worker.poolDisplayName(), worker.capabilities(), state, null, null, now(), worker.lastHeartbeatAt(),
                worker.registeredAt(), worker.cacheStats(), List.of(), 0, null, worker.origin()), true);
    }

    /** Call under this monitor: {@link #deleteWorker} relies on submissions never racing its flush. */
    private void submitWorkerRow(WorkerRecord row, boolean publish) {
        latestWorkerRows.put(row.workerId(), row);
        workerWriter.submit(row.workerId(), new WorkerUpdate(row, publish, false));
    }

    private void refreshRunningSessionSummary(SessionRuntime session) {
        if (session == null || session.record.status() != SessionStatus.RUNNING) {
            return;
        }
        SessionTestResults results = session.results;
        int executedTests = results.passed() + results.failed() + results.skipped();
        SessionSummary summary = new SessionSummary(
                Math.max(session.submittedUnitCount, executedTests), results.passed(), results.failed(), results.skipped(),
                session.cachedBlobs + session.uploadedBlobs, session.cachedBlobs, results.serialDurationMs(), 0L);
        // Recorded before it is submitted, so readers that overlay it never see an older stored summary.
        latestRunningSummaries.put(session.record.sessionId(), summary);
        summaryWriter.submit(session.record.sessionId(), summary);
    }

    /** A finishing session's own status write carries the final summary; a late running summary must not follow. */
    private void discardRunningSummary(String sessionId) {
        summaryWriter.discard(sessionId);
        latestRunningSummaries.remove(sessionId);
    }

    private static SessionSummary computeSessionSummary(SessionRuntime session, CompleteSessionRequest request, long finishedAt) {
        int passed = 0;
        int failed = 0;
        int skipped = 0;
        long serialMs = 0L;

        int recordedLocalPassed = 0;
        int recordedLocalFailed = 0;
        int recordedLocalSkipped = 0;
        long recordedLocalSerialMs = 0L;

        for (TestExecutionRecord exec : session.results.counted()) {
            long dur = Math.max(0L, exec.durationMs());
            serialMs += dur;
            boolean isLocal = "local".equals(exec.partitionId());
            if (isLocal) {
                recordedLocalSerialMs += dur;
            }
            if (exec.status() == TestOutcomeStatus.PASSED) {
                passed++;
                if (isLocal) {
                    recordedLocalPassed++;
                }
            } else if (exec.status() == TestOutcomeStatus.FAILED) {
                failed++;
                if (isLocal) {
                    recordedLocalFailed++;
                }
            } else if (exec.status() == TestOutcomeStatus.SKIPPED) {
                skipped++;
                if (isLocal) {
                    recordedLocalSkipped++;
                }
            }
        }

        if (request != null) {
            passed += Math.max(0, request.localPassedTests() - recordedLocalPassed);
            failed += Math.max(0, request.localFailedTests() - recordedLocalFailed);
            skipped += Math.max(0, request.localSkippedTests() - recordedLocalSkipped);
            serialMs += Math.max(0L, request.localSerialDurationMs() - recordedLocalSerialMs);
        }

        int totalTests = passed + failed + skipped;
        int totalBlobs = session.cachedBlobs + session.uploadedBlobs;
        long wallMs = Math.max(0L, finishedAt - session.record.startedAt());
        return new SessionSummary(
                totalTests,
                passed,
                failed,
                skipped,
                totalBlobs,
                session.cachedBlobs,
                serialMs,
                wallMs
        );
    }

    private SessionRuntime getOrRehydrateSession(String sessionId) {
        if (deletingSessions.contains(sessionId)) {
            return null;
        }
        SessionRuntime existing = sessions.get(sessionId);
        if (existing != null) {
            return existing;
        }
        Optional<BuildSessionRecord> stored = store.findSession(sessionId);
        if (stored.isEmpty()) {
            return null;
        }
        BuildSessionRecord record = stored.get();
        int defaultPartitionSize = config.defaultMaxPartitionSize();
        // Sessions created before the requested size was stored keep the fixed coordinator default.
        int requestedMaxPartitionSize = store.findRequestedMaxPartitionSize(sessionId)
                .orElse(Math.max(1, defaultPartitionSize));
        int maxPartitionSize = requestedMaxPartitionSize > 0 ? requestedMaxPartitionSize : defaultPartitionSize;
        SessionRuntime rehydrated = new SessionRuntime(
                record, maxPartitionSize, store.findSessionMaxRetries(sessionId).orElse(config.defaultMaxRetries()), requestedMaxPartitionSize,
                store.findSessionHistoryScope(sessionId)
                        .orElseGet(() -> DistributionSettings.historyScope(null, record.projectName())));
        var placement = provisioning.receipt(sessionId);
        rehydrated.selectedPoolId = placement == null ? null : placement.poolId();
        rehydrated.cachedBlobs = Math.max(0, record.cachedBlobs());
        rehydrated.uploadedBlobs = Math.max(0, record.totalBlobs() - record.cachedBlobs());
        Set<String> seenPartitionIds = new HashSet<>();
        for (PartitionRecord part : store.listPartitions(sessionId)) {
            if (seenPartitionIds.add(part.partitionId())) {
                rehydrated.partitionIds.add(part.partitionId());
                rehydrated.submittedUnitCount += part.workUnits().size();
            }
        }
        for (TestExecutionRecord exec : store.listTestExecutionsForRecovery(sessionId)) {
            if ("local".equals(exec.partitionId())) {
                recordLocalTest(rehydrated, exec);
            } else {
                rehydrated.results.record(exec);
            }
        }
        store.replayEvents(sessionId, 0, 0, event -> {
            Object interrupted = event.data().get("interruptedTestKeys");
            if (interrupted instanceof List<?> keys) {
                rehydrated.results.addInterrupted(keys.stream()
                        .filter(String.class::isInstance).map(String.class::cast).toList());
            }
            if ("test.event".equals(event.type()) && "local".equals(event.partitionId())) {
                String workUnitKey = stringField(event.data(), "workUnitKey");
                if (workUnitKey != null && !workUnitKey.isBlank()) {
                    rehydrated.locallyExecutedWorkUnitKeys.add(workUnitKey);
                }
            }
        });
        sessions.put(sessionId, rehydrated);
        if (record.passedTests() != rehydrated.results.passed() || record.failedTests() != rehydrated.results.failed()
                || record.skippedTests() != rehydrated.results.skipped()
                || record.serialDurationMs() != rehydrated.results.serialDurationMs()) {
            refreshRunningSessionSummary(rehydrated);
        }
        return rehydrated;
    }

    private static int intField(Map<String, Object> map, String key) {
        Object v = map != null ? map.get(key) : null;
        if (v instanceof Number number) {
            return number.intValue();
        }
        try {
            return v != null ? Integer.parseInt(v.toString()) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String stringField(Map<String, Object> map, String key) {
        if (map == null) {
            return null;
        }
        Object v = map.get(key);
        return v != null ? v.toString() : null;
    }

    private static final class SessionRuntime {
        private final BuildSessionRecord record;
        private final int maxPartitionSize;
        private final int maxRetries;
        private final int requestedMaxPartitionSize;
        private final String historyScope;
        private String selectedPoolId;
        private final List<String> partitionIds = new ArrayList<>();
        private final SessionTestResults results = new SessionTestResults();
        /** Partitions of tests that the build repeats after a failure, with the number of the rerun. */
        private final Map<String, Integer> rerunsByPartition = new HashMap<>();
        private final Set<String> locallyExecutedWorkUnitKeys = new HashSet<>();
        private final Set<String> appliedLocalResults = new HashSet<>();
        private int cachedBlobs;
        private int uploadedBlobs;
        private long previousShardWallMs = -1;
        private int submittedUnitCount;
        private int reportedLocalTestCount;
        /** Test-event batches with results that are being written or not yet applied; guarded by the coordinator. */
        private int pendingResultBatches;

        private SessionRuntime(BuildSessionRecord record, int maxPartitionSize, int maxRetries,
                               int requestedMaxPartitionSize, String historyScope) {
            this.record = record;
            this.maxPartitionSize = maxPartitionSize;
            this.maxRetries = maxRetries;
            this.requestedMaxPartitionSize = requestedMaxPartitionSize;
            this.historyScope = historyScope;
        }

        private int rerunOf(String partitionId) {
            return rerunsByPartition.getOrDefault(partitionId, 0);
        }

        private void restoreRerun(RecoverableWork work) {
            addSubmission(work.request(), work.response().partitionIds());
            // Restoring the session counted the work units of all its partitions.
            submittedUnitCount -= work.request().workUnits() == null ? 0 : work.request().workUnits().size();
        }

        /** Tests that the build repeats are not further tests of the session. */
        private void addSubmission(SubmitWorkRequest request, List<String> submittedPartitions) {
            if (request.rerun() > 0) {
                submittedPartitions.forEach(id -> rerunsByPartition.put(id, request.rerun()));
            } else {
                submittedUnitCount += request.workUnits() == null ? 0 : request.workUnits().size();
            }
        }
    }

    private static final class PartitionRuntime {
        private final boolean isolated;
        private Loan loan;
        private PartitionRecord record;
        private InputPreparation inputPreparation;
        private final String moduleName;
        private final List<ArtifactRef> classpathArtifacts;
        private final Map<String, String> systemProperties;
        private final List<WorkspaceFileSet> inputArtifacts;
        private final List<String> inputPaths;
        private final List<String> outputPaths;
        private final boolean forkWorkspace;
        private final String workingDirectory;
        /** The build's test runner; {@code null} when the build sent none. */
        private final RunnerBundle runner;
        private final int maxRetries;
        private int retriesUsed;
        private long lastProgressAt;
        /** Connection of the worker currently holding this partition; {@code null} while not assigned. */
        private String activeConnectionId;
        /** Tests currently started on this attempt, reconstructed from events on restart. */
        private final Set<String> inFlightTestKeys = new HashSet<>();
        /**
         * The latest attempt with a test event that could not be read; 0 when there is none. It need not survive a
         * restart, which ends every running attempt.
         */
        private int unreadableResultAttempt;
        /** Worker that received the most recent attempt. */
        private String lastAssignedWorkerId;
        private String assignmentOrigin;
        /** Execution slot of the worker that received the most recent attempt: 1 or 2; {@code null} when unknown. */
        private Integer assignmentSlot;
        /** Workers that received an attempt before the current one. */
        private final Set<String> earlierAttemptWorkerIds = new HashSet<>();

        private PartitionRuntime(PartitionRecord record, SubmitWorkRequest request, int maxRetries) {
            this.record = record;
            this.isolated = record.workUnits().stream().anyMatch(WorkUnitSpec::isolated);
            this.inputPreparation = record.inputPreparation();
            this.assignmentOrigin = record.workerOrigin();
            this.assignmentSlot = record.workerSlot();
            this.moduleName = record.moduleName();
            this.classpathArtifacts = request.classpathArtifacts() == null ? List.of() : List.copyOf(request.classpathArtifacts());
            this.systemProperties = request.systemProperties() == null ? Map.of() : Map.copyOf(request.systemProperties());
            this.inputArtifacts = request.inputArtifacts();
            this.inputPaths = record.inputPaths();
            this.outputPaths = request.outputPaths();
            this.forkWorkspace = request.forkWorkspace();
            this.workingDirectory = request.workingDirectory();
            this.runner = request.runner();
            this.maxRetries = maxRetries;
        }

        /** True for the files that the worker running this partition may download. */
        private boolean needsFile(String digest) {
            return classpathArtifacts.stream().anyMatch(a -> digest.equals(a.sha256()))
                    || inputArtifacts.stream().anyMatch(a -> digest.equals(a.artifact().sha256()))
                    || (runner != null && runner.all().stream().anyMatch(a -> digest.equals(a.sha256())));
        }

        private PartitionRecord buildRecord(String workerId,
                                            PartitionState state,
                                            int attempt,
                                            long startedAt,
                                            long finishedAt,
                                            List<String> producedOutputs,
                                            String errorMessage) {
            return buildRecord(workerId, state, attempt, startedAt, finishedAt, producedOutputs, errorMessage,
                    attempt == record.attempt() ? record.timing() : null);
        }

        private PartitionRecord buildRecord(String workerId,
                                            PartitionState state,
                                            int attempt,
                                            long startedAt,
                                            long finishedAt,
                                            List<String> producedOutputs,
                                            String errorMessage,
                                            PartitionTiming timing) {
            if (attempt != record.attempt()) {
                inputPreparation = null;
            }
            return new PartitionRecord(
                    record.partitionId(),
                    record.sessionId(),
                    workerId,
                    state,
                    attempt,
                    record.estimatedDurationMs(),
                    startedAt,
                    finishedAt,
                    record.requiredCapabilities(),
                    record.workUnits(),
                    moduleName,
                    forkWorkspace,
                    workingDirectory,
                    inputPaths,
                    outputPaths,
                    producedOutputs,
                    errorMessage, inputPreparation, workerId == null ? null : assignmentOrigin, timing,
                    workerId == null ? null : assignmentSlot
            );
        }
    }

    private static final long TRANSFER_LIFETIME_MS = java.time.Duration.ofMinutes(10).toMillis();

    private static final class WorkerConnection {
        private Transfer outputAssignment;
        private final Set<String> declaredOutputs = new HashSet<>();
        private String transferHash;
        private long transferExpiry;
        private String boundSession;
        private String reservationId;
        private boolean recoveryOnly;
        private long generation;
        private String origin;
        private final boolean overflowSlot;
        private final String connectionId;
        private final String workerId;
        private final String host;
        private final String version;
        private final Map<String, String> capabilities;
        private final Consumer<WorkerWsMessage> sender;
        private final Runnable closer;
        private final long connectedAt;
        private final StoredRegistrationKey key;
        private final Map<WorkerWarningCode, WorkerWarning> warnings = new EnumMap<>(WorkerWarningCode.class);
        private final LinkedHashMap<String, String> activeTests = new LinkedHashMap<>();
        /** Last configured pool snapshot, retained during deletion grace. */
        private AgentPoolRecord pool;
        private long lastHeartbeatAt;
        private long stateUpdatedAt;
        private WorkerRecord lastPersisted;
        private WorkerState state = WorkerState.IDLE;
        private boolean drainDeliveryPending;
        /** Sequence number of this worker's latest assignment (0 = never), for least-recently-used dispatch. */
        private long lastAssignedAt;
        private String activePartitionId;
        private WorkerCacheStats cacheStats;
        /** Partition whose expired attempt this worker was told to cancel and has not yet confirmed ending. */
        private String cancelledPartitionId;
        private String cancelledSessionId;
        private int cancelledAttempt;
        private boolean allowLegacyCancelAck;

        private WorkerConnection(String connectionId, String workerId, WorkerRegisterPayload payload,
                                 AgentPoolRecord pool, StoredRegistrationKey key, long now,
                                 Consumer<WorkerWsMessage> sender, Runnable closer) {
            this.overflowSlot = payload.overflowSlot();
            this.connectionId = connectionId;
            this.workerId = workerId;
            this.host = payload.host() == null ? "unknown" : payload.host();
            this.version = payload.version();
            this.capabilities = payload.capabilities();
            this.cacheStats = payload.cacheStats();
            this.pool = pool;
            this.key = key;
            this.connectedAt = now;
            this.lastHeartbeatAt = now;
            this.sender = sender;
            this.closer = closer;
        }

        private String poolId() {
            return pool == null ? null : pool.poolId();
        }

        private boolean matchesRenewalKey(String candidate) {
            if (key == null) {
                return candidate == null || candidate.isBlank();
            }
            return RegistrationKeyCrypto.verifySecret(candidate, key.keyHash());
        }

        private boolean inPool(String id) {
            return pool != null && pool.poolId().equals(id) && !warnings.containsKey(WorkerWarningCode.POOL_DELETED);
        }

        private WorkerWarning expiredWarning(long now) {
            return warnings.values().stream().filter(warning -> now >= warning.disconnectAt()).findFirst().orElse(null);
        }

        private boolean utilized() {
            return state == WorkerState.BUSY || activePartitionId != null;
        }

        private void warn(WorkerWarningCode code, String message, long detectedAt, long graceMs) {
            warnings.computeIfAbsent(code, k -> new WorkerWarning(code, message, detectedAt, detectedAt + graceMs));
        }
    }
}
