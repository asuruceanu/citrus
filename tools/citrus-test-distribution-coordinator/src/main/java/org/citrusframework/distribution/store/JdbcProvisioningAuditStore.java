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

import static org.citrusframework.distribution.store.JdbcAccountStore.update;

/** Append-only observations. Business writers append on the connection that commits their transition. */
public final class JdbcProvisioningAuditStore {

    public enum Source { COORDINATOR, PROVIDER, MAVEN, ADMINISTRATOR }
    public enum Outcome { PASSED, FAILED, WAITING, SKIPPED }
    public enum Step { RESERVED, DISPATCH_CLAIMED, PROVIDER_OBSERVED, RELEASE_REQUESTED, REGISTERED, REUSED, CONFIGURATION_CHECK }
    public enum Diagnostic { UNKNOWN_DISPATCH, ACCESS_DENIED, REGISTRATION_TIMEOUT, CAPACITY_UNAVAILABLE }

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


    public record Operation(String id, String poolId, String sessionId, String initiator, String kind,
                            long createdAt, long requested, long registered) {
    }

    public void validation(String pool, String actor, boolean passed, long now) {
        store.transact("audit configuration check", conn -> {
            String operation = java.util.UUID.randomUUID().toString();
            update(conn, """
                    INSERT INTO dist_provisioning_operations(operation_id,pool_id,session_id,initiator,operation_kind,created_at)
                    VALUES (?,?,NULL,?,'VALIDATE',?)
                    """, operation, pool == null ? "draft" : pool, actor, now);
            append(conn, new Event(0, operation, operation, null, null, 1, Source.ADMINISTRATOR, Step.CONFIGURATION_CHECK,
                    passed ? Outcome.PASSED : Outcome.FAILED, null, now));
            return null;
        });
    }

    public List<Operation> operations(String pool, String session, String outcome, int offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 1000) throw new IllegalArgumentException("Invalid audit page");
        StringBuilder sql = new StringBuilder("""
                SELECT o.*, (SELECT COUNT(*) FROM dist_worker_reservations r WHERE r.operation_id=o.operation_id) AS requested,
                  (SELECT COUNT(*) FROM dist_worker_reservations r WHERE r.operation_id=o.operation_id AND r.registered_at IS NOT NULL) AS registered
                FROM dist_provisioning_operations o WHERE 1=1
                """);
        List<String> filter = new ArrayList<>();
        if (pool != null) { sql.append(" AND o.pool_id=?"); filter.add(pool); }
        if (session != null) { sql.append(" AND o.session_id=?"); filter.add(session); }
        if (outcome != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM dist_provisioning_events e WHERE e.operation_id=o.operation_id AND e.outcome=?)");
            filter.add(Outcome.valueOf(outcome).name());
        }
        sql.append(" ORDER BY o.created_at DESC,o.operation_id OFFSET ? ROWS FETCH NEXT ? ROWS ONLY");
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
                            rows.getLong("created_at"), rows.getLong("requested"), rows.getLong("registered")));
                }
                return List.copyOf(operations);
            }
        });
    }

    public List<Event> events(String operationId, long afterSequence, int limit) {
        if (limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("Audit page size must be between 1 and 1000");
        }
        return store.transact("read provisioning history", conn -> {
            try (var stmt = conn.prepareStatement("""
                    SELECT * FROM dist_provisioning_events
                    WHERE (operation_id=? OR related_operation_id=?) AND sequence_id>?
                    ORDER BY sequence_id FETCH FIRST ? ROWS ONLY
                    """)) {
                stmt.setString(1, operationId);
                stmt.setString(2, operationId);
                stmt.setLong(3, afterSequence);
                stmt.setInt(4, limit);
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
