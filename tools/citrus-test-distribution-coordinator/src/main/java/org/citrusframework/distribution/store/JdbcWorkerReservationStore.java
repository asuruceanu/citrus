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

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.provisioning.WorkerReservation;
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
                       WorkerReservation.State providerState, boolean dispatchClaimed, boolean releaseRequested) {
    }

    private static final TypeReference<Map<String, String>> REQUIREMENTS = new TypeReference<>() {};
    private final JdbcDistributionStore store;

    JdbcWorkerReservationStore(JdbcDistributionStore store) {
        this.store = store;
    }

    public long configure(String poolId, long expectedRevision, Configuration config) {
        return store.transact("save worker pool revision", conn -> {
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
        });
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
                event(conn, operationId, reservationId, JdbcProvisioningAuditStore.Step.RESERVED, now);
            }
            return admitted == 1;
        });
    }

    /** Claim before the external call. A restart reconciles a previously claimed send. */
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
                            rows.getObject("dispatch_claimed_at") != null, rows.getObject("cancel_requested_at") != null));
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
