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

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Reconciles the schemas created by earlier coordinators before adding the indexes. */
public class V2__upgrade_legacy_distribution_tables extends BaseJavaMigration {

    @Override
    public Integer getChecksum() {
        // Keep this checksum with the released migration. Later schema changes require a new version.
        return 20261201;
    }

    @Override
    public void migrate(Context context) throws SQLException {
        Connection conn = context.getConnection();
        DatabaseMetaData metadata = conn.getMetaData();
        boolean postgres = "PostgreSQL".equals(metadata.getDatabaseProductName());
        String longText = postgres ? "TEXT" : "CLOB";
        String schema = conn.getSchema();
        boolean upperCaseIdentifiers = metadata.storesUpperCaseIdentifiers();
        Map<String, Map<String, String>> columns = readColumns(conn, schema, upperCaseIdentifiers);
        try (Statement stmt = conn.createStatement()) {
            upgradeColumns(stmt, columns, longText);
            upgradePartitionKey(conn, stmt, schema, upperCaseIdentifiers);
            createIndexes(stmt, postgres);
        }
    }

    private static Map<String, Map<String, String>> readColumns(Connection conn, String schema,
                                                               boolean upperCaseIdentifiers) throws SQLException {
        DatabaseMetaData metadata = conn.getMetaData();
        String escape = metadata.getSearchStringEscape();
        // The JDBC schema argument is a pattern, even when the configured schema contains literal wildcards.
        String schemaPattern = schema.replace(escape, escape + escape)
                .replace("_", escape + "_").replace("%", escape + "%");
        Map<String, Map<String, String>> columns = new HashMap<>();
        try (ResultSet rows = metadata.getColumns(conn.getCatalog(), schemaPattern, null, null)) {
            while (rows.next()) {
                String table = rows.getString("TABLE_NAME");
                String column = rows.getString("COLUMN_NAME");
                if (upperCaseIdentifiers) {
                    // Store SQL uses unquoted names. Ignore separately quoted objects with a different case.
                    if (!table.equals(table.toUpperCase(Locale.ROOT)) || !column.equals(column.toUpperCase(Locale.ROOT))) {
                        continue;
                    }
                    table = table.toLowerCase(Locale.ROOT);
                    column = column.toLowerCase(Locale.ROOT);
                }
                columns.computeIfAbsent(table, key -> new HashMap<>()).put(column, rows.getString("TYPE_NAME"));
            }
        }
        return columns;
    }

    private static void upgradeColumns(Statement stmt, Map<String, Map<String, String>> columns,
                                       String longText) throws SQLException {
        String capabilitiesType = columns.getOrDefault("dist_workers", Map.of()).get("capabilities_json");
        if (capabilitiesType != null && !longText.equalsIgnoreCase(capabilitiesType)) {
            stmt.execute("ALTER TABLE dist_workers ALTER COLUMN capabilities_json SET DATA TYPE " + longText);
        }
        addMissingColumns(stmt, columns, "dist_sessions", Map.of(
                "failure_reason", "VARCHAR(4096)", "run_group", "VARCHAR(255)", "requested_max_partition_size", "INT",
                "history_scope", "VARCHAR(1024)", "max_retries", "INT"));
        addMissingColumns(stmt, columns, "dist_session_changes", Map.of("change_json", longText));
        addMissingColumns(stmt, columns, "dist_workers", Map.of(
                "cache_stats_json", "VARCHAR(2048)", "version", "VARCHAR(64)", "pool_id", "VARCHAR(64)",
                "pool_display_name", "VARCHAR(255)", "active_test_display", "VARCHAR(512)",
                "state_updated_at", "BIGINT", "warnings_json", longText));
        addMissingColumns(stmt, columns, "dist_agent_pools", Map.of("split_ahead_workers", "INT"));
        addMissingColumns(stmt, columns, "dist_partitions", Map.of(
                "module_name", "VARCHAR(255)", "fork_workspace", "BOOLEAN", "working_directory", "VARCHAR(1024)",
                "inputs_json", longText, "outputs_json", longText, "produced_outputs_json", longText,
                "input_preparation_json", longText, "error_message", "VARCHAR(4096)"));
        addMissingColumns(stmt, columns, "dist_work_submissions", Map.of("request_json", longText, "max_retries", "INT"));
        addMissingColumns(stmt, columns, "dist_events", Map.of("delivery_id", "VARCHAR(64)", "partition_id", "VARCHAR(64)"));
        addMissingColumns(stmt, columns, "dist_test_executions", Map.of("unique_id", "VARCHAR(1024)"));
    }

    private static void addMissingColumns(Statement stmt, Map<String, Map<String, String>> columns, String table,
                                           Map<String, String> additions) throws SQLException {
        Map<String, String> existing = columns.getOrDefault(table, Map.of());
        for (Map.Entry<String, String> column : additions.entrySet()) {
            if (!existing.containsKey(column.getKey())) {
                stmt.execute("ALTER TABLE " + table + " ADD COLUMN " + column.getKey() + " " + column.getValue());
            }
        }
    }

    private static void upgradePartitionKey(Connection conn, Statement stmt, String schema,
                                            boolean upperCaseIdentifiers) throws SQLException {
        String table = upperCaseIdentifiers ? "DIST_PARTITIONS" : "dist_partitions";
        String partitionId = upperCaseIdentifiers ? "PARTITION_ID" : "partition_id";
        String keyName;
        try (ResultSet key = conn.getMetaData().getPrimaryKeys(conn.getCatalog(), schema, table)) {
            if (!key.next() || !partitionId.equals(key.getString("COLUMN_NAME"))) {
                return;
            }
            keyName = key.getString("PK_NAME");
            if (key.next()) {
                return;
            }
        }

        stmt.execute("UPDATE dist_partitions SET attempt = 1 WHERE attempt IS NULL");
        stmt.execute("ALTER TABLE dist_partitions ALTER COLUMN attempt SET NOT NULL");
        if (keyName == null) {
            stmt.execute("ALTER TABLE dist_partitions DROP PRIMARY KEY");
        } else {
            stmt.execute("ALTER TABLE dist_partitions DROP CONSTRAINT " + quoteIdentifier(keyName));
        }
        stmt.execute("ALTER TABLE dist_partitions ADD PRIMARY KEY (partition_id, attempt)");
    }

    private static String quoteIdentifier(String name) {
        return '"' + name.replace("\"", "\"\"") + '"';
    }

    private static void createIndexes(Statement stmt, boolean postgres) throws SQLException {
        stmt.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_dist_events_delivery ON dist_events (delivery_id)");
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_dist_events_session ON dist_events (session_id, sequence_id)");
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_dist_events_partition ON dist_events (session_id, partition_id, sequence_id)");
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_dist_reg_keys_pool ON dist_registration_keys (pool_id)");
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_dist_tests_session ON dist_test_executions (session_id)");
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_dist_tests_location ON dist_test_executions (session_id, partition_id)");
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_dist_tests_unit ON dist_test_executions (work_unit_key)");
        if (postgres) {
            stmt.execute("""
                    CREATE INDEX IF NOT EXISTS idx_dist_history_recent ON dist_test_executions
                    (work_unit_key, session_id, COALESCE(recorded_at, 0) DESC)
                    WHERE status IN ('PASSED', 'FAILED') OR (partition_id = 'local' AND status = 'SKIPPED')
                    """);
        }
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_dist_parts_module_finished ON dist_partitions (module_name, finished_at)");
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_dist_parts_session ON dist_partitions (session_id)");
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_dist_lending_session ON dist_lending_preferences (session_id)");
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_dist_failure_output_session ON dist_test_failure_output (session_id)");
    }
}
