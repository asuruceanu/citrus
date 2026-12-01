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
import java.sql.DatabaseMetaData;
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

import org.assertj.core.groups.Tuple;
import org.citrusframework.distribution.model.CoordinatorEvent;
import org.citrusframework.distribution.model.OutputChunk;
import org.citrusframework.distribution.store.DistributionStore;
import org.citrusframework.distribution.store.DuplicateDeliveryException;
import org.citrusframework.distribution.store.JdbcDistributionStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/** The populated schema captured from the coordinator before migration history was introduced. */
public final class BranchDatabaseFixture {

    public static final String SESSION_ID = "seed-session";
    public static final String INITIAL_PARTITION_ID = "seed-initial";
    public static final String EXTRA_PARTITION_ID = "seed-extra";
    public static final String LENDER_ID = "seed-lender";

    private static final String DELIVERY_ID = "seed-delivery";
    private static final Map<String, List<String>> MIGRATION_INDEXES = Map.of(
            "dist_events", List.of("idx_dist_events_delivery", "idx_dist_events_session", "idx_dist_events_partition"),
            "dist_registration_keys", List.of("idx_dist_reg_keys_pool"),
            "dist_test_executions", List.of("idx_dist_tests_session", "idx_dist_tests_location", "idx_dist_tests_unit"),
            "dist_partitions", List.of("idx_dist_parts_module_finished", "idx_dist_parts_session"),
            "dist_lending_preferences", List.of("idx_dist_lending_session"),
            "dist_test_failure_output", List.of("idx_dist_failure_output_session"));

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
                assertMigrationIndexes(connection);
                assertRegistrationAndPartitionKeys(connection);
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

    public static void assertMigrationIndexes(Connection connection) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        boolean uppercase = metadata.storesUpperCaseIdentifiers();
        boolean postgres = metadata.getDatabaseProductName().equals("PostgreSQL");
        for (var table : MIGRATION_INDEXES.entrySet()) {
            String tableName = physicalName(table.getKey(), uppercase);
            Map<String, Boolean> indexes = new HashMap<>();
            try (ResultSet rows = metadata.getIndexInfo(connection.getCatalog(), connection.getSchema(), tableName, false, false)) {
                while (rows.next()) {
                    if (rows.getShort("TYPE") != DatabaseMetaData.tableIndexStatistic) {
                        indexes.put(rows.getString("INDEX_NAME"), !rows.getBoolean("NON_UNIQUE"));
                    }
                }
            }
            assertThat(indexes).as("migration indexes on %s", tableName)
                    .containsKeys(table.getValue().stream().map(name -> physicalName(name, uppercase)).toArray(String[]::new));
            if (table.getKey().equals("dist_events")) {
                assertThat(indexes).containsEntry(physicalName("idx_dist_events_delivery", uppercase), true);
            }
            if (!postgres && table.getKey().equals("dist_test_executions")) {
                assertThat(indexes).doesNotContainKey(physicalName("idx_dist_history_recent", uppercase));
            }
        }
        if (postgres) {
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("""
                         SELECT indexdef FROM pg_indexes
                         WHERE schemaname = CURRENT_SCHEMA AND tablename = 'dist_test_executions'
                           AND indexname = 'idx_dist_history_recent'
                         """)) {
                assertThat(rows.next()).as("PostgreSQL partial history index").isTrue();
                assertThat(rows.getString(1)).contains("(work_unit_key, session_id, COALESCE(recorded_at", "DESC", "WHERE",
                        "'PASSED'", "'FAILED'", "'local'", "'SKIPPED'");
            }
        }
    }

    private static void assertRegistrationAndPartitionKeys(Connection connection) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        boolean uppercase = metadata.storesUpperCaseIdentifiers();
        String catalog = connection.getCatalog();
        String schema = connection.getSchema();
        String poolId = physicalName("pool_id", uppercase);
        try (ResultSet key = metadata.getImportedKeys(catalog, schema, physicalName("dist_registration_keys", uppercase))) {
            assertThat(key.next()).as("registration key foreign key").isTrue();
            assertThat(key.getString("FKCOLUMN_NAME")).isEqualTo(poolId);
            assertThat(key.getString("PKTABLE_SCHEM")).isEqualTo(schema);
            assertThat(key.getString("PKTABLE_NAME")).isEqualTo(physicalName("dist_agent_pools", uppercase));
            assertThat(key.getString("PKCOLUMN_NAME")).isEqualTo(poolId);
            assertThat(key.getInt("DELETE_RULE")).isEqualTo(DatabaseMetaData.importedKeyCascade);
            assertThat(key.next()).isFalse();
        }

        try (ResultSet key = metadata.getPrimaryKeys(catalog, schema, physicalName("dist_partitions", uppercase))) {
            List<Tuple> columns = new ArrayList<>();
            while (key.next()) {
                columns.add(tuple(key.getInt("KEY_SEQ"), key.getString("COLUMN_NAME")));
            }
            assertThat(columns).as("partition primary key columns and positions").containsExactlyInAnyOrder(
                    tuple(1, physicalName("partition_id", uppercase)), tuple(2, physicalName("attempt", uppercase)));
        }
    }

    private static String physicalName(String unquotedName, boolean uppercase) {
        return uppercase ? unquotedName.toUpperCase(Locale.ROOT) : unquotedName;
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
