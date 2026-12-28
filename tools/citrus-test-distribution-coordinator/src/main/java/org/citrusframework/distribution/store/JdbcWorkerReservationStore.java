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

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.ProtocolVersion;
import org.citrusframework.distribution.config.RunnerContract;
import org.citrusframework.distribution.model.CoordinatorEvent;
import org.citrusframework.distribution.model.ManagedSessionReceipt;
import org.citrusframework.distribution.model.PartitionRecord;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerDemandRequest;
import org.citrusframework.distribution.model.WorkerStartupState;
import org.citrusframework.distribution.provisioning.WorkerReservation;
import org.citrusframework.distribution.scheduler.CapabilityMatcher;
import tools.jackson.core.type.TypeReference;

import static org.citrusframework.distribution.store.JdbcAccountStore.update;
import static org.citrusframework.distribution.store.JdbcBrowserSessionStore.value;

/** Durable worker slots. All admissions and limit changes serialize on the pool row. */
public final class JdbcWorkerReservationStore {

    private static final String UNSATISFIABLE = "UNSATISFIABLE_POOL_CAPABILITIES";

    public record Configuration(String providerId, Map<String, String> capabilities, Map<String, String> settings,
                                int maxConcurrentWorkers, long registrationTimeoutMs) {
        public Configuration {
            if (providerId == null || providerId.isBlank() || maxConcurrentWorkers < 1 || registrationTimeoutMs < 1) {
                throw new IllegalArgumentException("Supply a provider, positive limit and timeout");
            }
            capabilities = Map.copyOf(capabilities);
            settings = Map.copyOf(settings);
        }

        public int maxSlotsPerWorker() {
            return WorkerReservation.maxSlotsPerWorker(settings);
        }
    }

    public record Slot(WorkerReservation reservation, String providerId, String operationId, String handle,
                       WorkerReservation.State providerState, Long dispatchClaimedAt, Long releaseRequestedAt, boolean sessionCompleted, String tier, long createdAt, Long registeredAt, long nextRetryAt, boolean cancellationAccepted, boolean operatorDraining) {
        public boolean offersCapacity() { return !releaseRequested() && !operatorDraining; }
        public boolean releaseRequested() { return releaseRequestedAt != null; }
        public boolean dispatchClaimed() { return dispatchClaimedAt != null; }
    }

    private static final TypeReference<Map<String, String>> REQUIREMENTS = new TypeReference<>() {};
    private static final TypeReference<List<WorkUnitSpec>> WORK_UNITS = new TypeReference<>() {};
    private final JdbcDistributionStore store;

    JdbcWorkerReservationStore(JdbcDistributionStore store) {
        this.store = store;
    }


    private record Publisher(Object lock, java.util.function.Consumer<CoordinatorEvent> publish) {}
    private volatile Publisher publisher = new Publisher(this, event -> {});

    /** Share the stream's commit-order lock with transactions that append startup transitions. */
    public void onStartupEvent(Object lock, java.util.function.Consumer<CoordinatorEvent> publish) {
        publisher = new Publisher(lock, publish);
    }

    interface StartupTransaction<T> {
        T execute(Connection conn, List<CoordinatorEvent> events) throws SQLException;
    }

    <T> T withStartupEvents(String operation, StartupTransaction<T> transaction) {
        Publisher target = publisher;
        synchronized (target.lock()) {
            var events = new ArrayList<CoordinatorEvent>();
            T result = store.transact(operation, conn -> transaction.execute(conn, events));
            events.forEach(target.publish());
            return result;
        }
    }

    /**
     * A session's pool placement. {@code observedCapabilities} holds the built-in capabilities ({@code jdk},
     * {@code citrus.workspace.*}) the revision's most recently registered worker reported; it is empty until a worker
     * registers. {@code connectedBuiltIns} holds those of every worker still bound to a live reservation of the
     * revision, which differ while a rolling update of the worker image is in progress. Work is accepted when one of
     * these runtimes can run it. Until a worker reports, built-in requirements are compared with the built-ins the
     * revision declares (revisions saved before workers reported them), or skipped when it declares none. The contract
     * of the build's test runner is compared only while a worker is connected: the remembered one may be from before an
     * upgrade.
     */
    public record Placement(String sessionId, String launcherId, long leaseUntil, boolean closed,
                            Configuration config, ManagedSessionReceipt receipt, Map<String, String> observedCapabilities,
                            List<Map<String, String>> connectedBuiltIns) {
        public Placement {
            observedCapabilities = observedCapabilities == null ? Map.of() : Map.copyOf(observedCapabilities);
            connectedBuiltIns = connectedBuiltIns == null ? List.of() : List.copyOf(connectedBuiltIns);
        }

        /** Whether this revision can run work with these requirements, as far as is known before a worker starts. */
        public boolean satisfies(Map<String, String> requirements) {
            return CapabilityMatcher.matchesManagedRuntimes(connectedBuiltIns.isEmpty()
                    ? CapabilityMatcher.withoutRunnerContract(requirements) : requirements, config.capabilities(), observedRuntimes());
        }

        /** Why workers that could run the work otherwise cannot start its test runner; null if that is not the reason. */
        private String runnerMismatch(Map<String, String> requirements) {
            var required = RunnerContract.supportedBy(requirements);
            var others = CapabilityMatcher.withoutRunnerContract(requirements);
            if (required.isEmpty() || satisfies(requirements) || !satisfies(others)) {
                return null;
            }
            return RunnerContract.mismatch(required.last(), observedRuntimes().stream()
                    .filter(runtime -> CapabilityMatcher.matchesManaged(others, config.capabilities(), runtime))
                    .flatMap(runtime -> RunnerContract.supportedBy(runtime).stream()).toList());
        }

        public void requireCapabilities(Collection<Map<String, String>> groups) {
            var unmet = new TreeSet<String>();
            for (var group : groups) {
                if (group == null || satisfies(group)) {
                    continue;
                }
                String runnerMismatch = runnerMismatch(group);
                if (runnerMismatch != null) {
                    throw new IllegalArgumentException(runnerMismatch);
                }
                int before = unmet.size();
                group.forEach((key, required) -> {
                    if (!satisfies(java.util.Collections.singletonMap(key, required))) {
                        String actual = config.capabilities().get(key);
                        var latest = latestBuiltIns();
                        if (actual == null && latest != null && CapabilityMatcher.isWorkerReported(key)) {
                            actual = latest.get(key);
                        }
                        unmet.add(key + "=" + required + (actual == null ? " (missing)" : " (advertises " + actual + ")"));
                    }
                });
                if (unmet.size() == before) {
                    // Each requirement is met by some worker, but no single worker meets them all.
                    unmet.add(new TreeMap<>(CapabilityMatcher.builtIns(group)) + " (no worker offers them together)");
                }
            }
            if (!unmet.isEmpty()) {
                throw new IllegalArgumentException(UNSATISFIABLE + ": pool revision "
                        + receipt.configurationRevision() + " cannot satisfy " + String.join(", ", unmet));
            }
        }

        /**
         * The runtimes to compare built-ins with: the most recently registered worker and every connected one, else
         * the built-ins a revision saved before the upgrade declares, so it schedules exactly as before; {@code null}
         * (skip built-ins) when there are none of these.
         */
        private List<Map<String, String>> observedRuntimes() {
            var runtimes = new LinkedHashSet<Map<String, String>>();
            if (!observedCapabilities.isEmpty()) {
                runtimes.add(observedCapabilities);
            }
            runtimes.addAll(connectedBuiltIns);
            if (!runtimes.isEmpty()) {
                return List.copyOf(runtimes);
            }
            var declared = latestBuiltIns();
            return declared == null ? null : List.of(declared);
        }

        private Map<String, String> latestBuiltIns() {
            if (!observedCapabilities.isEmpty()) {
                return observedCapabilities;
            }
            var declared = CapabilityMatcher.builtIns(config.capabilities());
            return declared.isEmpty() ? null : declared;
        }
    }

    public Placement placement(String sessionId) {
        return store.transact("read session placement", conn -> placement(conn, sessionId));
    }

    private static Placement placement(Connection conn, String sessionId) throws SQLException {
        try (var stmt = conn.prepareStatement("""
                SELECT p.*,c.configuration_json,c.observed_capabilities_json,
                    (SELECT COALESCE(MAX(sequence_id),0) FROM dist_events e WHERE e.session_id=p.session_id) AS high_water
                FROM dist_session_placement p JOIN dist_worker_pool_revisions c
                ON c.pool_id=p.pool_id AND c.revision=p.configuration_revision WHERE p.session_id=?
                """)) {
            stmt.setString(1, sessionId);
            try (var rows = stmt.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                var receipt = new ManagedSessionReceipt(rows.getString("pool_id"),
                        rows.getLong("configuration_revision"), rows.getLong("ownership_generation"),
                        rows.getString("prewarm_reservation_id"), WorkerStartupState.valueOf(
                        rows.getString("startup_state")), rows.getLong("startup_changed_at"),
                        (Long) rows.getObject("registration_deadline"), rows.getString("failure_reason"), rows.getLong("high_water"));
                String observed = rows.getString("observed_capabilities_json");
                return new Placement(sessionId, rows.getString("launcher_id"), rows.getLong("lease_until"),
                        rows.getBoolean("admission_closed"), DistributionJson.fromJson(rows.getString("configuration_json"),
                        Configuration.class), receipt, observed == null ? Map.of() : DistributionJson.fromJson(observed, REQUIREMENTS),
                        connectedBuiltIns(conn, "pool_id=? AND configuration_revision=?", receipt.poolId(), receipt.configurationRevision()));
            }
        }
    }

    /** The distinct built-ins of the workers bound to the live reservations that {@code condition} selects. */
    private static List<Map<String, String>> connectedBuiltIns(Connection conn, String condition, Object... values) throws SQLException {
        try (var stmt = conn.prepareStatement("""
                SELECT DISTINCT observed_capabilities_json FROM dist_worker_reservations
                WHERE %s AND observed_capabilities_json IS NOT NULL
                    AND registered_at IS NOT NULL AND terminated_at IS NULL AND cancel_requested_at IS NULL
                """.formatted(condition))) {
            for (int i = 0; i < values.length; i++) {
                stmt.setObject(i + 1, values[i]);
            }
            try (var rows = stmt.executeQuery()) {
                var runtimes = new ArrayList<Map<String, String>>();
                while (rows.next()) {
                    runtimes.add(DistributionJson.fromJson(rows.getString(1), REQUIREMENTS));
                }
                return runtimes;
            }
        }
    }

    public Configuration configuration(String pool, long revision) {
        return store.transact("read worker pool revision", conn -> {
            String json = value(conn, "SELECT configuration_json FROM dist_worker_pool_revisions WHERE pool_id=? AND revision=?",
                    pool, revision);
            if (json == null) {
                throw new NoSuchElementException("Missing worker pool revision");
            }
            return DistributionJson.fromJson(json, Configuration.class);
        });
    }

    public void verifyOwner(String sessionId, String launcher, String verifier, long generation, long now) {
        store.transact("verify session ownership", conn -> {
            if (value(conn, """
                    SELECT session_id FROM dist_session_placement WHERE session_id=? AND launcher_id=?
                        AND ownership_verifier=? AND ownership_generation=? AND lease_until>?
                    """, sessionId, launcher, verifier, generation, now) == null) {
                throw new JdbcBrowserSessionStore.Forbidden();
            }
            return null;
        });
    }

    public Placement resume(String sessionId, String launcher, String verifier, String pool, String project,
                            String commit, long now, long leaseMs, long graceMs) {
        return resume(sessionId, launcher, verifier, pool, project, commit, now, leaseMs, graceMs, null);
    }

    public Placement resume(String sessionId, String launcher, String verifier, String pool, String project,
                            String commit, long now, long leaseMs, long graceMs, String buildVerifier) {
        return store.transact("claim session ownership", conn -> {
            lockSession(conn, sessionId);
            Placement stored = placement(conn, sessionId);
            if (stored == null || stored.closed() || !stored.launcherId().equals(launcher)
                    || (pool != null && !pool.equals(stored.receipt().poolId()))
                    || value(conn, """
                    SELECT session_id FROM dist_sessions WHERE session_id=? AND status='RUNNING' AND project_name=?
                        AND git_commit IS NOT DISTINCT FROM CAST(? AS VARCHAR(64))
                    """, sessionId, project, commit) == null) {
                throw new JdbcAccountStore.Conflict("Session ownership, project, revision or selected pool does not match");
            }
            if (stored.leaseUntil() + graceMs <= now || waitingExpired(stored, now)) {
                throw new JdbcAccountStore.Conflict("Session has expired");
            }
            boolean sameOwner = verifier.equals(value(conn, "SELECT ownership_verifier FROM dist_session_placement WHERE session_id=?", sessionId));
            if (!sameOwner && now < stored.leaseUntil()) {
                throw new JdbcAccountStore.Conflict("Session already has a live owner");
            }
            if (!sameOwner && value(conn, """
                    SELECT session_id FROM dist_session_placement WHERE session_id=? AND build_verifier IS NOT NULL
                        AND build_verifier IS DISTINCT FROM CAST(? AS VARCHAR(64))
                    """, sessionId, buildVerifier) != null) {
                throw new JdbcBrowserSessionStore.Forbidden();
            }
            update(conn, "UPDATE dist_session_placement SET lease_until=?,ownership_verifier=?,ownership_generation=? WHERE session_id=?",
                    now + leaseMs, verifier, stored.receipt().ownershipGeneration() + (sameOwner ? 0 : 1), sessionId);
            return placement(conn, sessionId);
        });
    }

    public boolean renew(String sessionId, String launcher, String verifier, long generation, long now, long leaseMs) {
        return store.transact("renew session ownership", conn -> update(conn, """
                UPDATE dist_session_placement SET lease_until=? WHERE session_id=? AND launcher_id=? AND ownership_verifier=?
                    AND ownership_generation=? AND lease_until>? AND EXISTS
                    (SELECT 1 FROM dist_sessions s WHERE s.session_id=dist_session_placement.session_id AND s.status='RUNNING')
                """, now + leaseMs, sessionId, launcher, verifier, generation, now) == 1);
    }

    private static void lockSession(Connection conn, String session) throws SQLException {
        if (value(conn, "SELECT session_id FROM dist_sessions WHERE session_id=? FOR UPDATE", session) == null) {
            throw new NoSuchElementException("Unknown session");
        }
    }

    private static boolean waitingExpired(Placement placement, long now) {
        return placement.receipt().startupState() == WorkerStartupState.WAITING
                && now >= placement.receipt().registrationDeadline();
    }

    public long configure(String poolId, long expectedRevision, Configuration config) {
        return store.transact("save worker pool revision", conn -> configure(conn, poolId, expectedRevision, config));
    }

    /**
     * Saves a new revision of an on-demand pool and gives the pool the revision's capabilities in the same
     * transaction, so the pool and its current revision never disagree about what the pool declares.
     */
    public long configurePool(String poolId, long expectedRevision, Configuration config, long now) {
        return store.transact("save worker pool revision and capabilities", conn -> {
            long revision = configure(conn, poolId, expectedRevision, config);
            update(conn, "UPDATE dist_agent_pools SET capabilities_json=?,updated_at=? WHERE pool_id=?",
                    DistributionJson.toJson(config.capabilities()), now, poolId);
            return revision;
        });
    }

    static long configure(Connection conn, String poolId, long expectedRevision, Configuration config) throws SQLException {
            lockPool(conn, poolId);
            long revision = Long.parseLong(value(conn, """
                    SELECT COALESCE(provisioning_revision,0) FROM dist_agent_pools WHERE pool_id=?
                    """, poolId));
            if (revision != expectedRevision) {
                throw new JdbcAccountStore.Conflict("Worker pool configuration changed. Reload the saved revision.");
            }
            long next = Math.incrementExact(revision);
            update(conn, """
                    INSERT INTO dist_worker_pool_revisions(pool_id,revision,provider_id,configuration_json)
                    VALUES (?,?,?,?)
                    """, poolId, next, config.providerId(), DistributionJson.toJson(config));
            update(conn, "UPDATE dist_agent_pools SET provisioning_revision=?,max_concurrent_workers=? WHERE pool_id=?",
                    next, config.maxConcurrentWorkers(), poolId);
            return next;
    }

    public void bindSession(String sessionId, String poolId, long revision, String launcherId,
                            String verifier, long leaseUntil, long now) {
        store.transact("bind session to worker pool", conn -> {
            bindSession(conn, sessionId, poolId, revision, launcherId, verifier, leaseUntil, now);
            return null;
        });
    }

    static void bindSession(Connection conn, String sessionId, String poolId, long revision, String launcherId,
                            String verifier, long leaseUntil, long now) throws SQLException {
        update(conn, """
                INSERT INTO dist_session_placement(session_id,pool_id,configuration_revision,launcher_id,
                    ownership_verifier,ownership_generation,lease_until,startup_state,startup_changed_at)
                VALUES (?,?,?,?,?,1,?,'NOT_STARTED',?)
                """, sessionId, poolId, revision, launcherId, verifier, leaseUntil, now);
    }


    private static String operationId(String session, String kind, String submission) {
        return UUID.nameUUIDFromBytes((session + "/" + kind + "/" + submission).getBytes(StandardCharsets.UTF_8)).toString();
    }

    public void prewarm(String session, long now) {
        store.transact("request session prewarm", conn -> {
            lockSession(conn, session);
            prewarm(conn, session, now);
            return null;
        });
    }

    static void prewarm(Connection conn, String session, long now) throws SQLException {
        ensureOperation(conn, placement(conn, session), "PREWARM", "", now);
    }

    private static String ensureOperation(Connection conn, Placement placement, String kind, String submission, long now)
            throws SQLException {
        String id = operationId(placement.sessionId(), kind, submission);
        if (value(conn, "SELECT operation_id FROM dist_provisioning_operations WHERE operation_id=?", id) == null) {
            update(conn, """
                    INSERT INTO dist_provisioning_operations(operation_id,pool_id,session_id,initiator,operation_kind,created_at)
                    VALUES (?,?,?,?,?,?)
                    """, id, placement.receipt().poolId(), placement.sessionId(), placement.launcherId(), kind, now);
            JdbcProvisioningAuditStore.append(conn, new JdbcProvisioningAuditStore.Event(0, UUID.randomUUID().toString(), id,
                    null, null, 1, JdbcProvisioningAuditStore.Source.MAVEN, JdbcProvisioningAuditStore.Step.DEMAND_RECEIVED,
                    JdbcProvisioningAuditStore.Outcome.PASSED, null, now));
        }
        return id;
    }

    public void notice(String session, String submission, WorkerDemandRequest demand, long now) {
        store.transact("record discovery notice", conn -> {
            lockSession(conn, session);
            Placement p = placement(conn, session);
            if (p == null || p.closed() || waitingExpired(p, now)) {
                throw new JdbcAccountStore.Conflict("Worker admission is closed");
            }
            String state = demandState(conn, session, submission);
            if (state == null) {
                insertDemand(conn, session, submission, "ESTIMATED", demand, now);
                ensureOperation(conn, p, "DEMAND", submission, now);
            } else if ("ESTIMATED".equals(state)) {
                // Expiry permits authoritative submission but a late notice cannot resurrect an estimate.
                update(conn, """
                        UPDATE dist_worker_demand SET groups_json=?,renewed_at=? WHERE session_id=? AND submission_id=?
                        AND renewed_at>?
                        """, DistributionJson.toJson(demand), now, session, submission, now - 120_000L);
            }
            return null;
        });
    }

    public void withdraw(String session, String submission, long now) {
        store.transact("withdraw discovery notice", conn -> {
            lockSession(conn, session);
            String state = demandState(conn, session, submission);
            if (state == null) {
                insertDemand(conn, session, submission, "WITHDRAWN", new WorkerDemandRequest(List.of()), now);
            } else if ("ESTIMATED".equals(state)) {
                update(conn, "UPDATE dist_worker_demand SET state='WITHDRAWN' WHERE session_id=? AND submission_id=?",
                        session, submission);
            }
            return null;
        });
    }

    private static String demandState(Connection conn, String session, String submission) throws SQLException {
        return value(conn, "SELECT state FROM dist_worker_demand WHERE session_id=? AND submission_id=?", session, submission);
    }

    private static void insertDemand(Connection conn, String session, String submission, String state,
                                     WorkerDemandRequest demand, long now) throws SQLException {
        update(conn, """
                INSERT INTO dist_worker_demand(session_id,submission_id,state,groups_json,created_at,renewed_at,accepted_at)
                VALUES (?,?,?,?,?,?,?)
                """, session, submission, state, DistributionJson.toJson(demand), now, now, "ACCEPTED".equals(state) ? now : null);
    }

    /** Invoked with the locked session row, in the submission and partition transaction. */
    static void accept(Connection conn, String session, String submission, List<PartitionRecord> partitions,
                       long now, boolean eligibleWorker, List<CoordinatorEvent> events) throws SQLException {
        Placement p = placement(conn, session);
        if (p == null || partitions.isEmpty()) {
            return;
        }
        if (p.closed() || waitingExpired(p, now) || "WITHDRAWN".equals(demandState(conn, session, submission))) {
            throw new JdbcAccountStore.Conflict("Submission withdrawn or worker admission closed");
        }
        Map<Map<String, String>, Integer> groups = new LinkedHashMap<>();
        for (var partition : partitions) {
            groups.merge(partition.requiredCapabilities(), 1, Integer::sum);
        }
        p.requireCapabilities(groups.keySet());
        var demand = new WorkerDemandRequest(groups.entrySet().stream()
                .map(e -> new WorkerDemandRequest.Group(e.getKey(), e.getValue())).toList());
        if (demandState(conn, session, submission) == null) {
            insertDemand(conn, session, submission, "ACCEPTED", demand, now);
        } else {
            update(conn, """
                    UPDATE dist_worker_demand SET state='ACCEPTED',groups_json=?,accepted_at=? WHERE session_id=? AND submission_id=?
                    """, DistributionJson.toJson(demand), now, session, submission);
        }
        String operation = ensureOperation(conn, p, "DEMAND", submission, now);
        event(conn, operation, null, JdbcProvisioningAuditStore.Step.WORK_ACCEPTED, now);
        if (p.receipt().startupState() == WorkerStartupState.NOT_STARTED) {
            var state = eligibleWorker ? WorkerStartupState.READY : WorkerStartupState.WAITING;
            update(conn, """
                    UPDATE dist_session_placement SET first_submission_at=?,registration_deadline=?,startup_changed_at=?,
                        startup_state=? WHERE session_id=?
                    """, now, now + p.config().registrationTimeoutMs(), now, state.name(), session);
            startupEvent(conn, events, session, state, now);
        }
    }

    private static void startupEvent(Connection conn, List<CoordinatorEvent> events, String session, WorkerStartupState state, long now) throws SQLException {
        var data = Map.<String, Object>of("startupState", state.name());
        long sequence = JdbcDistributionStore.insertEvent(conn, new CoordinatorEvent(0, CoordinatorEvent.WORKER_STARTUP,
                session, null, null, now, data), null);
        events.add(new CoordinatorEvent(sequence, CoordinatorEvent.WORKER_STARTUP, session, null, null, now, data));
    }

    public List<Placement> sessions() {
        return store.transact("read managed sessions", conn -> {
            try (var query = conn.prepareStatement("SELECT session_id FROM dist_session_placement WHERE NOT admission_closed ORDER BY session_id");
                 var rows = query.executeQuery()) {
                var result = new ArrayList<Placement>();
                while (rows.next()) {
                    result.add(placement(conn, rows.getString(1)));
                }
                return List.copyOf(result);
            }
        });
    }

    public boolean expire(String session, long now, long grace) {
        return withStartupEvents("expire managed session", (conn, events) -> {
            lockSession(conn, session);
            Placement p = placement(conn, session);
            if (p == null || p.closed()) {
                return false;
            }
            boolean startupExpired = waitingExpired(p, now);
            if (!startupExpired && now < p.leaseUntil() + grace) {
                return false;
            }
            String reason = startupExpired ? "WORKER_START_TIMEOUT" : "LAUNCHER_LEASE_EXPIRED";
            update(conn, """
                    UPDATE dist_session_placement SET admission_closed=TRUE,startup_state='FAILED',startup_changed_at=?,
                        failure_reason=? WHERE session_id=?
                    """, now, reason, session);
            try (var stmt = conn.prepareStatement("SELECT operation_id FROM dist_provisioning_operations WHERE session_id=?")) {
                stmt.setString(1, session);
                try (var rows = stmt.executeQuery()) {
                    while (rows.next()) JdbcProvisioningAuditStore.append(conn, new JdbcProvisioningAuditStore.Event(0,
                            UUID.randomUUID().toString(), rows.getString(1), null, null, 1, JdbcProvisioningAuditStore.Source.COORDINATOR,
                            JdbcProvisioningAuditStore.Step.STARTUP_FAILED, JdbcProvisioningAuditStore.Outcome.FAILED,
                            startupExpired ? JdbcProvisioningAuditStore.Diagnostic.REGISTRATION_TIMEOUT : null, now));
                }
            }
            startupEvent(conn, events, session, WorkerStartupState.FAILED, now);
            return true;
        });
    }

    public record Demand(String session, String operation, String tier, int count, long since,
                         Map<String, String> requirements, int isolatedCount) {
        public Demand(String session, String operation, String tier, int count, long since, Map<String, String> requirements) {
            this(session, operation, tier, count, since, requirements, 0);
        }
    }

    /** Persist round-robin position across sweeps and coordinator restarts. */
    public Map<String, Long> lastAdmissions(String tier) {
        return store.transact("read last admissions by session", conn -> {
            try (var stmt = conn.prepareStatement("""
                    SELECT r.session_id,MAX(r.created_at) FROM dist_worker_reservations r
                    JOIN dist_session_placement p ON p.session_id=r.session_id
                    WHERE r.demand_tier=? AND NOT p.admission_closed GROUP BY r.session_id
                    """)) {
                stmt.setString(1, tier);
                var last = new java.util.HashMap<String, Long>();
                try (var rows = stmt.executeQuery()) {
                    while (rows.next()) last.put(rows.getString(1), rows.getLong(2));
                }
                return last;
            }
        });
    }

    /** Includes closed admission so a restart after expiry can finish the abandoned build. */
    public List<String> abandoned(long cutoff) {
        return store.transact("find abandoned builds", conn -> {
            try (var stmt = conn.prepareStatement("""
                    SELECT p.session_id FROM dist_session_placement p JOIN dist_sessions s ON s.session_id=p.session_id
                    WHERE s.status='RUNNING' AND p.admission_closed AND p.lease_until<=?
                    """)) {
                stmt.setLong(1, cutoff);
                try (var rows = stmt.executeQuery()) {
                    var sessions = new ArrayList<String>();
                    while (rows.next()) sessions.add(rows.getString(1));
                    return List.copyOf(sessions);
                }
            }
        });
    }

    public record BorrowedSlots(int count, boolean isolated) {
        public static final BorrowedSlots NONE = new BorrowedSlots(0, false);
    }

    public Map<String, BorrowedSlots> borrowedSlots() {
        return store.transact("read borrowed worker slots", conn -> {
            try (var stmt = conn.prepareStatement("""
                    SELECT p.borrowed_reservation_id,p.work_units_json FROM dist_partitions p
                    WHERE p.borrowed_reservation_id IS NOT NULL AND p.state IN ('ASSIGNED','RUNNING')
                    UNION ALL
                    SELECT c.reservation_id,p.work_units_json FROM dist_borrowed_cancellations c
                    JOIN dist_partitions p ON p.partition_id=c.partition_id AND p.attempt=c.attempt
                    """); var rows = stmt.executeQuery()) {
                var slots = new java.util.HashMap<String, BorrowedSlots>();
                while (rows.next()) {
                    String reservation = rows.getString(1);
                    var previous = slots.getOrDefault(reservation, BorrowedSlots.NONE);
                    slots.put(reservation, new BorrowedSlots(previous.count() + 1,
                            previous.isolated() || containsIsolatedWork(rows.getString(2))));
                }
                return slots;
            }
        });
    }

    private static boolean containsIsolatedWork(String units) {
        return units != null && !units.isBlank() && DistributionJson.fromJson(units, WORK_UNITS).stream().anyMatch(WorkUnitSpec::isolated);
    }

    /**
     * The worker demand of a session. Accepted work the pool revision can no longer run, because a worker reported
     * built-ins that rule it out, fails the session rather than waiting for a worker that will never be started.
     */
    public List<Demand> demand(Placement placement, long now) {
        var unsatisfiable = new boolean[1];
        var demands = readDemand(placement, now, unsatisfiable);
        if (unsatisfiable[0] && failUnsatisfiable(placement.sessionId(), now)) {
            return List.of();
        }
        return demands;
    }

    private List<Demand> readDemand(Placement placement, long now, boolean[] unsatisfiable) {
        return store.transact("read live worker demand", conn -> {
            String session = placement.sessionId();
            var demands = new ArrayList<Demand>();
            boolean sharing = placement.config().maxSlotsPerWorker() > 1;
            var unfinished = unfinishedWork(conn, session, sharing);
            var runnable = unfinished.requirements();
            var isolated = unfinished.isolated();
            try (var stmt = conn.prepareStatement("""
                    SELECT d.*,w.response_json FROM dist_worker_demand d LEFT JOIN dist_work_submissions w
                    ON d.session_id=w.session_id AND d.submission_id=w.submission_id
                    WHERE d.session_id=? AND (d.state='ACCEPTED' OR (d.state='ESTIMATED' AND renewed_at>?))
                    ORDER BY d.created_at,d.submission_id
                    """)) {
                stmt.setString(1, session);
                stmt.setLong(2, now - 120_000L);
                try (var rows = stmt.executeQuery()) {
                    while (rows.next()) {
                        String submission = rows.getString("submission_id");
                        var groups = DistributionJson.fromJson(rows.getString("groups_json"), WorkerDemandRequest.class).groups();
                        Map<Map<String, String>, Integer> isolatedCounts = new LinkedHashMap<>();
                        if ("ACCEPTED".equals(rows.getString("state"))) {
                            var response = DistributionJson.fromJson(rows.getString("response_json"),
                                    org.citrusframework.distribution.model.SubmitWorkResponse.class);
                            Map<Map<String, String>, Integer> counts = new LinkedHashMap<>();
                            for (String id : response.partitionIds()) {
                                if (runnable.containsKey(id)) counts.merge(runnable.get(id), 1, Integer::sum);
                                if (isolated.contains(id)) isolatedCounts.merge(runnable.get(id), 1, Integer::sum);
                            }
                            groups = counts.entrySet().stream().map(e -> new WorkerDemandRequest.Group(e.getKey(), e.getValue())).toList();
                        }
                        for (var g : groups) {
                            if (placement.satisfies(g.requirements())) {
                                demands.add(new Demand(session, operationId(session, "DEMAND", submission), rows.getString("state"),
                                        g.parallelBatches(), rows.getLong("created_at"), g.requirements(), isolatedCounts.getOrDefault(g.requirements(), 0)));
                            } else if ("ACCEPTED".equals(rows.getString("state"))) {
                                unsatisfiable[0] = true;
                            }
                        }
                    }
                }
            }
            if (demands.isEmpty() && placement.receipt().prewarmReservationId() == null) {
                String op = operationId(session, "PREWARM", "");
                String since = value(conn, "SELECT created_at FROM dist_provisioning_operations WHERE operation_id=?", op);
                if (since != null) {
                    demands.add(new Demand(session, op, "PREWARM", 1, Long.parseLong(since), Map.of()));
                }
            }
            return demands;
        });
    }

    /**
     * The requirements of the latest attempt of each partition of a session that still needs a worker of the
     * session's own pool, and which of them hold isolated work when {@code sharing}.
     */
    private record UnfinishedWork(Map<String, Map<String, String>> requirements, Set<String> isolated) {}

    private static UnfinishedWork unfinishedWork(Connection conn, String session, boolean sharing) throws SQLException {
        Map<String, Map<String, String>> requirements = new java.util.HashMap<>();
        var isolated = new HashSet<String>();
        try (var parts = conn.prepareStatement("""
                SELECT p.partition_id,p.required_caps_json%s FROM dist_partitions p
                WHERE p.session_id=? AND p.state IN ('PENDING','ASSIGNED','RUNNING')
                AND p.borrowed_reservation_id IS NULL
                AND (p.state='PENDING' OR NOT EXISTS (
                    SELECT 1 FROM dist_worker_reservations r WHERE r.session_id=p.session_id
                        AND r.worker_id=p.worker_id AND r.terminated_at IS NULL AND r.operator_draining))
                AND NOT EXISTS (SELECT 1 FROM dist_partitions newer WHERE newer.partition_id=p.partition_id AND newer.attempt>p.attempt)
                """.formatted(sharing ? ",p.work_units_json" : ""))) {
            parts.setString(1, session);
            try (var rows = parts.executeQuery()) {
                while (rows.next()) {
                    String id = rows.getString(1);
                    requirements.put(id, DistributionJson.fromJson(rows.getString(2), REQUIREMENTS));
                    if (sharing && containsIsolatedWork(rows.getString(3))) isolated.add(id);
                }
            }
        }
        return new UnfinishedWork(requirements, isolated);
    }

    public boolean reserve(String reservationId, String sessionId, String operationId, String tier,
                           Map<String, String> requirements, long now) {
        return store.transact("reserve worker capacity", conn -> {
            String pool = value(conn, "SELECT pool_id FROM dist_session_placement WHERE session_id=?", sessionId);
            if (pool == null) {
                throw new NoSuchElementException("No selected worker pool for session");
            }
            lockPool(conn, pool);
            String owner = value(conn, "SELECT session_id FROM dist_worker_reservations WHERE reservation_id=?", reservationId);
            if (owner != null) {
                if (!owner.equals(sessionId) || !operationId.equals(value(conn,
                        "SELECT operation_id FROM dist_worker_reservations WHERE reservation_id=?", reservationId))) {
                    throw new JdbcAccountStore.Conflict("Reservation ID belongs to another operation");
                }
                return true;
            }
            if (value(conn, """
                    SELECT operation_id FROM dist_provisioning_operations WHERE operation_id=? AND pool_id=? AND session_id=?
                    """, operationId, pool, sessionId) == null) {
                throw new IllegalStateException("Reservation requires an operation for the same session and pool");
            }
            int admitted = update(conn, """
                    INSERT INTO dist_worker_reservations(reservation_id,pool_id,session_id,configuration_revision,
                        provider_id,requirements_json,demand_tier,created_at,provider_state,operation_id)
                    SELECT ?,s.pool_id,s.session_id,s.configuration_revision,c.provider_id,?,?,?,'UNKNOWN',?
                    FROM dist_session_placement s JOIN dist_agent_pools p ON p.pool_id=s.pool_id
                    JOIN dist_worker_pool_revisions c ON c.pool_id=s.pool_id AND c.revision=s.configuration_revision
                    WHERE s.session_id=? AND NOT s.admission_closed AND NOT c.suspended AND p.max_concurrent_workers >
                        (SELECT COUNT(*) FROM dist_worker_reservations r WHERE r.pool_id=p.pool_id AND r.terminated_at IS NULL)
                    """, reservationId, DistributionJson.toJson(requirements), tier, now, operationId, sessionId);
            if (admitted == 1) {
                String predecessor = value(conn, """
                        SELECT r.reservation_id FROM dist_worker_reservations r
                        WHERE r.session_id=? AND r.terminated_at IS NOT NULL AND r.cancel_requested_at IS NULL
                        AND r.operation_id=? AND NOT EXISTS (SELECT 1 FROM dist_worker_reservations successor
                            WHERE successor.previous_reservation_id=r.reservation_id)
                        ORDER BY r.terminated_at DESC,r.reservation_id FETCH FIRST 1 ROW ONLY
                        """, sessionId, operationId);
                if (predecessor != null) {
                    update(conn, "UPDATE dist_worker_reservations SET previous_reservation_id=? WHERE reservation_id=?",
                            predecessor, reservationId);
                }
                if ("PREWARM".equals(tier)) {
                    update(conn, "UPDATE dist_session_placement SET prewarm_reservation_id=? WHERE session_id=?",
                            reservationId, sessionId);
                }
                event(conn, operationId, reservationId, JdbcProvisioningAuditStore.Step.RESERVED, now);
            } else {
                String key = operationId + "/capacity-wait";
                if (value(conn, "SELECT event_id FROM dist_provisioning_events WHERE event_id=?", key) == null
                        && value(conn, """
                                SELECT pool_id FROM dist_agent_pools p WHERE pool_id=? AND max_concurrent_workers <=
                                    (SELECT COUNT(*) FROM dist_worker_reservations r WHERE r.pool_id=p.pool_id AND r.terminated_at IS NULL)
                                """, pool) != null) {
                    JdbcProvisioningAuditStore.append(conn, new JdbcProvisioningAuditStore.Event(0, key, operationId,
                            null, null, 1, JdbcProvisioningAuditStore.Source.COORDINATOR, JdbcProvisioningAuditStore.Step.CAPACITY_WAIT,
                            JdbcProvisioningAuditStore.Outcome.WAITING, JdbcProvisioningAuditStore.Diagnostic.CAPACITY_UNAVAILABLE, now));
                }
            }
            return admitted == 1;
        });
    }

    public record Admission(String providerId, long generation, boolean draining, boolean recoveryOnly) {
    }

    /** Attribute HTTP handshake evidence only after the pool key and reservation binding match. */
    public void handshake(String reservationId, boolean rejected, long now) {
        store.transact("record worker identity handshake", conn -> {
            String operation = lockReservation(conn, reservationId);
            evidenceOnce(conn, operation, reservationId, rejected ? JdbcProvisioningAuditStore.Step.IDENTITY_REJECTED
                    : JdbcProvisioningAuditStore.Step.HANDSHAKE_RECEIVED, rejected, now);
            return null;
        });
    }

    private static void evidenceOnce(Connection conn, String operation, String id, JdbcProvisioningAuditStore.Step step,
                                     boolean rejected, long now) throws SQLException {
        String key = id + "/" + step;
        if (value(conn, "SELECT event_id FROM dist_provisioning_events WHERE event_id=?", key) == null) {
            JdbcProvisioningAuditStore.append(conn, new JdbcProvisioningAuditStore.Event(0, key, operation, id, null, 1,
                    JdbcProvisioningAuditStore.Source.COORDINATOR, step, rejected ? JdbcProvisioningAuditStore.Outcome.FAILED
                    : JdbcProvisioningAuditStore.Outcome.PASSED, rejected ? JdbcProvisioningAuditStore.Diagnostic.IDENTITY_UNVERIFIED : null, now));
        }
    }

    /** Called only after the provider verified the external run and attempt. Stores only a digest. */
    public boolean authorizeRegistration(String id, String pool, String handle, String attempt,
                                         String credentialVerifier, long expiresAt, long now) {
        return store.transact("authorize verified worker registration", conn -> {
            String session = value(conn, "SELECT session_id FROM dist_worker_reservations WHERE reservation_id=?", id);
            if (session == null) return false;
            lockSession(conn, session);
            Placement p = placement(conn, session);
            if (p == null || p.closed() || waitingExpired(p, now) || expiresAt <= now) return false;
            boolean authorized = update(conn, """
                    UPDATE dist_worker_reservations SET registration_verifier=?,registration_expires_at=?,provider_attempt=?
                    WHERE reservation_id=? AND pool_id=? AND provider_handle=? AND registered_at IS NULL
                    AND cancel_requested_at IS NULL AND terminated_at IS NULL AND dispatch_claimed_at IS NOT NULL
                    AND (provider_attempt IS NULL OR provider_attempt=?)
                    """, credentialVerifier, expiresAt, attempt, id, pool, handle, attempt) == 1;
            if (authorized) evidenceOnce(conn, lockReservation(conn, id), id, JdbcProvisioningAuditStore.Step.IDENTITY_VERIFIED, false, now);
            return authorized;
        });
    }

    public Admission register(String pool, org.citrusframework.distribution.model.WorkerRegisterPayload worker, long now) {
        if (worker.sessionId() == null || worker.workerId() == null || worker.registrationCredential() == null
                || worker.reconnectVerifier() == null || !worker.reconnectVerifier().matches("[0-9a-f]{64}")) return null;
        return withStartupEvents("redeem worker registration", (conn, events) -> {
            lockSession(conn, worker.sessionId());
            Placement p = placement(conn, worker.sessionId());
            if (p == null || p.closed() || !pool.equals(p.receipt().poolId()) || waitingExpired(p, now)) return null;
            boolean twoSlots = p.config().maxSlotsPerWorker() == 2;
            if (worker.overflowSlot() && !twoSlots) return null;
            String generation = generationColumn(worker.overflowSlot());
            String sibling = generationColumn(!worker.overflowSlot());
            // Keep the launch credential until every authorized slot has redeemed it. The
            // first slot binds the reservation to this worker and shared reconnect verifier.
            int redeemed = update(conn, """
                    UPDATE dist_worker_reservations SET
                        registration_verifier=CASE WHEN CAST(? AS BOOLEAN) AND %s=0 THEN registration_verifier ELSE NULL END,
                        registered_at=COALESCE(registered_at,CAST(? AS BIGINT)),reconnect_verifier=?,worker_id=?,%s=1
                    WHERE reservation_id=? AND session_id=? AND pool_id=? AND registration_verifier=?
                        AND registration_expires_at>? AND %s=0 AND terminated_at IS NULL AND cancel_requested_at IS NULL
                        AND (registered_at IS NULL OR (worker_id=? AND reconnect_verifier=?))
                    """.formatted(sibling, generation, generation), twoSlots, now, worker.reconnectVerifier(), worker.workerId(),
                    worker.reservationId(), worker.sessionId(), pool,
                    org.citrusframework.distribution.auth.SessionService.digest(worker.registrationCredential()), now,
                    worker.workerId(), worker.reconnectVerifier());
            String operation = value(conn, "SELECT operation_id FROM dist_worker_reservations WHERE reservation_id=? AND session_id=? AND pool_id=?",
                    worker.reservationId(), worker.sessionId(), pool);
            if (redeemed == 0) {
                if (operation != null) evidenceOnce(conn, operation, worker.reservationId(), JdbcProvisioningAuditStore.Step.REGISTRATION_REJECTED, true, now);
                return null;
            }
            if (!CapabilityMatcher.matches(p.config().capabilities(), worker.capabilities())) {
                evidenceOnce(conn, operation, worker.reservationId(), JdbcProvisioningAuditStore.Step.REGISTRATION_REJECTED, true, now);
                update(conn, "UPDATE dist_worker_pool_revisions SET suspended=TRUE WHERE pool_id=? AND revision=?",
                        pool, p.receipt().configurationRevision());
                update(conn, """
                        UPDATE dist_worker_reservations SET cancel_requested_at=?,reconnect_verifier=NULL,registered_at=NULL
                        WHERE reservation_id=?
                        """, now, worker.reservationId());
                var affected = new ArrayList<String>();
                try (var stmt = conn.prepareStatement("""
                        SELECT session_id FROM dist_session_placement WHERE pool_id=? AND configuration_revision=?
                        AND NOT admission_closed ORDER BY session_id FOR UPDATE
                        """)) {
                    stmt.setString(1, pool);
                    stmt.setLong(2, p.receipt().configurationRevision());
                    try (var rows = stmt.executeQuery()) {
                        while (rows.next()) affected.add(rows.getString(1));
                    }
                }
                for (String session : affected) {
                    failUnsatisfiable(conn, events, session, UNSATISFIABLE, now);
                }
                return null;
            }
            var reported = CapabilityMatcher.builtIns(worker.capabilities());
            if (!reported.isEmpty()) {
                // A worker that reports no built-ins must not reset the revision to skipping them.
                String json = DistributionJson.toJson(new TreeMap<>(reported));
                update(conn, "UPDATE dist_worker_pool_revisions SET observed_capabilities_json=? WHERE pool_id=? AND revision=?",
                        json, pool, p.receipt().configurationRevision());
                update(conn, "UPDATE dist_worker_reservations SET observed_capabilities_json=? WHERE reservation_id=?",
                        json, worker.reservationId());
            }
            String unmet = unmetDemand(conn, placement(conn, worker.sessionId()));
            if (unmet == null) {
                unmet = ownRunnerMismatch(conn, worker.sessionId());
            }
            if (unmet != null) {
                // The image cannot run this build. Other builds on the revision may still fit it, so only this one fails.
                evidenceOnce(conn, operation, worker.reservationId(), JdbcProvisioningAuditStore.Step.REGISTRATION_REJECTED, true, now);
                update(conn, """
                        UPDATE dist_worker_reservations SET cancel_requested_at=?,reconnect_verifier=NULL,registered_at=NULL
                        WHERE reservation_id=?
                        """, now, worker.reservationId());
                failUnsatisfiable(conn, events, worker.sessionId(), unmet, now);
                return null;
            }
            if (p.receipt().startupState() == WorkerStartupState.WAITING) {
                update(conn, "UPDATE dist_session_placement SET startup_state='READY',startup_changed_at=? WHERE session_id=?",
                        now, worker.sessionId());
                startupEvent(conn, events, worker.sessionId(), WorkerStartupState.READY, now);
            }
            evidenceOnce(conn, operation, worker.reservationId(), JdbcProvisioningAuditStore.Step.REGISTERED, false, now);
            return admission(conn, p.config().providerId(), worker.reservationId(), generation, false);
        });
    }

    /**
     * Releases the reservation of a worker that was refused because it speaks another protocol, and fails the build
     * that waits for it: every worker of the pool revision runs the same image. A session without submitted work stays
     * open, so that its submission reports the reason. Only a worker holding the reservation's credential has an effect.
     */
    public void refuseProtocol(String pool, org.citrusframework.distribution.model.WorkerRegisterPayload worker, long now) {
        if (worker.sessionId() == null || worker.registrationCredential() == null) return;
        withStartupEvents("refuse worker protocol", (conn, events) -> {
            if (value(conn, "SELECT session_id FROM dist_sessions WHERE session_id=? FOR UPDATE", worker.sessionId()) == null) {
                return null;
            }
            int released = update(conn, """
                    UPDATE dist_worker_reservations SET cancel_requested_at=?,registration_verifier=NULL
                    WHERE reservation_id=? AND session_id=? AND pool_id=? AND registration_verifier=?
                        AND registration_expires_at>? AND registered_at IS NULL AND terminated_at IS NULL
                        AND cancel_requested_at IS NULL
                    """, now, worker.reservationId(), worker.sessionId(), pool,
                    org.citrusframework.distribution.auth.SessionService.digest(worker.registrationCredential()), now);
            if (released == 0) return null;
            evidenceOnce(conn, lockReservation(conn, worker.reservationId()), worker.reservationId(),
                    JdbcProvisioningAuditStore.Step.REGISTRATION_REJECTED, true, now);
            // Without the release versions the text always fits the failure_reason column.
            String reason = ProtocolVersion.mismatch(Integer.toString(ProtocolVersion.WORKER), null, "worker",
                    Objects.toString(worker.protocolVersion(), null), null);
            if (update(conn, """
                    UPDATE dist_session_placement SET admission_closed=TRUE,startup_state='FAILED',startup_changed_at=?,
                        failure_reason=? WHERE session_id=? AND startup_state='WAITING' AND NOT admission_closed
                    """, now, reason, worker.sessionId()) == 1) {
                startupEvent(conn, events, worker.sessionId(), WorkerStartupState.FAILED, now);
            }
            return null;
        });
    }

    /** Fails the session's accepted demand if its pool revision still cannot run it. */
    private boolean failUnsatisfiable(String session, long now) {
        return withStartupEvents("fail unsatisfiable worker demand", (conn, events) -> {
            lockSession(conn, session);
            Placement current = placement(conn, session);
            String unmet = current == null || current.closed() ? null : unmetDemand(conn, current);
            if (unmet == null) {
                return false;
            }
            failUnsatisfiable(conn, events, session, unmet, now);
            return true;
        });
    }

    private static void failUnsatisfiable(Connection conn, List<CoordinatorEvent> events, String session, String reason,
                                          long now) throws SQLException {
        update(conn, """
                UPDATE dist_session_placement SET admission_closed=TRUE,startup_state='FAILED',startup_changed_at=?,
                failure_reason=? WHERE session_id=?
                """, now, reason, session);
        startupEvent(conn, events, session, WorkerStartupState.FAILED, now);
    }

    /** Why the placement's revision cannot run the session's accepted unfinished work, or null if it can. */
    private static String unmetDemand(Connection conn, Placement placement) throws SQLException {
        String unmet = null;
        for (var requirements : acceptedRequirements(conn, placement.sessionId())) {
            if (!placement.satisfies(requirements)) {
                String runnerMismatch = placement.runnerMismatch(requirements);
                if (runnerMismatch != null) {
                    return runnerMismatch;
                }
                unmet = UNSATISFIABLE;
            }
        }
        return unmet;
    }

    /**
     * Why none of the session's own workers can start the test runner of its accepted unfinished work, or null if one can.
     * Unlike for other capabilities, a worker of another session does not count.
     */
    private static String ownRunnerMismatch(Connection conn, String session) throws SQLException {
        var supported = new TreeSet<Integer>();
        connectedBuiltIns(conn, "session_id=?", session).forEach(worker -> supported.addAll(RunnerContract.supportedBy(worker)));
        for (var requirements : acceptedRequirements(conn, session)) {
            var required = RunnerContract.supportedBy(requirements);
            if (!supported.containsAll(required)) {
                return RunnerContract.mismatch(required.last(), supported);
            }
        }
        return null;
    }

    /**
     * The requirements of the session's accepted work that is still unfinished. Work that already completed, failed or
     * was cancelled no longer needs a worker.
     */
    private static Set<Map<String, String>> acceptedRequirements(Connection conn, String session) throws SQLException {
        var unfinished = unfinishedWork(conn, session, false).requirements();
        var accepted = new LinkedHashSet<Map<String, String>>();
        if (unfinished.isEmpty()) {
            return accepted;
        }
        try (var stmt = conn.prepareStatement("""
                SELECT w.response_json FROM dist_worker_demand d JOIN dist_work_submissions w
                ON d.session_id=w.session_id AND d.submission_id=w.submission_id
                WHERE d.session_id=? AND d.state='ACCEPTED'
                """)) {
            stmt.setString(1, session);
            try (var rows = stmt.executeQuery()) {
                while (rows.next()) {
                    var response = DistributionJson.fromJson(rows.getString(1),
                            org.citrusframework.distribution.model.SubmitWorkResponse.class);
                    for (String id : response.partitionIds()) {
                        var requirements = unfinished.get(id);
                        if (requirements != null) {
                            accepted.add(requirements);
                        }
                    }
                }
            }
        }
        return accepted;
    }

    public Admission reconnect(String pool, org.citrusframework.distribution.model.WorkerRegisterPayload worker,
                               String verifier, long now) {
        return store.transact("resume authenticated worker", conn -> {
            lockSession(conn, worker.sessionId());
            Placement p = placement(conn, worker.sessionId());
            if (p == null || !pool.equals(p.receipt().poolId())
                    || !CapabilityMatcher.matches(p.config().capabilities(), worker.capabilities())) return null;
            if (p.closed() ? !hasRetainedReservation(conn, worker.reservationId(), now) : waitingExpired(p, now)) {
                return null;
            }
            String generation = generationColumn(worker.overflowSlot());
            int changed = update(conn, """
                    UPDATE dist_worker_reservations SET %s=%s+1
                    WHERE reservation_id=? AND session_id=? AND pool_id=? AND worker_id=? AND reconnect_verifier=?
                    AND %s>0 AND registered_at IS NOT NULL AND terminated_at IS NULL AND cancel_requested_at IS NULL
                    """.formatted(generation, generation, generation), worker.reservationId(), worker.sessionId(), pool,
                    worker.workerId(), verifier);
            if (changed == 0) return null;
            // A reservation kept across a coordinator restart or upgrade may hold no built-ins yet (it predates
            // recording them per reservation), so the resumed worker reports them as a registering worker does.
            var reported = CapabilityMatcher.builtIns(worker.capabilities());
            if (!reported.isEmpty()) {
                update(conn, "UPDATE dist_worker_reservations SET observed_capabilities_json=? WHERE reservation_id=?",
                        DistributionJson.toJson(new TreeMap<>(reported)), worker.reservationId());
            }
            return admission(conn, p.config().providerId(), worker.reservationId(), generation, p.closed());
        });
    }

    private static final String RECOVERABLE_BORROWS = """
            SELECT p.partition_id FROM dist_partitions p
            JOIN dist_session_placement b ON p.session_id=b.session_id AND NOT b.admission_closed
            WHERE p.borrowed_reservation_id=?
                AND (p.state IN ('ASSIGNED','RUNNING') OR p.borrowed_recovery_until>?)
            """;

    // The two slot processes share a lifetime. Either previously redeemed slot may reconnect while
    // the reservation is retained, but only the slot that ran an attempt may deliver its results.
    private static boolean hasRetainedReservation(Connection conn, String reservation, long now) throws SQLException {
        return value(conn, RECOVERABLE_BORROWS, reservation, now) != null || value(conn, """
                SELECT partition_id FROM dist_borrowed_cancellations WHERE reservation_id=?
                """, reservation) != null;
    }

    public boolean mayReplayBorrowedAttempt(String reservation, boolean overflow, String partition, int attempt, long now) {
        // Open lenders use the normal exact-slot assignment history, including attempts recorded before V17.
        return store.transact("check borrowed journal recovery", conn -> value(conn, """
                SELECT r.reservation_id FROM dist_worker_reservations r
                JOIN dist_session_placement lender ON lender.session_id=r.session_id
                WHERE r.reservation_id=? AND (NOT lender.admission_closed OR EXISTS (
                """ + RECOVERABLE_BORROWS + " AND p.borrowed_overflow_slot=? AND p.partition_id=? AND p.attempt=?))",
                reservation, reservation, now, overflow, partition, attempt) != null);
    }

    private static Admission admission(Connection conn, String providerId, String reservation, String generationColumn,
                                       boolean recoveryOnly) throws SQLException {
        try (var query = conn.prepareStatement("SELECT " + generationColumn
                + ", operator_draining FROM dist_worker_reservations WHERE reservation_id=?")) {
            query.setString(1, reservation);
            try (var row = query.executeQuery()) {
                row.next();
                return new Admission(providerId, row.getLong(1), row.getBoolean(2), recoveryOnly);
            }
        }
    }

    // The provisioning sweep holds this monitor from its demand read through reservation admission.
    public synchronized void drainWorkerReservation(String reservation) {
        store.transact("drain worker reservation", conn -> update(conn,
                "UPDATE dist_worker_reservations SET operator_draining=TRUE WHERE reservation_id=?", reservation));
    }

    private static String generationColumn(boolean overflowSlot) {
        return overflowSlot ? "overflow_generation" : "connection_generation";
    }

    public boolean assignable(String reservation, String session, String worker, long generation) {
        return assignable(reservation, session, worker, generation, false);
    }

    public boolean assignable(String reservation, String session, String worker, long generation, boolean overflowSlot) {
        return currentBinding(reservation, session, worker, generation, overflowSlot, null);
    }

    public String siblingLauncher(String borrower, String lender, long now) {
        return store.transact("authorize sibling reservation", conn -> siblingLauncher(conn, borrower, lender, now));
    }

    private static String siblingLauncher(Connection conn, String borrower, String lender, long now) throws SQLException {
        return value(conn, """
                SELECT b.launcher_id FROM dist_session_placement b JOIN dist_session_placement l
                    ON b.pool_id=l.pool_id AND b.launcher_id=l.launcher_id AND b.build_verifier=l.build_verifier
                JOIN dist_sessions bs ON bs.session_id=b.session_id
                JOIN dist_sessions ls ON ls.session_id=l.session_id AND ls.run_group=bs.run_group
                WHERE b.session_id=? AND l.session_id=? AND NOT b.admission_closed AND NOT l.admission_closed
                    AND b.lease_until>? AND l.lease_until>? AND bs.status='RUNNING' AND ls.status='RUNNING'
                    AND (b.registration_deadline IS NULL OR b.startup_state='READY' OR b.registration_deadline>=?)
                """, borrower, lender, now, now, now);
    }

    /** Serialize the claim with capacity planning, then take the publisher lock for commit and broadcast. */
    public synchronized boolean assignBorrowed(String lender, String reservation, long generation, boolean overflow,
                                               PartitionRecord assignment, Map<String, Object> data, long now) {
        String session = assignment.sessionId();
        return withStartupEvents("assign borrowed worker", (conn, events) -> {
            lockSession(conn, lender);
            lockSession(conn, session);
            lockReservation(conn, reservation);
            if (siblingLauncher(conn, session, lender, now) == null || !currentBinding(conn, reservation, lender,
                    assignment.workerId(), generation, overflow, null)) return false;
            store.savePartition(conn, assignment);
            update(conn, """
                    UPDATE dist_partitions SET borrowed_reservation_id=?,borrowed_overflow_slot=?
                    WHERE partition_id=? AND attempt=?
                    """, reservation, overflow, assignment.partitionId(), assignment.attempt());
            if (update(conn, """
                    UPDATE dist_session_placement SET startup_state='READY',startup_changed_at=?
                    WHERE session_id=? AND startup_state='WAITING' AND NOT admission_closed
                    """, now, session) == 1) startupEvent(conn, events, session, WorkerStartupState.READY, now);
            var assigned = new CoordinatorEvent(0, "partition.assigned", session, assignment.partitionId(), assignment.workerId(), now, data);
            long sequence = JdbcDistributionStore.insertEvent(conn, assigned, null);
            JdbcProvisioningAuditStore.partitionTransition(conn, assigned, sequence);
            events.add(new CoordinatorEvent(sequence, assigned.type(), session, assigned.partitionId(), assigned.workerId(), now, data));
            return true;
        });
    }

    public boolean mayReport(String reservation, String session, String worker, long generation, boolean overflowSlot) {
        return mayReport(reservation, session, worker, generation, overflowSlot, session);
    }

    public boolean mayReport(String reservation, String session, String worker, long generation, boolean overflowSlot,
                             String resultSession) {
        return currentBinding(reservation, session, worker, generation, overflowSlot, resultSession);
    }

    private boolean currentBinding(String reservation, String session, String worker, long generation, boolean overflowSlot,
                                   String resultSession) {
        return generation > 0 && store.transact("check worker assignment binding", conn ->
                currentBinding(conn, reservation, session, worker, generation, overflowSlot, resultSession));
    }

    private static boolean currentBinding(Connection conn, String reservation, String session, String worker,
                                          long generation, boolean overflowSlot, String resultSession) throws SQLException {
        return value(conn, """
                SELECT r.reservation_id FROM dist_worker_reservations r JOIN dist_session_placement p ON r.session_id=p.session_id
                JOIN dist_session_placement target ON target.session_id=? AND NOT target.admission_closed
                WHERE r.reservation_id=? AND r.session_id=? AND r.worker_id=? AND r.%s=?
                    AND r.registered_at IS NOT NULL AND r.terminated_at IS NULL AND r.cancel_requested_at IS NULL
                    AND (p.startup_state IN ('READY','NOT_STARTED') OR (p.admission_closed AND p.session_id<>target.session_id))
                    AND (CAST(? AS BOOLEAN) OR NOT r.operator_draining)
                """.formatted(generationColumn(overflowSlot)), resultSession == null ? session : resultSession,
                reservation, session, worker, generation, resultSession != null) != null;
    }

    public boolean claimDispatch(Slot slot, boolean keyRequired, long now) {
        String key = slot.reservation().settings().get("registrationKeyId");
        if ((keyRequired && (key == null || key.isBlank())) || key != null && store.findRegistrationKey(key).filter(k -> k.metadata().revokedAt() == null
                && slot.reservation().poolId().equals(k.metadata().poolId())).isEmpty()) {
            withStartupEvents("reject revoked worker pool binding", (conn, events) -> {
                String session = slot.reservation().sessionId();
                lockSession(conn, session);
                int changed = update(conn, """
                        UPDATE dist_session_placement SET admission_closed=TRUE,startup_state='FAILED',startup_changed_at=?,
                            failure_reason='POOL_KEY_UNAVAILABLE' WHERE session_id=? AND NOT admission_closed
                        """, now, session);
                if (changed == 1) startupEvent(conn, events, session, WorkerStartupState.FAILED, now);
                return null;
            });
            requestRelease(slot.reservation().reservationId(), now);
            return false;
        }
        return claimDispatch(slot.reservation().reservationId(), now);
    }

    public boolean claimDispatch(String reservationId, long now) {
        return store.transact("claim worker dispatch", conn -> {
            int claimed = update(conn, """
                    UPDATE dist_worker_reservations SET dispatch_claimed_at=? WHERE reservation_id=?
                    AND dispatch_claimed_at IS NULL AND terminated_at IS NULL AND cancel_requested_at IS NULL
                    AND EXISTS (SELECT 1 FROM dist_session_placement p JOIN dist_worker_pool_revisions c
                        ON c.pool_id=p.pool_id AND c.revision=p.configuration_revision
                        WHERE p.session_id=dist_worker_reservations.session_id AND NOT p.admission_closed AND NOT c.suspended)
                    """, now, reservationId);
            if (claimed == 1) {
                String operation = value(conn, "SELECT operation_id FROM dist_worker_reservations WHERE reservation_id=?", reservationId);
                JdbcProvisioningAuditStore.append(conn, new JdbcProvisioningAuditStore.Event(0, UUID.randomUUID().toString(),
                        operation, reservationId, null, 1, JdbcProvisioningAuditStore.Source.COORDINATOR,
                        JdbcProvisioningAuditStore.Step.DISPATCH_CLAIMED, JdbcProvisioningAuditStore.Outcome.PASSED, null, now));
            }
            return claimed == 1;
        });
    }


    /** Recheck promotion and assignment under the same session lock used for authoritative submission. */
    public boolean reclaimSpeculative(String reservationId, long now) {
        return store.transact("reclaim unused speculative worker", conn -> {
            String session = value(conn, "SELECT session_id FROM dist_worker_reservations WHERE reservation_id=?", reservationId);
            lockSession(conn, session);
            String operation = lockReservation(conn, reservationId);
            int changed = update(conn, """
                    UPDATE dist_worker_reservations SET cancel_requested_at=?,next_retry_at=NULL,reconnect_verifier=NULL,registration_verifier=NULL,
                        terminated_at=CASE WHEN dispatch_claimed_at IS NULL THEN CAST(? AS BIGINT) ELSE terminated_at END
                    WHERE reservation_id=? AND demand_tier IN ('ESTIMATED','PREWARM') AND cancel_requested_at IS NULL
                        AND terminated_at IS NULL AND NOT EXISTS (
                            SELECT 1 FROM dist_partitions p WHERE p.session_id=? AND p.state IN ('PENDING','ASSIGNED','RUNNING'))
                        AND NOT EXISTS (SELECT 1 FROM dist_borrowed_cancellations c
                            WHERE c.reservation_id=dist_worker_reservations.reservation_id)
                        AND NOT EXISTS (SELECT 1 FROM dist_provisioning_events WHERE reservation_id=? AND step_code='FIRST_ASSIGNMENT')
                    """, now, now, reservationId, session, reservationId);
            if (changed == 1) {
                event(conn, operation, reservationId, JdbcProvisioningAuditStore.Step.SPECULATIVE_RECLAIM, now);
                event(conn, operation, reservationId, JdbcProvisioningAuditStore.Step.RELEASE_REQUESTED, now);
            }
            return changed == 1;
        });
    }

    public record BorrowedCancellation(String sessionId, String partitionId, int attempt) {}

    public BorrowedCancellation borrowedCancellation(String reservation, boolean overflow) {
        return store.transact("read borrowed cancellation", conn -> {
            try (var query = conn.prepareStatement("""
                    SELECT session_id,partition_id,attempt FROM dist_borrowed_cancellations
                    WHERE reservation_id=? AND overflow_slot=?
                    """)) {
                query.setString(1, reservation);
                query.setBoolean(2, overflow);
                try (var row = query.executeQuery()) {
                    return row.next() ? new BorrowedCancellation(row.getString(1), row.getString(2), row.getInt(3)) : null;
                }
            }
        });
    }

    public void confirmCancellation(String reservation, String lender, boolean overflow, long generation,
                                    String partition, int attempt, boolean eligible, long now) {
        withStartupEvents("acknowledge worker cancellation", (conn, events) -> {
            // A late acknowledgement may arrive after the reservation has already terminated and been deleted.
            value(conn, "SELECT session_id FROM dist_sessions WHERE session_id=? FOR UPDATE", lender);
            if (value(conn, "SELECT reservation_id FROM dist_worker_reservations WHERE reservation_id=? AND session_id=? AND "
                    + generationColumn(overflow) + "=? FOR UPDATE", reservation, lender, generation) == null) return null;
            update(conn, """
                    DELETE FROM dist_borrowed_cancellations
                    WHERE reservation_id=? AND overflow_slot=? AND partition_id=? AND attempt=?
                    """, reservation, overflow, partition, attempt);
            if (eligible && update(conn, """
                    UPDATE dist_session_placement SET startup_state='READY',startup_changed_at=?
                    WHERE session_id=? AND NOT admission_closed AND startup_state='WAITING' AND registration_deadline>?
                    AND EXISTS (SELECT 1 FROM dist_worker_reservations r WHERE r.reservation_id=?
                        AND r.terminated_at IS NULL AND r.cancel_requested_at IS NULL AND NOT r.operator_draining)
                    """, now, lender, now, reservation) == 1) {
                startupEvent(conn, events, lender, WorkerStartupState.READY, now);
            }
            return null;
        });
    }

    /** Obligations on this reservation that must survive both provider release and session deletion. */
    private static final String BORROWED_WORK = """
            EXISTS (SELECT 1 FROM dist_borrowed_cancellations c
                WHERE c.reservation_id=dist_worker_reservations.reservation_id)
            OR EXISTS (SELECT 1 FROM dist_partitions p
                WHERE p.borrowed_reservation_id=dist_worker_reservations.reservation_id AND p.state IN ('ASSIGNED','RUNNING'))
            OR EXISTS (SELECT 1 FROM dist_partitions p
                JOIN dist_session_placement b ON b.session_id=p.session_id AND NOT b.admission_closed
                WHERE p.borrowed_reservation_id=dist_worker_reservations.reservation_id AND p.borrowed_recovery_until>?)
            """;

    static boolean protectsSession(Connection conn, String session, long now) throws SQLException {
        // Borrower partition rows supply isolation metadata until the worker acknowledges cancellation.
        return value(conn, """
                SELECT session_id FROM dist_borrowed_cancellations WHERE session_id=?
                UNION ALL
                SELECT session_id FROM dist_worker_reservations WHERE session_id=? AND (%s)
                """.formatted(BORROWED_WORK), session, session, now) != null;
    }

    public boolean requestRelease(String reservationId, long now) {
        return store.transact("request worker release", conn -> {
            String operation = lockReservation(conn, reservationId);
            int changed = update(conn, """
                    UPDATE dist_worker_reservations SET cancel_requested_at=?,next_retry_at=NULL,reconnect_verifier=NULL,registration_verifier=NULL,
                        terminated_at=CASE WHEN dispatch_claimed_at IS NULL THEN CAST(? AS BIGINT) ELSE terminated_at END,
                        provider_state=CASE WHEN dispatch_claimed_at IS NULL THEN 'ABSENT' ELSE provider_state END
                    WHERE reservation_id=? AND cancel_requested_at IS NULL AND terminated_at IS NULL
                        AND NOT (%s)
                    """.formatted(BORROWED_WORK), now, now, reservationId, now);
            if (changed == 1) {
                event(conn, operation, reservationId, JdbcProvisioningAuditStore.Step.RELEASE_REQUESTED, now);
            }
            return changed == 1;
        });
    }

    public void observe(String reservationId, String eventId, WorkerReservation.Result result) {
        withStartupEvents("record provider observation", (conn, events) -> {
            String operation = lockReservation(conn, reservationId);
            if (value(conn, "SELECT event_id FROM dist_provisioning_events WHERE event_id=?", eventId) != null) {
                return null;
            }
            long observed = result.lastObservedAt().toEpochMilli();
            boolean terminal = result.state() == WorkerReservation.State.TERMINAL || result.state() == WorkerReservation.State.ABSENT;
            String firstUnknown = value(conn, "SELECT first_inconclusive_at FROM dist_worker_reservations WHERE reservation_id=?", reservationId);
            boolean unknown = result.state() == WorkerReservation.State.UNKNOWN;
            long retryDelay = unknown && firstUnknown != null
                    ? Math.clamp(observed - Long.parseLong(firstUnknown), 5_000L, 120_000L) : 5_000L;
            int changed = update(conn, """
                    UPDATE dist_worker_reservations SET provider_state=?,provider_handle=COALESCE(?,provider_handle),
                        last_observed_at=?,terminated_at=?,next_retry_at=?,first_inconclusive_at=CASE WHEN ?='UNKNOWN'
                            THEN COALESCE(first_inconclusive_at,CAST(? AS BIGINT)) ELSE NULL END
                    WHERE reservation_id=? AND terminated_at IS NULL AND dispatch_claimed_at IS NOT NULL
                        AND (last_observed_at IS NULL OR last_observed_at<=?)
                    """, result.state().name(), result.handle(), observed, terminal ? observed : null, observed + retryDelay, result.state().name(),
                    observed, reservationId, observed);
            if (changed == 1) {
                if (terminal) {
                    update(conn, "DELETE FROM dist_borrowed_cancellations WHERE reservation_id=?", reservationId);
                }
                if (result.reason() == WorkerReservation.Diagnostic.RETRY_BEFORE_DISPATCH) {
                    update(conn, """
                            UPDATE dist_worker_reservations SET dispatch_claimed_at=NULL,
                                terminated_at=CASE WHEN cancel_requested_at IS NULL THEN NULL ELSE CAST(? AS BIGINT) END
                            WHERE reservation_id=?
                            """, observed, reservationId);
                }
                if (result.state() == WorkerReservation.State.ABSENT) {
                    String session = value(conn, "SELECT session_id FROM dist_worker_reservations WHERE reservation_id=?", reservationId);
                    if (update(conn, """
                            UPDATE dist_session_placement SET admission_closed=TRUE,startup_state='FAILED',startup_changed_at=?,
                                failure_reason='PROVIDER_DISPATCH_REJECTED' WHERE session_id=? AND NOT admission_closed
                            """, observed, session) == 1) startupEvent(conn, events, session, WorkerStartupState.FAILED, observed);
                }
                if (result.reason() == WorkerReservation.Diagnostic.CANCELLATION_ACCEPTED) {
                    String acknowledgement = reservationId + "/cancel-accepted";
                    if (value(conn, "SELECT event_id FROM dist_provisioning_events WHERE event_id=?", acknowledgement) == null) {
                        JdbcProvisioningAuditStore.append(conn, new JdbcProvisioningAuditStore.Event(0, acknowledgement, operation,
                                reservationId, null, 1, JdbcProvisioningAuditStore.Source.PROVIDER, JdbcProvisioningAuditStore.Step.CANCELLATION_ACCEPTED,
                                JdbcProvisioningAuditStore.Outcome.PASSED, null, observed));
                    }
                }
                var outcome = result.state() == WorkerReservation.State.ABSENT ? JdbcProvisioningAuditStore.Outcome.FAILED
                        : unknown ? JdbcProvisioningAuditStore.Outcome.WAITING : JdbcProvisioningAuditStore.Outcome.PASSED;
                JdbcProvisioningAuditStore.append(conn, new JdbcProvisioningAuditStore.Event(0, eventId, operation,
                        reservationId, null, 1, JdbcProvisioningAuditStore.Source.PROVIDER,
                        switch (result.state()) {
                            case QUEUED -> JdbcProvisioningAuditStore.Step.PROVIDER_QUEUED;
                            case ACTIVE -> JdbcProvisioningAuditStore.Step.PROVIDER_ACTIVE;
                            case TERMINAL -> JdbcProvisioningAuditStore.Step.RELEASE_CONFIRMED;
                            default -> JdbcProvisioningAuditStore.Step.PROVIDER_OBSERVED;
                        }, outcome,
                        result.reason() != null ? JdbcProvisioningAuditStore.Diagnostic.valueOf(result.reason().name()) :
                                unknown ? JdbcProvisioningAuditStore.Diagnostic.UNKNOWN_DISPATCH : null, observed));
            }
            return null;
        });
    }

    private static String lockReservation(Connection conn, String reservationId) throws SQLException {
        String operation = value(conn, "SELECT operation_id FROM dist_worker_reservations WHERE reservation_id=? FOR UPDATE",
                reservationId);
        if (operation == null) {
            throw new NoSuchElementException("Unknown worker reservation");
        }
        return operation;
    }

    public void linkReused(String reservation, String borrowingOperation, long now) {
        store.transact("link reused worker capacity", conn -> {
            String owner = lockReservation(conn, reservation);
            String event = UUID.nameUUIDFromBytes(("reuse:" + reservation + ":" + borrowingOperation)
                    .getBytes(StandardCharsets.UTF_8)).toString();
            if (value(conn, "SELECT event_id FROM dist_provisioning_events WHERE event_id=?", event) == null) {
                JdbcProvisioningAuditStore.append(conn, new JdbcProvisioningAuditStore.Event(0, event, owner, reservation,
                        borrowingOperation, 1, JdbcProvisioningAuditStore.Source.COORDINATOR, JdbcProvisioningAuditStore.Step.REUSED,
                        JdbcProvisioningAuditStore.Outcome.PASSED, null, now));
            }
            return null;
        });
    }

    public void recordReconciliation(Slot slot, String actor, long now) {
        store.transact("audit requested reconciliation", conn -> {
            var reservation = slot.reservation();
            String owner = lockReservation(conn, reservation.reservationId());
            String operation = UUID.randomUUID().toString();
            update(conn, """
                    INSERT INTO dist_provisioning_operations(operation_id,pool_id,session_id,initiator,operation_kind,created_at)
                    VALUES (?,?,?,?,'RECONCILE',?)
                    """, operation, reservation.poolId(), reservation.sessionId(), actor, now);
            JdbcProvisioningAuditStore.append(conn, new JdbcProvisioningAuditStore.Event(0, operation, operation,
                    reservation.reservationId(), owner, 1, JdbcProvisioningAuditStore.Source.ADMINISTRATOR,
                    JdbcProvisioningAuditStore.Step.RECONCILE_REQUESTED, JdbcProvisioningAuditStore.Outcome.PASSED, null, now));
            return null;
        });
    }

    public List<Slot> outstanding() {
        return store.transact("recover outstanding worker reservations", conn -> {
            try (var stmt = conn.prepareStatement("""
                    SELECT r.*, c.configuration_json, s.status AS session_status, EXISTS (SELECT 1 FROM dist_provisioning_events e
                        WHERE e.event_id = r.reservation_id || '/cancel-accepted') AS cancellation_accepted
                    FROM dist_worker_reservations r JOIN dist_worker_pool_revisions c
                    ON c.pool_id=r.pool_id AND c.revision=r.configuration_revision
                    LEFT JOIN dist_sessions s ON s.session_id=r.session_id
                    WHERE r.terminated_at IS NULL ORDER BY r.created_at,r.reservation_id
                    """); var rows = stmt.executeQuery()) {
                var slots = new ArrayList<Slot>();
                while (rows.next()) {
                    var config = DistributionJson.fromJson(rows.getString("configuration_json"), Configuration.class);
                    var reservation = new WorkerReservation(rows.getString("reservation_id"), rows.getString("session_id"),
                            rows.getString("pool_id"), rows.getLong("configuration_revision"), config.settings(),
                            DistributionJson.fromJson(rows.getString("requirements_json"), REQUIREMENTS));
                    slots.add(new Slot(reservation, rows.getString("provider_id"), rows.getString("operation_id"),
                            rows.getString("provider_handle"), WorkerReservation.State.valueOf(rows.getString("provider_state")),
                            (Long) rows.getObject("dispatch_claimed_at"), (Long) rows.getObject("cancel_requested_at"),
                            "PASSED".equals(rows.getString("session_status")) || "FAILED".equals(rows.getString("session_status")),
                            rows.getString("demand_tier"),
                            rows.getLong("created_at"), (Long) rows.getObject("registered_at"), rows.getLong("next_retry_at"), rows.getBoolean("cancellation_accepted"),
                            rows.getBoolean("operator_draining")));
                }
                return List.copyOf(slots);
            }
        });
    }

    private static void event(Connection conn, String operation, String reservation, JdbcProvisioningAuditStore.Step step,
                              long now) throws SQLException {
        JdbcProvisioningAuditStore.append(conn, new JdbcProvisioningAuditStore.Event(0, (reservation == null ? operation : reservation) + "/" + step,
                operation, reservation, null, 1, JdbcProvisioningAuditStore.Source.COORDINATOR, step,
                JdbcProvisioningAuditStore.Outcome.PASSED, null, now));
    }

    private static void lockPool(Connection conn, String pool) throws SQLException {
        if (value(conn, "SELECT pool_id FROM dist_agent_pools WHERE pool_id=? FOR UPDATE", pool) == null) {
            throw new NoSuchElementException("Worker pool does not exist");
        }
    }
}
