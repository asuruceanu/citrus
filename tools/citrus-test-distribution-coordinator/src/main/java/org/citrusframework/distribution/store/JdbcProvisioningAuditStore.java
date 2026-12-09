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
import java.util.Locale;

import org.citrusframework.distribution.provisioning.WorkerProvisioner.ValidationReport;

import static org.citrusframework.distribution.store.JdbcAccountStore.update;

/** Append-only observations. Business writers append on the connection that commits their transition. */
public final class JdbcProvisioningAuditStore {

    public enum Source { COORDINATOR, PROVIDER, MAVEN, ADMINISTRATOR }
    public enum Outcome { PASSED, FAILED, WAITING, SKIPPED }
    public enum Step { CAPACITY_WAIT, SPECULATIVE_RECLAIM, RESERVED, DISPATCH_CLAIMED, PROVIDER_OBSERVED, RELEASE_REQUESTED, HANDSHAKE_RECEIVED, IDENTITY_REJECTED, IDENTITY_VERIFIED, REGISTRATION_REJECTED, REGISTERED, REUSED, DEMAND_RECEIVED, WORK_ACCEPTED, STARTUP_FAILED, PROVIDER_QUEUED, PROVIDER_ACTIVE, CANCELLATION_ACCEPTED, RELEASE_CONFIRMED, RECONCILE_REQUESTED, FIRST_ASSIGNMENT, WORKER_LOST, PARTITION_RETRY, CREDENTIAL_REFERENCE, AUTHENTICATION, DESTINATION, EXECUTION_PERMISSION, EXECUTION_DEFINITION, CONFIGURATION_CHECK }
    public enum Diagnostic { RETRY_BEFORE_DISPATCH, UNKNOWN_DISPATCH, ACCESS_DENIED, IDENTITY_UNVERIFIED, DISPATCH_REJECTED, CANCELLATION_ACCEPTED, REGISTRATION_TIMEOUT, CAPACITY_UNAVAILABLE }

    public record Event(long sequence, String eventId, String operationId, String reservationId,
                        String relatedOperationId, int attempt, Source source, Step step,
                        Outcome outcome, Diagnostic diagnostic, long occurredAt) {
    }

    private final JdbcDistributionStore store;

    JdbcProvisioningAuditStore(JdbcDistributionStore store) {
        this.store = store;
    }

    public void open(String operationId, String poolId, String sessionId, String initiator, String kind, long now) {
        store.transact("open provisioning operation", conn -> {
            update(conn, """
                    INSERT INTO dist_provisioning_operations
                    (operation_id, pool_id, session_id, initiator, operation_kind, created_at) VALUES (?,?,?,?,?,?)
                    """, operationId, poolId, sessionId, initiator, kind, now);
            return null;
        });
    }

    static void append(Connection conn, Event event) throws SQLException {
        update(conn, """
                INSERT INTO dist_provisioning_events
                (event_id, operation_id, reservation_id, related_operation_id, attempt, observed_source,
                 step_code, outcome, diagnostic_code, occurred_at) VALUES (?,?,?,?,?,?,?,?,?,?)
                """, event.eventId(), event.operationId(), event.reservationId(), event.relatedOperationId(),
                event.attempt(), event.source().name(), event.step().name(), event.outcome().name(),
                event.diagnostic() == null ? null : event.diagnostic().name(), event.occurredAt());
    }


    /** Attribute scheduler evidence to the admitted worker that owned the completed attempt. */
    static void partitionTransition(Connection conn, org.citrusframework.distribution.model.CoordinatorEvent event,
                                    long sequence) throws SQLException {
        Step step = switch (event.type()) {
            case "partition.assigned" -> Step.FIRST_ASSIGNMENT;
            case "partition.requeued" -> Step.PARTITION_RETRY;
            case "partition.lost" -> Step.WORKER_LOST;
            default -> null;
        };
        if (step == null || event.workerId() == null) return;
        int attempt = event.data().get("attempt") instanceof Number n ? n.intValue() :
                event.data().get("nextAttempt") instanceof Number next ? next.intValue() : 1;
        try (var stmt = conn.prepareStatement("""
                SELECT r.reservation_id,r.operation_id FROM dist_worker_reservations r
                LEFT JOIN dist_partitions p ON p.partition_id=? AND p.attempt=?
                WHERE (r.reservation_id=p.borrowed_reservation_id OR (p.borrowed_reservation_id IS NULL AND r.session_id=?))
                    AND r.worker_id=? AND r.registered_at IS NOT NULL
                ORDER BY r.registered_at DESC FETCH FIRST 1 ROW ONLY
                """)) {
            stmt.setString(1, event.partitionId());
            stmt.setInt(2, attempt);
            stmt.setString(3, event.sessionId());
            stmt.setString(4, event.workerId());
            try (var rows = stmt.executeQuery()) {
                if (!rows.next()) return;
                String id = rows.getString(1);
                String key = step == Step.FIRST_ASSIGNMENT ? id + "/first-assignment" : "partition-event/" + sequence;
                if (step == Step.FIRST_ASSIGNMENT) {
                    try (var check = conn.prepareStatement("SELECT event_id FROM dist_provisioning_events WHERE event_id=?")) {
                        check.setString(1, key);
                        try (var seen = check.executeQuery()) { if (seen.next()) return; }
                    }
                }
                append(conn, new Event(0, key, rows.getString(2), id, null, Math.max(1, attempt), Source.COORDINATOR, step,
                        step == Step.WORKER_LOST ? Outcome.FAILED : Outcome.PASSED, null, event.timestamp()));
            }
        }
    }

    public record Operation(String id, String poolId, String sessionId, String initiator, String kind,
                            long createdAt, long requested, long registered, String operationOutcome) {
    }

    public String beginValidation(String pool, String actor, long now) {
        String operation = java.util.UUID.randomUUID().toString();
        open(operation, pool == null ? "draft" : pool, null, actor, "VALIDATE", now);
        return operation;
    }

    public void validation(String operation, ValidationReport report, long now) {
        store.transact("audit configuration check", conn -> {
            for (var check : report.checks()) {
                Outcome outcome = switch (check.outcome()) {
                    case PASSED -> Outcome.PASSED;
                    case FAILED -> Outcome.FAILED;
                    case SKIPPED -> Outcome.SKIPPED;
                    case UNVERIFIED -> Outcome.WAITING;
                };
                append(conn, new Event(0, operation + "/" + check.stage(), operation, null, null, 1, Source.PROVIDER,
                        Step.valueOf(check.stage().name()), outcome,
                        outcome == Outcome.WAITING ? Diagnostic.IDENTITY_UNVERIFIED : null, now));
            }
            append(conn, new Event(0, operation, operation, null, null, 1, Source.ADMINISTRATOR, Step.CONFIGURATION_CHECK,
                    report.errors().isEmpty() ? Outcome.PASSED : Outcome.FAILED, null, now));
            return null;
        });
    }

    public List<Operation> operations(String pool, String session, String outcome, int offset, int limit) {
        return operations(pool, session, outcome, null, offset, limit);
    }

    public List<Operation> operations(String pool, String session, String outcome, String request, int offset, int limit) {
        return operations(pool, session, outcome, request, null, null, offset, limit);
    }

    public List<Operation> operations(String pool, String session, String outcome, String request, String query, String operationOutcome, int offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 1000) throw new IllegalArgumentException("Invalid audit page");
        StringBuilder sql = new StringBuilder("""
                SELECT report.* FROM (SELECT o.*,
                  TRIM(CASE
                    WHEN EXISTS (SELECT 1 FROM dist_provisioning_events e WHERE e.operation_id=o.operation_id
                        AND e.outcome='FAILED') THEN 'FAILED'
                    WHEN EXISTS (SELECT 1 FROM dist_provisioning_events e WHERE e.operation_id=o.operation_id
                        AND e.step_code='CONFIGURATION_CHECK' AND e.outcome='PASSED') THEN 'PASSED'
                    WHEN EXISTS (SELECT 1 FROM dist_worker_reservations r WHERE r.operation_id=o.operation_id
                        AND r.terminated_at IS NULL) THEN 'WAITING'
                    WHEN EXISTS (SELECT 1 FROM dist_provisioning_events e
                        JOIN dist_worker_reservations r ON r.reservation_id=e.reservation_id
                        WHERE e.related_operation_id=o.operation_id AND e.step_code='REUSED'
                          AND r.registered_at IS NULL AND r.terminated_at IS NULL) THEN 'WAITING'
                    WHEN EXISTS (SELECT 1 FROM dist_worker_reservations r WHERE r.operation_id=o.operation_id
                        AND (r.cancel_requested_at IS NOT NULL OR r.registered_at IS NOT NULL)) THEN 'PASSED'
                    WHEN EXISTS (SELECT 1 FROM dist_provisioning_events e
                        JOIN dist_worker_reservations r ON r.reservation_id=e.reservation_id
                        WHERE e.related_operation_id=o.operation_id AND e.step_code='REUSED' AND e.outcome='PASSED'
                          AND (r.registered_at IS NOT NULL OR r.cancel_requested_at IS NOT NULL)) THEN 'PASSED'
                    ELSE 'WAITING'
                  END) AS operation_outcome,
                  (SELECT COUNT(*) FROM dist_worker_reservations r WHERE r.operation_id=o.operation_id) AS requested,
                  (SELECT COUNT(*) FROM dist_worker_reservations r WHERE r.operation_id=o.operation_id AND r.registered_at IS NOT NULL) AS registered
                FROM dist_provisioning_operations o WHERE 1=1
                """);
        List<String> filter = new ArrayList<>();
        if (query != null && !query.isBlank()) {
            sql.append(" AND (LOWER(o.operation_id) LIKE ? ESCAPE '!' OR LOWER(o.pool_id) LIKE ? ESCAPE '!' OR LOWER(o.session_id) LIKE ? ESCAPE '!')");
            String pattern = "%" + query.trim().toLowerCase(Locale.ROOT).replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
            filter.addAll(List.of(pattern, pattern, pattern));
        }
        if (request != null) { sql.append(" AND o.operation_id=?"); filter.add(request); }
        if (pool != null) { sql.append(" AND o.pool_id=?"); filter.add(pool); }
        if (session != null) { sql.append(" AND o.session_id=?"); filter.add(session); }
        if (outcome != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM dist_provisioning_events e WHERE e.operation_id=o.operation_id AND e.outcome=?)");
            filter.add(Outcome.valueOf(outcome).name());
        }
        sql.append(") report");
        if (operationOutcome != null) {
            sql.append(" WHERE report.operation_outcome=?");
            filter.add(Outcome.valueOf(operationOutcome).name());
        }
        sql.append(" ORDER BY report.created_at DESC,report.operation_id OFFSET ? ROWS FETCH NEXT ? ROWS ONLY");
        return store.transact("read provisioning operations", conn -> {
            try (var stmt = conn.prepareStatement(sql.toString())) {
                int i = 1;
                for (String parameter : filter) stmt.setString(i++, parameter);
                stmt.setInt(i++, offset);
                stmt.setInt(i, limit);
                var operations = new ArrayList<Operation>();
                try (var rows = stmt.executeQuery()) {
                    while (rows.next()) operations.add(new Operation(rows.getString("operation_id"), rows.getString("pool_id"),
                            rows.getString("session_id"), rows.getString("initiator"), rows.getString("operation_kind"),
                            rows.getLong("created_at"), rows.getLong("requested"), rows.getLong("registered"), rows.getString("operation_outcome")));
                }
                return List.copyOf(operations);
            }
        });
    }

    public record ReservationDetail(String id, String previousReservationId, String workerId, String handle,
                                    String state, long createdAt, Long observedAt, Long nextRetryAt, Long firstInconclusiveAt, Long terminatedAt) {}

    public List<ReservationDetail> reservations(String operation) {
        return reservations(operation, 0, null);
    }

    public List<ReservationDetail> reservations(String operation, int offset, Integer limit) {
        if (offset < 0 || (limit != null && (limit < 1 || limit > 1000))) {
            throw new IllegalArgumentException("Invalid reservation page");
        }
        return store.transact("read operation reservations", conn -> {
            try (var stmt = conn.prepareStatement("""
                    SELECT r.* FROM dist_worker_reservations r WHERE r.operation_id=? OR EXISTS (
                        SELECT 1 FROM dist_provisioning_events e WHERE e.reservation_id=r.reservation_id
                        AND (e.operation_id=? OR e.related_operation_id=?))
                    ORDER BY r.created_at,r.reservation_id OFFSET ? ROWS
                    """ + (limit == null ? "" : " FETCH NEXT ? ROWS ONLY"))) {
                stmt.setString(1, operation);
                stmt.setString(2, operation);
                stmt.setString(3, operation);
                stmt.setInt(4, offset);
                if (limit != null) stmt.setInt(5, limit);
                try (var rows = stmt.executeQuery()) {
                    var reservations = new ArrayList<ReservationDetail>();
                    while (rows.next()) reservations.add(new ReservationDetail(rows.getString("reservation_id"),
                            rows.getString("previous_reservation_id"), rows.getString("worker_id"), rows.getString("provider_handle"),
                            rows.getString("provider_state"), rows.getLong("created_at"), (Long) rows.getObject("last_observed_at"),
                            (Long) rows.getObject("next_retry_at"), (Long) rows.getObject("first_inconclusive_at"), (Long) rows.getObject("terminated_at")));
                    return List.copyOf(reservations);
                }
            }
        });
    }

    public List<Event> events(String operationId, long afterSequence, int limit) {
        return events(operationId, afterSequence, limit, null, null);
    }

    public List<Event> events(String operationId, long afterSequence, int limit, String reservation, String outcome) {
        if (limit < 1 || limit > 1000 || afterSequence < 0) {
            throw new IllegalArgumentException("Audit page size must be between 1 and 1000");
        }
        return store.transact("read provisioning history", conn -> {
            try (var stmt = conn.prepareStatement("""
                    SELECT * FROM dist_provisioning_events
                    WHERE (operation_id=? OR related_operation_id=?) AND sequence_id>?
                    """ + (reservation == null ? "" : " AND (reservation_id=? OR reservation_id IS NULL)")
                    + (outcome == null ? "" : " AND outcome=?")
                    + " ORDER BY sequence_id FETCH FIRST ? ROWS ONLY")) {
                stmt.setString(1, operationId);
                stmt.setString(2, operationId);
                stmt.setLong(3, afterSequence);
                int index = 4;
                if (reservation != null) stmt.setString(index++, reservation);
                if (outcome != null) stmt.setString(index++, Outcome.valueOf(outcome).name());
                stmt.setInt(index, limit);
                try (var rows = stmt.executeQuery()) {
                    var events = new ArrayList<Event>();
                    while (rows.next()) {
                        String diagnostic = rows.getString("diagnostic_code");
                        events.add(new Event(rows.getLong("sequence_id"), rows.getString("event_id"),
                                rows.getString("operation_id"), rows.getString("reservation_id"),
                                rows.getString("related_operation_id"), rows.getInt("attempt"),
                                Source.valueOf(rows.getString("observed_source")), Step.valueOf(rows.getString("step_code")),
                                Outcome.valueOf(rows.getString("outcome")),
                                diagnostic == null ? null : Diagnostic.valueOf(diagnostic), rows.getLong("occurred_at")));
                    }
                    return List.copyOf(events);
                }
            }
        });
    }
}
