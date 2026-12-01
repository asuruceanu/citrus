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

package org.citrusframework.distribution.migration;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import org.citrusframework.distribution.model.CoordinatorEvent;
import org.citrusframework.distribution.model.OutputChunk;
import org.citrusframework.distribution.store.DistributionStore;
import org.citrusframework.distribution.store.DuplicateDeliveryException;
import org.citrusframework.distribution.store.JdbcDistributionStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The populated schema captured from the coordinator before migration history was introduced. */
public final class BranchDatabaseFixture {

    public static final String SESSION_ID = "seed-session";
    public static final String INITIAL_PARTITION_ID = "seed-initial";
    public static final String EXTRA_PARTITION_ID = "seed-extra";
    public static final String LENDER_ID = "seed-lender";

    private static final String DELIVERY_ID = "seed-delivery";
    private static final Map<String, List<String>> KEYS = Map.ofEntries(
            Map.entry("dist_sessions", List.of("session_id")),
            Map.entry("dist_session_changes", List.of("session_id", "file_path")),
            Map.entry("dist_workers", List.of("worker_id")),
            Map.entry("dist_agent_pools", List.of("pool_id")),
            Map.entry("dist_registration_keys", List.of("key_id")),
            Map.entry("dist_usage_samples", List.of("sampled_at")),
            Map.entry("dist_partitions", List.of("partition_id", "attempt")),
            Map.entry("dist_work_submissions", List.of("session_id", "submission_id")),
            Map.entry("dist_events", List.of("sequence_id")),
            Map.entry("dist_test_executions", List.of("id")),
            Map.entry("dist_lending_preferences", List.of("partition_id")),
            Map.entry("dist_test_failure_output", List.of("execution_id")));

    private BranchDatabaseFixture() {
    }

    public static void seed(Connection connection) throws IOException, SQLException {
        String dialect = connection.getMetaData().getDatabaseProductName().equals("PostgreSQL") ? "postgresql" : "hsqldb";
        String fixture = "populated-" + dialect + ".sql";
        try (var resource = Objects.requireNonNull(BranchDatabaseFixture.class.getResourceAsStream(fixture), fixture);
             var statement = connection.createStatement()) {
            String sql = new String(resource.readAllBytes(), StandardCharsets.UTF_8).replaceAll("(?m)^--.*$", "");
            for (String command : sql.strip().split("(?m);[ \\t]*$")) {
                statement.execute(command);
            }
        }
    }

    public static void assertAdoptionPreservesAllRows(String url, String username, String password) throws Exception {
        Map<RowKey, Map<String, String>> before;
        long lastSequence;
        try (Connection connection = DriverManager.getConnection(url, username, password)) {
            seed(connection);
            before = snapshot(connection);
            assertThat(before.keySet()).extracting(RowKey::table).containsAll(KEYS.keySet());
            lastSequence = latestEventSequence(connection);
        }

        try (var store = new JdbcDistributionStore(url, username, password)) {
            store.initialize();
            try (Connection connection = DriverManager.getConnection(url, username, password)) {
                assertThat(snapshot(connection)).isEqualTo(before);
                assertThat(migrationVersions(connection)).containsExactly("0", "1", "2");
            }
        }

        try (var reopenedStore = new JdbcDistributionStore(url, username, password)) {
            reopenedStore.initialize();
            try (Connection connection = DriverManager.getConnection(url, username, password)) {
                assertThat(snapshot(connection)).isEqualTo(before);
                assertThat(migrationVersions(connection)).containsExactly("0", "1", "2");
            }
            assertReadable(reopenedStore);
            var event = new CoordinatorEvent(0, "fixture.new-event", SESSION_ID, null, null, 1L, Map.of());
            assertThat(reopenedStore.appendEvent(event)).isGreaterThan(lastSequence);
            assertThatThrownBy(() -> reopenedStore.appendTestEvents(DELIVERY_ID,
                    List.of(new DistributionStore.TestEventWrite(event, null))))
                    .isInstanceOf(DuplicateDeliveryException.class);
        }
    }

    public static void assertReadable(DistributionStore store) {
        assertThat(store.findSession(SESSION_ID)).hasValueSatisfying(session ->
                assertThat(session.projectName()).isEqualTo("Fixture project"));
        assertThat(store.findWorkSubmission(SESSION_ID, "seed-submission")).hasValueSatisfying(response ->
                assertThat(response.partitionIds()).containsExactly(INITIAL_PARTITION_ID, EXTRA_PARTITION_ID));
        assertThat(store.hasDelivery(DELIVERY_ID)).isTrue();
        assertThat(store.findTestLog(SESSION_ID, "seed-execution")).hasValueSatisfying(log ->
                assertThat(log.chunks()).containsExactly(OutputChunk.err("seed failure output")));
    }

    public static Map<RowKey, Map<String, String>> snapshot(Connection connection) throws SQLException {
        Map<RowKey, Map<String, String>> snapshot = new HashMap<>();
        try (Statement statement = connection.createStatement()) {
            for (var table : KEYS.entrySet()) {
                try (ResultSet rows = statement.executeQuery("SELECT * FROM " + table.getKey())) {
                    var metadata = rows.getMetaData();
                    while (rows.next()) {
                        Map<String, String> columns = new HashMap<>();
                        for (int index = 1; index <= metadata.getColumnCount(); index++) {
                            String name = metadata.getColumnName(index).toLowerCase(Locale.ROOT);
                            String value = switch (metadata.getColumnType(index)) {
                                case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY -> {
                                    byte[] bytes = rows.getBytes(index);
                                    yield bytes == null ? null : HexFormat.of().formatHex(bytes);
                                }
                                default -> rows.getString(index);
                            };
                            columns.put(name, value);
                        }
                        var key = new RowKey(table.getKey(), table.getValue().stream().map(columns::get).toList());
                        assertThat(snapshot.put(key, columns)).as("duplicate fixture row %s", key).isNull();
                    }
                }
            }
        }
        return snapshot;
    }

    public record RowKey(String table, List<String> values) {
    }

    public static List<String> migrationVersions(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet history = statement.executeQuery("""
                     SELECT "version" FROM "dist_schema_history"
                     WHERE "success" = TRUE AND "version" IS NOT NULL AND "type" <> 'SCHEMA'
                     ORDER BY "installed_rank"
                     """)) {
            List<String> versions = new ArrayList<>();
            while (history.next()) {
                versions.add(history.getString(1));
            }
            return versions;
        }
    }

    private static long latestEventSequence(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet sequence = statement.executeQuery("SELECT MAX(sequence_id) FROM dist_events")) {
            assertThat(sequence.next()).isTrue();
            return sequence.getLong(1);
        }
    }
}
