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

package org.citrusframework.distribution.store;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.AgentPoolRecord;
import org.citrusframework.distribution.model.BuildSessionRecord;
import org.citrusframework.distribution.model.MavenSubmission;
import org.citrusframework.distribution.model.CoordinatorEvent;
import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.PartitionRecord;
import org.citrusframework.distribution.model.SessionStatus;
import org.citrusframework.distribution.model.ShardPartition;
import org.citrusframework.distribution.model.SessionSummary;
import org.citrusframework.distribution.model.SubmitWorkRequest;
import org.citrusframework.distribution.model.SubmitWorkResponse;
import org.citrusframework.distribution.model.TestExecutionRecord;
import org.citrusframework.distribution.model.WorkspaceChange;
import org.citrusframework.distribution.model.TestHistoryRun;
import org.citrusframework.distribution.model.TestHistorySummary;
import org.citrusframework.distribution.model.TestLogRecord;
import org.citrusframework.distribution.model.UsageSampleRecord;
import org.citrusframework.distribution.model.WorkerRecord;
import org.citrusframework.distribution.model.WorkUnitSpec;

/**
 * Persistence contract for distributed build sessions, worker registrations, partitions,
 * and per-test execution telemetry.
 */
public interface DistributionStore extends AutoCloseable {

    void initialize();

    JdbcWorkerReservationStore workerReservations();

    JdbcProvisioningAuditStore provisioningAudit();

    void saveSession(BuildSessionRecord session);

    /** Saves the session and its requested partition size. A non-positive size requests coordinator-managed sizing. */
    default void saveSession(BuildSessionRecord session, int requestedMaxPartitionSize) {
        saveSession(session);
    }

    default void saveSession(BuildSessionRecord session, int requestedMaxPartitionSize, String historyScope) {
        saveSession(session, requestedMaxPartitionSize);
    }

    void saveSession(BuildSessionRecord session, int requestedMaxPartitionSize, String historyScope, int maxRetries);

    default void createOwnedSession(BuildSessionRecord session, int partitionSize, String historyScope, int maxRetries, String owner) {
        throw new UnsupportedOperationException("Run ownership requires a transactional store");
    }


    record SessionBinding(String poolId, long revision, String ownershipVerifier, long leaseUntil, boolean prewarm,
                          String buildVerifier) {
        @Override
        public String toString() {
            return "SessionBinding[poolId=" + poolId + ", revision=" + revision + "]";
        }
    }

    void createManagedSession(BuildSessionRecord session, int partitionSize, String historyScope, int maxRetries,
                              String owner, SessionBinding binding);

    OptionalInt findSessionMaxRetries(String sessionId);

    default Optional<String> findSessionHistoryScope(String sessionId) {
        return Optional.empty();
    }

    /** Returns the original requested size when available, including zero for coordinator-managed sizing. */
    default OptionalInt findRequestedMaxPartitionSize(String sessionId) {
        return OptionalInt.empty();
    }

    /** Updates status and totals and clears any failure reason. */
    default void updateSessionStatus(String sessionId, SessionStatus status, long finishedAt, SessionSummary summary) {
        updateSessionStatus(sessionId, status, finishedAt, summary, null);
    }

    /** Updates status and totals; {@code failureReason} explains a failed or aborted session ({@code null} for none). */
    void updateSessionStatus(String sessionId, SessionStatus status, long finishedAt, SessionSummary summary,
                             String failureReason);

    default long finishSession(CoordinatorEvent event, SessionStatus status, SessionSummary summary, String failureReason) {
        return finishSession(event, status, summary, failureReason, List.of());
    }

    /** Returns the new terminal event sequence, or zero if the session was already terminal. */
    long finishSession(CoordinatorEvent event, SessionStatus status, SessionSummary summary, String failureReason,
                       List<PartitionRecord> endedPartitions);

    /** Retires any outstanding attempts using the immutable finish time and reason of the terminal session. */
    void reconcileFinishedSession(String sessionId);

    /**
     * Updates the running summary only while the session is RUNNING. Returns whether a row changed.
     * This default is not atomic (it reads the status, then updates), so a session finishing in between can be
     * reopened. {@code JdbcDistributionStore} overrides it with a single conditional UPDATE.
     */
    default boolean updateRunningSessionSummary(String sessionId, SessionSummary summary) {
        var session = findSession(sessionId);
        if (session.isPresent() && session.get().status() == SessionStatus.RUNNING) {
            updateSessionStatus(sessionId, SessionStatus.RUNNING, 0L, summary);
            return true;
        }
        return false;
    }

    Optional<BuildSessionRecord> findSession(String sessionId);

    boolean isSessionRunning(String sessionId);

    Optional<MavenSubmission> findMavenSubmission(String sessionId);

    default List<BuildSessionRecord> listSessions(int limit) {
        return listSessions(limit, false);
    }

    List<BuildSessionRecord> listSessions(int limit, boolean completeGroups);

    default void saveChangedFiles(String sessionId, List<String> changedFiles) {
        saveChangedFiles(sessionId, changedFiles, List.of());
    }

    void saveChangedFiles(String sessionId, List<String> changedFiles, List<WorkspaceChange> workspaceChanges);

    List<WorkspaceChange> findWorkspaceChanges(String sessionId);

    List<String> findChangedFiles(String sessionId);

    void upsertAgentPool(AgentPoolRecord pool);

    /** Creates the pool together with its optional initial key. */
    default void insertAgentPool(AgentPoolRecord pool, StoredRegistrationKey initialKey) {
        insertAgentPool(pool, initialKey, null);
    }

    void insertAgentPool(AgentPoolRecord pool, StoredRegistrationKey initialKey, JdbcWorkerReservationStore.Configuration binding);

    Optional<AgentPoolRecord> findAgentPool(String poolId);

    List<AgentPoolRecord> listAgentPools();

    /** Deletes the pool and all of its registration keys. */
    boolean deleteAgentPool(String poolId);

    /** Assigns zero-based priorities to a permutation of the current pool IDs. */
    void updateAgentPoolPriorities(List<String> orderedPoolIds, long updatedAt);

    void insertRegistrationKey(StoredRegistrationKey key);

    List<StoredRegistrationKey> listRegistrationKeys(String poolId);

    Optional<StoredRegistrationKey> findRegistrationKey(String keyId);

    /** Returns whether the pool owns the key, preserving its first revocation time. */
    boolean revokeRegistrationKey(String poolId, String keyId, long revokedAt);

    void touchRegistrationKeyUsage(String keyId, long usedAt, String workerId);

    /** Stores the sample and discards samples strictly older than the cutoff in one transaction. */
    void recordUsageSample(UsageSampleRecord sample, long pruneBeforeTimestamp);

    List<UsageSampleRecord> listUsageSamples(long fromTimestamp, long toTimestamp);

    void upsertWorker(WorkerRecord worker);

    /** Clears only the BUSY assignment and registration observed during orphan cleanup. */
    boolean resetOrphanedWorker(WorkerRecord observed, long resetAt);

    record RunGroupMember(SessionStatus status, long results) {}

    Map<String, RunGroupMember> findRunGroupMembers(String runGroup);

    default void deleteFinishedSessions(List<String> sessionIds) {
        deleteFinishedSessions(sessionIds, System.currentTimeMillis());
    }

    void deleteFinishedSessions(List<String> sessionIds, long now);

    boolean deleteOfflineWorker(String workerId);

    List<WorkerRecord> listWorkers();

    /** Includes reservation lifecycle data for the Workers view. */
    List<WorkerRecord> withReservationStatus(List<WorkerRecord> workers);

    void savePartition(PartitionRecord partition);

    List<PartitionRecord> listPartitions(String sessionId);

    /** The started partitions of all other sessions in a run group, by start time. */
    List<ShardPartition> listOtherShardPartitions(String runGroup, String sessionId);

    /** Duration of the latest successful grouped session for the same project and shard label. */
    OptionalLong recentShardWallMs(String historyScope, String projectName);

    /**
     * Estimated wall time of this entire capability group in one partition: the median recent run of exactly this
     * group, or else an estimate from per-unit shares of recent partitions of the same phase.
     */
    OptionalLong recentPartitionWallMs(String scope, String module, boolean fork, String workingDirectory,
                                                List<WorkUnitSpec> group);

    record RecoverableWork(String sessionId, SubmitWorkRequest request, SubmitWorkResponse response, int maxRetries) {
    }

    void saveWorkSubmission(String sessionId, SubmitWorkResponse response);

    default long saveWorkSubmission(RecoverableWork work, List<PartitionRecord> partitions, CoordinatorEvent event) {
        return saveWorkSubmission(work, partitions, List.of(), event);
    }

    /**
     * Placement preference of a queued extra batch. While any of the initial partitions of its submission is pending
     * or running, the batch only goes to a fully idle worker that was busy at submission or has received another
     * assignment since.
     */
    record LendingPreference(String partitionId, String sessionId, List<String> initialPartitionIds,
                             List<String> busyWorkerIds) {
        public LendingPreference {
            initialPartitionIds = List.copyOf(initialPartitionIds);
            busyWorkerIds = List.copyOf(busyWorkerIds);
        }
    }

    /** Stores the submission, its partitions and the lending preferences of its extra batches in one transaction. */
    long saveWorkSubmission(RecoverableWork work, List<PartitionRecord> partitions,
                            List<LendingPreference> lendingPreferences, CoordinatorEvent event);

    /** Lending preferences recorded for the session's submissions. */
    List<LendingPreference> listLendingPreferences(String sessionId);

    List<RecoverableWork> listRecoverableWork();

    Long firstSubmittedAt(String sessionId);

    /** How often the build had repeated the tests of this partition when it submitted them; 0 is the first run. */
    int findRerun(String sessionId, String partitionId);

    Optional<SubmitWorkResponse> findWorkSubmission(String sessionId, String submissionId);

    default long appendEvent(CoordinatorEvent event) {
        return appendEvent(event, null, null, List.of());
    }

    /** Returns zero if a partition state change lost the race with the terminal session commit. */
    long appendEvent(CoordinatorEvent event, String deliveryId, TestExecutionRecord result, List<PartitionRecord> partitions);

    /**
     * Same as {@link #appendEvent(CoordinatorEvent, String, TestExecutionRecord, List)}, and saves a failed test's
     * {@code output} under the result's id in the same transaction. The output never goes into the event or the result.
     */
    default long appendEvent(CoordinatorEvent event, String deliveryId, TestExecutionRecord result,
                             List<PartitionRecord> partitions, FailureOutput output) {
        return appendEvent(event, deliveryId, result, partitions);
    }

    /**
     * One event of a worker's test-event batch, its result row, and the failed test's trimmed output to save under the
     * result's id ({@code null} when there is none).
     */
    record TestEventWrite(CoordinatorEvent event, TestExecutionRecord result, FailureOutput output, String encodedEvent) {
        public TestEventWrite(CoordinatorEvent event, TestExecutionRecord result, FailureOutput output) {
            this(event, result, output, null);
        }

        /** Encodes the journal payload before acquiring the lock that orders database commits and live delivery. */
        public TestEventWrite encodeEvent() {
            return new TestEventWrite(event, result, output, eventJson());
        }

        public String eventJson() {
            return encodedEvent == null ? DistributionJson.toJson(event) : encodedEvent;
        }

        public TestEventWrite(CoordinatorEvent event, TestExecutionRecord result) {
            this(event, result, null);
        }
    }

    List<Long> appendTestEvents(String deliveryId, List<TestEventWrite> events);

    /** Commits a local batch with each execution ID also serving as its delivery receipt. */
    List<Long> appendLocalTestEvents(List<TestEventWrite> events);

    /** Previously committed local deliveries for this source and session, in their original commit order. */
    List<TestExecutionRecord> findLocalDeliveries(String sessionId, String workerId, List<String> ids);

    /** Summaries (no chunks, no report file) of the failed tests' output saved for the session. */
    default List<TestLogRecord> listTestLogs(String sessionId) {
        return List.of();
    }

    /** A failed test's saved output, with its chunks, when it belongs to the session. */
    default Optional<TestLogRecord> findTestLog(String sessionId, String executionId) {
        return Optional.empty();
    }

    boolean hasDelivery(String deliveryId);

    void replayEvents(String sessionId, long afterSequence, int globalLimit, Consumer<CoordinatorEvent> consumer);

    /** Streams candidate rows in sequence order, including session and legacy unindexed events.
     * A false callback result releases the cursor as soon as a subscriber disconnects. */
    void replaySubmissionEvents(String sessionId, long afterSequence, Set<String> partitions, Predicate<CoordinatorEvent> consume);

    boolean hasAssignment(String sessionId, String partitionId, int attempt, String workerId, String poolId, String keyId,
                          String reservationId, boolean overflowSlot);

    default void replayPartitionEvents(String sessionId, String partitionId, Consumer<CoordinatorEvent> consumer) {
        replayEvents(sessionId, 0, 0, event -> {
            if (partitionId.equals(event.partitionId())) {
                consumer.accept(event);
            }
        });
    }

    void saveTestExecution(TestExecutionRecord execution);

    List<TestExecutionRecord> listTestExecutions(String sessionId);

    /** Restores the original identity from durable local result events where display fields were clipped. */
    List<TestExecutionRecord> listTestExecutionsForRecovery(String sessionId);

    default Map<String, Long> findHistoricalDurationsMs(Collection<String> workUnitKeys, int recentLimit) {
        return findHistoricalDurationsMs(workUnitKeys, recentLimit, null);
    }

    Map<String, Long> findHistoricalDurationsMs(Collection<String> workUnitKeys, int recentLimit, String historyScope);

    List<TestHistorySummary> listTestHistory(int limit);

    List<TestHistoryRun> listTestHistoryRuns(String projectScope, String workUnitKey, String className,
                                            String testName, int limit);

    @Override
    void close();
}
