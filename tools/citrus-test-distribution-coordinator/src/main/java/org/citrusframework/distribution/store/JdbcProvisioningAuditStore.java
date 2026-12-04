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
    public enum Step { RESERVED, DISPATCH_CLAIMED, PROVIDER_OBSERVED, RELEASE_REQUESTED, REGISTERED, REUSED }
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
