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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import org.apache.commons.dbcp2.BasicDataSource;
import org.citrusframework.distribution.TestExecutionIdentity;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.InputPreparation;
import org.citrusframework.distribution.model.PartitionTiming;
import org.citrusframework.distribution.model.AgentPoolRecord;
import org.citrusframework.distribution.model.BuildSessionRecord;
import org.citrusframework.distribution.model.MavenSubmission;
import org.citrusframework.distribution.model.CoordinatorEvent;
import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.OutputChunk;
import org.citrusframework.distribution.model.PartitionRecord;
import org.citrusframework.distribution.model.PartitionState;
import org.citrusframework.distribution.model.RegistrationKeyRecord;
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
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.TestOutputState;
import org.citrusframework.distribution.model.UsageSampleRecord;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerCacheStats;
import org.citrusframework.distribution.model.WorkerRecord;
import org.citrusframework.distribution.model.WorkerState;
import org.citrusframework.distribution.model.WorkerWarning;
import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonToken;
import tools.jackson.core.type.TypeReference;

/**
 * JDBC implementation of {@link DistributionStore} supporting both embedded/file HSQLDB
 * and PostgreSQL with standard SQL DDL.
 */
public class JdbcDistributionStore implements DistributionStore {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcDistributionStore.class);
    private static final Duration EVICTION_INTERVAL = Duration.ofSeconds(30);

    /** SQLState of a unique violation on both PostgreSQL and HSQLDB. */
    private static final String UNIQUE_VIOLATION = "23505";
    /** Both drivers name the violated index in the message: PostgreSQL quotes it, HSQLDB upper-cases it. */
    private static final String DELIVERY_INDEX = "idx_dist_events_delivery";
    private static final TypeReference<Map<String, String>> STRING_MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<WorkUnitSpec>> WORK_UNITS_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<WorkerWarning>> WORKER_WARNINGS_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<OutputChunk>> OUTPUT_CHUNKS_TYPE = new TypeReference<>() {};
    /** Largest compressed failure output kept; the HSQLDB column holds exactly this much. */
    static final int MAX_OUTPUT_GZ_BYTES = 4 * 1024 * 1024;

    private static final String POOL_COLUMNS = "display_name, capabilities_json, priority_order, created_at, updated_at, split_ahead_workers, max_slots_per_worker, min_workers, max_workers, pool_id";
    private static final String SELECT_POOLS = "SELECT " + POOL_COLUMNS + """
            , provisioning_revision, max_concurrent_workers,
              (SELECT r.provider_id FROM dist_worker_pool_revisions r
               WHERE r.pool_id=p.pool_id AND r.revision=p.provisioning_revision) AS provider_id
            FROM dist_agent_pools p
            """;

    private static final String REGISTRATION_KEY_COLUMNS = "key_id, pool_id, key_prefix, description, created_at, "
            + "last_used_at, last_used_by, revoked_at, key_hash";

    private static final int ENDPOINTS_JSON_LIMIT = 4096;

    private static final int HISTORY_PAGE_SIZE = 32;
    /** Distinct work unit keys whose first history page PostgreSQL reads in one query. */
    private static final int HISTORY_BATCH_KEYS = 500;
    /** Recent partitions searched for a run of the exact selection in one partition. */
    private static final int EXACT_WALL_ROWS = 128;
    /** Recent partitions searched for per-unit shares when no exact run is found. */
    private static final int ESTIMATE_WALL_ROWS = 512;
    private static final int LEGACY_HISTORY_ROW = 0;
    private static final int SESSION_HISTORY = 1;
    private static final Comparator<DurationObservation> HISTORY_ORDER =
            Comparator.comparingLong(DurationObservation::recordedAt).reversed()
                    .thenComparing(DurationObservation::id)
                    .thenComparingInt(DurationObservation::candidateKind);

    private final JdbcAccountStore accounts;
    private final JdbcWorkerReservationStore workerReservations = new JdbcWorkerReservationStore(this);
    private final JdbcProvisioningAuditStore provisioningAudit = new JdbcProvisioningAuditStore(this);

    @Override
    public JdbcWorkerReservationStore workerReservations() {
        return workerReservations;
    }

    @Override
    public JdbcProvisioningAuditStore provisioningAudit() {
        return provisioningAudit;
    }


    public JdbcAccountStore accounts() {
        return accounts;
    }

    private final String jdbcUrl;
    private final BasicDataSource dataSource;
    /** Set when a borrow timed out, cleared by the next successful one. */
    private volatile boolean exhausted;
    private final UpsertStatement.Dialect dialect;
    private final String upsertSessionSql;
    private final String upsertAgentPoolSql;
    private final String upsertUsageSampleSql;
    private final String upsertWorkerSql;
    private final String upsertPartitionSql;
    private final String upsertWorkSubmissionSql;
    private final String upsertTestExecutionSql;
    private final String upsertFailureOutputSql;

    public JdbcDistributionStore(String jdbcUrl, String username, String password) {
        this(jdbcUrl, username, password, ConnectionPoolSettings.DEFAULT);
    }

    public JdbcDistributionStore(String jdbcUrl, String username, String password, ConnectionPoolSettings pool) {
        this(jdbcUrl, username, password, pool, System::currentTimeMillis);
    }

    public JdbcDistributionStore(String jdbcUrl, String username, String password, ConnectionPoolSettings pool,
                                 java.util.function.LongSupplier clock) {
        this.accounts = new JdbcAccountStore(this, clock);
        Objects.requireNonNull(pool, "pool");
        this.jdbcUrl = jdbcUrl;
        this.dialect = UpsertStatement.Dialect.of(jdbcUrl);
        String longText = resolveLongTextType(jdbcUrl);
        this.upsertSessionSql = UpsertStatement.sql(dialect, "dist_sessions", List.of(col("session_id", "VARCHAR(64)")),
                List.of(col("project_name", "VARCHAR(255)"), col("git_branch", "VARCHAR(255)"),
                        col("git_commit", "VARCHAR(64)"), col("status", "VARCHAR(32)"), col("started_at", "BIGINT"),
                        col("finished_at", "BIGINT"), col("total_tests", "INT"), col("passed_tests", "INT"),
                        col("failed_tests", "INT"), col("skipped_tests", "INT"), col("total_blobs", "INT"),
                        col("cached_blobs", "INT"), col("serial_duration_ms", "BIGINT"),
                        col("wall_duration_ms", "BIGINT"), col("failure_reason", "VARCHAR(4096)"),
                        UpsertStatement.Column.keepIfNull("requested_max_partition_size", "INT"),
                        UpsertStatement.Column.keepIfNull("history_scope", "VARCHAR(1024)"),
                        UpsertStatement.Column.keepIfNull("max_retries", "INT"),
                        UpsertStatement.Column.keepIfNull("run_group", "VARCHAR(255)"),
                        UpsertStatement.Column.keepIfNull("submission_origin", "VARCHAR(128)"),
                        UpsertStatement.Column.keepIfNull("maven_submission_json", longText)));
        this.upsertAgentPoolSql = UpsertStatement.sql(dialect, "dist_agent_pools", List.of(col("pool_id", "VARCHAR(64)")),
                List.of(col("display_name", "VARCHAR(255)"), col("capabilities_json", longText),
                        col("priority_order", "INT"), col("created_at", "BIGINT"), col("updated_at", "BIGINT"),
                        col("split_ahead_workers", "INT"), col("max_slots_per_worker", "INT"),
                        col("min_workers", "INT"), col("max_workers", "INT")));
        this.upsertUsageSampleSql = UpsertStatement.sql(dialect, "dist_usage_samples",
                List.of(col("sampled_at", "BIGINT")), List.of(col("payload_json", longText)));
        this.upsertWorkerSql = UpsertStatement.sql(dialect, "dist_workers", List.of(col("worker_id", "VARCHAR(128)")),
                List.of(col("host", "VARCHAR(255)"), col("capabilities_json", longText), col("state", "VARCHAR(32)"),
                        col("active_partition_id", "VARCHAR(64)"), col("last_heartbeat_at", "BIGINT"),
                        col("registered_at", "BIGINT"), col("cache_stats_json", "VARCHAR(2048)"),
                        col("version", "VARCHAR(64)"), col("pool_id", "VARCHAR(64)"),
                        col("pool_display_name", "VARCHAR(255)"), col("active_test_display", "VARCHAR(512)"),
                        col("state_updated_at", "BIGINT"), col("warnings_json", longText), col("worker_origin", "VARCHAR(128)")));
        this.upsertPartitionSql = UpsertStatement.sql(dialect, "dist_partitions",
                List.of(col("partition_id", "VARCHAR(64)"), col("attempt", "INT")),
                List.of(col("session_id", "VARCHAR(64)"), col("worker_id", "VARCHAR(128)"),
                        col("state", "VARCHAR(32)"), col("estimated_duration_ms", "BIGINT"),
                        col("started_at", "BIGINT"), col("finished_at", "BIGINT"),
                        col("required_caps_json", "VARCHAR(4096)"), col("work_units_json", longText),
                        col("module_name", "VARCHAR(255)"), col("fork_workspace", "BOOLEAN"),
                        col("working_directory", "VARCHAR(1024)"), col("inputs_json", longText),
                        col("outputs_json", longText), col("produced_outputs_json", longText),
                        col("error_message", "VARCHAR(4096)"), col("input_preparation_json", longText),
                        UpsertStatement.Column.keepIfNull("worker_origin", "VARCHAR(128)"), col("timing_json", longText),
                        UpsertStatement.Column.keepIfNull("worker_slot", "INT")));
        this.upsertWorkSubmissionSql = UpsertStatement.sql(dialect, "dist_work_submissions",
                List.of(col("session_id", "VARCHAR(64)"), col("submission_id", "VARCHAR(128)")),
                List.of(col("response_json", longText), col("recorded_at", "BIGINT")));
        this.upsertTestExecutionSql = UpsertStatement.sql(dialect, "dist_test_executions",
                List.of(col("id", "VARCHAR(64)")),
                List.of(col("session_id", "VARCHAR(64)"), col("partition_id", "VARCHAR(64)"),
                        col("worker_id", "VARCHAR(128)"), col("work_unit_key", "VARCHAR(512)"),
                        col("class_name", "VARCHAR(512)"), col("test_name", "VARCHAR(512)"),
                        col("status", "VARCHAR(32)"), col("duration_ms", "BIGINT"), col("attempt", "INT"),
                        col("flaky", "BOOLEAN"), col("error_message", "VARCHAR(4096)"), col("stack_trace", longText),
                        col("endpoints_json", "VARCHAR(4096)"), col("recorded_at", "BIGINT"),
                        col("unique_id", "VARCHAR(1024)"), col("identity_json", longText), col("rerun", "INT")));
        // A failed test's output is saved once; the upsert only keeps a repeated write from failing its batch.
        this.upsertFailureOutputSql = UpsertStatement.sql(dialect, "dist_test_failure_output",
                List.of(col("execution_id", "VARCHAR(64)")),
                List.of(col("session_id", "VARCHAR(64)"), col("state", "VARCHAR(32)"), col("total_bytes", "BIGINT"),
                        col("kept_bytes", "BIGINT"), col("truncated", "BOOLEAN"), col("report_file", "VARCHAR(600)"),
                        col("output_gz", resolveBinaryType(jdbcUrl))));
        this.dataSource = new BasicDataSource();
        this.dataSource.setDriverClassLoader(JdbcDistributionStore.class.getClassLoader());
        String driverClass = resolveDriverClassName(jdbcUrl);
        if (driverClass != null) {
            this.dataSource.setDriverClassName(driverClass);
        }
        this.dataSource.setUrl(jdbcUrl);
        if ("org.postgresql.Driver".equals(driverClass)) {
            // Send compatible JDBC insert batches as multi-row inserts. URL options take precedence.
            this.dataSource.addConnectionProperty("reWriteBatchedInserts", "true");
        }
        this.dataSource.setUsername(username != null ? username : "SA");
        this.dataSource.setPassword(password != null ? password : "");
        this.dataSource.setMaxTotal(pool.maxTotal());
        // DBCP closes returned connections above maxIdle (8 by default), and with them their statement caches.
        this.dataSource.setMaxIdle(pool.maxTotal());
        this.dataSource.setMinIdle(pool.minIdle());
        // DBCP opens initialSize connections when the pool starts, and only its evictor restores minIdle afterwards.
        this.dataSource.setInitialSize(pool.minIdle());
        this.dataSource.setDurationBetweenEvictionRuns(EVICTION_INTERVAL);
        // A finite wait turns an exhausted pool into StoreUnavailableException instead of an unbounded stall.
        this.dataSource.setMaxWait(pool.maxWait());
        // Cache prepared statements per connection. The cap bounds findModules' IN lists, which produce up to 200
        // distinct SQL texts on one connection, so it does not depend on the pool size. Abandoned-connection
        // tracking stays off: an SSE replay legitimately holds its connection for as long as the client reads, and
        // tracking records a stack trace on every borrow.
        this.dataSource.setPoolPreparedStatements(true);
        this.dataSource.setMaxOpenPreparedStatements(128);
    }

    /**
     * Borrows a pooled connection, waiting at most the configured {@link ConnectionPoolSettings#maxWait()}. Throws
     * {@link StoreUnavailableException}, and logs the pool's state, when none became free in time.
     */
    Connection connection() throws SQLException {
        // After a timeout, callers queued behind it fail at once while every connection is still taken, instead of
        // each waiting out maxWait in turn (some of them while holding the event hub's lock).
        if (exhausted && dataSource.getNumIdle() == 0 && dataSource.getNumActive() >= dataSource.getMaxTotal()) {
            String message = "Database connection pool exhausted: still no free connection (active="
                    + dataSource.getNumActive() + ", idle=0, maxTotal=" + dataSource.getMaxTotal() + ")";
            LOG.debug(message);
            throw new StoreUnavailableException(message, null);
        }
        try {
            Connection connection = dataSource.getConnection();
            exhausted = false;
            return connection;
        } catch (SQLException e) {
            if (!isPoolExhausted(e)) {
                throw e;
            }
            exhausted = true;
            String message = "Database connection pool exhausted: no connection became free within "
                    + dataSource.getMaxWaitDuration().toMillis() + " ms (active=" + dataSource.getNumActive()
                    + ", idle=" + dataSource.getNumIdle() + ", maxTotal=" + dataSource.getMaxTotal() + ")";
            LOG.warn(message);
            throw new StoreUnavailableException(message, e);
        }
    }

    /**
     * Whether a failed borrow timed out on a full pool. Commons Pool also reports a connection it could not activate
     * or validate as a {@link NoSuchElementException}; that is a database problem, so it is rethrown as it is.
     */
    static boolean isPoolExhausted(SQLException e) {
        return e.getCause() instanceof NoSuchElementException cause && cause.getMessage() != null
                && (cause.getMessage().startsWith("Timeout waiting for idle object")
                || cause.getMessage().startsWith("Pool exhausted"));
    }

    private static UpsertStatement.Column col(String name, String sqlType) {
        return UpsertStatement.Column.of(name, sqlType);
    }

    BasicDataSource dataSource() {
        return dataSource;
    }

    public static String resolveDriverClassName(String jdbcUrl) {
        if (jdbcUrl == null) {
            return null;
        }
        String lower = jdbcUrl.toLowerCase(Locale.ROOT);
        if (lower.startsWith("jdbc:hsqldb:")) {
            return "org.hsqldb.jdbc.JDBCDriver";
        }
        if (lower.startsWith("jdbc:postgresql:")) {
            return "org.postgresql.Driver";
        }
        return null;
    }

    public static String resolveLongTextType(String jdbcUrl) {
        if (jdbcUrl != null && jdbcUrl.toLowerCase(Locale.ROOT).startsWith("jdbc:postgresql:")) {
            return "TEXT";
        }
        return "CLOB";
    }

    public static String resolveBinaryType(String jdbcUrl) {
        if (jdbcUrl != null && jdbcUrl.toLowerCase(Locale.ROOT).startsWith("jdbc:postgresql:")) {
            return "BYTEA";
        }
        return "VARBINARY(" + MAX_OUTPUT_GZ_BYTES + ")";
    }

    @Override
    public synchronized void initialize() {
        String schema;
        try (Connection conn = connection()) {
            schema = conn.getSchema();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to determine the distribution schema", e);
        }
        if (schema == null) {
            throw new IllegalStateException("No default schema configured for the distribution database");
        }

        var flyway = Flyway.configure(JdbcDistributionStore.class.getClassLoader());
        if (dialect == UpsertStatement.Dialect.POSTGRESQL) {
            // Session-level advisory locking lets Flyway migrate with a single pooled connection.
            flyway.configuration(Map.of("flyway.postgresql.transactional.lock", "false"));
        }
        flyway.dataSource(dataSource)
                .defaultSchema(schema)
                .locations("classpath:org/citrusframework/distribution/migration")
                .table("dist_schema_history")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .validateOnMigrate(true)
                .placeholders(Map.of("longTextType", resolveLongTextType(jdbcUrl),
                        "failureOutputType", resolveBinaryType(jdbcUrl),
                        "postgresOnly", dialect == UpsertStatement.Dialect.POSTGRESQL ? "" : "-- ",
                        "hsqldbOnly", dialect == UpsertStatement.Dialect.HSQLDB ? "" : "-- "))
                .load()
                .migrate();

        if (dialect == UpsertStatement.Dialect.HSQLDB) {
            restoreHsqldbPoolSchema(schema);
        }
        if (jdbcUrl.startsWith("jdbc:hsqldb:file:")) {
            try (Connection conn = connection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("SET FILES WRITE DELAY FALSE");
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to set HSQLDB file write delay", e);
            }
        }
    }

    private void restoreHsqldbPoolSchema(String schema) {
        try (Connection existing = connection()) {
            String databaseDefault = null;
            try (ResultSet schemas = existing.getMetaData().getSchemas()) {
                while (schemas.next()) {
                    if (schemas.getBoolean("IS_DEFAULT")) {
                        databaseDefault = schemas.getString("TABLE_SCHEM");
                        break;
                    }
                }
            }
            if (!schema.equals(databaseDefault)) {
                // Flyway restores the database-wide default. Fresh connections use the login's initial schema.
                // Keep the old connection open until the new pool holds a connection to the same HSQLDB database.
                dataSource.restart();
                try (Connection replacement = connection()) {
                    if (!schema.equals(replacement.getSchema())) {
                        throw new IllegalStateException("HSQLDB connection pool reopened in an unexpected schema");
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to restore the HSQLDB connection pool schema", e);
        }
    }

    @Override
    public void saveSession(BuildSessionRecord s) {
        saveSession(s, null, null, null);
    }

    @Override
    public void saveSession(BuildSessionRecord s, int requestedMaxPartitionSize) {
        saveSession(s, Integer.valueOf(requestedMaxPartitionSize), null, null);
    }

    @Override
    public void saveSession(BuildSessionRecord s, int requestedMaxPartitionSize, String historyScope) {
        saveSession(s, Integer.valueOf(requestedMaxPartitionSize), historyScope, null);
    }

    @Override
    public void saveSession(BuildSessionRecord s, int requestedMaxPartitionSize, String historyScope, int maxRetries) {
        saveSession(s, Integer.valueOf(requestedMaxPartitionSize), historyScope, Integer.valueOf(maxRetries));
    }

    private void saveSession(BuildSessionRecord s, Integer requestedMaxPartitionSize, String historyScope,
                             Integer maxRetries) {
        try (Connection conn = connection()) {
            writeSession(conn, s, requestedMaxPartitionSize, historyScope, maxRetries);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save build session " + s.sessionId(), e);
        }
    }

    @Override
    public void createOwnedSession(BuildSessionRecord session, int partitionSize, String historyScope, int maxRetries, String owner) {
        inTransaction("create owned run", conn -> {
            writeSession(conn, session, partitionSize, historyScope, maxRetries);
            JdbcAccountStore.update(conn, "INSERT INTO dist_run_owners (session_id,client_id) VALUES (?,?)", session.sessionId(), owner);
        });
    }

    @Override
    public void createManagedSession(BuildSessionRecord session, int partitionSize, String historyScope, int maxRetries,
                                     String owner, SessionBinding binding) {
        inTransaction("create managed session", conn -> {
            writeSession(conn, session, partitionSize, historyScope, maxRetries);
            JdbcAccountStore.update(conn, "INSERT INTO dist_run_owners (session_id,client_id) VALUES (?,?)", session.sessionId(), owner);
            JdbcWorkerReservationStore.bindSession(conn, session.sessionId(), binding.poolId(), binding.revision(), owner,
                    binding.ownershipVerifier(), binding.leaseUntil(), session.startedAt());
            if (binding.buildVerifier() != null) {
                JdbcAccountStore.update(conn, "UPDATE dist_session_placement SET build_verifier=? WHERE session_id=?",
                        binding.buildVerifier(), session.sessionId());
            }
            if (binding.prewarm()) {
                JdbcWorkerReservationStore.prewarm(conn, session.sessionId(), session.startedAt());
            }
        });
    }

    private void writeSession(Connection conn, BuildSessionRecord s, Integer requestedMaxPartitionSize, String historyScope,
                              Integer maxRetries) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(upsertSessionSql)) {
            ps.setString(1, s.sessionId());
            ps.setString(2, s.projectName());
            ps.setString(3, s.gitBranch());
            ps.setString(4, s.gitCommit());
            ps.setString(5, s.status().name());
            ps.setLong(6, s.startedAt());
            ps.setLong(7, s.finishedAt());
            ps.setInt(8, s.totalTests());
            ps.setInt(9, s.passedTests());
            ps.setInt(10, s.failedTests());
            ps.setInt(11, s.skippedTests());
            ps.setInt(12, s.totalBlobs());
            ps.setInt(13, s.cachedBlobs());
            ps.setLong(14, s.serialDurationMs());
            ps.setLong(15, s.wallDurationMs());
            ps.setString(16, truncate(s.failureReason(), 4096));
            ps.setObject(17, requestedMaxPartitionSize, Types.INTEGER);
            ps.setString(18, historyScope);
            ps.setObject(19, maxRetries, Types.INTEGER);
            ps.setString(20, s.runGroup());
            ps.setString(21, s.submissionOrigin());
            ps.setString(22, s.mavenSubmission() == null ? null : DistributionJson.toJson(s.mavenSubmission()));
            ps.executeUpdate();
        }
    }

    @Override
    public OptionalInt findSessionMaxRetries(String sessionId) {
        return findSessionInt(sessionId, "max_retries");
    }

    @Override
    public Optional<String> findSessionHistoryScope(String sessionId) {
        String sql = "SELECT history_scope FROM dist_sessions WHERE session_id=?";
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read history scope for " + sessionId, e);
        }
    }

    @Override
    public OptionalInt findRequestedMaxPartitionSize(String sessionId) {
        return findSessionInt(sessionId, "requested_max_partition_size");
    }

    private OptionalInt findSessionInt(String sessionId, String column) {
        String sql = "SELECT " + column + " FROM dist_sessions WHERE session_id=?";
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    int requestedSize = rs.getInt(1);
                    if (!rs.wasNull()) {
                        return OptionalInt.of(requestedSize);
                    }
                }
                return OptionalInt.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read " + column + " for session " + sessionId, e);
        }
    }

    @Override
    public void updateSessionStatus(String sessionId, SessionStatus status, long finishedAt,
                                    SessionSummary summary, String failureReason) {
        try (Connection conn = connection()) {
            updateSessionStatus(conn, sessionId, status, finishedAt, summary, failureReason, false);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update session status for " + sessionId, e);
        }
    }

    @Override
    public boolean updateRunningSessionSummary(String sessionId, SessionSummary summary) {
        // The status guard keeps a late summary write from reopening a session that finished meanwhile.
        String sql = "UPDATE dist_sessions SET total_tests=?, passed_tests=?, failed_tests=?, skipped_tests=?, " +
                "total_blobs=?, cached_blobs=?, serial_duration_ms=?, wall_duration_ms=? " +
                "WHERE session_id=? AND status='RUNNING'";
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, summary.totalTests());
            ps.setInt(2, summary.passedTests());
            ps.setInt(3, summary.failedTests());
            ps.setInt(4, summary.skippedTests());
            ps.setInt(5, summary.totalBlobs());
            ps.setInt(6, summary.cachedBlobs());
            ps.setLong(7, summary.serialDurationMs());
            ps.setLong(8, summary.wallDurationMs());
            ps.setString(9, sessionId);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update the running summary of session " + sessionId, e);
        }
    }

    @Override
    public long finishSession(CoordinatorEvent event, SessionStatus status, SessionSummary summary,
                              String failureReason, List<PartitionRecord> endedPartitions) {
        return transact("finish session " + event.sessionId(), conn -> {
            if (!updateSessionStatus(conn, event.sessionId(), status, event.timestamp(), summary, failureReason, true)) {
                reconcileFinishedSession(conn, event.sessionId());
                return 0L;
            }
            retireOutstandingPartitions(conn, event.sessionId(), event.timestamp(), failureReason, endedPartitions);
            JdbcAccountStore.update(conn, "UPDATE dist_session_placement SET admission_closed=TRUE WHERE session_id=?", event.sessionId());
            return insertEvent(conn, event, null);
        });
    }

    @Override
    public void reconcileFinishedSession(String sessionId) {
        transact("reconcile finished session " + sessionId, conn -> {
            reconcileFinishedSession(conn, sessionId);
            return null;
        });
    }

    private void reconcileFinishedSession(Connection conn, String sessionId) throws SQLException {
        try (var query = conn.prepareStatement(
                "SELECT finished_at, failure_reason FROM dist_sessions WHERE session_id=? AND status<>'RUNNING' FOR UPDATE")) {
            query.setString(1, sessionId);
            try (var rows = query.executeQuery()) {
                if (rows.next()) {
                    retireOutstandingPartitions(conn, sessionId, rows.getLong(1), rows.getString(2), List.of());
                }
            }
        }
    }

    private void retireOutstandingPartitions(Connection conn, String sessionId, long finishedAt, String reason,
                                                    List<PartitionRecord> endedPartitions) throws SQLException {
        holdBorrowedCancellations(conn, sessionId, null);
        for (PartitionRecord partition : endedPartitions) {
            savePartition(conn, partition);
        }
        String partitionReason = reason == null ? "Session finished before partition completion" : reason;
        JdbcAccountStore.update(conn, """
                UPDATE dist_partitions SET state='LOST',finished_at=?,error_message=?,
                    started_at=CASE WHEN state='PENDING' THEN 0 WHEN started_at>0 THEN started_at ELSE ? END
                WHERE session_id=? AND state IN ('PENDING','ASSIGNED','RUNNING')
                """, finishedAt, truncate(partitionReason, 4096), finishedAt, sessionId);
    }

    /** Keep the execution hold and terminal partition transition in the same transaction. */
    private static void holdBorrowedCancellations(Connection conn, String sessionId, String partitionId) throws SQLException {
        String sql = """
                INSERT INTO dist_borrowed_cancellations (reservation_id, overflow_slot, partition_id, session_id, attempt)
                SELECT p.borrowed_reservation_id, p.borrowed_overflow_slot, p.partition_id, p.session_id, p.attempt
                FROM dist_partitions p JOIN dist_worker_reservations r ON r.reservation_id=p.borrowed_reservation_id
                WHERE p.session_id=? AND p.state IN ('ASSIGNED','RUNNING') AND r.terminated_at IS NULL
                    AND p.borrowed_overflow_slot IS NOT NULL
                    AND NOT EXISTS (SELECT 1 FROM dist_borrowed_cancellations c WHERE c.reservation_id=p.borrowed_reservation_id
                        AND c.overflow_slot=p.borrowed_overflow_slot AND c.partition_id=p.partition_id
                        AND c.session_id=p.session_id AND c.attempt=p.attempt)
                """;
        if (partitionId == null) {
            JdbcAccountStore.update(conn, sql, sessionId);
        } else {
            JdbcAccountStore.update(conn, sql + " AND p.partition_id=?", sessionId, partitionId);
        }
    }

    private static boolean updateSessionStatus(Connection conn, String sessionId, SessionStatus status, long finishedAt,
                                               SessionSummary summary, String failureReason, boolean onlyRunning) throws SQLException {
        String sql = "UPDATE dist_sessions SET status=?, finished_at=?, total_tests=?, passed_tests=?, " +
                "failed_tests=?, skipped_tests=?, total_blobs=?, cached_blobs=?, serial_duration_ms=?, wall_duration_ms=?, " +
                "failure_reason=? WHERE session_id=?" + (onlyRunning ? " AND status='RUNNING'" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, status.name());
            ps.setLong(2, finishedAt);
            ps.setInt(3, summary.totalTests());
            ps.setInt(4, summary.passedTests());
            ps.setInt(5, summary.failedTests());
            ps.setInt(6, summary.skippedTests());
            ps.setInt(7, summary.totalBlobs());
            ps.setInt(8, summary.cachedBlobs());
            ps.setLong(9, summary.serialDurationMs());
            ps.setLong(10, summary.wallDurationMs());
            ps.setString(11, truncate(failureReason, 4096));
            ps.setString(12, sessionId);
            if (ps.executeUpdate() != 1) {
                return false;
            }
        }
        if (status != SessionStatus.RUNNING) {
            storeExecutionCounts(conn, sessionId);
        }
        return true;
    }

    /**
     * Stores the distinct tests per location of a finished session, so listing sessions reads them instead of counting
     * every result again. The hub serializes result writes with session completion, so no result commits in between.
     */
    private static void storeExecutionCounts(Connection conn, String sessionId) throws SQLException {
        long local;
        long workers;
        try (var query = conn.prepareStatement("SELECT " + EXECUTION_COUNTS
                + " FROM dist_test_executions e WHERE e.session_id=?")) {
            query.setString(1, sessionId);
            try (var rows = query.executeQuery()) {
                rows.next();
                local = rows.getLong("local_count");
                workers = rows.getLong("worker_count");
            }
        }
        JdbcAccountStore.update(conn, "UPDATE dist_sessions SET local_count=?, worker_count=? "
                + "WHERE session_id=? AND status<>'RUNNING'", local, workers, sessionId);
    }

    /** A result recorded after its session finished makes the stored counts stale; the list then counts again. */
    private static void clearExecutionCounts(Connection conn, Collection<String> sessionIds) throws SQLException {
        for (String sessionId : sessionIds) {
            if (sessionId == null) {
                continue;
            }
            JdbcAccountStore.update(conn, "UPDATE dist_sessions SET local_count=NULL, worker_count=NULL "
                    + "WHERE session_id=? AND local_count IS NOT NULL", sessionId);
        }
    }

    @Override
    public Optional<MavenSubmission> findMavenSubmission(String sessionId) {
        try (Connection conn = connection();
             PreparedStatement query = conn.prepareStatement("SELECT maven_submission_json FROM dist_sessions WHERE session_id=?")) {
            query.setString(1, sessionId);
            try (ResultSet rows = query.executeQuery()) {
                String json = rows.next() ? rows.getString(1) : null;
                return json == null ? Optional.empty() : Optional.of(DistributionJson.fromJson(json, MavenSubmission.class));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read Maven submission for " + sessionId, e);
        }
    }

    private static final String SESSION_COLUMNS = "session_id, project_name, git_branch, git_commit, status, started_at, "
            + "finished_at, total_tests, passed_tests, failed_tests, skipped_tests, total_blobs, cached_blobs, "
            + "serial_duration_ms, wall_duration_ms, failure_reason, run_group, submission_origin";

    @Override
    public Optional<BuildSessionRecord> findSession(String sessionId) {
        String sql = "SELECT " + SESSION_COLUMNS + " FROM dist_sessions WHERE session_id=?";
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    BuildSessionRecord session = mapSession(rs, null);
                    return Optional.of(session.withModules(
                            findModules(conn, List.of(session.sessionId())).getOrDefault(session.sessionId(), List.of())));
                }
                return Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to find session " + sessionId, e);
        }
    }

    @Override
    public boolean isSessionRunning(String sessionId) {
        try (Connection conn = connection()) {
            return readRunningSession(conn, sessionId, false);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read status of session " + sessionId, e);
        }
    }

    /** One test across its retried attempts; mirrors the identity the UI uses to group attempts. */
    private static final String TEST_IDENTITY = "COALESCE(e.work_unit_key, e.class_name, '') || '#' || "
            + "COALESCE(e.class_name, '') || '#' || COALESCE(e.test_name, '')";

    /** Counted per location, like the session detail: a test that ran locally and on a worker counts in both. */
    private static final String EXECUTION_COUNTS =
            "COUNT(DISTINCT CASE WHEN e.partition_id='local' THEN " + TEST_IDENTITY + " END) AS local_count, "
            + "COUNT(DISTINCT CASE WHEN COALESCE(e.partition_id,'')<>'local' THEN " + TEST_IDENTITY + " END) AS worker_count";

    @Override
    public List<BuildSessionRecord> listSessions(int limit, boolean completeGroups) {
        String columns = SESSION_COLUMNS + ", local_count AS stored_local, worker_count AS stored_workers";
        String selected = completeGroups
                ? "SELECT " + columns + " FROM dist_sessions s WHERE s.session_id IN (SELECT session_id FROM recent) "
                    + "OR s.run_group IN (SELECT run_group FROM recent WHERE run_group IS NOT NULL)"
                : "SELECT * FROM recent";
        // Only sessions without stored counts, running or with a late result, have their results counted here.
        String sql = "WITH recent AS (SELECT " + columns + " FROM dist_sessions ORDER BY started_at DESC, session_id FETCH FIRST ? ROWS ONLY), "
                + "selected AS (" + selected + "), "
                + "counts AS (SELECT e.session_id, " + EXECUTION_COUNTS + " FROM dist_test_executions e "
                + "JOIN selected s ON s.session_id=e.session_id "
                + "WHERE s.status='RUNNING' OR s.stored_local IS NULL OR s.stored_workers IS NULL GROUP BY e.session_id) "
                + "SELECT s.*, "
                + "CASE WHEN s.status<>'RUNNING' AND s.stored_local IS NOT NULL AND s.stored_workers IS NOT NULL "
                + "THEN s.stored_local ELSE COALESCE(c.local_count,0) END AS local_count, "
                + "CASE WHEN s.status<>'RUNNING' AND s.stored_local IS NOT NULL AND s.stored_workers IS NOT NULL "
                + "THEN s.stored_workers ELSE COALESCE(c.worker_count,0) END AS worker_count FROM selected s "
                + "LEFT JOIN counts c ON c.session_id=s.session_id ORDER BY s.started_at DESC, s.session_id";
        List<BuildSessionRecord> result = new ArrayList<>();
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, Math.max(1, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapSession(rs, new BuildSessionRecord.ExecutionCounts(
                            rs.getLong("local_count"), rs.getLong("worker_count"))));
                }
            }
            Map<String, List<String>> modules = findModules(conn, result.stream().map(BuildSessionRecord::sessionId).toList());
            List<BuildSessionRecord> withModules = new ArrayList<>(result.size());
            for (BuildSessionRecord session : result) {
                withModules.add(session.withModules(modules.getOrDefault(session.sessionId(), List.of())));
            }
            return withModules;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list sessions", e);
        }
    }

    @Override
    public synchronized void saveChangedFiles(String sessionId, List<String> changedFiles,
                                              List<WorkspaceChange> workspaceChanges) {
        Map<String, WorkspaceChange> files = new LinkedHashMap<>();
        if (changedFiles != null) {
            for (String path : changedFiles) {
                if (path != null && !path.isEmpty()) {
                    files.put(truncate(path, 1024), null);
                }
            }
        }
        if (workspaceChanges != null) {
            for (WorkspaceChange change : workspaceChanges) {
                if (change != null && change.path() != null && !change.path().isEmpty()) {
                    files.put(truncate(change.path(), 1024), change);
                }
            }
        }
        if (files.isEmpty()) {
            return;
        }
        String deleteSql = "DELETE FROM dist_session_changes WHERE session_id=?";
        String insertSql = "INSERT INTO dist_session_changes (session_id, file_path, change_json) VALUES (?, ?, ?)";
        try (Connection conn = connection();
             PreparedStatement del = conn.prepareStatement(deleteSql);
             PreparedStatement ins = conn.prepareStatement(insertSql)) {
            conn.setAutoCommit(false);
            del.setString(1, sessionId);
            del.executeUpdate();
            for (Map.Entry<String, WorkspaceChange> entry : files.entrySet()) {
                ins.setString(1, sessionId);
                ins.setString(2, entry.getKey());
                ins.setString(3, entry.getValue() == null ? null : DistributionJson.toJson(entry.getValue()));
                ins.addBatch();
            }
            ins.executeBatch();
            conn.commit();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save changed files for " + sessionId, e);
        }
    }

    @Override
    public List<WorkspaceChange> findWorkspaceChanges(String sessionId) {
        String sql = "SELECT file_path, change_json FROM dist_session_changes WHERE session_id=? ORDER BY file_path ASC";
        List<WorkspaceChange> changes = new ArrayList<>();
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String json = rs.getString("change_json");
                    changes.add(json == null
                            ? new WorkspaceChange(rs.getString("file_path"), WorkspaceChange.Kind.UNKNOWN,
                                    null, null, null, null, false)
                            : DistributionJson.fromJson(json, WorkspaceChange.class));
                }
            }
            return changes;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read workspace changes for " + sessionId, e);
        }
    }

    @Override
    public List<String> findChangedFiles(String sessionId) {
        String sql = "SELECT file_path FROM dist_session_changes WHERE session_id=? ORDER BY file_path ASC";
        List<String> files = new ArrayList<>();
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    files.add(rs.getString(1));
                }
            }
            return files;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read changed files for " + sessionId, e);
        }
    }

    @Override
    public synchronized void upsertAgentPool(AgentPoolRecord pool) {
        inTransaction("update agent pool " + pool.poolId(), conn -> {
            JdbcAccountStore.flag(conn, "SELECT completed FROM dist_auth_setup WHERE singleton_id=1 FOR UPDATE");
            if (JdbcBrowserSessionStore.value(conn, """
                    SELECT client_id FROM dist_provisioner_reservations
                    WHERE pool_name=? AND (bound_pool_id IS NULL OR bound_pool_id<>?)
                    """, pool.displayName(), pool.poolId()) != null) {
                throw new JdbcAccountStore.Conflict("Pool name reserved for a provisioner");
            }
            // Parameters bind values first for the plain INSERT (POOL_COLUMNS), so bind keys-then-values here.
            try (PreparedStatement ps = conn.prepareStatement(upsertAgentPoolSql)) {
                ps.setString(1, pool.poolId());
                ps.setString(2, pool.displayName());
                ps.setString(3, DistributionJson.toJson(pool.capabilities()));
                ps.setInt(4, pool.priorityOrder());
                ps.setLong(5, pool.createdAt());
                ps.setLong(6, pool.updatedAt());
                ps.setInt(7, pool.splitAheadWorkers());
                ps.setObject(8, pool.maxSlotsPerWorker(), java.sql.Types.INTEGER);
                ps.setObject(9, pool.minWorkers(), java.sql.Types.INTEGER);
                ps.setObject(10, pool.maxWorkers(), java.sql.Types.INTEGER);
                ps.executeUpdate();
            }
        });
    }

    @Override
    public synchronized void insertAgentPool(AgentPoolRecord pool, StoredRegistrationKey initialKey, JdbcWorkerReservationStore.Configuration binding) {
        if (initialKey != null && !pool.poolId().equals(initialKey.metadata().poolId())) {
            throw new IllegalArgumentException("Initial registration key belongs to a different pool");
        }
        inTransaction("create agent pool " + pool.poolId(), conn -> {
            JdbcAccountStore.flag(conn,"SELECT completed FROM dist_auth_setup WHERE singleton_id=1 FOR UPDATE");
            if (JdbcBrowserSessionStore.value(conn,"SELECT client_id FROM dist_provisioner_reservations WHERE pool_name=?",pool.displayName())!=null) {
                throw new JdbcAccountStore.Conflict("Pool name reserved for a provisioner");
            }
            insertPool(conn, pool);
            if (binding != null) JdbcWorkerReservationStore.configure(conn, pool.poolId(), 0, binding);
            if (initialKey != null) {
                insertRegistrationKey(conn, initialKey);
            }
        });
    }

    static void insertPool(Connection conn, AgentPoolRecord pool) throws SQLException {
        writePool(conn, "INSERT INTO dist_agent_pools (" + POOL_COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", pool);
    }

    private static int writePool(Connection conn, String sql, AgentPoolRecord pool) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, pool.displayName());
            ps.setString(2, DistributionJson.toJson(pool.capabilities()));
            ps.setInt(3, pool.priorityOrder());
            ps.setLong(4, pool.createdAt());
            ps.setLong(5, pool.updatedAt());
            ps.setInt(6, pool.splitAheadWorkers());
            ps.setObject(7, pool.maxSlotsPerWorker(), java.sql.Types.INTEGER);
            ps.setObject(8, pool.minWorkers(), java.sql.Types.INTEGER);
            ps.setObject(9, pool.maxWorkers(), java.sql.Types.INTEGER);
            ps.setString(10, pool.poolId());
            return ps.executeUpdate();
        }
    }

    @Override
    public Optional<AgentPoolRecord> findAgentPool(String poolId) {
        String sql = SELECT_POOLS + " WHERE pool_id=?";
        try (Connection conn = connection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, poolId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapPool(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to find agent pool " + poolId, e);
        }
    }

    @Override
    public List<AgentPoolRecord> listAgentPools() {
        String sql = SELECT_POOLS + " ORDER BY priority_order, created_at, pool_id";
        try (Connection conn = connection(); PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            List<AgentPoolRecord> pools = new ArrayList<>();
            while (rs.next()) {
                pools.add(mapPool(rs));
            }
            return pools;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list agent pools", e);
        }
    }

    private static AgentPoolRecord mapPool(ResultSet rs) throws SQLException {
        return new AgentPoolRecord(rs.getString("pool_id"), rs.getString("display_name"),
                DistributionJson.fromJson(rs.getString("capabilities_json"), STRING_MAP_TYPE),
                rs.getInt("priority_order"), rs.getLong("created_at"), rs.getLong("updated_at"),
                rs.getInt("split_ahead_workers"), (Long) rs.getObject("provisioning_revision"),
                (Integer) rs.getObject("max_concurrent_workers"), rs.getString("provider_id"),
                (Integer) rs.getObject("max_slots_per_worker"),
                (Integer) rs.getObject("min_workers"), (Integer) rs.getObject("max_workers"));
    }

    @Override
    public synchronized boolean deleteAgentPool(String poolId) {
        return transact("delete agent pool", conn -> {
            if (JdbcBrowserSessionStore.value(conn, "SELECT pool_id FROM dist_agent_pools WHERE pool_id=? FOR UPDATE", poolId) == null) {
                return false;
            }
            if (JdbcBrowserSessionStore.value(conn, "SELECT p.session_id FROM dist_session_placement p JOIN dist_sessions s ON s.session_id=p.session_id WHERE p.pool_id=? AND s.status='RUNNING'", poolId) != null
                    || JdbcBrowserSessionStore.value(conn, "SELECT reservation_id FROM dist_worker_reservations WHERE pool_id=? AND terminated_at IS NULL", poolId) != null) {
                throw new JdbcAccountStore.Conflict("Pool still has an active session or worker reservation");
            }
            JdbcAccountStore.update(conn, "DELETE FROM dist_worker_reservations WHERE pool_id=?", poolId);
            JdbcAccountStore.update(conn, "DELETE FROM dist_session_placement WHERE pool_id=?", poolId);
            JdbcAccountStore.update(conn, "DELETE FROM dist_worker_pool_revisions WHERE pool_id=?", poolId);
            return JdbcAccountStore.update(conn, "DELETE FROM dist_agent_pools WHERE pool_id=?", poolId) == 1;
        });
    }

    @Override
    public synchronized void updateAgentPoolPriorities(List<String> orderedPoolIds, long updatedAt) {
        if (new HashSet<>(orderedPoolIds).size() != orderedPoolIds.size()) {
            throw new IllegalArgumentException("Duplicate pool IDs in priority order");
        }
        inTransaction("update agent pool priorities", conn -> {
            // Held by everything that locks several pools, so a reorder and a credential issue cannot deadlock.
            JdbcAccountStore.flag(conn, "SELECT completed FROM dist_auth_setup WHERE singleton_id=1 FOR UPDATE");
            try (Statement stmt = conn.createStatement();
                 ResultSet count = stmt.executeQuery("SELECT COUNT(*) FROM dist_agent_pools")) {
                count.next();
                if (orderedPoolIds.size() != count.getLong(1)) {
                    throw new IllegalArgumentException("Priority order must include every agent pool");
                }
            }
            String sql = "UPDATE dist_agent_pools SET priority_order=?, updated_at=? WHERE pool_id=?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (int i = 0; i < orderedPoolIds.size(); i++) {
                    String id = orderedPoolIds.get(i);
                    ps.setInt(1, i);
                    ps.setLong(2, updatedAt);
                    ps.setString(3, id);
                    if (ps.executeUpdate() != 1) {
                        throw new IllegalArgumentException("Unknown agent pool " + id);
                    }
                }
            }
        });
    }

    @Override
    public void insertRegistrationKey(StoredRegistrationKey key) {
        try (Connection conn = connection()) {
            insertRegistrationKey(conn, key);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to insert registration key " + key.metadata().keyId(), e);
        }
    }

    private static void insertRegistrationKey(Connection conn, StoredRegistrationKey key) throws SQLException {
        String sql = "INSERT INTO dist_registration_keys (" + REGISTRATION_KEY_COLUMNS
                + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        RegistrationKeyRecord metadata = key.metadata();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, metadata.keyId());
            ps.setString(2, metadata.poolId());
            ps.setString(3, metadata.keyPrefix());
            ps.setString(4, metadata.description());
            ps.setLong(5, metadata.createdAt());
            ps.setObject(6, metadata.lastUsedAt(), Types.BIGINT);
            ps.setString(7, metadata.lastUsedBy());
            ps.setObject(8, metadata.revokedAt(), Types.BIGINT);
            ps.setString(9, key.keyHash());
            ps.executeUpdate();
        }
    }

    @Override
    public List<StoredRegistrationKey> listRegistrationKeys(String poolId) {
        String sql = "SELECT " + REGISTRATION_KEY_COLUMNS
                + " FROM dist_registration_keys WHERE pool_id=? ORDER BY created_at, key_id";
        try (Connection conn = connection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, poolId);
            try (ResultSet rs = ps.executeQuery()) {
                List<StoredRegistrationKey> keys = new ArrayList<>();
                while (rs.next()) {
                    keys.add(mapRegistrationKey(rs));
                }
                return keys;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list registration keys for pool " + poolId, e);
        }
    }

    @Override
    public Optional<StoredRegistrationKey> findRegistrationKey(String keyId) {
        String sql = "SELECT " + REGISTRATION_KEY_COLUMNS + " FROM dist_registration_keys WHERE key_id=?";
        try (Connection conn = connection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, keyId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRegistrationKey(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to find registration key " + keyId, e);
        }
    }

    private static StoredRegistrationKey mapRegistrationKey(ResultSet rs) throws SQLException {
        var metadata = new RegistrationKeyRecord(rs.getString("key_id"), rs.getString("pool_id"),
                rs.getString("key_prefix"), rs.getString("description"), rs.getLong("created_at"),
                rs.getObject("last_used_at", Long.class), rs.getString("last_used_by"),
                rs.getObject("revoked_at", Long.class));
        return new StoredRegistrationKey(metadata, rs.getString("key_hash"));
    }

    @Override
    public boolean revokeRegistrationKey(String poolId, String keyId, long revokedAt) {
        String sql = "UPDATE dist_registration_keys SET revoked_at=COALESCE(revoked_at, ?) WHERE pool_id=? AND key_id=?";
        try (Connection conn = connection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, revokedAt);
            ps.setString(2, poolId);
            ps.setString(3, keyId);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to revoke registration key " + keyId, e);
        }
    }

    @Override
    public void touchRegistrationKeyUsage(String keyId, long usedAt, String workerId) {
        String sql = "UPDATE dist_registration_keys SET last_used_at=?, last_used_by=? WHERE key_id=? "
                + "AND revoked_at IS NULL AND (last_used_at IS NULL OR last_used_at <= ?)";
        try (Connection conn = connection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, usedAt);
            ps.setString(2, workerId);
            ps.setString(3, keyId);
            ps.setLong(4, usedAt);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update usage for registration key " + keyId, e);
        }
    }

    @Override
    public void recordUsageSample(UsageSampleRecord sample, long pruneBeforeTimestamp) {
        String json = DistributionJson.toJson(sample);
        inTransaction("record usage sample", conn -> {
            try (PreparedStatement ps = conn.prepareStatement(upsertUsageSampleSql)) {
                ps.setLong(1, sample.sampledAt());
                ps.setString(2, json);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM dist_usage_samples WHERE sampled_at < ?")) {
                ps.setLong(1, pruneBeforeTimestamp);
                ps.executeUpdate();
            }
        });
    }

    @Override
    public List<UsageSampleRecord> listUsageSamples(long fromTimestamp, long toTimestamp) {
        String sql = "SELECT payload_json FROM dist_usage_samples WHERE sampled_at BETWEEN ? AND ? ORDER BY sampled_at";
        try (Connection conn = connection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, fromTimestamp);
            ps.setLong(2, toTimestamp);
            try (ResultSet rs = ps.executeQuery()) {
                List<UsageSampleRecord> samples = new ArrayList<>();
                while (rs.next()) {
                    samples.add(DistributionJson.fromJson(rs.getString("payload_json"), UsageSampleRecord.class));
                }
                return samples;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list usage samples", e);
        }
    }

    @FunctionalInterface
    private interface SqlTransaction {
        void execute(Connection conn) throws SQLException;
    }

    private void inTransaction(String operation, SqlTransaction action) {
        transact(operation, conn -> {
            action.execute(conn);
            return null;
        });
    }

    @FunctionalInterface
    interface SqlOperation<T> {
        T execute(Connection conn) throws SQLException;
    }

    private volatile Runnable accessChanged = () -> {};

    public void onAccessChanged(Runnable listener) {
        accessChanged = listener;
    }

    <T> T changeAccess(String operation, SqlOperation<T> action) {
        T result = transact(operation, action);
        accessChanged.run();
        return result;
    }

    <T> T transact(String operation, SqlOperation<T> action) {
        try (Connection conn = connection()) {
            conn.setAutoCommit(false);
            try {
                T result = action.execute(conn);
                conn.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    conn.rollback();
                } catch (SQLException rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                }
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to " + operation, e);
        }
    }

    @Override
    public void upsertWorker(WorkerRecord w) {
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(upsertWorkerSql)) {
            ps.setString(1, w.workerId());
            ps.setString(2, w.host());
            ps.setString(3, DistributionJson.toJson(w.capabilities()));
            ps.setString(4, w.state().name());
            ps.setString(5, w.activePartitionId());
            ps.setLong(6, w.lastHeartbeatAt());
            ps.setLong(7, w.registeredAt());
            ps.setString(8, w.cacheStats() == null ? null : DistributionJson.toJson(w.cacheStats()));
            ps.setString(9, truncateWorkerText(w.version(), 64));
            ps.setString(10, w.poolId());
            ps.setString(11, w.poolDisplayName());
            ps.setString(12, truncateWorkerText(w.activeTestDisplay(), 512));
            ps.setLong(13, w.stateUpdatedAt());
            ps.setString(14, DistributionJson.toJson(w.warnings()));
            ps.setString(15, w.origin());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to upsert worker " + w.workerId(), e);
        }
    }

    @Override
    public boolean resetOrphanedWorker(WorkerRecord observed, long resetAt) {
        try (Connection conn = connection()) {
            return JdbcAccountStore.update(conn, """
                    UPDATE dist_workers SET state='IDLE', active_partition_id=NULL, active_test_display=NULL,
                        state_updated_at=?, warnings_json='[]'
                    WHERE worker_id=? AND state='BUSY' AND active_partition_id=?
                        AND COALESCE(registered_at, 0)=? AND COALESCE(state_updated_at, 0)=?
                        AND COALESCE(last_heartbeat_at, 0)=?
                    """, resetAt, observed.workerId(), observed.activePartitionId(), observed.registeredAt(),
                    observed.stateUpdatedAt(), observed.lastHeartbeatAt()) == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to reset orphaned worker " + observed.workerId(), e);
        }
    }

    private static String truncateWorkerText(String text, int limit) {
        if (text != null && text.length() > limit
                && Character.isSurrogatePair(text.charAt(limit - 1), text.charAt(limit))) {
            return text.substring(0, limit - 1);
        }
        return truncate(text, limit);
    }

    @Override
    public Map<String, RunGroupMember> findRunGroupMembers(String runGroup) {
        String sql = """
                SELECT s.session_id, s.status, COUNT(t.session_id)
                FROM dist_sessions s LEFT JOIN dist_test_executions t ON t.session_id = s.session_id
                WHERE s.run_group = ? GROUP BY s.session_id, s.status
                """;
        try (Connection conn = connection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, runGroup);
            Map<String, RunGroupMember> members = new LinkedHashMap<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    members.put(rs.getString(1), new RunGroupMember(SessionStatus.valueOf(rs.getString(2)), rs.getLong(3)));
                }
            }
            return members;
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot read shard group", e);
        }
    }

    @Override
    public void deleteFinishedSessions(List<String> sessionIds, long now) {
        inTransaction("delete finished sessions", conn -> {
            // Lock the same session rows used to admit borrowed assignments, before any cascading deletion.
            for (String id : sessionIds.stream().sorted().toList()) {
                JdbcBrowserSessionStore.value(conn, "SELECT session_id FROM dist_sessions WHERE session_id=? FOR UPDATE", id);
                if (JdbcWorkerReservationStore.protectsSession(conn, id, now)) {
                    throw new JdbcAccountStore.Conflict("A borrowed worker still needs this session for execution, recovery or cancellation");
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM dist_sessions WHERE session_id=? AND status IN ('PASSED','FAILED','ABORTED')")) {
                for (String id : sessionIds) {
                    ps.setString(1, id);
                    if (ps.executeUpdate() != 1) {
                        throw new IllegalStateException("Session is missing or still running");
                    }
                }
            }
            for (String table : List.of("dist_work_submissions", "dist_lending_preferences", "dist_partitions",
                    "dist_test_executions", "dist_test_failure_output", "dist_session_changes", "dist_events")) {
                try (PreparedStatement ps = conn.prepareStatement("DELETE FROM " + table + " WHERE session_id=?")) {
                    for (String id : sessionIds) {
                        ps.setString(1, id);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
            }
        });
    }

    @Override
    public boolean deleteOfflineWorker(String workerId) {
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM dist_workers WHERE worker_id=? AND state='OFFLINE'")) {
            ps.setString(1, workerId);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to delete worker " + workerId, e);
        }
    }

    @Override
    public List<WorkerRecord> listWorkers() {
        String sql = "SELECT * FROM dist_workers ORDER BY registered_at";
        List<WorkerRecord> workers = new ArrayList<>();
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String workerId = rs.getString("worker_id");
                Map<String, String> caps = readWorkerCapabilities(rs.getString("capabilities_json"), workerId);
                WorkerCacheStats cacheStats = readWorkerCacheStats(rs.getString("cache_stats_json"), workerId);
                workers.add(new WorkerRecord(
                        workerId,
                        rs.getString("host"),
                        rs.getString("version"),
                        rs.getString("pool_id"),
                        rs.getString("pool_display_name"),
                        caps,
                        WorkerState.valueOf(rs.getString("state")),
                        rs.getString("active_partition_id"),
                        rs.getString("active_test_display"),
                        rs.getLong("state_updated_at"),
                        rs.getLong("last_heartbeat_at"),
                        rs.getLong("registered_at"),
                        cacheStats,
                        readWorkerWarnings(rs.getString("warnings_json"), workerId),
                        0, null, rs.getString("worker_origin")
                ));
            }
            return workers;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list workers", e);
        }
    }

    private static boolean needsReservationStatus(WorkerRecord worker) {
        return worker.state() == WorkerState.OFFLINE && "github-actions".equals(worker.origin()) && worker.poolId() != null;
    }

    @Override
    public List<WorkerRecord> withReservationStatus(List<WorkerRecord> workers) {
        if (workers.stream().noneMatch(JdbcDistributionStore::needsReservationStatus)) {
            return workers;
        }
        String sql = """
                SELECT p.pool_id, finished.worker_id FROM dist_agent_pools p
                LEFT JOIN (
                    SELECT pool_id, worker_id FROM dist_worker_reservations
                    WHERE provider_id='github-actions' AND worker_id IS NOT NULL
                    GROUP BY pool_id, worker_id HAVING COUNT(*)=COUNT(terminated_at)
                ) finished ON finished.pool_id=p.pool_id
                """;
        Map<String, Set<String>> finishedByPool = new HashMap<>();
        try (Connection conn = connection(); PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) {
                Set<String> finished = finishedByPool.computeIfAbsent(rs.getString("pool_id"), id -> new HashSet<>());
                String workerId = rs.getString("worker_id");
                if (workerId != null) {
                    finished.add(workerId);
                }
            }
        } catch (SQLException | StoreUnavailableException e) {
            LOG.warn("Could not read worker reservation status; returning connection states", e);
            return workers;
        }
        return workers.stream().map(worker -> {
            if (!needsReservationStatus(worker)) {
                return worker;
            }
            Set<String> finished = finishedByPool.get(worker.poolId());
            // Pools can only be deleted after all of their reservations terminate.
            return finished == null || finished.contains(worker.workerId()) ? worker.withTerminatedReservation() : worker;
        }).toList();
    }

    private static Map<String, String> readWorkerCapabilities(String json, String workerId) {
        if (json != null && !json.isBlank()) {
            try {
                Map<String, String> capabilities = DistributionJson.fromJson(json, STRING_MAP_TYPE);
                if (capabilities != null) {
                    return capabilities;
                }
            } catch (JacksonException e) {
                LOG.warn("Ignoring malformed capabilities JSON for worker {}", workerId);
            }
        }
        return Map.of();
    }

    private static List<WorkerWarning> readWorkerWarnings(String json, String workerId) {
        if (json != null && !json.isBlank()) {
            try {
                List<WorkerWarning> warnings = DistributionJson.fromJson(json, WORKER_WARNINGS_TYPE);
                if (warnings != null && warnings.stream().allMatch(w -> w != null && w.code() != null)) {
                    return warnings;
                }
            } catch (JacksonException e) {
                // A malformed telemetry field must not hide other workers.
            }
            LOG.warn("Ignoring malformed warnings JSON for worker {}", workerId);
        }
        return List.of();
    }

    private static WorkerCacheStats readWorkerCacheStats(String json, String workerId) {
        if (json != null && !json.isBlank()) {
            try {
                return DistributionJson.fromJson(json, WorkerCacheStats.class);
            } catch (JacksonException e) {
                LOG.warn("Ignoring malformed cache statistics JSON for worker {}", workerId);
            }
        }
        return null;
    }

    @Override
    public void savePartition(PartitionRecord p) {
        try (Connection conn = connection()) {
            savePartition(conn, p);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save partition " + p.partitionId(), e);
        }
    }

    void savePartition(Connection conn, PartitionRecord p) throws SQLException {
        String capsJson = truncate(DistributionJson.toJson(p.requiredCapabilities() != null ? p.requiredCapabilities() : Map.of()), 4096);
        String unitsJson = DistributionJson.toJson(p.workUnits() != null ? p.workUnits() : List.of());
        String inputsJson = DistributionJson.toJson(p.inputPaths() != null ? p.inputPaths() : List.of());
        String outputsJson = DistributionJson.toJson(p.outputPaths() != null ? p.outputPaths() : List.of());
        String preparation = p.inputPreparation() == null ? null : DistributionJson.toJson(p.inputPreparation());
        String producedJson = DistributionJson.toJson(p.producedOutputs() != null ? p.producedOutputs() : List.of());
        try (PreparedStatement ps = conn.prepareStatement(upsertPartitionSql)) {
            ps.setString(1, p.partitionId());
            ps.setInt(2, p.attempt());
            ps.setString(3, p.sessionId());
            ps.setString(4, p.workerId());
            ps.setString(5, p.state().name());
            ps.setLong(6, p.estimatedDurationMs());
            ps.setLong(7, p.startedAt());
            ps.setLong(8, p.finishedAt());
            ps.setString(9, capsJson);
            ps.setString(10, unitsJson);
            ps.setString(11, truncate(p.moduleName(), 255));
            ps.setBoolean(12, p.forkWorkspace());
            ps.setString(13, truncate(p.workingDirectory(), 1024));
            ps.setString(14, inputsJson);
            ps.setString(15, outputsJson);
            ps.setString(16, producedJson);
            ps.setString(17, truncate(p.errorMessage(), 4096));
            ps.setString(18, preparation);
            ps.setString(19, p.workerOrigin());
            ps.setString(20, p.timing() == null ? null : DistributionJson.toJson(p.timing()));
            ps.setObject(21, p.workerSlot(), Types.INTEGER);
            ps.executeUpdate();
        }
    }

    @Override
    public OptionalLong recentShardWallMs(String historyScope, String projectName) {
        String sql = """
                SELECT wall_duration_ms FROM dist_sessions
                WHERE history_scope = ? AND project_name = ? AND run_group IS NOT NULL
                  AND status = 'PASSED' AND wall_duration_ms > 0
                ORDER BY finished_at DESC, session_id FETCH FIRST 1 ROW ONLY
                """;
        try (Connection conn = connection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, historyScope);
            ps.setString(2, projectName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? OptionalLong.of(rs.getLong(1)) : OptionalLong.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot read previous shard duration", e);
        }
    }

    /**
     * Estimates the elapsed time of {@code group} run in one partition.
     * <p>
     * The preferred observation is the median of up to three recent successful first attempts that ran exactly this
     * selection in one partition, within the latest {@value #EXACT_WALL_ROWS} completed partitions of the phase.
     * Without one, the estimate is assembled per work unit from the latest {@value #ESTIMATE_WALL_ROWS} finished
     * partitions of the same phase, whatever the session outcome or partition split: each partition's wall time is
     * divided among its units in proportion to their estimated durations, and the most recent share of every unit is
     * summed. Completed partitions take precedence: a failed partition may have stopped early, so its share of a unit
     * is used only when no completed partition in the window ran that unit. Units without a share count as the average
     * covered unit. The estimate is empty when fewer than half of the units have a share, so a mostly new phase is
     * measured in one partition again.
     */
    @Override
    public OptionalLong recentPartitionWallMs(String scope, String module, boolean fork, String workingDirectory,
                                              List<WorkUnitSpec> group) {
        if (group.isEmpty()) {
            return OptionalLong.empty();
        }
        String sql = """
                SELECT p.work_units_json, p.finished_at - p.started_at AS wall_ms, p.state, p.attempt, s.status
                FROM dist_partitions p JOIN dist_sessions s ON p.session_id = s.session_id
                WHERE %s AND p.fork_workspace = ? AND COALESCE(p.working_directory, '') = ?
                  AND COALESCE(s.history_scope, CONCAT('name:', s.project_name)) = ?
                  AND p.state IN ('COMPLETED', 'FAILED') AND s.status <> 'RUNNING'
                  AND p.started_at > 0 AND p.finished_at > p.started_at
                ORDER BY p.finished_at DESC, p.partition_id
                FETCH FIRST %d ROWS ONLY
                """.formatted(module == null ? "p.module_name IS NULL" : "p.module_name = ?", ESTIMATE_WALL_ROWS);
        var keys = group.stream().map(WorkUnitSpec::key).sorted().toList();
        var caps = group.getFirst().requiredCapabilities();
        var times = new ArrayList<Long>(3);
        Map<String, Long> shares = new HashMap<>();
        Map<String, Long> failedShares = new HashMap<>();
        Set<String> wanted = new HashSet<>(keys);
        try (Connection conn = connection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            int index = 1;
            if (module != null) {
                ps.setString(index++, module);
            }
            ps.setBoolean(index++, fork);
            ps.setString(index++, workingDirectory == null ? "" : workingDirectory);
            ps.setString(index, scope);
            try (ResultSet rs = ps.executeQuery()) {
                int row = 0;
                while (times.size() < 3 && rs.next()) {
                    row++;
                    var previous = DistributionJson.fromJson(rs.getString(1), WORK_UNITS_TYPE);
                    if (previous == null || previous.isEmpty()
                            || !previous.stream().allMatch(u -> Objects.equals(caps, u.requiredCapabilities()))) {
                        continue;
                    }
                    long wall = rs.getLong(2);
                    boolean firstSuccess = "COMPLETED".equals(rs.getString(3)) && rs.getInt(4) == 1
                            && SessionStatus.PASSED.name().equals(rs.getString(5));
                    if (firstSuccess && row <= EXACT_WALL_ROWS && previous.size() == keys.size()
                            && previous.stream().map(WorkUnitSpec::key).sorted().toList().equals(keys)) {
                        times.add(wall);
                    }
                    if (shares.size() < wanted.size()) {
                        // A failed partition may have stopped early, so its shares only fill in for completed ones.
                        attributeWall(previous, wall, wanted,
                                "COMPLETED".equals(rs.getString(3)) ? shares : failedShares);
                    } else if (row >= EXACT_WALL_ROWS) {
                        break;
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot read recent partition wall times for " + module, e);
        }
        if (!times.isEmpty()) {
            times.sort(Long::compare);
            long middle = times.get(times.size() / 2);
            return OptionalLong.of(times.size() == 2 ? times.getFirst() + (middle - times.getFirst()) / 2 : middle);
        }
        failedShares.forEach(shares::putIfAbsent);
        if (shares.isEmpty() || shares.size() * 2 < wanted.size()) {
            return OptionalLong.empty();
        }
        long covered = shares.values().stream().mapToLong(Long::longValue).sum();
        long average = covered / shares.size();
        return OptionalLong.of(covered + average * (wanted.size() - shares.size()));
    }

    /** Records each wanted unit's share of a partition's wall time unless a more recent partition already did. */
    private static void attributeWall(List<WorkUnitSpec> units, long wall, Set<String> wanted, Map<String, Long> shares) {
        double weights = units.stream().mapToLong(JdbcDistributionStore::wallWeight).sum();
        for (WorkUnitSpec unit : units) {
            if (wanted.contains(unit.key()) && !shares.containsKey(unit.key())) {
                shares.put(unit.key(), Math.round(wall * (wallWeight(unit) / weights)));
            }
        }
    }

    private static long wallWeight(WorkUnitSpec unit) {
        return Math.max(1L, unit.estimatedDurationMs());
    }

    @Override
    public List<PartitionRecord> listPartitions(String sessionId) {
        String sql = "SELECT partition_id, session_id, worker_id, state, attempt, estimated_duration_ms, " +
                "started_at, finished_at, required_caps_json, work_units_json, module_name, fork_workspace, " +
                "working_directory, inputs_json, outputs_json, produced_outputs_json, error_message, input_preparation_json, worker_origin, timing_json, worker_slot " +
                "FROM dist_partitions WHERE session_id=? " +
                "ORDER BY CASE WHEN started_at > 0 THEN 0 ELSE 1 END ASC, started_at ASC, partition_id ASC, attempt ASC";
        List<PartitionRecord> partitions = new ArrayList<>();
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String capsRaw = rs.getString("required_caps_json");
                    String unitsRaw = rs.getString("work_units_json");
                    String inputsRaw = rs.getString("inputs_json");
                    String outputsRaw = rs.getString("outputs_json");
                    String producedRaw = rs.getString("produced_outputs_json");
                    partitions.add(new PartitionRecord(
                            rs.getString("partition_id"),
                            rs.getString("session_id"),
                            rs.getString("worker_id"),
                            PartitionState.valueOf(rs.getString("state")),
                            rs.getInt("attempt"),
                            rs.getLong("estimated_duration_ms"),
                            rs.getLong("started_at"),
                            rs.getLong("finished_at"),
                            capsRaw == null || capsRaw.isBlank() ? Map.of() : DistributionJson.fromJson(capsRaw, STRING_MAP_TYPE),
                            unitsRaw == null || unitsRaw.isBlank() ? List.of() : DistributionJson.fromJson(unitsRaw, WORK_UNITS_TYPE),
                            rs.getString("module_name"),
                            rs.getBoolean("fork_workspace"),
                            rs.getString("working_directory"),
                            inputsRaw == null || inputsRaw.isBlank() ? List.of() : DistributionJson.fromJson(inputsRaw, STRING_LIST_TYPE),
                            outputsRaw == null || outputsRaw.isBlank() ? List.of() : DistributionJson.fromJson(outputsRaw, STRING_LIST_TYPE),
                            producedRaw == null || producedRaw.isBlank() ? List.of() : DistributionJson.fromJson(producedRaw, STRING_LIST_TYPE),
                            rs.getString("error_message"),
                            rs.getString("input_preparation_json") == null ? null : DistributionJson.fromJson(
                                    rs.getString("input_preparation_json"), InputPreparation.class), rs.getString("worker_origin"),
                            rs.getString("timing_json") == null ? null : DistributionJson.fromJson(
                                    rs.getString("timing_json"), PartitionTiming.class),
                            rs.getObject("worker_slot", Integer.class)
                    ));
                }
            }
            return partitions;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list partitions for " + sessionId, e);
        }
    }

    @Override
    public List<ShardPartition> listOtherShardPartitions(String runGroup, String sessionId) {
        String sql = """
                SELECT s.session_id, s.project_name, p.module_name, p.partition_id, p.attempt, p.worker_id, p.worker_origin,
                       p.worker_slot, p.state, p.started_at, p.finished_at
                FROM dist_sessions s JOIN dist_partitions p ON p.session_id = s.session_id
                WHERE s.run_group = ? AND s.session_id <> ? AND p.worker_id IS NOT NULL AND p.started_at > 0
                ORDER BY p.started_at, p.partition_id, p.attempt
                """;
        List<ShardPartition> partitions = new ArrayList<>();
        try (Connection conn = connection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, runGroup);
            ps.setString(2, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    partitions.add(new ShardPartition(rs.getString("session_id"), rs.getString("project_name"),
                            rs.getString("module_name"), rs.getString("partition_id"), rs.getInt("attempt"),
                            rs.getString("worker_id"), rs.getString("worker_origin"),
                            rs.getObject("worker_slot", Integer.class), PartitionState.valueOf(rs.getString("state")),
                            rs.getLong("started_at"), rs.getLong("finished_at")));
                }
            }
            return partitions;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list the partitions of the other shards of " + sessionId, e);
        }
    }

    @Override
    public void saveWorkSubmission(String sessionId, SubmitWorkResponse response) {
        if (sessionId == null || response == null || response.submissionId() == null) {
            return;
        }
        String responseJson = DistributionJson.toJson(response);
        long now = System.currentTimeMillis();
        String submissionId = truncate(response.submissionId(), 128);
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(upsertWorkSubmissionSql)) {
            ps.setString(1, sessionId);
            ps.setString(2, submissionId);
            ps.setString(3, responseJson);
            ps.setLong(4, now);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Failed to save work submission " + submissionId + " for session " + sessionId, e);
        }
    }

    @Override
    public long saveWorkSubmission(RecoverableWork work, List<PartitionRecord> partitions,
                                   List<LendingPreference> lendingPreferences, CoordinatorEvent event) {
        String sql = "INSERT INTO dist_work_submissions (session_id, submission_id, response_json, recorded_at, "
                + "request_json, max_retries) VALUES (?, ?, ?, ?, ?, ?)";
        return workerReservations.withStartupEvents("persist assignment instructions for " + work.sessionId(), (conn, events) -> {
            if (!lockRunningSession(conn, work.sessionId())) {
                throw new JdbcAccountStore.Conflict("Run is closed");
            }
            if (work.request().systemProperties() != null && !work.request().systemProperties().isEmpty()) {
                var snapshot = new MavenSubmission(work.request().systemProperties(), null, false, false,
                        work.response().submissionId());
                JdbcAccountStore.update(conn, "UPDATE dist_sessions SET maven_submission_json=? "
                                + "WHERE session_id=? AND maven_submission_json IS NULL",
                        DistributionJson.toJson(snapshot), work.sessionId());
            }
            String discovery = work.request().discoveryId();
            if (discovery != null && !discovery.equals(work.response().submissionId())) {
                int consumed = JdbcAccountStore.update(conn, """
                        UPDATE dist_worker_demand SET state='WITHDRAWN' WHERE session_id=? AND submission_id=? AND state='ESTIMATED'
                        """, work.sessionId(), discovery);
                if (consumed == 0) throw new JdbcAccountStore.Conflict("Discovery estimate missing or withdrawn");
            }
            JdbcWorkerReservationStore.accept(conn, work.sessionId(), work.response().submissionId(), partitions,
                    event.timestamp(), Boolean.TRUE.equals(event.data().get("eligibleWorker")), events);
            long sequence = insertEvent(conn, event, null);
            try (var ps = conn.prepareStatement(sql)) {
                ps.setString(1, work.sessionId());
                ps.setString(2, work.response().submissionId());
                ps.setString(3, DistributionJson.toJson(work.response().withAfterSequence(sequence)));
                ps.setLong(4, System.currentTimeMillis());
                ps.setString(5, DistributionJson.toJson(work.request()));
                ps.setInt(6, work.maxRetries());
                ps.executeUpdate();
            }
            for (PartitionRecord partition : partitions) {
                savePartition(conn, partition);
            }
            saveLendingPreferences(conn, lendingPreferences);
            return sequence;
        });
    }

    private static void saveLendingPreferences(Connection conn, List<LendingPreference> preferences) throws SQLException {
        if (preferences.isEmpty()) {
            return;
        }
        String sql = "INSERT INTO dist_lending_preferences (partition_id, session_id, initial_partition_ids_json, "
                + "busy_worker_ids_json, recorded_at) VALUES (?, ?, ?, ?, ?)";
        long now = System.currentTimeMillis();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (LendingPreference preference : preferences) {
                ps.setString(1, preference.partitionId());
                ps.setString(2, preference.sessionId());
                ps.setString(3, DistributionJson.toJson(preference.initialPartitionIds()));
                ps.setString(4, DistributionJson.toJson(preference.busyWorkerIds()));
                ps.setLong(5, now);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    @Override
    public List<LendingPreference> listLendingPreferences(String sessionId) {
        String sql = "SELECT partition_id, initial_partition_ids_json, busy_worker_ids_json "
                + "FROM dist_lending_preferences WHERE session_id=? ORDER BY partition_id";
        try (Connection conn = connection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            List<LendingPreference> preferences = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    preferences.add(new LendingPreference(rs.getString(1), sessionId,
                            DistributionJson.fromJson(rs.getString(2), STRING_LIST_TYPE),
                            DistributionJson.fromJson(rs.getString(3), STRING_LIST_TYPE)));
                }
            }
            return preferences;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load lending preferences for " + sessionId, e);
        }
    }

    @Override
    public List<RecoverableWork> listRecoverableWork() {
        String sql = "SELECT w.session_id, w.request_json, w.response_json, w.max_retries FROM dist_work_submissions w "
                + "JOIN dist_sessions s ON s.session_id = w.session_id WHERE s.status = ? AND w.request_json IS NOT NULL";
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, SessionStatus.RUNNING.name());
            List<RecoverableWork> work = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    work.add(new RecoverableWork(rs.getString(1), DistributionJson.fromJson(rs.getString(2), SubmitWorkRequest.class),
                            DistributionJson.fromJson(rs.getString(3), SubmitWorkResponse.class), rs.getInt(4)));
                }
            }
            return work;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load queued distribution work", e);
        }
    }

    @Override
    public int findRerun(String sessionId, String partitionId) {
        String sql = "SELECT response_json, request_json FROM dist_work_submissions WHERE session_id=? AND request_json IS NOT NULL";
        try (Connection conn = connection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (DistributionJson.fromJson(rs.getString(1), SubmitWorkResponse.class).partitionIds().contains(partitionId)) {
                        return DistributionJson.fromJson(rs.getString(2), SubmitWorkRequest.class).rerun();
                    }
                }
            }
            return 0;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the rerun of partition " + partitionId, e);
        }
    }

    @Override
    public Long firstSubmittedAt(String sessionId) {
        String sql = "SELECT recorded_at, response_json FROM dist_work_submissions WHERE session_id=? ORDER BY recorded_at, submission_id";
        try (Connection conn = connection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            ps.setMaxRows(1);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                long recordedAt = rs.getLong(1);
                // Older coordinators wrote the row a few milliseconds after the submission event.
                var submission = DistributionJson.fromJson(rs.getString(2), SubmitWorkResponse.class);
                if (submission.acceptedAt() != null) return submission.acceptedAt();
                if (submission.afterSequence() > 0) {
                    try (var event = conn.prepareStatement("SELECT event_json FROM dist_events WHERE session_id=? AND sequence_id=?")) {
                        event.setString(1, sessionId);
                        event.setLong(2, submission.afterSequence());
                        try (var rows = event.executeQuery()) {
                            if (rows.next()) return DistributionJson.fromJson(rows.getString(1), CoordinatorEvent.class).timestamp();
                        }
                    }
                }
                return recordedAt;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read first submission time for " + sessionId, e);
        }
    }

    @Override
    public Optional<SubmitWorkResponse> findWorkSubmission(String sessionId, String submissionId) {
        if (sessionId == null || submissionId == null) {
            return Optional.empty();
        }
        String sql = "SELECT response_json FROM dist_work_submissions WHERE session_id=? AND submission_id=?";
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            ps.setString(2, truncate(submissionId, 128));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String json = rs.getString(1);
                    if (json != null && !json.isBlank()) {
                        return Optional.of(DistributionJson.fromJson(json, SubmitWorkResponse.class));
                    }
                }
                return Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Failed to find work submission " + submissionId + " for session " + sessionId, e);
        }
    }

    /** Serializes admission and attempt state changes with session completion. */
    private static boolean lockRunningSession(Connection conn, String sessionId) throws SQLException {
        return readRunningSession(conn, sessionId, true);
    }

    private static boolean readRunningSession(Connection conn, String sessionId, boolean lock) throws SQLException {
        String querySql = "SELECT status FROM dist_sessions WHERE session_id=?" + (lock ? " FOR UPDATE" : "");
        try (var query = conn.prepareStatement(querySql)) {
            query.setString(1, sessionId);
            try (var rows = query.executeQuery()) {
                return rows.next() && "RUNNING".equals(rows.getString(1));
            }
        }
    }

    @Override
    public long appendEvent(CoordinatorEvent event, String deliveryId, TestExecutionRecord result,
                            List<PartitionRecord> partitions) {
        return appendEvent(event, deliveryId, result, partitions, null);
    }

    @Override
    public long appendEvent(CoordinatorEvent event, String deliveryId, TestExecutionRecord result,
                            List<PartitionRecord> partitions, FailureOutput output) {
        try (Connection conn = connection()) {
            conn.setAutoCommit(false);
            if (!partitions.isEmpty() && !lockRunningSession(conn, event.sessionId())) {
                conn.rollback();
                return 0;
            }
            if (result != null) {
                saveTestExecution(conn, result);
                if (output != null) {
                    try (PreparedStatement ps = conn.prepareStatement(upsertFailureOutputSql)) {
                        bindFailureOutput(ps, result, output);
                        ps.executeUpdate();
                    }
                }
            }
            if (("partition.requeued".equals(event.type()) || "partition.lost".equals(event.type()))
                    && Boolean.TRUE.equals(event.data().get("cancelBorrowedAttempt"))) {
                holdBorrowedCancellations(conn, event.sessionId(), event.partitionId());
            }
            for (PartitionRecord partition : partitions) {
                savePartition(conn, partition);
                if (partition.state() == PartitionState.COMPLETED || partition.state() == PartitionState.FAILED
                        || (partition.state() == PartitionState.LOST && !Boolean.TRUE.equals(event.data().get("cancelBorrowedAttempt")))) {
                    // Completion may precede the last journal delivery, and the lender may close on either side of it.
                    JdbcAccountStore.update(conn, """
                            UPDATE dist_partitions SET borrowed_recovery_until=?
                            WHERE partition_id=? AND attempt=? AND borrowed_recovery_until IS NULL AND borrowed_reservation_id IS NOT NULL
                            """, partition.finishedAt() + java.util.concurrent.TimeUnit.MINUTES.toMillis(1),
                            partition.partitionId(), partition.attempt());
                }
            }
            long sequence = insertEvent(conn, event, deliveryId);
            JdbcProvisioningAuditStore.partitionTransition(conn, event, sequence);
            conn.commit();
            return sequence;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to persist distribution event", e);
        }
    }

    static long insertEvent(Connection conn, CoordinatorEvent event, String deliveryId) throws SQLException {
        String sql = "INSERT INTO dist_events (session_id, event_json, delivery_id, partition_id, is_assignment) VALUES (?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql, new String[] {"sequence_id"})) {
            ps.setString(1, event.sessionId());
            ps.setString(2, DistributionJson.toJson(event));
            ps.setString(3, deliveryId);
            ps.setString(4, event.partitionId());
            ps.setBoolean(5, "partition.assigned".equals(event.type()));
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                if (!rs.next()) {
                    throw new SQLException("No event sequence returned");
                }
                return rs.getLong(1);
            }
        }
    }

    @Override
    public boolean hasDelivery(String deliveryId) {
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement("SELECT sequence_id FROM dist_events WHERE delivery_id=?")) {
            ps.setString(1, deliveryId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to look up event delivery", e);
        }
    }

    @Override
    public void replayEvents(String sessionId, long afterSequence, int globalLimit, Consumer<CoordinatorEvent> consumer) {
        replayEvents(sessionId, afterSequence, globalLimit, null, null, event -> {
            consumer.accept(event);
            return true;
        });
    }

    @Override
    public boolean hasAssignment(String sessionId, String partitionId, int attempt, String workerId, String poolId, String keyId,
                          String reservationId, boolean overflowSlot) {
        try (var conn = connection(); var query = conn.prepareStatement(
                """
                SELECT event_json, (SELECT session_id FROM dist_worker_reservations WHERE reservation_id=?) AS reservation_session
                FROM dist_events WHERE session_id=? AND partition_id=? AND is_assignment=TRUE
                """)) {
            query.setString(1, reservationId);
            query.setString(2, sessionId);
            query.setString(3, partitionId);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    var event = DistributionJson.fromJson(rows.getString(1), CoordinatorEvent.class);
                    // Old managed assignments were primary-only. Unmanaged journals retain their worker-level scope.
                    Object assignedReservation = event.data().get("reservationId");
                    boolean sameSlot = assignedReservation == null
                            ? reservationId == null || (!overflowSlot && sessionId.equals(rows.getString("reservation_session")))
                            : assignedReservation.equals(reservationId) && Boolean.valueOf(overflowSlot).equals(event.data().get("overflowSlot"));
                    if (sameSlot && "partition.assigned".equals(event.type()) && workerId.equals(event.workerId())
                            && event.data().get("attempt") instanceof Number number && number.intValue() == attempt
                            && poolId.equals(event.data().get("poolId")) && keyId.equals(event.data().get("registrationKeyId"))) return true;
                }
                return false;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read partition assignment", e);
        }
    }

    @Override
    public void replayPartitionEvents(String sessionId, String partitionId, Consumer<CoordinatorEvent> consumer) {
        replayEvents(sessionId, 0, 0, partitionId, null, event -> {
            consumer.accept(event);
            return true;
        });
    }

    @Override
    public void replaySubmissionEvents(String sessionId, long afterSequence, Set<String> partitions, Predicate<CoordinatorEvent> consume) {
        replayEvents(sessionId, afterSequence, 0, null, List.copyOf(partitions), consume);
    }

    private void replayEvents(String sessionId, long afterSequence, int globalLimit, String partitionId, List<String> partitions,
                              Predicate<CoordinatorEvent> consume) {
        String selector = "";
        if (partitionId != null) {
            selector = " AND (partition_id = ? OR (partition_id IS NULL AND event_json LIKE ?))";
        } else if (partitions != null) {
            // Null rows carry session events and, in older databases, worker events indexed only in the JSON.
            selector = partitions.isEmpty() ? " AND partition_id IS NULL"
                    : " AND (partition_id IS NULL OR partition_id IN ("
                    + String.join(",", java.util.Collections.nCopies(partitions.size(), "?")) + "))";
        }
        String sql = sessionId == null
                ? "SELECT sequence_id, event_json FROM (SELECT sequence_id, event_json FROM dist_events "
                    + "WHERE sequence_id > ? ORDER BY sequence_id DESC FETCH FIRST " + globalLimit + " ROWS ONLY) recent "
                    + "ORDER BY sequence_id"
                : "SELECT sequence_id, event_json FROM dist_events WHERE sequence_id > ? AND session_id = ?"
                    + selector + " ORDER BY sequence_id";
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            // PostgreSQL only uses a cursor with autocommit disabled.
            conn.setAutoCommit(false);
            ps.setFetchSize(256);
            ps.setLong(1, afterSequence);
            if (sessionId != null) {
                ps.setString(2, sessionId);
            }
            if (partitionId != null) {
                ps.setString(3, partitionId);
                // Events written before the partition_id column existed carry the id only inside their JSON.
                ps.setString(4, "%" + partitionId + "%");
            } else if (partitions != null) {
                for (int i = 0; i < partitions.size(); i++) ps.setString(3 + i, partitions.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    CoordinatorEvent data = DistributionJson.fromJson(rs.getString(2), CoordinatorEvent.class);
                    var event = new CoordinatorEvent(rs.getLong(1), data.type(), data.sessionId(), data.partitionId(),
                            data.workerId(), data.timestamp(), data.data());
                    if (!consume.test(event)) break;
                }
            }
            conn.commit();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read distribution events", e);
        }
    }

    @Override
    public void saveTestExecution(TestExecutionRecord t) {
        try (Connection conn = connection()) {
            saveTestExecution(conn, t);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save test execution " + t.id(), e);
        }
    }

    private void saveTestExecution(Connection conn, TestExecutionRecord t) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(upsertTestExecutionSql)) {
            bindTestExecution(ps, t);
            ps.executeUpdate();
        }
        clearExecutionCounts(conn, java.util.Collections.singleton(t.sessionId()));
    }

    private static final String INSERT_TEST = "INSERT INTO dist_test_executions (id, session_id, partition_id, worker_id, " +
                "work_unit_key, class_name, test_name, status, duration_ms, attempt, flaky, error_message, " +
                "stack_trace, endpoints_json, recorded_at, unique_id, identity_json, rerun) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static void bindTestExecution(PreparedStatement ps, TestExecutionRecord t) throws SQLException {
        ps.setString(1, t.id());
        ps.setString(2, t.sessionId());
        ps.setString(3, t.partitionId());
        ps.setString(4, t.workerId());
        ps.setString(5, truncate(t.workUnitKey(), TEST_DISPLAY_FIELD_LIMIT));
        ps.setString(6, truncate(t.className(), TEST_DISPLAY_FIELD_LIMIT));
        ps.setString(7, truncate(t.testName(), TEST_DISPLAY_FIELD_LIMIT));
        ps.setString(8, t.status().name());
        ps.setLong(9, t.durationMs());
        ps.setInt(10, t.attempt());
        ps.setBoolean(11, t.flaky());
        ps.setString(12, truncate(t.errorMessage(), 4096));
        ps.setString(13, t.stackTrace());
        ps.setString(14, encodeEndpoints(t));
        ps.setLong(15, t.recordedAt());
        ps.setString(16, truncate(t.uniqueId(), 1024));
        ps.setString(17, encodeTestIdentity(t));
        ps.setInt(18, t.rerun());
    }

    private static final int TEST_DISPLAY_FIELD_LIMIT = 512;

    private record TestIdentityFields(String workUnitKey, String className, String testName) {
    }

    private static String encodeTestIdentity(TestExecutionRecord result) {
        // The receipt of a rerun names the work unit that ran, which can differ from the stored one.
        if (result.rerun() == 0 && !clipsTestIdentity(result.workUnitKey()) && !clipsTestIdentity(result.className())
                && !clipsTestIdentity(result.testName())) {
            return null;
        }
        // Keep indexed/display fields bounded without shortening the identity used for recovery.
        return DistributionJson.toJson(new TestIdentityFields(result.workUnitKey(), result.className(), result.testName()));
    }

    private static boolean clipsTestIdentity(String value) {
        return value != null && value.length() > TEST_DISPLAY_FIELD_LIMIT;
    }

    private static String encodeEndpoints(TestExecutionRecord result) {
        List<String> endpoints = result.endpoints();
        if (endpoints == null || endpoints.isEmpty()) return "[]";
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < endpoints.size(); i++) {
            String entry = DistributionJson.toJson(endpoints.get(i));
            int separator = i == 0 ? 0 : 1;
            if (entry.length() > ENDPOINTS_JSON_LIMIT - json.length() - separator - 1) {
                LOG.debug("Stored {} of {} endpoints for test execution {} within the {}-character limit",
                        i, endpoints.size(), result.id(), ENDPOINTS_JSON_LIMIT);
                break;
            }
            if (i > 0) json.append(',');
            json.append(entry);
        }
        return json.append(']').toString();
    }

    /** Text kept from the start and from the end of a failed test's output, whatever the client sent. */
    static final int STORED_OUTPUT_HEAD_BYTES = 32 * 1024;
    static final int STORED_OUTPUT_TAIL_BYTES = 32 * 1024;

    /**
     * Keeps at most the first 32 KiB and the last 32 KiB of a failed test's output text (UTF-8 bytes, never splitting
     * a character), with one gap chunk for everything between, so a misbehaving client cannot store more than 64 KiB
     * per test. Output within the limit is returned as sent.
     */
    static FailureOutput trimForStorage(FailureOutput output) {
        long textBytes = 0;
        for (OutputChunk chunk : output.chunks()) {
            if (!chunk.isGap() && chunk.text() != null) {
                textBytes += utf8Length(chunk.text());
            }
        }
        if (textBytes <= STORED_OUTPUT_HEAD_BYTES + STORED_OUTPUT_TAIL_BYTES) {
            return output;
        }
        long dropped = 0;
        long kept = 0;
        java.util.Deque<OutputChunk> middle = new java.util.ArrayDeque<>(output.chunks());
        // head: whole chunks while they fit, then the start of the first one that does not
        List<OutputChunk> head = new ArrayList<>();
        int budget = STORED_OUTPUT_HEAD_BYTES;
        while (budget > 0 && !middle.isEmpty()) {
            OutputChunk chunk = middle.pollFirst();
            if (chunk.isGap()) {
                dropped += gapBytes(chunk);
                continue;
            }
            String text = chunk.text() != null ? chunk.text() : "";
            int end = utf8Prefix(text, budget);
            String keptText = text.substring(0, end);
            int keptBytes = utf8Length(keptText);
            budget -= keptBytes;
            kept += keptBytes;
            if (!keptText.isEmpty()) {
                head.add(new OutputChunk(chunk.stream(), keptText, null));
            }
            if (end < text.length()) {
                middle.addFirst(new OutputChunk(chunk.stream(), text.substring(end), null));
                break;
            }
        }
        // tail: whole chunks from the end while they fit, then the end of the first one that does not
        List<OutputChunk> tail = new ArrayList<>();
        budget = STORED_OUTPUT_TAIL_BYTES;
        while (budget > 0 && !middle.isEmpty()) {
            OutputChunk chunk = middle.pollLast();
            if (chunk.isGap()) {
                dropped += gapBytes(chunk);
                continue;
            }
            String text = chunk.text() != null ? chunk.text() : "";
            int start = utf8Suffix(text, budget);
            String keptText = text.substring(start);
            int keptBytes = utf8Length(keptText);
            budget -= keptBytes;
            kept += keptBytes;
            if (!keptText.isEmpty()) {
                tail.addFirst(new OutputChunk(chunk.stream(), keptText, null));
            }
            if (start > 0) {
                middle.addLast(new OutputChunk(chunk.stream(), text.substring(0, start), null));
                break;
            }
        }
        // everything between head and tail becomes the one gap
        for (OutputChunk chunk : middle) {
            dropped += chunk.isGap() ? gapBytes(chunk) : utf8Length(chunk.text() != null ? chunk.text() : "");
        }
        List<OutputChunk> trimmed = new ArrayList<>(head.size() + tail.size() + 1);
        trimmed.addAll(head);
        trimmed.add(OutputChunk.gap(dropped));
        trimmed.addAll(tail);
        return new FailureOutput(output.state(), trimmed, output.totalBytes(), kept, true);
    }

    private static long gapBytes(OutputChunk gap) {
        return gap.droppedBytes() != null ? Math.max(0L, gap.droppedBytes()) : 0L;
    }

    private static int utf8Length(String text) {
        int bytes = 0;
        for (int i = 0; i < text.length(); i++) {
            bytes += utf8Width(text, i);
            if (Character.isHighSurrogate(text.charAt(i)) && i + 1 < text.length()
                    && Character.isLowSurrogate(text.charAt(i + 1))) {
                i++;
            }
        }
        return bytes;
    }

    /** UTF-8 width of the character at {@code i}: 4 for a surrogate pair (counted at its high surrogate). */
    private static int utf8Width(String text, int i) {
        char c = text.charAt(i);
        if (c < 0x80) {
            return 1;
        }
        if (c < 0x800) {
            return 2;
        }
        if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
            return 4;
        }
        return 3;
    }

    /** End index of the longest prefix of {@code text} that fits {@code budget} UTF-8 bytes. */
    private static int utf8Prefix(String text, int budget) {
        int bytes = 0;
        int i = 0;
        while (i < text.length()) {
            int width = utf8Width(text, i);
            if (bytes + width > budget) {
                break;
            }
            bytes += width;
            i += width == 4 ? 2 : 1;
        }
        return i;
    }

    /** Start index of the longest suffix of {@code text} that fits {@code budget} UTF-8 bytes. */
    private static int utf8Suffix(String text, int budget) {
        int bytes = 0;
        int i = text.length();
        while (i > 0) {
            int start = i - 1;
            if (Character.isLowSurrogate(text.charAt(start)) && start > 0
                    && Character.isHighSurrogate(text.charAt(start - 1))) {
                start--;
            }
            int width = utf8Width(text, start);
            if (bytes + width > budget) {
                break;
            }
            bytes += width;
            i = start;
        }
        return i;
    }

    private static void bindFailureOutput(PreparedStatement ps, TestExecutionRecord result, FailureOutput output)
            throws SQLException {
        output = trimForStorage(output);
        byte[] compressed = output.chunks().isEmpty() ? null : gzip(DistributionJson.toJson(output.chunks()));
        if (compressed != null && compressed.length > MAX_OUTPUT_GZ_BYTES) {
            LOG.warn("Output of failed test {} compresses to {} bytes, above the {} byte limit; saving it without text",
                    result.id(), compressed.length, MAX_OUTPUT_GZ_BYTES);
            compressed = null;
        }
        ps.setString(1, result.id());
        ps.setString(2, result.sessionId());
        ps.setString(3, (output.state() != null ? output.state() : TestOutputState.CAPTURED).name());
        ps.setLong(4, output.totalBytes());
        ps.setLong(5, output.keptBytes());
        ps.setBoolean(6, output.truncated());
        ps.setString(7, truncate(TestLogRecord.reportFileOf(result.className()), 600));
        if (compressed == null) {
            ps.setNull(8, Types.VARBINARY);
        } else {
            ps.setBytes(8, compressed);
        }
    }

    private static byte[] gzip(String text) {
        var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes) {
            {
                def.setLevel(Deflater.BEST_SPEED);
            }
        }) {
            gzip.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    private static List<OutputChunk> gunzipChunks(byte[] compressed) {
        if (compressed == null) {
            return List.of();
        }
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            return DistributionJson.fromJson(new String(gzip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8),
                    OUTPUT_CHUNKS_TYPE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public List<TestLogRecord> listTestLogs(String sessionId) {
        String sql = "SELECT execution_id, state, total_bytes, kept_bytes, truncated FROM dist_test_failure_output "
                + "WHERE session_id=? ORDER BY execution_id";
        List<TestLogRecord> logs = new ArrayList<>();
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    logs.add(new TestLogRecord(rs.getString(1), TestOutputState.valueOf(rs.getString(2)), rs.getLong(3),
                            rs.getLong(4), rs.getBoolean(5), null, null));
                }
            }
            return logs;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list test logs for " + sessionId, e);
        }
    }

    @Override
    public Optional<TestLogRecord> findTestLog(String sessionId, String executionId) {
        String sql = "SELECT execution_id, state, total_bytes, kept_bytes, truncated, report_file, output_gz "
                + "FROM dist_test_failure_output WHERE session_id=? AND execution_id=?";
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            ps.setString(2, executionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new TestLogRecord(rs.getString(1), TestOutputState.valueOf(rs.getString(2)),
                        rs.getLong(3), rs.getLong(4), rs.getBoolean(5), rs.getString(6), gunzipChunks(rs.getBytes(7))));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read test log " + executionId + " of " + sessionId, e);
        }
    }

    @Override
    public List<Long> appendTestEvents(String deliveryId, List<TestEventWrite> events) {
        return appendTestEvents(deliveryId, events, false);
    }

    @Override
    public List<Long> appendLocalTestEvents(List<TestEventWrite> events) {
        return appendTestEvents(null, events, true);
    }

    private static final String LOCAL_RESULT_RECEIPT = " LEFT JOIN dist_events receipt "
            + "ON receipt.delivery_id=e.id AND receipt.session_id=e.session_id";
    // A batch's delivery ID belongs to its first event. Only its first result has a reliably linked receipt.
    private static final String LEGACY_RESULT_RECEIPT = " LEFT JOIN dist_events receipt ON receipt.delivery_id="
            + "CASE WHEN e.partition_id<>'local' AND e.id LIKE '%-0' "
            + "THEN SUBSTRING(e.id FROM 1 FOR CHAR_LENGTH(e.id)-2) ELSE e.id END"
            + " AND receipt.session_id=e.session_id AND receipt.partition_id=e.partition_id";
    // A display column clipped to 512 UTF-16 units can occupy as few as 256 SQL characters.
    private static final String POSSIBLY_CLIPPED_TEST_IDENTITY = "e.identity_json IS NULL AND (CHAR_LENGTH(e.work_unit_key)>=256 "
            + "OR CHAR_LENGTH(e.class_name)>=256 OR CHAR_LENGTH(e.test_name)>=256)";

    @Override
    public List<TestExecutionRecord> findLocalDeliveries(String sessionId, String workerId, List<String> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        String parameters = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        String sql = "SELECT e.*, CASE WHEN " + POSSIBLY_CLIPPED_TEST_IDENTITY
                + " THEN receipt.event_json END AS identity_event FROM dist_test_executions e" + LOCAL_RESULT_RECEIPT
                + " WHERE e.session_id=? AND e.worker_id=? AND e.partition_id='local' AND e.id IN (" + parameters + ") "
                + "ORDER BY receipt.sequence_id NULLS LAST, e.recorded_at, e.id";
        try (Connection conn = connection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            ps.setString(2, workerId);
            for (int i = 0; i < ids.size(); i++) {
                ps.setString(i + 3, ids.get(i));
            }
            List<TestExecutionRecord> delivered = new ArrayList<>();
            try (ResultSet rows = ps.executeQuery()) {
                while (rows.next()) {
                    delivered.add(mapRecoveredTestExecution(rows));
                }
            }
            return delivered;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read local delivery receipts", e);
        }
    }

    private List<Long> appendTestEvents(String deliveryId, List<TestEventWrite> events, boolean local) {
        boolean insertingEvents = false;
        try (Connection conn = connection()) {
            conn.setAutoCommit(false);
            try (var history = conn.prepareStatement("INSERT INTO dist_events (session_id, event_json, delivery_id, partition_id) VALUES (?, ?, ?, ?)",
                         new String[] {"sequence_id"});
                 var results = conn.prepareStatement(INSERT_TEST);
                 var outputs = conn.prepareStatement(upsertFailureOutputSql)) {
                boolean hasOutputs = false;
                for (int i = 0; i < events.size(); i++) {
                    var write = events.get(i);
                    history.setString(1, write.event().sessionId());
                    history.setString(2, write.eventJson());
                    // This receipt and every row in the envelope commit atomically.
                    String receipt = local ? write.result().id() : (i == 0 ? deliveryId : null);
                    history.setString(3, receipt);
                    history.setString(4, write.event().partitionId());
                    history.addBatch();
                    if (write.result() != null) {
                        bindTestExecution(results, write.result());
                        results.addBatch();
                        if (write.output() != null) {
                            bindFailureOutput(outputs, write.result(), write.output());
                            outputs.addBatch();
                            hasOutputs = true;
                        }
                    }
                }
                insertingEvents = true;
                history.executeBatch();
                insertingEvents = false;
                List<Long> sequences = new ArrayList<>();
                try (var keys = history.getGeneratedKeys()) {
                    while (keys.next()) {
                        sequences.add(keys.getLong(1));
                    }
                }
                if (sequences.size() != events.size()) {
                    throw new SQLException("Missing sequence numbers for test event batch");
                }
                if (events.stream().anyMatch(write -> write.result() != null)) {
                    results.executeBatch();
                    clearExecutionCounts(conn, events.stream().filter(write -> write.result() != null)
                            .map(write -> write.result().sessionId()).collect(java.util.stream.Collectors.toSet()));
                }
                if (hasOutputs) {
                    outputs.executeBatch();
                }
                conn.commit();
                return sequences;
            } catch (SQLException | RuntimeException failure) {
                conn.rollback();
                throw failure;
            }
        } catch (SQLException e) {
            // Only the event inserts carry the delivery id, so only their failure can be a duplicate delivery.
            if (insertingEvents && deliveryId != null && violatesDeliveryIndex(e)) {
                throw new DuplicateDeliveryException(deliveryId, e);
            }
            throw new IllegalStateException("Failed to persist test event batch", e);
        }
    }

    /**
     * True when {@code failure}, or an exception chained to it, is a unique violation of the delivery index. A batch
     * failure can carry the driver's error on a chained exception rather than on itself, so both the
     * {@link SQLException#getNextException() next exception} chain and the causes are searched.
     */
    static boolean violatesDeliveryIndex(SQLException failure) {
        var pending = new java.util.ArrayDeque<Throwable>();
        var seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable, Boolean>());
        pending.add(failure);
        while (!pending.isEmpty()) {
            Throwable current = pending.poll();
            if (!seen.add(current)) {
                continue;
            }
            if (current instanceof SQLException sql) {
                String message = sql.getMessage();
                if (UNIQUE_VIOLATION.equals(sql.getSQLState()) && message != null
                        && message.toLowerCase(java.util.Locale.ROOT).contains(DELIVERY_INDEX)) {
                    return true;
                }
                if (sql.getNextException() != null) {
                    pending.add(sql.getNextException());
                }
            }
            if (current.getCause() != null) {
                pending.add(current.getCause());
            }
        }
        return false;
    }

    @Override
    public List<TestExecutionRecord> listTestExecutions(String sessionId) {
        return readTestExecutions(sessionId, false);
    }

    @Override
    public List<TestExecutionRecord> listTestExecutionsForRecovery(String sessionId) {
        return readTestExecutions(sessionId, true);
    }

    private List<TestExecutionRecord> readTestExecutions(String sessionId, boolean recovering) {
        String projection = recovering
                ? "SELECT e.*, receipt.event_json AS identity_event FROM dist_test_executions e" + LEGACY_RESULT_RECEIPT
                    + " AND " + POSSIBLY_CLIPPED_TEST_IDENTITY
                : "SELECT e.* FROM dist_test_executions e";
        String sql = projection + " WHERE e.session_id=? ORDER BY e.recorded_at ASC";
        List<TestExecutionRecord> records = new ArrayList<>();
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    records.add(recovering ? mapRecoveredTestExecution(rs) : mapTestExecution(rs));
                }
            }
            return records;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list test executions for " + sessionId, e);
        }
    }

    private static TestExecutionRecord mapRecoveredTestExecution(ResultSet rs) throws SQLException {
        TestExecutionRecord stored = mapTestExecution(rs);
        String identity = rs.getString("identity_json");
        if (identity != null) {
            return withTestIdentity(stored, DistributionJson.fromJson(identity, TestIdentityFields.class));
        }
        String receipt = rs.getString("identity_event");
        if (receipt == null) {
            return stored;
        }
        Map<String, Object> original = DistributionJson.fromJson(receipt, CoordinatorEvent.class).data();
        return withTestIdentity(stored, new TestIdentityFields(
                receiptText(original, "workUnitKey", stored.workUnitKey()),
                receiptText(original, "className", stored.className()),
                receiptText(original, "testName", stored.testName())));
    }

    private static TestExecutionRecord withTestIdentity(TestExecutionRecord stored, TestIdentityFields identity) {
        return new TestExecutionRecord(stored.id(), stored.sessionId(), stored.partitionId(), stored.workerId(),
                identity.workUnitKey(), identity.className(), identity.testName(),
                stored.status(), stored.durationMs(), stored.attempt(), stored.flaky(), stored.errorMessage(),
                stored.stackTrace(), stored.endpoints(), stored.recordedAt(), stored.uniqueId(), stored.rerun());
    }

    private static String receiptText(Map<String, Object> original, String field, String stored) {
        return original != null && original.get(field) instanceof String value ? value : stored;
    }

    private static TestExecutionRecord mapTestExecution(ResultSet rs) throws SQLException {
        String id = rs.getString("id");
        return new TestExecutionRecord(
                id,
                rs.getString("session_id"),
                rs.getString("partition_id"),
                rs.getString("worker_id"),
                rs.getString("work_unit_key"),
                rs.getString("class_name"),
                rs.getString("test_name"),
                TestOutcomeStatus.valueOf(rs.getString("status")),
                rs.getLong("duration_ms"),
                rs.getInt("attempt"),
                rs.getBoolean("flaky"),
                rs.getString("error_message"),
                rs.getString("stack_trace"),
                decodeEndpoints(id, rs.getString("endpoints_json")),
                rs.getLong("recorded_at"),
                rs.getString("unique_id"),
                rs.getInt("rerun")
        );
    }

    /** Older writers cut JSON at the column boundary, sometimes in the middle of an escaped endpoint name. */
    private static List<String> decodeEndpoints(String id, String json) {
        if (json == null || json.isBlank() || json.equals("[]")) return List.of();
        List<String> endpoints = new ArrayList<>();
        try (var parser = DistributionJson.mapper().createParser(json)) {
            if (parser.nextToken() == JsonToken.START_ARRAY) {
                var token = parser.nextToken();
                while (token == JsonToken.VALUE_STRING || token == JsonToken.VALUE_NULL) {
                    endpoints.add(token == JsonToken.VALUE_NULL ? null : parser.getString());
                    token = parser.nextToken();
                }
                if (token == JsonToken.END_ARRAY) return endpoints;
            }
        } catch (JacksonException e) {
            // Keep names already read, even when the next string or the closing bracket is incomplete.
        }
        LOG.warn("Recovered {} complete endpoints from malformed endpoint data for test execution {}", endpoints.size(), id);
        return endpoints;
    }

    @Override
    public Map<String, Long> findHistoricalDurationsMs(Collection<String> workUnitKeys, int recentLimit,
                                                       String historyScope) {
        if (workUnitKeys == null || workUnitKeys.isEmpty()) {
            return Map.of();
        }
        List<String> keys = new ArrayList<>(new LinkedHashSet<>(workUnitKeys));
        // HSQLDB cannot join a LATERAL subquery to UNNEST of an array parameter, and unscoped history has no
        // LATERAL form. Both keep reading one key at a time.
        if (historyScope == null || dialect != UpsertStatement.Dialect.POSTGRESQL) {
            return findHistoricalDurationsMsPerKey(keys, recentLimit, historyScope);
        }
        int runLimit = Math.max(1, recentLimit);
        Map<String, Long> durations = new LinkedHashMap<>();
        try (Connection conn = connection();
             PreparedStatement firstPages = conn.prepareStatement(batchedHistorySql());
             PreparedStatement nextPages = conn.prepareStatement(perKeyHistorySql(true))) {
            for (int from = 0; from < keys.size(); from += HISTORY_BATCH_KEYS) {
                List<String> chunk = keys.subList(from, Math.min(keys.size(), from + HISTORY_BATCH_KEYS));
                Map<String, List<HistoryRow>> rowsByKey = collectFirstHistoryPages(conn, firstPages, chunk, historyScope);
                for (String key : chunk) {
                    List<HistoryRow> rows = rowsByKey.get(key);
                    if (rows == null) {
                        // No candidate at all: the per-key path stops after its first, empty page too.
                        continue;
                    }
                    PriorityQueue<DurationObservation> recent = new PriorityQueue<>(HISTORY_ORDER.reversed());
                    HistoryPage page = applyHistoryPage(rows, key, recent, runLimit, HISTORY_PAGE_SIZE);
                    collectRemainingHistory(nextPages, key, historyScope, page, recent, runLimit);
                    averageDuration(recent).ifPresent(average -> durations.put(key, average));
                }
            }
            return durations;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to query historical durations", e);
        }
    }

    /**
     * The first page of up to {@value #HISTORY_PAGE_SIZE} candidates for every key of an array parameter, in
     * the per-key order within each key. The parameters are the key array and the history scope twice.
     */
    private static String batchedHistorySql() {
        return """
                SELECT k.key AS history_key, h.*
                FROM unnest(CAST(? AS varchar[])) AS k(key)
                CROSS JOIN LATERAL (
                    %s
                ) h
                ORDER BY k.key, h.upper_at DESC, h.candidate_kind, h.candidate_id,
                         h.last_recorded_at ASC NULLS FIRST, h.run_attempt, h.row_id
                """.formatted(historyDetailSql("""
                (
                    SELECT candidate_kind, candidate_id, upper_at
                    FROM (
                        %s
                    ) AS runs
                    ORDER BY upper_at DESC, candidate_kind, candidate_id
                    FETCH FIRST %d ROWS ONLY
                )""".formatted(historyCandidatesSql(true, "k.key"), HISTORY_PAGE_SIZE), "k.key"));
    }

    private static Map<String, List<HistoryRow>> collectFirstHistoryPages(Connection conn, PreparedStatement ps,
                                                                          List<String> keys, String historyScope)
            throws SQLException {
        Array keyArray = conn.createArrayOf("varchar", keys.toArray());
        try {
            ps.setArray(1, keyArray);
            ps.setString(2, historyScope);
            ps.setString(3, historyScope);
            Map<String, List<HistoryRow>> rowsByKey = new HashMap<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rowsByKey.computeIfAbsent(rs.getString("history_key"), ignored -> new ArrayList<>())
                            .add(readHistoryRow(rs));
                }
            }
            return rowsByKey;
        } finally {
            keyArray.free();
        }
    }

    /**
     * Reads the history of one work unit key after another, page by page. The portable path, and the reference that
     * every faster path must agree with.
     */
    Map<String, Long> findHistoricalDurationsMsPerKey(Collection<String> workUnitKeys, int recentLimit,
                                                      String historyScope) {
        if (workUnitKeys == null || workUnitKeys.isEmpty()) {
            return Map.of();
        }
        int runLimit = Math.max(1, recentLimit);
        Map<String, Long> durations = new LinkedHashMap<>();
        boolean lateral = historyScope != null && "org.postgresql.Driver".equals(resolveDriverClassName(jdbcUrl));
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(perKeyHistorySql(lateral))) {
            for (String key : workUnitKeys) {
                PriorityQueue<DurationObservation> recent = new PriorityQueue<>(HISTORY_ORDER.reversed());
                HistoryPage page = applyHistoryPage(collectHistoryPage(ps, key, historyScope, null, runLimit),
                        key, recent, runLimit, Math.min(runLimit, HISTORY_PAGE_SIZE));
                collectRemainingHistory(ps, key, historyScope, page, recent, runLimit);
                averageDuration(recent).ifPresent(average -> durations.put(key, average));
            }
            return durations;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to query historical durations", e);
        }
    }

    /**
     * Page by the last recorded row's timestamp, an upper bound on the selected observation's timestamp.
     * Group remote rows by attempt and keep local and sessionless rows separate.
     * In scoped PostgreSQL history, one index probe per session gives its upper bound.
     * Blank legacy session IDs still represent independent observations, one per result.
     * Only first runs count: a rerun repeats a few tests of the class, or adds to the time the class takes once.
     *
     * @param lateral whether to use the scoped PostgreSQL form
     * @param keyExpression the SQL expression for the work unit key, a parameter or a column
     */
    private static String historyCandidatesSql(boolean lateral, String keyExpression) {
        return lateral
                ? """
                        SELECT CASE WHEN TRIM(s.session_id) = '' THEN 0 ELSE 1 END AS candidate_kind,
                               CASE WHEN TRIM(s.session_id) = '' THEN e.id ELSE s.session_id END AS candidate_id,
                               e.upper_at
                        FROM dist_sessions s
                        CROSS JOIN LATERAL (
                            SELECT id, COALESCE(recorded_at, 0) AS upper_at
                            FROM dist_test_executions
                            WHERE work_unit_key = %1$s AND session_id = s.session_id
                              AND rerun = 0 AND (status IN ('PASSED', 'FAILED') OR (partition_id = 'local' AND status = 'SKIPPED'))
                            ORDER BY COALESCE(recorded_at, 0) DESC
                            LIMIT CASE WHEN TRIM(s.session_id) = '' THEN NULL ELSE 1 END
                        ) e
                        WHERE (CAST(? AS VARCHAR(1024)) IS NULL OR COALESCE(s.history_scope, CONCAT('name:', s.project_name)) = ?)
                        """.formatted(keyExpression) : """
                        SELECT CASE WHEN TRIM(COALESCE(session_id, '')) = '' THEN 0 ELSE 1 END AS candidate_kind,
                               CASE WHEN TRIM(COALESCE(session_id, '')) = '' THEN id ELSE session_id END AS candidate_id,
                               MAX(COALESCE(recorded_at, 0)) AS upper_at
                        FROM dist_test_executions
                        WHERE work_unit_key = %1$s
                          AND (CAST(? AS VARCHAR(1024)) IS NULL OR session_id IN (
                              SELECT session_id FROM dist_sessions
                              WHERE COALESCE(history_scope, CONCAT('name:', project_name)) = ?))
                          AND rerun = 0 AND (status IN ('PASSED', 'FAILED') OR (partition_id = 'local' AND status = 'SKIPPED'))
                        GROUP BY CASE WHEN TRIM(COALESCE(session_id, '')) = '' THEN 0 ELSE 1 END,
                                 CASE WHEN TRIM(COALESCE(session_id, '')) = '' THEN id ELSE session_id END
                        """.formatted(keyExpression);
    }

    /**
     * The rows of the candidates in {@code c}, grouped by attempt, with local and sessionless rows kept separate.
     * Each branch filters on the key: kind 0 joins on the result id, kind 1 on the session id.
     */
    private static String historyDetailSql(String candidates, String keyExpression) {
        return """
                SELECT c.candidate_id, c.candidate_kind, c.upper_at, COALESCE(e.attempt, 1) AS run_attempt,
                       CASE WHEN e.partition_id = 'local' OR c.candidate_kind = 0 THEN e.id END AS row_id,
                       MAX(CASE WHEN e.partition_id = 'local' THEN 1 ELSE 0 END) AS local_run,
                       MAX(CASE WHEN e.partition_id = 'local' THEN e.unique_id END) AS unique_id,
                       MAX(CASE WHEN e.partition_id = 'local' THEN e.class_name END) AS class_name,
                       MAX(CASE WHEN e.partition_id = 'local' THEN e.test_name END) AS test_name,
                       MAX(CASE WHEN e.status IN ('PASSED', 'FAILED') THEN 1 ELSE 0 END) AS timed_result,
                       SUM(CASE WHEN e.duration_ms > 0 THEN CAST(e.duration_ms AS DECIMAL(38, 0)) ELSE 0 END) AS total_ms,
                       MAX(e.recorded_at) AS last_recorded_at
                FROM %1$s c
                JOIN (
                    SELECT 0 AS candidate_kind, id AS candidate_id, id, session_id, partition_id, status, attempt,
                           unique_id, class_name, test_name, duration_ms, recorded_at
                    FROM dist_test_executions
                    WHERE work_unit_key = %2$s
                      AND rerun = 0 AND (status IN ('PASSED', 'FAILED') OR (partition_id = 'local' AND status = 'SKIPPED'))
                    UNION ALL
                    SELECT 1 AS candidate_kind, session_id AS candidate_id, id, session_id, partition_id, status, attempt,
                           unique_id, class_name, test_name, duration_ms, recorded_at
                    FROM dist_test_executions
                    WHERE work_unit_key = %2$s
                      AND rerun = 0 AND (status IN ('PASSED', 'FAILED') OR (partition_id = 'local' AND status = 'SKIPPED'))
                ) e ON e.candidate_kind = c.candidate_kind AND e.candidate_id = c.candidate_id
                GROUP BY c.candidate_id, c.candidate_kind, c.upper_at, COALESCE(e.attempt, 1),
                         CASE WHEN e.partition_id = 'local' OR c.candidate_kind = 0 THEN e.id END
                """.formatted(candidates, keyExpression);
    }

    /** One page of one key's history after a cursor; see {@link #collectHistoryPage} for its parameters. */
    private static String perKeyHistorySql(boolean lateral) {
        return """
                WITH candidates AS (
                    SELECT candidate_kind, candidate_id, upper_at
                    FROM (
                        %s
                    ) AS runs
                    WHERE ? = 0 OR upper_at < ?
                       OR (upper_at = ? AND (candidate_kind > ? OR (candidate_kind = ? AND candidate_id > ?)))
                    ORDER BY upper_at DESC, candidate_kind, candidate_id
                    FETCH FIRST ? ROWS ONLY
                )
                %s
                ORDER BY c.upper_at DESC, c.candidate_kind, c.candidate_id,
                         last_recorded_at ASC NULLS FIRST, run_attempt, row_id
                """.formatted(historyCandidatesSql(lateral, "?"), historyDetailSql("candidates", "?"));
    }

    /** Reads further pages of one key while an unread candidate could still change the selection. */
    private static void collectRemainingHistory(PreparedStatement ps, String key, String historyScope, HistoryPage page,
                                                PriorityQueue<DurationObservation> recent, int runLimit)
            throws SQLException {
        // On equal timestamps, an unread candidate could still win the session ID tie-break.
        while (page.candidateCount() == page.pageSize()
                && (recent.size() < runLimit || page.lastCandidate().upperAt() >= recent.element().recordedAt())) {
            page = applyHistoryPage(collectHistoryPage(ps, key, historyScope, page.lastCandidate(), runLimit),
                    key, recent, runLimit, Math.min(runLimit, HISTORY_PAGE_SIZE));
        }
    }

    private static Optional<Long> averageDuration(Collection<DurationObservation> recent) {
        if (recent.isEmpty()) {
            return Optional.empty();
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (DurationObservation observation : recent) {
            sum = sum.add(observation.duration().max(BigDecimal.ONE));
        }
        BigDecimal average = sum.divide(BigDecimal.valueOf(recent.size()), 0, RoundingMode.HALF_UP);
        return Optional.of(average.min(BigDecimal.valueOf(Long.MAX_VALUE)).longValueExact());
    }

    private static List<HistoryRow> collectHistoryPage(PreparedStatement ps, String key, String historyScope,
                                                       HistoryCursor after, int runLimit) throws SQLException {
        long upperAt = after == null ? 0 : after.upperAt();
        int candidateKind = after == null ? LEGACY_HISTORY_ROW : after.kind();
        ps.setString(1, key);
        ps.setString(2, historyScope);
        ps.setString(3, historyScope);
        ps.setInt(4, after == null ? 0 : 1);
        ps.setLong(5, upperAt);
        ps.setLong(6, upperAt);
        ps.setInt(7, candidateKind);
        ps.setInt(8, candidateKind);
        ps.setString(9, after == null ? "" : after.id());
        ps.setInt(10, Math.min(runLimit, HISTORY_PAGE_SIZE));
        // The detail query repeats the key filter in its id branch and its session branch.
        ps.setString(11, key);
        ps.setString(12, key);

        List<HistoryRow> rows = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rows.add(readHistoryRow(rs));
            }
        }
        return rows;
    }

    private static HistoryRow readHistoryRow(ResultSet rs) throws SQLException {
        return new HistoryRow(rs.getString("candidate_id"), rs.getInt("candidate_kind"), rs.getLong("upper_at"),
                rs.getInt("run_attempt"), rs.getInt("local_run") == 1, rs.getString("unique_id"),
                rs.getString("class_name"), rs.getString("test_name"), rs.getInt("timed_result") == 1,
                rs.getBigDecimal("total_ms"), rs.getLong("last_recorded_at"));
    }

    /**
     * Applies one page of one key's history, rows in query order, to the recent observations.
     *
     * @param pageSize the candidate limit the page was read with
     */
    private static HistoryPage applyHistoryPage(List<HistoryRow> rows, String key,
                                                PriorityQueue<DurationObservation> recent, int runLimit, int pageSize) {
        int count = 0;
        HistoryCursor cursor = null;
        SessionDurationHistory session = null;
        for (HistoryRow row : rows) {
            String id = row.candidateId();
            int kind = row.candidateKind();
            if (cursor == null || kind != cursor.kind() || !id.equals(cursor.id())) {
                retainSessionObservation(recent, runLimit, session);
                cursor = new HistoryCursor(id, kind, row.upperAt());
                count++;
                session = kind == LEGACY_HISTORY_ROW ? null : new SessionDurationHistory(id);
            }
            long recordedAt = row.lastRecordedAt();
            BigDecimal duration = row.totalMs();
            boolean timed = row.timed();
            if (session == null) {
                if (timed) {
                    retainObservation(recent, runLimit, new DurationObservation(id, duration, recordedAt, kind));
                }
            } else {
                int attempt = row.runAttempt();
                if (row.localRun()) {
                    session.addLocal(key, row.className(), row.testName(), row.uniqueId(),
                            new LocalTestDuration(attempt, timed, duration, recordedAt));
                } else {
                    session.addRemote(attempt, duration, recordedAt);
                }
            }
        }
        retainSessionObservation(recent, runLimit, session);
        return new HistoryPage(cursor, count, pageSize);
    }

    private static void retainSessionObservation(PriorityQueue<DurationObservation> recent, int runLimit,
                                                  SessionDurationHistory session) {
        if (session != null) {
            session.latest().ifPresent(observation -> retainObservation(recent, runLimit, observation));
        }
    }

    private static void retainObservation(PriorityQueue<DurationObservation> recent, int runLimit,
                                          DurationObservation observation) {
        if (recent.size() < runLimit) {
            recent.add(observation);
        } else if (HISTORY_ORDER.compare(observation, recent.element()) < 0) {
            recent.remove();
            recent.add(observation);
        }
    }

    private record HistoryCursor(String id, int kind, long upperAt) {
    }

    /** @param pageSize the candidate limit the page was read with; a full page may have a successor */
    private record HistoryPage(HistoryCursor lastCandidate, int candidateCount, int pageSize) {
    }

    private record HistoryRow(String candidateId, int candidateKind, long upperAt, int runAttempt, boolean localRun,
                              String uniqueId, String className, String testName, boolean timed, BigDecimal totalMs,
                              long lastRecordedAt) {
    }

    private record DurationObservation(String id, BigDecimal duration, long recordedAt, int candidateKind) {
    }

    private record LocalTestDuration(int attempt, boolean timed, BigDecimal duration, long recordedAt) {
    }

    private static final class SessionDurationHistory {

        private final String sessionId;
        private final TestExecutionIdentity testIdentities = new TestExecutionIdentity();
        private final Map<String, LocalTestDuration> localTests = new LinkedHashMap<>();
        private DurationObservation remote;
        private int remoteAttempt;

        private SessionDurationHistory(String sessionId) {
            this.sessionId = sessionId;
        }

        private void addRemote(int attempt, BigDecimal duration, long recordedAt) {
            if (remote == null || attempt > remoteAttempt) {
                remote = new DurationObservation(sessionId, duration, recordedAt, SESSION_HISTORY);
                remoteAttempt = attempt;
            }
        }

        private void addLocal(String workUnitKey, String className, String testName, String uniqueId,
                              LocalTestDuration observed) {
            String identity = testIdentities.resolve(workUnitKey, className, testName, uniqueId, localTests::containsKey);
            // Rows arrive in recording order. An old attempt can still arrive after a retry.
            LocalTestDuration previous = localTests.get(identity);
            if (previous == null || observed.attempt() >= previous.attempt()) {
                localTests.put(identity, observed);
            }
        }

        private Optional<DurationObservation> latest() {
            BigDecimal localDuration = null;
            long lastLocalResult = Long.MIN_VALUE;
            for (LocalTestDuration test : localTests.values()) {
                lastLocalResult = Math.max(lastLocalResult, test.recordedAt());
                if (test.timed()) {
                    localDuration = localDuration == null ? test.duration() : localDuration.add(test.duration());
                }
            }
            // The local fallback can start in the same millisecond as the last remote observation.
            if (localDuration != null && (remote == null || lastLocalResult >= remote.recordedAt())) {
                return Optional.of(new DurationObservation(sessionId, localDuration, lastLocalResult, SESSION_HISTORY));
            }
            return Optional.ofNullable(remote);
        }
    }

    @Override
    public List<TestHistorySummary> listTestHistory(int limit) {
        // The slowest groups are cut off inside the CTE, so the latest status is only read for those. The group
        // columns make the cut deterministic when averages tie. Rows of one group sharing the newest recorded_at
        // arrive ordered by rerun, then attempt, then id, and the last one wins.
        String sql = """
                WITH scoped_tests AS (
                    SELECT e.*, s.project_name,
                           COALESCE(s.history_scope, CONCAT('name:', COALESCE(s.project_name, ''))) AS project_scope
                    FROM dist_test_executions e LEFT JOIN dist_sessions s ON e.session_id = s.session_id
                ), top_tests AS (
                    SELECT project_scope, MAX(project_name) AS project_name, work_unit_key, class_name, test_name,
                           AVG(duration_ms) AS avg_ms, MAX(duration_ms) AS max_ms, COUNT(*) AS total_runs,
                           SUM(CASE WHEN status='PASSED' THEN 1 ELSE 0 END) AS passed_runs,
                           SUM(CASE WHEN status='FAILED' THEN 1 ELSE 0 END) AS failed_runs,
                           SUM(CASE WHEN flaky=TRUE THEN 1 ELSE 0 END) AS flaky_runs,
                           MAX(recorded_at) AS last_at
                    FROM scoped_tests GROUP BY project_scope, work_unit_key, class_name, test_name
                    ORDER BY avg_ms DESC, project_scope, work_unit_key, class_name, test_name
                    FETCH FIRST ? ROWS ONLY
                )
                SELECT t.project_scope, t.project_name, t.work_unit_key, t.class_name, t.test_name,
                       t.avg_ms, t.max_ms, t.total_runs, t.passed_runs, t.failed_runs, t.flaky_runs, e.status
                FROM top_tests t LEFT JOIN scoped_tests e ON e.project_scope = t.project_scope
                    AND COALESCE(e.work_unit_key, '') = COALESCE(t.work_unit_key, '')
                    AND COALESCE(e.class_name, '') = COALESCE(t.class_name, '')
                    AND COALESCE(e.test_name, '') = COALESCE(t.test_name, '') AND e.recorded_at = t.last_at
                ORDER BY t.avg_ms DESC, t.project_scope, t.work_unit_key, t.class_name, t.test_name,
                         e.rerun, e.attempt, e.id
                """;
        Map<String, TestHistorySummary> history = new java.util.LinkedHashMap<>();
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, Math.max(1, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String key = rs.getString("work_unit_key");
                    String className = rs.getString("class_name");
                    String testName = rs.getString("test_name");
                    String scope = rs.getString("project_scope");
                    String rawStatus = rs.getString("status");
                    String groupKey = historyKey(scope, key, className, testName);
                    TestHistorySummary previous = history.get(groupKey);
                    TestOutcomeStatus status = rawStatus != null && !rawStatus.isBlank()
                            ? TestOutcomeStatus.valueOf(rawStatus)
                            : previous != null ? previous.lastStatus() : TestOutcomeStatus.PASSED;
                    history.put(groupKey, new TestHistorySummary(
                            key,
                            className,
                            testName,
                            rs.getLong("avg_ms"),
                            rs.getLong("max_ms"),
                            rs.getInt("total_runs"),
                            rs.getInt("passed_runs"),
                            rs.getInt("failed_runs"),
                            rs.getInt("flaky_runs"),
                            status,
                            scope,
                            rs.getString("project_name")
                    ));
                }
            }
            return new ArrayList<>(history.values());
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to query test history", e);
        }
    }

    @Override
    public List<TestHistoryRun> listTestHistoryRuns(String projectScope, String workUnitKey, String className,
                                                   String testName, int limit) {
        String sql = """
                SELECT e.session_id, s.git_branch, s.git_commit, p.module_name, e.worker_id,
                       e.status, e.duration_ms, e.attempt, e.flaky, e.recorded_at, e.rerun
                FROM dist_test_executions e
                LEFT JOIN dist_sessions s ON e.session_id = s.session_id
                LEFT JOIN dist_partitions p ON e.partition_id = p.partition_id
                    AND e.session_id = p.session_id AND e.attempt = p.attempt
                WHERE COALESCE(e.work_unit_key, '') = ? AND COALESCE(e.class_name, '') = ?
                      AND COALESCE(e.test_name, '') = ?
                      AND COALESCE(s.history_scope, CONCAT('name:', COALESCE(s.project_name, ''))) = ?
                ORDER BY e.recorded_at DESC NULLS LAST, e.rerun DESC, e.attempt DESC, e.id
                """;
        List<TestHistoryRun> runs = new ArrayList<>();
        try (Connection conn = connection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, Objects.requireNonNullElse(workUnitKey, ""));
            ps.setString(2, Objects.requireNonNullElse(className, ""));
            ps.setString(3, Objects.requireNonNullElse(testName, ""));
            ps.setString(4, projectScope);
            ps.setMaxRows(Math.max(1, Math.min(limit, 100)));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    runs.add(new TestHistoryRun(rs.getString("session_id"), rs.getString("git_branch"),
                            rs.getString("git_commit"), rs.getString("module_name"), rs.getString("worker_id"),
                            TestOutcomeStatus.valueOf(rs.getString("status")), rs.getLong("duration_ms"),
                            rs.getInt("attempt"), rs.getBoolean("flaky"), rs.getLong("recorded_at"), rs.getInt("rerun")));
                }
            }
            return runs;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to query test run history", e);
        }
    }

    @Override
    public synchronized void close() {
        if (jdbcUrl != null && jdbcUrl.toLowerCase(Locale.ROOT).startsWith("jdbc:hsqldb:file:")) {
            try (Connection conn = dataSource.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("SHUTDOWN");
            } catch (SQLException e) {
                LOG.debug("HSQLDB shutdown notice: {}", e.getMessage());
            }
        }
        try {
            dataSource.close();
        } catch (SQLException e) {
            LOG.debug("Error closing datasource: {}", e.getMessage());
        }
    }

    private static String historyKey(String scope, String workUnitKey, String className, String testName) {
        return scope + '\u0000' + (workUnitKey != null ? workUnitKey : "") + '\u0000' + (className != null ? className : "") + '\u0000'
                + (testName != null ? testName : "");
    }

    /**
     * Modules that submitted partitions to each session, in the order they first started (Maven reactor order;
     * modules none of whose partitions started yet come last). One query per chunk of sessions.
     */
    private static Map<String, List<String>> findModules(Connection conn, List<String> sessionIds) throws SQLException {
        Map<String, List<String>> modules = new java.util.HashMap<>();
        int chunk = 200;
        for (int from = 0; from < sessionIds.size(); from += chunk) {
            List<String> ids = sessionIds.subList(from, Math.min(sessionIds.size(), from + chunk));
            String sql = "SELECT session_id, module_name, MIN(CASE WHEN started_at > 0 THEN started_at END) AS first_start "
                    + "FROM dist_partitions WHERE module_name IS NOT NULL AND session_id IN ("
                    + String.join(",", java.util.Collections.nCopies(ids.size(), "?")) + ") "
                    + "GROUP BY session_id, module_name";
            Map<String, List<Object[]>> rows = new java.util.HashMap<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (int i = 0; i < ids.size(); i++) {
                    ps.setString(i + 1, ids.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long firstStart = rs.getLong("first_start");
                        rows.computeIfAbsent(rs.getString("session_id"), k -> new ArrayList<>()).add(new Object[] {
                                rs.getString("module_name"), rs.wasNull() ? Long.MAX_VALUE : firstStart});
                    }
                }
            }
            rows.forEach((session, list) -> modules.put(session, list.stream()
                    .sorted(java.util.Comparator.<Object[]>comparingLong(r -> (Long) r[1]).thenComparing(r -> (String) r[0]))
                    .map(r -> (String) r[0])
                    .toList()));
        }
        return modules;
    }

    private static BuildSessionRecord mapSession(ResultSet rs, BuildSessionRecord.ExecutionCounts counts) throws SQLException {
        return new BuildSessionRecord(
                rs.getString("session_id"),
                rs.getString("project_name"),
                rs.getString("git_branch"),
                rs.getString("git_commit"),
                SessionStatus.valueOf(rs.getString("status")),
                rs.getLong("started_at"),
                rs.getLong("finished_at"),
                rs.getInt("total_tests"),
                rs.getInt("passed_tests"),
                rs.getInt("failed_tests"),
                rs.getInt("skipped_tests"),
                rs.getInt("total_blobs"),
                rs.getInt("cached_blobs"),
                rs.getLong("serial_duration_ms"),
                rs.getLong("wall_duration_ms"),
                rs.getString("failure_reason"), List.of(), rs.getString("run_group"), counts, rs.getString("submission_origin")
        );
    }

    private static String truncate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) {
            return s;
        }
        return s.substring(0, maxLen);
    }
}
