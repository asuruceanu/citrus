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
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.citrusframework.testsupport.PostgresTestDatabase;
import org.citrusframework.distribution.model.AgentPoolRecord;
import org.citrusframework.distribution.model.BuildSessionRecord;
import org.citrusframework.distribution.model.CoordinatorEvent;
import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.OutputChunk;
import org.citrusframework.distribution.model.PartitionRecord;
import org.citrusframework.distribution.model.PartitionState;
import org.citrusframework.distribution.model.SessionStatus;
import org.citrusframework.distribution.model.SessionSummary;
import org.citrusframework.distribution.model.SubmitWorkRequest;
import org.citrusframework.distribution.model.SubmitWorkResponse;
import org.citrusframework.distribution.model.TestExecutionRecord;
import org.citrusframework.distribution.model.TestHistorySummary;
import org.citrusframework.distribution.model.TestLogRecord;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.TestOutputState;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerRecord;
import org.citrusframework.distribution.model.WorkerState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Runs the PostgreSQL-specific SQL of {@link JdbcDistributionStore} against a real PostgreSQL server: the partial
 * history index, the LATERAL scoped history query and its batched first page, multi-row batch inserts with generated keys, the lending
 * preference table, the adaptive LPT wall-time query and the distinct session-list counts.
 * Each test gets its own database. Skipped when no Docker environment is available.
 */
class JdbcDistributionStorePostgresIT {

    private static final String SCOPE = "key:project";

    @BeforeAll
    static void startPostgres() {
        Assumptions.assumeTrue(PostgresTestDatabase.start(),
                "Skipping test execution as no proper Docker environment is available on host system!");
    }

    private static JdbcDistributionStore open(String url) {
        var store = new JdbcDistributionStore(url, PostgresTestDatabase.username(), PostgresTestDatabase.password());
        store.initialize();
        return store;
    }

    @Test
    void requeueWaitsForConcurrentFinishAndCannotWriteAfterItCommits() throws Exception {
        String url = PostgresTestDatabase.newDatabaseUrl();
        try (var store = open(url);
             var finishing = DriverManager.getConnection(url, PostgresTestDatabase.username(), PostgresTestDatabase.password())) {
            store.saveSession(new BuildSessionRecord("finishing", "shared", "main", "abc", SessionStatus.RUNNING,
                    1, 0, 0, 0, 0, 0, 0, 0, 0, 0));
            var next = new PartitionRecord("p", "finishing", null, PartitionState.PENDING, 2, 0, 0, 0, Map.of(), List.of());
            finishing.setAutoCommit(false);
            try (var update = finishing.createStatement()) {
                update.executeUpdate("UPDATE dist_sessions SET status='FAILED' WHERE session_id='finishing'");
            }
            var starting = new CountDownLatch(1);
            var requeue = CompletableFuture.supplyAsync(() -> {
                starting.countDown();
                return store.appendEvent(new CoordinatorEvent(0, "partition.requeued", "finishing", "p", "worker", 2, Map.of()),
                        null, null, List.of(next));
            });
            assertThat(starting.await(5, TimeUnit.SECONDS)).isTrue();
            try {
                assertThatThrownBy(() -> requeue.get(250, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            } finally {
                finishing.commit();
            }
            assertThat(requeue.get(5, TimeUnit.SECONDS)).isZero();
            assertThat(store.listPartitions("finishing")).isEmpty();
            List<CoordinatorEvent> events = new ArrayList<>();
            store.replayEvents("finishing", 0, 0, events::add);
            assertThat(events).isEmpty();
        }
    }

    @Test
    void upgradesVersionSevenRecordsOnPostgres() throws Exception {
        JdbcDistributionStoreTest.verifyOldRows(PostgresTestDatabase.newDatabaseUrl(),
                PostgresTestDatabase.username(), PostgresTestDatabase.password());
    }

    @Test
    void limitsReservationsAndRecordsAdmissionsAtomicallyOnPostgres() throws Exception {
        try (var store = open(PostgresTestDatabase.newDatabaseUrl())) {
            JdbcDistributionStoreTest.verifyWorkerReservations(store);
        }
    }

    @Test
    void copiesOnDemandRevisionCapabilitiesToPoolsOnPostgres() throws Exception {
        JdbcDistributionStoreTest.verifyRevisionCapabilitiesCopied(PostgresTestDatabase.newDatabaseUrl(),
                PostgresTestDatabase.username(), PostgresTestDatabase.password());
    }

    @Test
    void persistsWorkerLimitsOfAPoolOnPostgres() {
        try (var store = open(PostgresTestDatabase.newDatabaseUrl())) {
            JdbcDistributionStoreTest.verifyWorkerLimits(store);
        }
    }

    @Test
    void reorderWaitsForTheSharedSetupLock() throws Exception {
        String url = PostgresTestDatabase.newDatabaseUrl();
        try (var store = open(url)) {
            store.insertAgentPool(new AgentPoolRecord("a", "A", Map.of(), 0, 1, 1), null);
            store.insertAgentPool(new AgentPoolRecord("b", "B", Map.of(), 1, 1, 1), null);
            CompletableFuture<Void> reorder;
            try (Connection holder = connect(url); Connection observer = connect(url);
                 Statement lock = holder.createStatement()) {
                holder.setAutoCommit(false);
                lock.executeQuery("SELECT completed FROM dist_auth_setup WHERE singleton_id=1 FOR UPDATE").close();

                reorder = CompletableFuture.runAsync(() -> store.updateAgentPoolPriorities(List.of("b", "a"), 40));

                awaitBlocked(observer, 1);
                assertThat(reorder).isNotDone();
                holder.commit();
            }
            reorder.get(10, TimeUnit.SECONDS);
            assertThat(store.listAgentPools()).extracting(AgentPoolRecord::poolId).containsExactly("b", "a");
        }
    }

    @Test
    void reorderAndProvisionerIssueForTheSamePoolsBothSucceed() throws Exception {
        String url = PostgresTestDatabase.newDatabaseUrl();
        // The reorder and the issue block each other's store calls, so each gets its own store, as two requests would.
        try (var reordering = open(url); var issuing = open(url)) {
            var admin = issuing.accounts().createFirstAdmin("admin@example.org", "test-password", "", "").orElseThrow();
            reordering.insertAgentPool(new AgentPoolRecord("a", "A", Map.of(), 1, 1, 1), null);
            reordering.insertAgentPool(new AgentPoolRecord("b", "B", Map.of(), 0, 1, 1), null);
            var provisioners = new JdbcProvisionerStore(issuing, new JdbcCredentialStore(issuing, () -> 1000), () -> 1000);
            var pools = new LinkedHashSet<>(List.of("b", "a"));
            CompletableFuture<JdbcAccountStore.Registration> issue;
            CompletableFuture<Void> reorder;
            try (Connection holder = connect(url); Connection observer = connect(url);
                 Statement statement = holder.createStatement()) {
                // Stops the issue after it has inserted the grant for "b" and before it inserts the one for "a".
                statement.execute("""
                        CREATE FUNCTION pause_before_a() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN
                            IF NEW.pool_id = 'a' THEN PERFORM pg_advisory_xact_lock(42); END IF;
                            RETURN NEW;
                        END $$
                        """);
                statement.execute("CREATE TRIGGER pause_before_a BEFORE INSERT ON dist_provisioner_pools "
                        + "FOR EACH ROW EXECUTE FUNCTION pause_before_a()");
                holder.setAutoCommit(false);
                statement.executeQuery("SELECT pg_advisory_xact_lock(42)").close();
                issue = CompletableFuture.supplyAsync(() -> provisioners.issue(admin.accountId(), "Provisioner", pools, Set.of()));
                awaitBlocked(observer, 1);

                reorder = CompletableFuture.runAsync(() -> reordering.updateAgentPoolPriorities(List.of("a", "b"), 40));

                awaitBlocked(observer, 2);
                holder.commit();
            }
            String client = issue.get(10, TimeUnit.SECONDS).clientId();
            reorder.get(10, TimeUnit.SECONDS);
            assertThat(provisioners.pools(client)).containsExactlyInAnyOrder("a", "b");
            assertThat(reordering.listAgentPools()).extracting(AgentPoolRecord::poolId).containsExactly("a", "b");
        }
    }

    private static Connection connect(String url) throws SQLException {
        return DriverManager.getConnection(url, PostgresTestDatabase.username(), PostgresTestDatabase.password());
    }

    /** Waits until this many connections to the database are waiting for a lock. */
    private static void awaitBlocked(Connection observer, int count) throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try (Statement statement = observer.createStatement()) {
            while (System.nanoTime() < deadline) {
                try (ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM pg_stat_activity "
                        + "WHERE datname=current_database() AND wait_event_type='Lock'")) {
                    rows.next();
                    if (rows.getInt(1) >= count) {
                        return;
                    }
                }
                Thread.sleep(10);
            }
        }
        throw new AssertionError(count + " connections did not start to wait for a lock");
    }

    @Test
    void recordsObservedCapabilitiesOnPostgres() throws Exception {
        try (var store = open(PostgresTestDatabase.newDatabaseUrl())) {
            JdbcDistributionStoreTest.verifyObservedCapabilities(store);
        }
    }

    @Test
    void savesFailureOutputAsByteaAndDeletesItWithTheSession() {
        String url = PostgresTestDatabase.newDatabaseUrl();
        try (var store = open(url)) {
            store.saveSession(new BuildSessionRecord("s", "shared", "main", "abc", SessionStatus.RUNNING,
                    1, 0, 0, 0, 0, 0, 0, 0, 0, 0), 0, SCOPE);
            var output = new FailureOutput(TestOutputState.CAPTURED,
                    List.of(OutputChunk.out("out ".repeat(4000)), OutputChunk.gap(7), OutputChunk.err("err")), 16_010, 16_003, true);
            var event = new CoordinatorEvent(0, "test.event", "s", "p", "w", 1, Map.of());
            var result = new TestExecutionRecord("exec-1", "s", "p", "w", "key", "pkg.FailingIT", "fails",
                    TestOutcomeStatus.FAILED, 1, 1, false, "boom", null, List.of(), 1, "u");
            store.appendTestEvents("delivery-1", List.of(new DistributionStore.TestEventWrite(event, result, output)));
            assertThatThrownBy(() -> store.appendTestEvents("delivery-1",
                    List.of(new DistributionStore.TestEventWrite(event, result, output))))
                    .isInstanceOf(DuplicateDeliveryException.class);
            var local = new TestExecutionRecord("exec-2", "s", "local", "host", "key2", "pkg.LocalIT", "fails",
                    TestOutcomeStatus.FAILED, 1, 1, false, "boom", null, List.of(), 2, "u2");
            // A repeated write of the same execution upserts instead of failing.
            store.appendEvent(event, null, local, List.of(), FailureOutput.of(TestOutputState.EMPTY));
            store.appendEvent(event, null, local, List.of(), FailureOutput.of(TestOutputState.BUDGET_EXCEEDED));

            assertThat(store.listTestLogs("s"))
                    .extracting(TestLogRecord::executionId, TestLogRecord::state, TestLogRecord::chunks)
                    .containsExactly(tuple("exec-1", TestOutputState.CAPTURED, null),
                            tuple("exec-2", TestOutputState.BUDGET_EXCEEDED, null));
            assertThat(store.findTestLog("s", "exec-1")).hasValueSatisfying(log -> {
                assertThat(log.chunks()).containsExactlyElementsOf(output.chunks());
                assertThat(log.reportFile()).isEqualTo("TEST-pkg.FailingIT.xml");
                assertThat(log.truncated()).isTrue();
            });
            assertThat(store.findTestLog("s", "exec-2")).hasValueSatisfying(log -> assertThat(log.chunks()).isEmpty());

            store.updateSessionStatus("s", SessionStatus.FAILED, 2, new SessionSummary(0, 0, 0, 0, 0, 0, 0L, 0L), "done");
            store.deleteFinishedSessions(List.of("s"));
            assertThat(store.listTestLogs("s")).isEmpty();
        }
    }

    @Test
    void initializesTheSchemaTwiceAndCreatesThePartialHistoryIndex() throws SQLException {
        String url = PostgresTestDatabase.newDatabaseUrl();
        try (var store = open(url)) {
            store.initialize();
        }
        try (Connection conn = DriverManager.getConnection(url, PostgresTestDatabase.username(), PostgresTestDatabase.password());
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT indexdef FROM pg_indexes WHERE indexname = 'idx_dist_history_recent'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).contains("work_unit_key", "session_id", "COALESCE(recorded_at", "WHERE");
        }
        try (Connection conn = DriverManager.getConnection(url, PostgresTestDatabase.username(), PostgresTestDatabase.password());
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("""
                     SELECT data_type FROM information_schema.columns
                     WHERE table_name = 'dist_lending_preferences' AND column_name IN ('initial_partition_ids_json', 'busy_worker_ids_json')
                     """)) {
            List<String> types = new ArrayList<>();
            while (rs.next()) {
                types.add(rs.getString(1));
            }
            assertThat(types).containsExactly("text", "text");
        }
    }

    @Test
    void keepsScopedTimingHistorySeparateWithTheLateralQuery() {
        String key = "pkg.SharedTest";
        try (var store = open(PostgresTestDatabase.newDatabaseUrl())) {
            store.saveSession(new BuildSessionRecord("first", "shared", "main", "abc123", SessionStatus.PASSED,
                    1, 2, 1, 1, 0, 0, 0, 0, 8, 8), 0, "key:example.first:shared");
            store.saveSession(new BuildSessionRecord("second", "shared", "main", "def456", SessionStatus.PASSED,
                    1, 2, 1, 1, 0, 0, 0, 0, 4000, 4000), 0, "key:example.second:shared");
            saveDuration(store, key, "first", 1, TestOutcomeStatus.PASSED, 8, 1);
            saveDuration(store, key, "second", 1, TestOutcomeStatus.PASSED, 4000, 2);

            assertThat(store.findHistoricalDurationsMs(List.of(key), 10, "key:example.first:shared"))
                    .containsEntry(key, 8L);
            assertThat(store.findHistoricalDurationsMs(List.of(key), 10, "key:example.second:shared"))
                    .containsEntry(key, 4000L);
            assertThat(store.findHistoricalDurationsMs(List.of(key), 10, "name:shared")).isEmpty();
            assertThat(store.listTestHistoryRuns("key:example.first:shared", key, key, "test", 30))
                    .singleElement().satisfies(run -> assertThat(run.durationMs()).isEqualTo(8));
            assertThat(store.listTestHistory(10)).extracting(h -> h.projectScope(), h -> h.avgDurationMs(), h -> h.totalRuns())
                    .containsExactly(tuple("key:example.second:shared", 4000L, 1),
                            tuple("key:example.first:shared", 8L, 1));
        }
    }

    @Test
    void sumsTheLatestScopedAttemptPerSessionWithTheLateralQuery() {
        String key = "pkg.MultiMethodTest";
        try (var store = open(PostgresTestDatabase.newDatabaseUrl())) {
            for (String session : List.of("sess-1", "sess-2")) {
                store.saveSession(new BuildSessionRecord(session, "demo", "main", "abc", SessionStatus.PASSED,
                        1, 2, 0, 0, 0, 0, 0, 0, 0, 0), 0, SCOPE);
            }
            saveDuration(store, key, "sess-1", 1, TestOutcomeStatus.FAILED, 100L, 1L);
            saveDuration(store, key, "sess-1", 2, TestOutcomeStatus.PASSED, 400L, 2L);
            saveDuration(store, key, "sess-1", 2, TestOutcomeStatus.PASSED, 600L, 3L);
            saveDuration(store, key, "sess-2", 1, TestOutcomeStatus.PASSED, 700L, 4L);
            saveDuration(store, key, "sess-2", 1, TestOutcomeStatus.PASSED, 800L, 5L);
            saveDuration(store, key, "sess-2", 1, TestOutcomeStatus.SKIPPED, 0L, 6L);

            assertThat(store.findHistoricalDurationsMs(List.of(key), 10, SCOPE)).containsEntry(key, 1_250L);
            assertThat(store.findHistoricalDurationsMs(List.of(key), 1, SCOPE)).containsEntry(key, 1_500L);
            assertThat(store.findHistoricalDurationsMs(List.of(key), 10, "key:other")).isEmpty();

            saveDuration(store, key, "sess-2", 2, TestOutcomeStatus.PASSED, 3_000L, 5L);
            assertThat(store.findHistoricalDurationsMs(List.of(key), 2, SCOPE)).containsEntry(key, 2_000L);
            // The unscoped query takes the other branch and must agree.
            assertThat(store.findHistoricalDurationsMs(List.of(key), 2)).containsEntry(key, 2_000L);
        }
    }

    @Test
    void batchedHistoryMatchesPerKeyLookup() throws SQLException {
        String url = PostgresTestDatabase.newDatabaseUrl();
        try (var store = open(url)) {
            var random = new Random(42);
            List<String> sessions = new ArrayList<>();
            List<Object[]> sessionRows = new ArrayList<>();
            for (int s = 0; s < 60; s++) {
                String session = "hist-" + s;
                sessions.add(session);
                // Every tenth session belongs to another scope and must not count.
                sessionRows.add(new Object[] {session, s % 10 == 9 ? "key:other" : SCOPE});
            }
            // Blank legacy session ids: every row is its own candidate.
            for (String blank : List.of("", " ")) {
                sessions.add(blank);
                sessionRows.add(new Object[] {blank, SCOPE});
            }
            List<Object[]> rows = new ArrayList<>();
            List<String> allKeys = new ArrayList<>();
            int keysBeyondOnePage = 0;
            for (int k = 0; k < 1_200; k++) {
                String key = "pkg.HistoryTest" + k;
                allKeys.add(key);
                List<String> chosen = new ArrayList<>(sessions);
                java.util.Collections.shuffle(chosen, random);
                int candidates = 0;
                for (String session : chosen.subList(0, random.nextInt(41))) {
                    boolean blank = session.isBlank();
                    int rowsInSession = blank ? 1 + random.nextInt(4) : 1 + random.nextInt(3);
                    if (!session.startsWith("hist-") || Integer.parseInt(session.substring(5)) % 10 != 9) {
                        candidates += blank ? rowsInSession : 1;
                    }
                    for (int r = 0; r < rowsInSession; r++) {
                        int attempt = 1 + random.nextInt(3);
                        boolean local = random.nextInt(4) == 0;
                        int roll = random.nextInt(10);
                        String status = roll < 6 ? "PASSED" : roll < 8 ? "FAILED" : "SKIPPED";
                        String test = "t" + random.nextInt(3);
                        // Narrow timestamp ranges produce recorded-at ties across sessions and rows. Every fifth
                        // key ties so often that a full first page usually ends on the selection's last timestamp.
                        Long recordedAt = random.nextInt(50) == 0 ? null : (long) random.nextInt(k % 5 == 0 ? 3 : 120);
                        rows.add(new Object[] {UUID.randomUUID().toString(), session, local ? "local" : "part", key,
                                key, test, status, (long) random.nextInt(2_000) - 50, attempt, recordedAt,
                                local ? key + "#" + test : null});
                    }
                }
                if (candidates > 32) {
                    keysBeyondOnePage++;
                }
            }
            // Tie keys: 45 candidates share one upper bound. The first 32 in candidate order select an earlier
            // retry, so the later candidates win, and only a page after the batched first page can find them.
            for (int t = 0; t < 45; t++) {
                sessionRows.add(new Object[] {"tie-%02d".formatted(t), SCOPE});
            }
            for (int k = 0; k < 3; k++) {
                String key = "pkg.TieTest" + k;
                allKeys.add(key);
                for (int t = 0; t < 45; t++) {
                    String session = "tie-%02d".formatted(t);
                    rows.add(new Object[] {UUID.randomUUID().toString(), session, "part", key, key, "t", "PASSED",
                            9_000L, 1, 5L, null});
                    if (t < 32) {
                        rows.add(new Object[] {UUID.randomUUID().toString(), session, "part", key, key, "t", "PASSED",
                                1_000L + t, 2, 4L, null});
                    } else {
                        rows.set(rows.size() - 1, new Object[] {UUID.randomUUID().toString(), session, "part", key,
                                key, "t", "PASSED", 1_000L + t, 1, 5L, null});
                    }
                }
            }
            insertHistory(url, sessionRows, rows);
            // An upper bound: rows that are SKIPPED outside local runs are no candidates.
            System.out.printf("History differential seed: %d keys, %d rows, up to %d keys beyond one page%n",
                    allKeys.size(), rows.size(), keysBeyondOnePage);
            assertThat(keysBeyondOnePage).as("keys that need a continuation page").isPositive();

            var keys = new ArrayList<>(allKeys);
            keys.add(allKeys.get(0));
            keys.add("never-ran");
            for (int limit : new int[] {1, 10, 40}) {
                assertThat(store.findHistoricalDurationsMs(keys, limit, SCOPE))
                        .as("recent limit %d", limit)
                        .isEqualTo(store.findHistoricalDurationsMsPerKey(keys, limit, SCOPE))
                        .doesNotContainKey("never-ran");
            }
            // tie-32 .. tie-41: 1_032 .. 1_041 ms.
            assertThat(store.findHistoricalDurationsMs(keys, 10, SCOPE)).containsEntry("pkg.TieTest0", 1_037L);
            assertThat(store.findHistoricalDurationsMs(keys, 10, "key:other"))
                    .isEqualTo(store.findHistoricalDurationsMsPerKey(keys, 10, "key:other"));
        }
    }

    @Test
    void shouldLookUpHistoryForManyKeysQuickly() throws SQLException {
        String url = PostgresTestDatabase.newDatabaseUrl();
        List<String> keys = new ArrayList<>();
        for (int k = 0; k < 2_000; k++) {
            keys.add("pkg.ManyKeysTest" + k);
        }
        try (var store = open(url)) {
            List<Object[]> sessionRows = new ArrayList<>();
            List<Object[]> rows = new ArrayList<>();
            for (int s = 0; s < 20; s++) {
                sessionRows.add(new Object[] {"many-" + s, SCOPE});
                for (String key : keys) {
                    rows.add(new Object[] {UUID.randomUUID().toString(), "many-" + s, "part", key, key, "test",
                            "PASSED", 100L + s, 1, 1_000L + s, null});
                }
            }
            insertHistory(url, sessionRows, rows);

            long started = System.nanoTime();
            Map<String, Long> durations = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                    java.time.Duration.ofSeconds(5), () -> store.findHistoricalDurationsMs(keys, 10, SCOPE));
            long batchedMs = (System.nanoTime() - started) / 1_000_000;
            started = System.nanoTime();
            Map<String, Long> perKey = store.findHistoricalDurationsMsPerKey(keys, 10, SCOPE);
            long perKeyMs = (System.nanoTime() - started) / 1_000_000;
            System.out.printf("PostgreSQL history lookup for %d keys: batched %d ms, per key %d ms%n",
                    keys.size(), batchedMs, perKeyMs);

            assertThat(durations).hasSize(2_000).isEqualTo(perKey);
        }
    }

    /**
     * Inserts sessions ({@code session_id, history_scope}) and results ({@code id, session_id, partition_id,
     * work_unit_key, class_name, test_name, status, duration_ms, attempt, recorded_at, unique_id}) in JDBC batches.
     */
    private static void insertHistory(String url, List<Object[]> sessions, List<Object[]> results) throws SQLException {
        try (Connection conn = DriverManager.getConnection(url, PostgresTestDatabase.username(), PostgresTestDatabase.password())) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dist_sessions (session_id, project_name, status, started_at, finished_at, history_scope)
                    VALUES (?, 'shared', 'PASSED', 1, 2, ?)
                    """)) {
                for (Object[] session : sessions) {
                    ps.setString(1, (String) session[0]);
                    ps.setString(2, (String) session[1]);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dist_test_executions (id, session_id, partition_id, worker_id, work_unit_key, class_name,
                        test_name, status, duration_ms, attempt, flaky, recorded_at, unique_id)
                    VALUES (?, ?, ?, 'worker', ?, ?, ?, ?, ?, ?, FALSE, ?, ?)
                    """)) {
                int pending = 0;
                for (Object[] row : results) {
                    for (int i = 0; i < row.length; i++) {
                        ps.setObject(i + 1, row[i]);
                    }
                    ps.addBatch();
                    if (++pending == 1_000) {
                        ps.executeBatch();
                        pending = 0;
                    }
                }
                ps.executeBatch();
            }
            conn.commit();
        }
    }

    @Test
    void appendsRewrittenEventBatchesWithGeneratedSequencesInOrder() {
        try (var store = open(PostgresTestDatabase.newDatabaseUrl())) {
            List<DistributionStore.TestEventWrite> writes = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                var event = new CoordinatorEvent(0, "test.event", "s", "p", "w", i, Map.of("index", i));
                TestExecutionRecord result = i == 2 ? null : new TestExecutionRecord("id-" + i, "s", "p", "w", "key",
                        "Test", "t" + i, TestOutcomeStatus.PASSED, i, 1, false, null, null, List.of(), i, "t" + i);
                writes.add(new DistributionStore.TestEventWrite(event, result));
            }
            List<Long> sequences = store.appendTestEvents("delivery-1", writes);
            assertThat(sequences).hasSize(5).doesNotHaveDuplicates().isSorted();
            assertThat(store.hasDelivery("delivery-1")).isTrue();
            assertThat(store.listTestExecutions("s")).hasSize(4);

            List<CoordinatorEvent> replayed = new ArrayList<>();
            store.replayEvents("s", 0, 0, replayed::add);
            assertThat(replayed).extracting(CoordinatorEvent::sequence).containsExactlyElementsOf(sequences);
            assertThat(replayed).extracting(event -> String.valueOf(event.data().get("index"))).containsExactly("0", "1", "2", "3", "4");

            List<Long> next = store.appendTestEvents("delivery-2", writes.subList(2, 3));
            assertThat(next).singleElement().satisfies(sequence -> assertThat(sequence).isGreaterThan(sequences.getLast()));
        }
    }

    @Test
    void shouldStorePartitionIdOnEvents() {
        try (var store = open(PostgresTestDatabase.newDatabaseUrl())) {
            store.appendEvent(new CoordinatorEvent(0, "test.event", "s", "p-1", "w", 1, Map.of()));
            store.appendEvent(new CoordinatorEvent(0, "test.event", "s", "p-10", "w", 2, Map.of()));
            store.appendTestEvents(null, List.of(new DistributionStore.TestEventWrite(
                    new CoordinatorEvent(0, "test.event", "s", "p-1", "w", 3, Map.of()), null)));
            store.appendEvent(new CoordinatorEvent(0, "session.updated", "s", null, null, 4, Map.of()));

            List<CoordinatorEvent> replayed = new ArrayList<>();
            store.replayPartitionEvents("s", "p-1", replayed::add);

            assertThat(replayed).extracting(CoordinatorEvent::partitionId).containsExactly("p-1", "p-1");
            assertThat(replayed).extracting(CoordinatorEvent::timestamp).containsExactly(1L, 3L);
        }
    }

    @Test
    void shouldThrowDuplicateDeliveryForAReusedDeliveryId() {
        try (var store = open(PostgresTestDatabase.newDatabaseUrl())) {
            var first = new DistributionStore.TestEventWrite(new CoordinatorEvent(0, "test.event", "s", "p", "w", 1, Map.of()),
                    new TestExecutionRecord("first", "s", "p", "w", "key", "Test", "one",
                            TestOutcomeStatus.PASSED, 1, 1, false, null, null, List.of(), 1, "one"));
            var second = new DistributionStore.TestEventWrite(new CoordinatorEvent(0, "test.event", "s", "p", "w", 2, Map.of()),
                    new TestExecutionRecord("second", "s", "p", "w", "key", "Test", "two",
                            TestOutcomeStatus.PASSED, 1, 1, false, null, null, List.of(), 2, "two"));
            store.appendTestEvents("delivery", List.of(first));

            assertThatThrownBy(() -> store.appendTestEvents("delivery", List.of(second, first)))
                    .isInstanceOf(DuplicateDeliveryException.class);
            List<CoordinatorEvent> events = new ArrayList<>();
            store.replayEvents("s", 0, 0, events::add);
            assertThat(events).hasSize(1);
            assertThat(store.listTestExecutions("s")).extracting(TestExecutionRecord::id).containsExactly("first");

            // A clash on another key is an ordinary failure, not a duplicate delivery.
            assertThatThrownBy(() -> store.appendTestEvents("other-delivery", List.of(first)))
                    .isInstanceOf(IllegalStateException.class)
                    .isNotInstanceOf(DuplicateDeliveryException.class);
        }
    }

    @Test
    void rollsBackTheWholeRewrittenBatchWhenAResultInsertFails() {
        try (var store = open(PostgresTestDatabase.newDatabaseUrl())) {
            var event = new CoordinatorEvent(0, "test.event", "s", "p", "w", 1, Map.of());
            var result = new TestExecutionRecord("id", "s", "p", "w", "key", "Test", "one",
                    TestOutcomeStatus.PASSED, 1, 1, false, null, null, List.of(), 1, "one");
            var entry = new DistributionStore.TestEventWrite(event, result);
            assertThatThrownBy(() -> store.appendTestEvents("delivery", List.of(entry, entry)))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(store.hasDelivery("delivery")).isFalse();
            assertThat(store.listTestExecutions("s")).isEmpty();
            store.replayEvents("s", 0, 0, ignored -> { throw new AssertionError("Partial event batch"); });
            assertThat(store.appendTestEvents("delivery", List.of(entry))).hasSize(1);
            assertThat(store.listTestExecutions("s")).containsExactly(result);
        }
    }

    @Test
    void persistsLendingPreferencesAcrossRestartAndDeletesThemWithTheSession() {
        String url = PostgresTestDatabase.newDatabaseUrl();
        var request = new SubmitWorkRequest("sub", "core", List.of(), Map.of(),
                List.of(unit("A", 1L), unit("B", 1L), unit("C", 1L)), 0, 0);
        var response = new SubmitWorkResponse("sub", 3, List.of("initial", "extra-1", "extra-2"), 0, 0);
        var first = new DistributionStore.LendingPreference("extra-1", "s", List.of("initial"), List.of("busy-a", "busy-b"));
        var second = new DistributionStore.LendingPreference("extra-2", "s", List.of("initial"), List.of());
        var other = new DistributionStore.LendingPreference("other-extra", "t", List.of("other-initial"), List.of("busy-c"));
        try (var store = open(url)) {
            for (String session : List.of("s", "t")) {
                store.saveSession(new BuildSessionRecord(session, "shared", "main", "abc", SessionStatus.RUNNING,
                        1, 0, 0, 0, 0, 0, 0, 0, 0, 0), 0, SCOPE);
            }
            store.saveWorkSubmission(new DistributionStore.RecoverableWork("s", request, response, 1), List.of(),
                    List.of(first, second), new CoordinatorEvent(0, "work.submitted", "s", null, null, 1, Map.of()));
            var otherResponse = new SubmitWorkResponse("sub-t", 2, List.of("other-initial", "other-extra"), 0, 0);
            var otherRequest = new SubmitWorkRequest("sub-t", "core", List.of(), Map.of(),
                    List.of(unit("A", 1L), unit("B", 1L)), 0, 0);
            store.saveWorkSubmission(new DistributionStore.RecoverableWork("t", otherRequest, otherResponse, 1), List.of(),
                    List.of(other), new CoordinatorEvent(0, "work.submitted", "t", null, null, 1, Map.of()));
        }
        try (var store = open(url)) {
            assertThat(store.listLendingPreferences("s")).containsExactlyInAnyOrder(first, second);
            assertThat(store.listLendingPreferences("t")).containsExactly(other);
            assertThat(store.listRecoverableWork()).extracting(DistributionStore.RecoverableWork::sessionId)
                    .containsExactlyInAnyOrder("s", "t");

            store.updateSessionStatus("s", SessionStatus.ABORTED, 2, new SessionSummary(0, 0, 0, 0, 0, 0, 0L, 0L), "done");
            store.deleteFinishedSessions(List.of("s"));
            assertThat(store.listLendingPreferences("s")).isEmpty();
            assertThat(store.listLendingPreferences("t")).containsExactly(other);
            assertThatThrownBy(() -> store.deleteFinishedSessions(List.of("t")))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(store.listLendingPreferences("t")).containsExactly(other);
        }
    }

    @Test
    void estimatesPartitionWallTimeFromExactAndPerClassHistory() {
        try (var store = open(PostgresTestDatabase.newDatabaseUrl())) {
            passedSession(store, "s1", 1_000);
            var previous = List.of(unit("A", 3_000L), unit("B", 1_000L), unit("C", 1_000L), unit("D", 1_000L));
            completedPartition(store, "p1", "s1", previous, 1_000, 61_000);

            assertThat(store.recentPartitionWallMs(SCOPE, "core", true, "target", previous.reversed())).hasValue(60_000);
            assertThat(store.recentPartitionWallMs("key:other", "core", true, "target", previous)).isEmpty();
            assertThat(store.recentPartitionWallMs(SCOPE, "other", true, "target", previous)).isEmpty();
            assertThat(store.recentPartitionWallMs(SCOPE, "core", false, "target", previous)).isEmpty();
            assertThat(store.recentPartitionWallMs(SCOPE, "core", true, "elsewhere", previous)).isEmpty();

            var renamed = List.of(unit("A", 3_000L), unit("B", 1_000L), unit("C", 1_000L), unit("E", 1_000L));
            assertThat(store.recentPartitionWallMs(SCOPE, "core", true, "target", renamed))
                    .hasValue(30_000 + 10_000 + 10_000 + 50_000 / 3);
            var added = new ArrayList<>(previous);
            added.add(unit("F", 1_000L));
            assertThat(store.recentPartitionWallMs(SCOPE, "core", true, "target", added)).hasValue(60_000 + 15_000);
            assertThat(store.recentPartitionWallMs(SCOPE, "core", true, "target",
                    List.of(unit("A", 3_000L), unit("X", 1_000L), unit("Y", 1_000L), unit("Z", 1_000L)))).isEmpty();
        }
    }

    @Test
    void estimatesPartitionWallTimeAfterFailuresSplitsAndWithoutModuleOrWorkingDirectory() {
        try (var store = open(PostgresTestDatabase.newDatabaseUrl())) {
            store.saveSession(new BuildSessionRecord("failed", "shared", "main", "abc", SessionStatus.FAILED,
                    1, 2, 2, 1, 1, 0, 0, 0, 10, 10), 0, SCOPE);
            var failedUnits = List.of(unit("F1", 1_000L), unit("F2", 1_000L));
            store.savePartition(new PartitionRecord("pf", "failed", "w", PartitionState.FAILED, 1, 1000,
                    1_000, 41_000, Map.of(), failedUnits, "core", true, "target", List.of(), List.of(), List.of(), null));
            assertThat(store.recentPartitionWallMs(SCOPE, "core", true, "target", failedUnits)).hasValue(40_000);

            // A running session must not feed the estimate.
            store.saveSession(new BuildSessionRecord("running", "shared", "main", "abc", SessionStatus.RUNNING,
                    1, 0, 0, 0, 0, 0, 0, 0, 0, 0), 0, SCOPE);
            var runningUnits = List.of(unit("R1", 1_000L));
            completedPartition(store, "pr", "running", runningUnits, 1_000, 9_000);
            assertThat(store.recentPartitionWallMs(SCOPE, "core", true, "target", runningUnits)).isEmpty();

            var units = List.of(unit("A", 1_000L), unit("B", 1_000L), unit("C", 1_000L), unit("D", 1_000L));
            for (int run = 0; run < 3; run++) {
                String session = "split" + run;
                passedSession(store, session, run * 100_000L + 1);
                completedPartition(store, session + "-a", session, units.subList(0, 2), run * 100_000L + 1, run * 100_000L + 21_001);
                completedPartition(store, session + "-b", session, units.subList(2, 4), run * 100_000L + 1, run * 100_000L + 19_001);
            }
            assertThat(store.recentPartitionWallMs(SCOPE, "core", true, "target", units)).hasValue(40_000);

            passedSession(store, "plain", 1_000);
            var plainUnits = List.of(unit("P1", 1_000L), unit("P2", 1_000L));
            store.savePartition(new PartitionRecord("pp", "plain", "w", PartitionState.COMPLETED, 1, 1000,
                    1_000, 31_000, Map.of(), plainUnits, null, false, null, List.of(), List.of(), List.of(), null));
            assertThat(store.recentPartitionWallMs(SCOPE, null, false, null, plainUnits)).hasValue(30_000);
            assertThat(store.recentPartitionWallMs(SCOPE, null, false, "", plainUnits)).hasValue(30_000);
            assertThat(store.recentPartitionWallMs(SCOPE, "core", false, null, plainUnits)).isEmpty();
        }
    }

    @Test
    void countsDistinctTestsPerLocationWhenListingCompleteGroups() {
        try (var store = open(PostgresTestDatabase.newDatabaseUrl())) {
            for (int i = 1; i <= 3; i++) {
                store.saveSession(new BuildSessionRecord("s" + i, "demo", "main", "abc", SessionStatus.RUNNING,
                        i, 0, 0, 0, 0, 0, 0, 0, 0, 0, null, List.of(), i == 2 ? null : "group"));
            }
            saveDuration(store, "test", "s1", 1, TestOutcomeStatus.PASSED, 10, 20);
            store.saveTestExecution(new TestExecutionRecord("local-id", "s1", "local", null, "unit", "Test",
                    "local", TestOutcomeStatus.PASSED, 1, 1, false, null, null, List.of(), 20));
            store.saveTestExecution(new TestExecutionRecord("retry-id", "s1", "p1", "w1", "unit", "Test",
                    "retried", TestOutcomeStatus.FAILED, 1, 1, false, null, null, List.of(), 21));
            store.saveTestExecution(new TestExecutionRecord("retry-id-2", "s1", "p1", "w1", "unit", "Test",
                    "retried", TestOutcomeStatus.PASSED, 1, 2, true, null, null, List.of(), 22));
            store.saveTestExecution(new TestExecutionRecord("both-id", "s1", "p1", "w1", "unit", "Test",
                    "local", TestOutcomeStatus.PASSED, 1, 1, false, null, null, List.of(), 23));

            assertThat(store.listSessions(1)).extracting(BuildSessionRecord::sessionId).containsExactly("s3");
            List<BuildSessionRecord> group = store.listSessions(1, true);
            assertThat(group).extracting(BuildSessionRecord::sessionId).containsExactly("s3", "s1");
            assertThat(group).extracting(BuildSessionRecord::executionCounts).containsExactly(
                    new BuildSessionRecord.ExecutionCounts(0, 0), new BuildSessionRecord.ExecutionCounts(1, 3));
        }
    }

    @Test
    void upsertBuilderRunsOnPostgres() throws SQLException {
        var keys = List.of(UpsertStatement.Column.of("id", "VARCHAR(64)"));
        var values = List.of(UpsertStatement.Column.of("host", "VARCHAR(255)"),
                UpsertStatement.Column.keepIfNull("n", "INT"));
        String sql = UpsertStatement.sql(UpsertStatement.Dialect.of(PostgresTestDatabase.newDatabaseUrl()), "t", keys, values);
        try (Connection conn = DriverManager.getConnection(PostgresTestDatabase.newDatabaseUrl(),
                PostgresTestDatabase.username(), PostgresTestDatabase.password())) {
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE t (id VARCHAR(64) PRIMARY KEY, host VARCHAR(255), n INT)");
            }
            upsert(conn, sql, "a", "h1", 1);
            upsert(conn, sql, "a", "h2", 2);
            assertThat(readRow(conn)).containsExactly("h2", "2");
            upsert(conn, sql, "a", "h3", null);
            assertThat(readRow(conn)).containsExactly("h3", "2");
            upsert(conn, sql, "a", null, 3);
            assertThat(readRow(conn)).containsExactly(null, "3");
        }
    }

    @Test
    void shouldKeepSessionSettingsButOverwriteOtherColumnsWithNull() {
        try (var store = open(PostgresTestDatabase.newDatabaseUrl())) {
            store.saveSession(new BuildSessionRecord("s", "shared", "main", "abc", SessionStatus.FAILED,
                    1, 2, 1, 0, 1, 0, 0, 0, 5, 5, "boom", List.of(), "g"), 5, "git:x", 2);
            store.saveSession(new BuildSessionRecord("s", "shared", "main", "abc", SessionStatus.RUNNING,
                    1, 0, 0, 0, 0, 0, 0, 0, 0, 0, null, List.of(), null));
            assertThat(store.findRequestedMaxPartitionSize("s")).hasValue(5);
            assertThat(store.findSessionHistoryScope("s")).hasValue("git:x");
            assertThat(store.findSessionMaxRetries("s")).hasValue(2);
            var session = store.findSession("s").orElseThrow();
            assertThat(session.runGroup()).isEqualTo("g");
            assertThat(session.failureReason()).isNull();
            assertThat(session.status()).isEqualTo(SessionStatus.RUNNING);
        }
    }

    @Test
    void shouldUpsertTheSameNewWorkerConcurrently() throws Exception {
        try (var store = open(PostgresTestDatabase.newDatabaseUrl())) {
            int threads = 8;
            var ready = new java.util.concurrent.CountDownLatch(1);
            var executor = java.util.concurrent.Executors.newFixedThreadPool(threads);
            try {
                var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
                for (int t = 0; t < threads; t++) {
                    futures.add(executor.submit(() -> {
                        ready.await();
                        for (int i = 0; i < 50; i++) {
                            store.upsertWorker(new WorkerRecord("same-worker", "host", Map.of(), WorkerState.IDLE,
                                    null, i, i));
                        }
                        return null;
                    }));
                }
                ready.countDown();
                for (var future : futures) {
                    future.get(60, java.util.concurrent.TimeUnit.SECONDS);
                }
            } finally {
                executor.shutdownNow();
            }
            assertThat(store.listWorkers()).extracting(WorkerRecord::workerId).containsExactly("same-worker");
        }
    }

    @Test
    void shouldSaveDistinctPartitionsAndResultsConcurrently() throws Exception {
        try (var store = open(PostgresTestDatabase.newDatabaseUrl())) {
            passedSession(store, "concurrent", 1L);
            int threads = 8;
            var ready = new java.util.concurrent.CountDownLatch(1);
            var executor = java.util.concurrent.Executors.newFixedThreadPool(threads);
            try {
                var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
                for (int t = 0; t < threads; t++) {
                    int thread = t;
                    futures.add(executor.submit(() -> {
                        ready.await();
                        for (int i = 0; i < 100; i++) {
                            String id = "t" + thread + "-" + i;
                            for (int attempt = 1; attempt <= 2; attempt++) {
                                store.savePartition(new PartitionRecord(id, "concurrent", "w", PartitionState.COMPLETED,
                                        attempt, 1000, 1, 2, Map.of(), List.of(unit(id, 1)), "core", true, "target",
                                        List.of(), List.of(), List.of(), null));
                            }
                            store.saveTestExecution(new TestExecutionRecord("e-" + id, "concurrent", id, "w", id,
                                    "a.T", "t()", TestOutcomeStatus.PASSED, 1, 1, false, null, null, List.of(), 1, id));
                        }
                        return null;
                    }));
                }
                ready.countDown();
                for (var future : futures) {
                    future.get(120, java.util.concurrent.TimeUnit.SECONDS);
                }
            } finally {
                executor.shutdownNow();
            }
            assertThat(store.listPartitions("concurrent")).hasSize(1600);
            assertThat(store.listTestExecutions("concurrent")).hasSize(800);
        }
    }

    private static void upsert(Connection conn, String sql, String id, String host, Integer n) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, host);
            ps.setObject(3, n, java.sql.Types.INTEGER);
            ps.executeUpdate();
        }
    }

    private static List<String> readRow(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery("SELECT host, n FROM t")) {
            assertThat(rs.next()).isTrue();
            List<String> row = new ArrayList<>();
            row.add(rs.getString(1));
            row.add(rs.getString(2));
            assertThat(rs.next()).isFalse();
            return row;
        }
    }

    private static WorkUnitSpec unit(String key, long estimate) {
        return new WorkUnitSpec(key, key, null, null, Map.of(), estimate);
    }

    private static void passedSession(DistributionStore store, String sessionId, long startedAt) {
        store.saveSession(new BuildSessionRecord(sessionId, "shared", "main", "abc", SessionStatus.PASSED,
                startedAt, startedAt + 1, 0, 0, 0, 0, 0, 0, 0, 0), 0, SCOPE);
    }

    private static void completedPartition(DistributionStore store, String partitionId, String sessionId,
                                           List<WorkUnitSpec> units, long startedAt, long finishedAt) {
        store.savePartition(new PartitionRecord(partitionId, sessionId, "w", PartitionState.COMPLETED, 1, 1000,
                startedAt, finishedAt, Map.of(), units, "core", true, "target", List.of(), List.of(), List.of(), null));
    }

    @Test
    void shouldKeepTestsWhoseRunsHaveNoRecordedTime() throws Exception {
        String jdbcUrl = PostgresTestDatabase.newDatabaseUrl();
        try (JdbcDistributionStore store = open(jdbcUrl)) {
            // Legacy rows without a recorded_at, inserted directly so that the store's binding is bypassed.
            try (Connection conn = DriverManager.getConnection(jdbcUrl, PostgresTestDatabase.username(), PostgresTestDatabase.password());
                 Statement stmt = conn.createStatement()) {
                stmt.execute("INSERT INTO dist_test_executions (id, session_id, partition_id, worker_id, work_unit_key, "
                        + "class_name, test_name, status, duration_ms, attempt, flaky) VALUES "
                        + "('n-1', 's', 'p', 'w', 'legacy', 'a.Legacy', 't()', 'FAILED', 100, 1, FALSE), "
                        + "('n-2', 's', 'p', 'w', 'legacy', 'a.Legacy', 't()', 'FAILED', 300, 2, FALSE)");
            }
            store.saveTestExecution(new TestExecutionRecord("r-1", "s", "p", "w", "recent", "a.Recent", "t()",
                    TestOutcomeStatus.FAILED, 50L, 1, false, null, null, List.of(), 5_000L));

            List<TestHistorySummary> history = store.listTestHistory(10);

            assertThat(history).extracting(TestHistorySummary::workUnitKey).containsExactly("legacy", "recent");
            assertThat(history.get(0)).satisfies(h -> {
                assertThat(h.lastStatus()).isEqualTo(TestOutcomeStatus.PASSED);
                assertThat(h.totalRuns()).isEqualTo(2);
                assertThat(h.failedRuns()).isEqualTo(2);
                assertThat(h.avgDurationMs()).isEqualTo(200L);
                assertThat(h.maxDurationMs()).isEqualTo(300L);
            });
            assertThat(history.get(1).lastStatus()).isEqualTo(TestOutcomeStatus.FAILED);
        }
    }

    @Test
    void picksTheLatestStatusByAttemptThenIdOnRecordedAtTies() {
        try (var store = open(PostgresTestDatabase.newDatabaseUrl())) {
            store.saveTestExecution(new TestExecutionRecord("x-1", "s", "part", "worker", "byAttempt", "a.T", "t()",
                    TestOutcomeStatus.FAILED, 10, 1, false, null, null, List.of(), 5_000L));
            store.saveTestExecution(new TestExecutionRecord("x-2", "s", "part", "worker", "byAttempt", "a.T", "t()",
                    TestOutcomeStatus.PASSED, 10, 2, false, null, null, List.of(), 5_000L));
            store.saveTestExecution(new TestExecutionRecord("a", "s", "part", "worker", "byId", "a.T", "t()",
                    TestOutcomeStatus.FAILED, 10, 1, false, null, null, List.of(), 5_000L));
            store.saveTestExecution(new TestExecutionRecord("b", "s", "part", "worker", "byId", "a.T", "t()",
                    TestOutcomeStatus.PASSED, 10, 1, false, null, null, List.of(), 5_000L));

            assertThat(store.listTestHistory(10)).hasSize(2)
                    .extracting(TestHistorySummary::lastStatus).containsOnly(TestOutcomeStatus.PASSED);
        }
    }

    private static void saveDuration(JdbcDistributionStore store, String key, String session, int attempt,
                                     TestOutcomeStatus status, long duration, long recordedAt) {
        store.saveTestExecution(new TestExecutionRecord(UUID.randomUUID().toString(), session, "part",
                "worker", key, key, "test", status, duration, attempt, false, null, null, List.of(), recordedAt));
    }
}
