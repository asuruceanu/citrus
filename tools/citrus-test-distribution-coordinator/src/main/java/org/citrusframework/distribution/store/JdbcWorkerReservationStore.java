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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.CoordinatorEvent;
import org.citrusframework.distribution.model.ManagedSessionReceipt;
import org.citrusframework.distribution.model.PartitionRecord;
import org.citrusframework.distribution.model.WorkerDemandRequest;
import org.citrusframework.distribution.model.WorkerStartupState;
import org.citrusframework.distribution.provisioning.WorkerReservation;
import org.citrusframework.distribution.scheduler.CapabilityMatcher;
import tools.jackson.core.type.TypeReference;

import static org.citrusframework.distribution.store.JdbcAccountStore.update;
import static org.citrusframework.distribution.store.JdbcBrowserSessionStore.value;

/** Durable worker slots. All admissions and limit changes serialize on the pool row. */
public final class JdbcWorkerReservationStore {

    public record Configuration(String providerId, String runnerProfile, int profileVersion,
                                Map<String, String> capabilities, Map<String, String> settings,
                                int maxConcurrentWorkers, long registrationTimeoutMs) {
        public Configuration {
            if (providerId == null || providerId.isBlank() || runnerProfile == null || runnerProfile.isBlank()
                    || profileVersion < 1 || maxConcurrentWorkers < 1 || registrationTimeoutMs < 1) {
                throw new IllegalArgumentException("Supply a provider, versioned profile, positive limit and timeout");
            }
            capabilities = Map.copyOf(capabilities);
            settings = Map.copyOf(settings);
        }
    }

    public record Slot(WorkerReservation reservation, String providerId, String operationId, String handle,
                       WorkerReservation.State providerState, boolean dispatchClaimed, boolean releaseRequested, String tier, long createdAt, Long registeredAt) {
    }

    private static final TypeReference<Map<String, String>> REQUIREMENTS = new TypeReference<>() {};
    private final JdbcDistributionStore store;

    JdbcWorkerReservationStore(JdbcDistributionStore store) {
        this.store = store;
    }


    public record Placement(String sessionId, String launcherId, long leaseUntil, boolean closed,
                            Configuration config, ManagedSessionReceipt receipt) {
    }

    public Placement placement(String sessionId) {
        return store.transact("read session placement", conn -> placement(conn, sessionId));
    }

    private static Placement placement(Connection conn, String sessionId) throws SQLException {
        try (var stmt = conn.prepareStatement("""
                SELECT p.*,c.configuration_json,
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
                return new Placement(sessionId, rows.getString("launcher_id"), rows.getLong("lease_until"),
                        rows.getBoolean("admission_closed"), DistributionJson.fromJson(rows.getString("configuration_json"),
                        Configuration.class), receipt);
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
            update(conn, "UPDATE dist_session_placement SET lease_until=?,ownership_verifier=?,ownership_generation=? WHERE session_id=?",
                    now + leaseMs, verifier, stored.receipt().ownershipGeneration() + (sameOwner ? 0 : 1), sessionId);
            return placement(conn, sessionId);
        });
    }

    public boolean renew(String sessionId, String launcher, String verifier, long generation, long now, long leaseMs) {
        return store.transact("renew session ownership", conn -> update(conn, """
                UPDATE dist_session_placement SET lease_until=? WHERE session_id=? AND launcher_id=? AND ownership_verifier=?
                    AND ownership_generation=? AND lease_until>? AND NOT admission_closed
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
                       long now, boolean eligibleWorker) throws SQLException {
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
        var unmatched = groups.keySet().stream().filter(requirements ->
                !CapabilityMatcher.matches(requirements, p.config().capabilities())).toList();
        if (!unmatched.isEmpty()) {
            throw new IllegalArgumentException("UNSATISFIABLE_POOL_CAPABILITIES: " + unmatched);
        }
        var demand = new WorkerDemandRequest(groups.entrySet().stream()
                .map(e -> new WorkerDemandRequest.Group(e.getKey(), e.getValue())).toList());
        if (demandState(conn, session, submission) == null) {
            insertDemand(conn, session, submission, "ACCEPTED", demand, now);
        } else {
            update(conn, """
                    UPDATE dist_worker_demand SET state='ACCEPTED',groups_json=?,accepted_at=? WHERE session_id=? AND submission_id=?
                    """, DistributionJson.toJson(demand), now, session, submission);
        }
        ensureOperation(conn, p, "DEMAND", submission, now);
        if (p.receipt().startupState() == WorkerStartupState.NOT_STARTED) {
            var state = eligibleWorker ? WorkerStartupState.READY : WorkerStartupState.WAITING;
            update(conn, """
                    UPDATE dist_session_placement SET first_submission_at=?,registration_deadline=?,startup_changed_at=?,
                        startup_state=? WHERE session_id=?
                    """, now, now + p.config().registrationTimeoutMs(), now, state.name(), session);
            startupEvent(conn, session, state, now);
        }
    }

    private static void startupEvent(Connection conn, String session, WorkerStartupState state, long now) throws SQLException {
        JdbcDistributionStore.insertEvent(conn, new CoordinatorEvent(0, CoordinatorEvent.WORKER_STARTUP, session,
                null, null, now, Map.of("startupState", state.name())), null);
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
        return store.transact("expire managed session", conn -> {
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
            startupEvent(conn, session, WorkerStartupState.FAILED, now);
            return true;
        });
    }

    public record Demand(String session, String operation, String tier, int count, long since, Map<String, String> requirements) {
    }

    public List<Demand> demand(Placement placement, long now) {
        return store.transact("read live worker demand", conn -> {
            String session = placement.sessionId();
            var demands = new ArrayList<Demand>();
            Map<String, Map<String, String>> runnable = new java.util.HashMap<>();
            try (var parts = conn.prepareStatement("""
                    SELECT p.partition_id,p.required_caps_json FROM dist_partitions p
                    WHERE p.session_id=? AND p.state IN ('PENDING','ASSIGNED','RUNNING')
                    AND NOT EXISTS (SELECT 1 FROM dist_partitions newer WHERE newer.partition_id=p.partition_id AND newer.attempt>p.attempt)
                    """)) {
                parts.setString(1, session);
                try (var rows = parts.executeQuery()) {
                    while (rows.next()) runnable.put(rows.getString(1), DistributionJson.fromJson(rows.getString(2), REQUIREMENTS));
                }
            }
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
                        if ("ACCEPTED".equals(rows.getString("state"))) {
                            var response = DistributionJson.fromJson(rows.getString("response_json"),
                                    org.citrusframework.distribution.model.SubmitWorkResponse.class);
                            Map<Map<String, String>, Integer> counts = new LinkedHashMap<>();
                            for (String id : response.partitionIds()) {
                                if (runnable.containsKey(id)) counts.merge(runnable.get(id), 1, Integer::sum);
                            }
                            groups = counts.entrySet().stream().map(e -> new WorkerDemandRequest.Group(e.getKey(), e.getValue())).toList();
                        }
                        for (var g : groups) {
                            if (CapabilityMatcher.matches(g.requirements(), placement.config().capabilities())) {
                                demands.add(new Demand(session, operationId(session, "DEMAND", submission), rows.getString("state"),
                                        g.parallelBatches(), rows.getLong("created_at"), g.requirements()));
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
                if ("PREWARM".equals(tier)) {
                    update(conn, "UPDATE dist_session_placement SET prewarm_reservation_id=? WHERE session_id=?",
                            reservationId, sessionId);
                }
                event(conn, operationId, reservationId, JdbcProvisioningAuditStore.Step.RESERVED, now);
            }
            return admitted == 1;
        });
    }

    /** Claim before the external call. A restart reconciles a previously claimed send. */

    public record Admission(String providerId, long generation) {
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
            return update(conn, """
                    UPDATE dist_worker_reservations SET registration_verifier=?,registration_expires_at=?,provider_attempt=?
                    WHERE reservation_id=? AND pool_id=? AND provider_handle=? AND registered_at IS NULL
                    AND cancel_requested_at IS NULL AND terminated_at IS NULL AND dispatch_claimed_at IS NOT NULL
                    AND (provider_attempt IS NULL OR provider_attempt=?)
                    """, credentialVerifier, expiresAt, attempt, id, pool, handle, attempt) == 1;
        });
    }

    public Admission register(String pool, org.citrusframework.distribution.model.WorkerRegisterPayload worker, long now) {
        if (worker.sessionId() == null || worker.workerId() == null || worker.registrationCredential() == null
                || worker.reconnectVerifier() == null || !worker.reconnectVerifier().matches("[0-9a-f]{64}")) return null;
        return store.transact("redeem worker registration", conn -> {
            lockSession(conn, worker.sessionId());
            Placement p = placement(conn, worker.sessionId());
            if (p == null || p.closed() || !pool.equals(p.receipt().poolId()) || waitingExpired(p, now)) return null;
            // Authenticate the reservation before acting on a capability discrepancy.
            int redeemed = update(conn, """
                    UPDATE dist_worker_reservations SET registration_verifier=NULL,registered_at=?,reconnect_verifier=?,
                        worker_id=?,connection_generation=1 WHERE reservation_id=? AND session_id=? AND pool_id=?
                        AND registration_verifier=? AND registration_expires_at>? AND registered_at IS NULL
                        AND terminated_at IS NULL AND cancel_requested_at IS NULL
                    """, now, worker.reconnectVerifier(), worker.workerId(), worker.reservationId(), worker.sessionId(), pool,
                    org.citrusframework.distribution.auth.SessionService.digest(worker.registrationCredential()), now);
            if (redeemed == 0) return null;
            if (!CapabilityMatcher.matches(p.config().capabilities(), worker.capabilities())) {
                update(conn, "UPDATE dist_worker_pool_revisions SET suspended=TRUE WHERE pool_id=? AND revision=?",
                        pool, p.receipt().configurationRevision());
                update(conn, """
                        UPDATE dist_worker_reservations SET cancel_requested_at=?,reconnect_verifier=NULL
                        WHERE reservation_id=?
                        """, now, worker.reservationId());
                update(conn, """
                        UPDATE dist_session_placement SET admission_closed=TRUE,startup_state='FAILED',startup_changed_at=?,
                        failure_reason='UNSATISFIABLE_POOL_CAPABILITIES' WHERE pool_id=? AND configuration_revision=? AND NOT admission_closed
                        """, now, pool, p.receipt().configurationRevision());
                startupEvent(conn, worker.sessionId(), WorkerStartupState.FAILED, now);
                return null;
            }
            if (p.receipt().startupState() == WorkerStartupState.WAITING) {
                update(conn, "UPDATE dist_session_placement SET startup_state='READY',startup_changed_at=? WHERE session_id=?",
                        now, worker.sessionId());
                startupEvent(conn, worker.sessionId(), WorkerStartupState.READY, now);
            }
            String op = value(conn, "SELECT operation_id FROM dist_worker_reservations WHERE reservation_id=?", worker.reservationId());
            event(conn, op, worker.reservationId(), JdbcProvisioningAuditStore.Step.REGISTERED, now);
            return new Admission(p.config().providerId(), 1);
        });
    }

    public boolean assignable(String reservation, String session, String worker, long generation) {
        return store.transact("check worker assignment binding", conn -> value(conn, """
                SELECT r.reservation_id FROM dist_worker_reservations r JOIN dist_session_placement p ON r.session_id=p.session_id
                WHERE r.reservation_id=? AND r.session_id=? AND r.worker_id=? AND r.connection_generation=?
                    AND r.registered_at IS NOT NULL AND r.terminated_at IS NULL AND r.cancel_requested_at IS NULL
                    AND NOT p.admission_closed AND p.startup_state='READY'
                """, reservation, session, worker, generation) != null);
    }

    public boolean claimDispatch(String reservationId, long now) {
        return store.transact("claim worker dispatch", conn -> {
            int claimed = update(conn, """
                    UPDATE dist_worker_reservations SET dispatch_claimed_at=? WHERE reservation_id=?
                    AND dispatch_claimed_at IS NULL AND terminated_at IS NULL AND cancel_requested_at IS NULL
                    """, now, reservationId);
            if (claimed == 1) {
                String operation = value(conn, "SELECT operation_id FROM dist_worker_reservations WHERE reservation_id=?", reservationId);
                event(conn, operation, reservationId, JdbcProvisioningAuditStore.Step.DISPATCH_CLAIMED, now);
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
                    UPDATE dist_worker_reservations SET cancel_requested_at=?,
                        terminated_at=CASE WHEN dispatch_claimed_at IS NULL THEN CAST(? AS BIGINT) ELSE terminated_at END
                    WHERE reservation_id=? AND demand_tier IN ('ESTIMATED','PREWARM') AND cancel_requested_at IS NULL
                        AND terminated_at IS NULL AND NOT EXISTS (
                            SELECT 1 FROM dist_partitions p WHERE p.session_id=? AND p.state IN ('PENDING','ASSIGNED','RUNNING'))
                    """, now, now, reservationId, session);
            if (changed == 1) {
                event(conn, operation, reservationId, JdbcProvisioningAuditStore.Step.RELEASE_REQUESTED, now);
            }
            return changed == 1;
        });
    }

    public boolean requestRelease(String reservationId, long now) {
        return store.transact("request worker release", conn -> {
            String operation = lockReservation(conn, reservationId);
            int changed = update(conn, """
                    UPDATE dist_worker_reservations SET cancel_requested_at=?,
                        terminated_at=CASE WHEN dispatch_claimed_at IS NULL THEN CAST(? AS BIGINT) ELSE terminated_at END,
                        provider_state=CASE WHEN dispatch_claimed_at IS NULL THEN 'ABSENT' ELSE provider_state END
                    WHERE reservation_id=? AND cancel_requested_at IS NULL AND terminated_at IS NULL
                    """, now, now, reservationId);
            if (changed == 1) {
                event(conn, operation, reservationId, JdbcProvisioningAuditStore.Step.RELEASE_REQUESTED, now);
            }
            return changed == 1;
        });
    }

    public void observe(String reservationId, String eventId, WorkerReservation.Result result) {
        store.transact("record provider observation", conn -> {
            String operation = lockReservation(conn, reservationId);
            if (value(conn, "SELECT event_id FROM dist_provisioning_events WHERE event_id=?", eventId) != null) {
                return null;
            }
            long observed = result.lastObservedAt().toEpochMilli();
            boolean terminal = result.state() == WorkerReservation.State.TERMINAL || result.state() == WorkerReservation.State.ABSENT;
            int changed = update(conn, """
                    UPDATE dist_worker_reservations SET provider_state=?,provider_handle=COALESCE(?,provider_handle),
                        last_observed_at=?,terminated_at=?,first_inconclusive_at=CASE WHEN ?='UNKNOWN'
                            THEN COALESCE(first_inconclusive_at,CAST(? AS BIGINT)) ELSE NULL END
                    WHERE reservation_id=? AND terminated_at IS NULL AND dispatch_claimed_at IS NOT NULL
                        AND (last_observed_at IS NULL OR last_observed_at<=?)
                    """, result.state().name(), result.handle(), observed, terminal ? observed : null, result.state().name(),
                    observed, reservationId, observed);
            if (changed == 1) {
                boolean unknown = result.state() == WorkerReservation.State.UNKNOWN;
                var outcome = unknown ? JdbcProvisioningAuditStore.Outcome.WAITING : JdbcProvisioningAuditStore.Outcome.PASSED;
                JdbcProvisioningAuditStore.append(conn, new JdbcProvisioningAuditStore.Event(0, eventId, operation,
                        reservationId, null, 1, JdbcProvisioningAuditStore.Source.PROVIDER,
                        JdbcProvisioningAuditStore.Step.PROVIDER_OBSERVED, outcome,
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

    public List<Slot> outstanding() {
        return store.transact("recover outstanding worker reservations", conn -> {
            try (var stmt = conn.prepareStatement("""
                    SELECT r.*, c.configuration_json FROM dist_worker_reservations r JOIN dist_worker_pool_revisions c
                    ON c.pool_id=r.pool_id AND c.revision=r.configuration_revision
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
                            rows.getObject("dispatch_claimed_at") != null, rows.getObject("cancel_requested_at") != null, rows.getString("demand_tier"),
                            rows.getLong("created_at"), (Long) rows.getObject("registered_at")));
                }
                return List.copyOf(slots);
            }
        });
    }

    private static void event(Connection conn, String operation, String reservation, JdbcProvisioningAuditStore.Step step,
                              long now) throws SQLException {
        JdbcProvisioningAuditStore.append(conn, new JdbcProvisioningAuditStore.Event(0, reservation + "/" + step,
                operation, reservation, null, 1, JdbcProvisioningAuditStore.Source.COORDINATOR, step,
                JdbcProvisioningAuditStore.Outcome.PASSED, null, now));
    }

    private static void lockPool(Connection conn, String pool) throws SQLException {
        if (value(conn, "SELECT pool_id FROM dist_agent_pools WHERE pool_id=? FOR UPDATE", pool) == null) {
            throw new NoSuchElementException("Worker pool does not exist");
        }
    }
}
