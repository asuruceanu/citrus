# Coordinator Persistence and Concurrency Performance Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Raise the coordinator's throughput for worker messages and dashboard reads. Do it by cutting database round trips and by taking database I/O out of the sections that run one at a time, without adopting an ORM.

**Architecture:** Part A (Tasks 3–10) keeps raw JDBC in `JdbcDistributionStore` and fixes how it talks to the database. Part B (Tasks 11–15) removes the serialization above the store:
- Vert.x's ordered blocking queue becomes per-connection queues.
- Read endpoints stop taking the `SessionCoordinator` lock.
- Worker status and running-session summaries move to background writers that keep only the latest value.
- Test-event batches commit outside the coordinator lock.

The event hub keeps its lock around "write events, then broadcast"; see [Decisions](#decisions). Task 2 measures throughput before any change, and Task 16 measures it again.

**Tech Stack:** Java 21, Vert.x 5.2.3, plain JDBC, Apache Commons DBCP2, HSQLDB 2.7.4, PostgreSQL 16 (pgjdbc 42.7.15), JUnit Jupiter, AssertJ, Testcontainers 2.0.5.

**Base:** `origin/incubator/test-distribution` at `657ead9`. References are by method name, because tasks move lines.

**Spec:** No separate spec. The [Background](#background) and [Decisions](#decisions) below record the reasons. They come from a review of the coordinator's persistence and locking, judged only on performance.

## Background

**Persistence.** The store is mostly inserts to append-only tables (`dist_events`, `dist_test_executions`), upserts on every heartbeat and every test-event batch, and a few complex read queries. Hibernate was rejected for three reasons: it disables JDBC insert batching for `IDENTITY` keys (`dist_events.sequence_id`), `merge()` costs a SELECT plus a write, and the complex queries would stay native SQL anyway. The real costs in the store:

1. Every upsert is UPDATE-then-INSERT, so a new row takes two round trips.
2. The pool doesn't cache prepared statements, so HSQLDB re-parses every statement on every call.
3. Store write methods are `synchronized`.
4. Partition replay filters with `event_json LIKE '%partitionId%'`.
5. `findHistoricalDurationsMs` runs one or two queries per work unit.
6. The history detail query joins on an `OR`, which blocks index use.
7. `listTestHistory` sends the latest status of every test in the whole history to Java.

**Concurrency.** Four layers of serialization sit above the store, checked in this session:

8. **Vert.x ordered queue.** `vertx.executeBlocking(callable)` means `ordered = true` (Vert.x 5.2.3 `Vertx.java:840`). The coordinator is one verticle, so one context. Every worker WebSocket message from every worker, and every REST call except `GET /api/v1/workers` and the maintenance timers, runs one at a time in one FIFO queue (`handleWorkerWebSocket`'s message and close handlers, `respond`, `deleteRecord` and the `handle*` methods).
9. **`SessionCoordinator` monitor.** `handleWorkerMessage` and nearly every public method are `synchronized`, including pure reads such as `getSessionDetail` (store reads only) and `listWorkers`. Each test-event batch writes to the database three times under this lock: the event transaction (`publishTestEvents`), `persistWorker` → `store.upsertWorker`, and `refreshRunningSessionSummary` → `store.updateSessionStatus`.
10. **`CoordinatorEventStreamHub` monitor.** `publish*` and `finishSession` hold it across the database transaction and the broadcast. `subscribeSession` and `subscribeGlobal` hold it while replaying events from the database.
11. **Blocking on the event loop.** `handleSessionEvents` and `handleGlobalEvents` call `subscribeSession` / `subscribeGlobal` directly on the event-loop thread (`DistributionCoordinatorVerticle.handleSessionEvents` / `handleGlobalEvents`). So a database replay, plus waiting for the hub lock, blocks all network I/O.

HSQLDB 2.7.4 facts, checked in this session:
- `MERGE … USING (VALUES (?, …))` needs every parameter wrapped in `CAST(? AS <type>)`.
- `ROW_NUMBER() OVER (PARTITION BY …)` is not supported.
- `LATERAL` over `UNNEST(?)` fails.
- `col IN (UNNEST(?))` works.

## Decisions

- **Keep the hub lock around "insert events, commit, broadcast".** `sequence_id` is an `IDENTITY`. If two event transactions run in parallel, the lower sequence can commit after the higher one. An SSE client that reconnects with `afterSequence` would then skip the lower one for good. One short, batched transaction under this lock is cheap once nothing else runs under it.
- **Order worker messages per WebSocket connection, not globally.** One worker's test events must be handled before its `PARTITION_COMPLETED`, and its close after its last message. Different workers have never had an order guarantee between them.
- **Worker status and running-session summaries are written by background writers that keep only the latest value per key.** They are telemetry for the UI. Readers merge in pending values, so the API never shows something older than the in-memory state. A worker row is flushed before it is deleted. A running-summary write uses `WHERE status = 'RUNNING'`, so it can never undo a finished session.
- **A session finishes only after its in-flight result batches are applied.** `completeSession` and `abortSession` wait, with the monitor released, until the session's count of committed-but-not-yet-applied test-result batches reaches zero, or 30 s pass. The summary therefore stays exact.
- **A duplicate `delivery_id` insert means "already stored".** The worker gets an ack and nothing is applied twice. This covers the same delivery resent on a new connection while the old connection is still writing it. Both PostgreSQL and HSQLDB report this as SQLState `23505`.

## Global Constraints

- No ORM and no new runtime dependencies. Testcontainers is test scope only.
- Keep `DistributionStore`'s existing method signatures and results, and the coordinator's HTTP and WebSocket protocol, unchanged. New store methods are additions. Every existing test in `JdbcDistributionStoreTest`, `SessionCoordinatorTest` and `DistributionCoordinatorServerTest` must pass. Changing a test's waiting strategy is allowed only where Part B makes an effect asynchronous, and the task says so.
- Support HSQLDB 2.7.4 (embedded and file) and PostgreSQL 16. Dialect comes from the JDBC URL prefix.
- Schema changes are additive (`ensureColumns`, `CREATE INDEX IF NOT EXISTS`) and must work on databases created by the current release.
- Never block a Vert.x event-loop thread on the database or on a Java monitor.
- New Java files carry the module's Apache 2.0 license header. Unit tests end in `Test.java`, integration tests in `IT.java`. Docker-based ITs skip, not fail, without Docker.
- Out of scope: a test-history summary table, a pool swap to HikariCP, running the verticle as several instances, and narrowing the coordinator lock for dispatch, completion and requeue. Those happen once per partition, not once per test.

## Review Focus

1. **A session completes or aborts while a worker's result batch is committed but not yet applied.** The stored summary must include that batch. Task 15 adds `shouldCountResultsCommittedBeforeCompletion`.
2. **The same delivery is resent on a new connection while the old connection is still writing it.** Exactly one set of rows must be stored and both connections acked. Task 15 adds `shouldAckADuplicateDeliveryRacingOnTwoConnections`.
3. **An SSE client subscribes during heavy publishing.** It must receive every event after its cursor exactly once, in sequence order, and the subscribe must not stall other traffic. Task 11 adds `shouldStreamEveryEventOnceWhileSubscribingDuringPublishing`.
4. **A database upgraded from the current release has `dist_events` rows without `partition_id`.** Partition replay of a session that was running during the upgrade must still return them. Task 7 adds `shouldReplayLegacyEventsWithoutPartitionColumn`.
5. **A worker row is deleted while a status write for it is pending, or the session status changes while a summary write is pending.** The row must stay deleted, and a finished session must stay finished. Task 14 adds `shouldNotResurrectADeletedWorker` and `shouldNotReopenAFinishedSession`.

---

## Part A — Store

### Task 1: Share the existing PostgreSQL IT harness

Upstream (`657ead9`) already ships `JdbcDistributionStorePostgresIT`: a `postgres:16-alpine` container, a per-test database (`newDatabase()`), Docker skipping, and the `testcontainers-postgresql` test dependency. This task only makes that harness reusable by Task 2's benchmark and by later tasks.

**Files:**
- Create: `tools/citrus-test-distribution-coordinator/src/test/java/org/citrusframework/distribution/store/PostgresTestDatabase.java`
- Modify: `tools/citrus-test-distribution-coordinator/src/test/java/org/citrusframework/distribution/store/JdbcDistributionStorePostgresIT.java` (use the new class; no test changes)

**Interfaces:**
- Produces (public, test scope, so the `coordinator` test package can use it):
  ```java
  public final class PostgresTestDatabase {
      /** Starts the shared container once per JVM; returns false (and starts nothing) without Docker. */
      public static boolean start();
      /** Creates an empty database and returns its JDBC URL. Requires start() == true. */
      public static String newDatabaseUrl();
      public static String username();
      public static String password();
  }
  ```
  Move `isDockerAvailable`, `newDatabase` and the container field out of `JdbcDistributionStorePostgresIT` into this class unchanged in behavior. The container stops through a JVM shutdown hook (Testcontainers' Ryuk also reaps it), so a class that finishes first doesn't stop it under another. `JdbcDistributionStorePostgresIT` keeps its `@BeforeAll` skip: `Assumptions.assumeTrue(PostgresTestDatabase.start(), "Skipping test execution as no proper Docker environment is available on host system!")`, and its `open(url)` helper.

- [ ] **Step 1: Extract the class** and switch `JdbcDistributionStorePostgresIT` to it.
- [ ] **Step 2: Run** `./mvnw verify -Dit.test=JdbcDistributionStorePostgresIT -pl tools/citrus-test-distribution-coordinator`. Expected: the same tests as before PASS with Docker (record the count), or all skip without it.
- [ ] **Step 3: Commit** `test: share the PostgreSQL test database between coordinator ITs`

### Task 2: Baseline throughput benchmark

**Files:**
- Create: `…/src/test/java/org/citrusframework/distribution/coordinator/WorkerTestClient.java`: move `connectWorker`, `sendWs`, `WsCollector`, `api` and `postJson` out of `DistributionCoordinatorServerTest` into this package-private helper, and make `DistributionCoordinatorServerTest` use it.
- Create: `…/src/test/java/org/citrusframework/distribution/coordinator/CoordinatorThroughputIT.java`

**Interfaces:**
- Produces: `WorkerTestClient` (package-private), and the benchmark line format that Task 16 compares:
  `BENCHMARK store=<hsqldb|postgres> workers=8 events=<n> wallMs=<n> eventsPerSec=<n> readP50Ms=<n> readP95Ms=<n> readMaxMs=<n>`

The scenario follows the flow of `shouldDispatchPartitionsMatchCapabilitiesRequeueOnDisconnectAndReplaySse`  for the message shapes:
- Start `DistributionCoordinatorServer` on port 0. Create a session, then submit one work request of 8 × 250 work units with `maxPartitionSize` 250 (`POST /api/v1/sessions/{id}/work`).
- Connect 8 workers. Each, on `PARTITION_ASSIGNED`, sends 250 `TEST_EVENTS` messages, each a 2-event batch (STARTED, then PASSED) with its own `deliveryId`. It sends them without waiting, sends a `WORKER_HEARTBEAT` every 100 ms, waits for all 250 `RESULT_ACK`s, then sends `PARTITION_COMPLETED`.
- At the same time, one reader calls `GET /api/v1/sessions/{id}` every 20 ms and records each latency.
- `wallMs` runs from the first `PARTITION_ASSIGNED` to the last `RESULT_ACK`, and `events` = 4,000.

- [ ] **Step 1: Move the helpers.** Run `./mvnw test -Dtest=DistributionCoordinatorServerTest -pl tools/citrus-test-distribution-coordinator`. Expected: all PASS.
- [ ] **Step 2: Write `benchmarkOnHsqldbFile()`** (store `jdbc:hsqldb:file:<tempDir>/bench`) and `benchmarkOnPostgres()` (store on `PostgresTestDatabase.newDatabaseUrl()` (Task 1), skipped without Docker). Each prints the benchmark line and asserts only that `GET /api/v1/sessions/{id}` reports 2,000 test executions. There are no timing assertions, so the test can't be flaky.
- [ ] **Step 3: Run** `./mvnw verify -Dit.test=CoordinatorThroughputIT -pl tools/citrus-test-distribution-coordinator` three times, and save the median of each metric per store in the commit message as the baseline.
- [ ] **Step 4: Commit** `test: add a coordinator throughput benchmark and record the baseline`

### Task 3: Cache prepared statements in the pool

**Files:**
- Modify: `…/store/JdbcDistributionStore.java` (constructor)
- Test: `…/store/JdbcDistributionStoreTest.java`

**Interfaces:**
- Produces: package-private `BasicDataSource dataSource()`, used by tests only.

- [ ] **Step 1: Write the failing test** `shouldPoolPreparedStatements()`:
  ```java
  assertThat(store.dataSource().isPoolPreparedStatements()).isTrue();
  assertThat(store.dataSource().getMaxOpenPreparedStatements()).isEqualTo(128);
  ```
- [ ] **Step 2: Run** `./mvnw test -Dtest=JdbcDistributionStoreTest#shouldPoolPreparedStatements -pl tools/citrus-test-distribution-coordinator`. Expected: FAIL to compile.
- [ ] **Step 3: Implement.** Call `setPoolPreparedStatements(true)` and `setMaxOpenPreparedStatements(128)`; the cap bounds `findModules`'s IN lists of up to 200 different sizes. Add the accessor.
- [ ] **Step 4: Run** `./mvnw test -pl tools/citrus-test-distribution-coordinator`. Expected: all PASS.
- [ ] **Step 5: Commit** `perf: cache prepared statements in the coordinator store pool`

### Task 4: One-statement upsert builder

**Files:**
- Create: `…/store/UpsertStatement.java`
- Test: `…/store/UpsertStatementTest.java`, plus one method in `JdbcDistributionStorePostgresIT`

**Interfaces:**
- Produces (package-private):
  ```java
  final class UpsertStatement {
      enum Dialect { HSQLDB, POSTGRESQL; static Dialect of(String jdbcUrl) }
      record Column(String name, String sqlType, boolean keepExistingWhenNull) {
          static Column of(String name, String sqlType);
          static Column keepIfNull(String name, String sqlType);
      }
      /** Parameters bind in this order: keys, then values. */
      static String sql(Dialect dialect, String table, List<Column> keys, List<Column> values);
  }
  ```
- SQL shapes. `sqlType` is the column's DDL type:
  - PostgreSQL: `INSERT INTO t (k…, v…) VALUES (?…) ON CONFLICT (k…) DO UPDATE SET v = EXCLUDED.v`. A keep-if-null column uses `v = COALESCE(EXCLUDED.v, t.v)`.
  - HSQLDB: `MERGE INTO t USING (VALUES (CAST(? AS type)…)) AS src(k…, v…) ON t.k = src.k AND … WHEN MATCHED THEN UPDATE SET v = src.v WHEN NOT MATCHED THEN INSERT (k…, v…) VALUES (src.k…, src.v…)`. A keep-if-null column uses `v = COALESCE(src.v, t.v)`.

- [ ] **Step 1: Write failing tests** in `UpsertStatementTest`, against an in-memory HSQLDB table `t (id VARCHAR(64) PRIMARY KEY, host VARCHAR(255), n INT)`:
  - `insertsThenUpdatesInOneStatement`: `("a","h1",1)` then `("a","h2",2)` leaves one row `("a","h2",2)`.
  - `keepIfNullColumnKeepsStoredValue`: with `n` declared `keepIfNull`, `("a","h1",1)` then `("a","h2",null)` gives `n == 1` and `host == "h2"`.
  - `plainColumnIsOverwrittenWithNull`: `("a","h1",1)` then `("a",null,1)` gives a null `host`.
  - `postgresSqlUsesOnConflict`: assert the exact string for `sql(POSTGRESQL, "t", [id], [host, keepIfNull n])`.
  - `dialectFromUrl`: `jdbc:postgresql://x/y` gives POSTGRESQL; `jdbc:hsqldb:mem:a` and `jdbc:hsqldb:file:/a` give HSQLDB; any other URL throws `IllegalArgumentException`.
- [ ] **Step 2: Run** `./mvnw test -Dtest=UpsertStatementTest -pl tools/citrus-test-distribution-coordinator`. Expected: FAIL to compile.
- [ ] **Step 3: Implement `UpsertStatement`.**
- [ ] **Step 4: Run.** Expected: PASS.
- [ ] **Step 5: Add** `upsertBuilderRunsOnPostgres` (the first three cases, run against PostgreSQL) to `JdbcDistributionStorePostgresIT`, and run it. Expected: PASS.
- [ ] **Step 6: Commit** `perf: add a one-statement upsert builder for HSQLDB and PostgreSQL`

### Task 5: Switch store upserts to one statement

**Files:**
- Modify: `…/store/JdbcDistributionStore.java`: private `saveSession`, `upsertAgentPool`, `recordUsageSample`, `upsertWorker`/`writeWorker`, `savePartition(Connection, PartitionRecord)`, `saveWorkSubmission(String, SubmitWorkResponse)`, `saveTestExecution(Connection, TestExecutionRecord)`
- Test: `JdbcDistributionStoreTest`, `JdbcDistributionStorePostgresIT`

**Interfaces:**
- Consumes: `UpsertStatement.sql` and `UpsertStatement.Dialect.of` (Task 4).
- Produces: a `private final UpsertStatement.Dialect dialect` field. Build each table's upsert SQL once, in the constructor, and keep it in a final field.

Keys: `dist_sessions(session_id)`, `dist_agent_pools(pool_id)`, `dist_usage_samples(sampled_at)`, `dist_workers(worker_id)`, `dist_partitions(partition_id, attempt)`, `dist_work_submissions(session_id, submission_id)`, `dist_test_executions(id)`. The only keep-if-null columns are `saveSession`'s four `COALESCE` columns: `requested_max_partition_size`, `history_scope`, `max_retries`, `run_group`. Keep every `truncate`/`truncateWorkerText` call and every JSON conversion. The submission-with-partitions `saveWorkSubmission` overloads, `saveLendingPreferences` and `appendTestEvents` stay plain INSERTs.

- [ ] **Step 1: Write tests** in `JdbcDistributionStoreTest`:
  - `shouldKeepSessionSettingsButOverwriteOtherColumnsWithNull`: save with `requestedMaxPartitionSize=5`, `historyScope="git:x"`, `maxRetries=2`, `runGroup="g"` and a `failureReason`. Re-save through `saveSession(BuildSessionRecord)` with no settings and a null reason, then assert that the four settings are kept and `failureReason()` is null.
  - `shouldUpsertTheSameNewWorkerConcurrently`: 8 threads behind a `CountDownLatch` each call `upsertWorker` 50 times for the same new `workerId`. Assert that no thread threw and that `listWorkers()` has exactly one row with that id.
- [ ] **Step 2: Run both.** Expected: PASS today, because they pin current behavior and `upsertWorker` is still `synchronized`. They guard Tasks 5 and 6.
- [ ] **Step 3: Replace each UPDATE-then-INSERT pair** with one `executeUpdate()` of the prepared upsert. `recordUsageSample` keeps its prune `DELETE` in the same transaction.
- [ ] **Step 4: Run** `./mvnw test -pl tools/citrus-test-distribution-coordinator`. Expected: all PASS.
- [ ] **Step 5: Add both tests to `JdbcDistributionStorePostgresIT`** and run them. Expected: PASS.
- [ ] **Step 6: Commit** `perf: write coordinator upserts in one statement`

### Task 6: Remove the store-level lock from write paths

**Files:**
- Modify: `…/store/JdbcDistributionStore.java`
- Test: `JdbcDistributionStoreTest`, `JdbcDistributionStorePostgresIT`

Remove `synchronized` from `saveSession` (private overload), `updateSessionStatus`, `finishSession`, `upsertWorker`, `savePartition`, every `saveWorkSubmission` overload, `saveTestExecution` and `recordUsageSample`. Keep it on `initialize`, `close`, `saveChangedFiles` (its delete-then-insert would race on the primary key) and the agent-pool writes.

- [ ] **Step 1: Write the test** `shouldSaveDistinctPartitionsAndResultsConcurrently`: 8 threads each save 100 partitions (attempts 1 and 2) and 100 test executions with distinct ids for one session, then assert that `listPartitions` has 1,600 rows and `listTestExecutions` has 800.
- [ ] **Step 2: Remove the listed modifiers.**
- [ ] **Step 3: Run** `./mvnw test -pl tools/citrus-test-distribution-coordinator`, then the PostgreSQL IT with this test and `shouldUpsertTheSameNewWorkerConcurrently` added to it. Expected: all PASS. A duplicate-key error here means an upsert is still two statements.
- [ ] **Step 4: Commit** `perf: let coordinator store writes use the whole connection pool`

### Task 7: Index event replay by partition

**Files:**
- Modify: `…/store/JdbcDistributionStore.java`: `ensureColumns`, the index statements in `initialize`, `insertEvent`, `appendTestEvents`, private `replayEvents`
- Modify: `…/coordinator/SessionCoordinator.java` (`restoreInFlightTests`)
- Test: `JdbcDistributionStoreTest`, `JdbcDistributionStorePostgresIT`

**Interfaces:**
- Produces: a `dist_events.partition_id VARCHAR(64)` column, and the index `idx_dist_events_partition ON dist_events (session_id, partition_id, sequence_id)`. Event inserts write `event.partitionId()`.

The partition filter becomes `AND (partition_id = ? OR (partition_id IS NULL AND event_json LIKE ?))`. The second branch finds events written before the column existed. Callers already re-check `event.partitionId()`.

- [ ] **Step 1: Write failing tests:**
  - `shouldStorePartitionIdOnEvents`: append events for `p-1` and `p-10`; `replayPartitionEvents(session, "p-1")` returns only `p-1`'s. Today's `LIKE '%p-1%'` also returns `p-10`'s.
  - `shouldReplayLegacyEventsWithoutPartitionColumn`: on a file HSQLDB, create `dist_events` with only `sequence_id`, `session_id`, `event_json` and `delivery_id`, and insert one `p-1` event as raw JSON. Then run `initialize()`, append one new `p-1` event, and assert that replay returns both, in order.
- [ ] **Step 2: Run them.** Expected: the first FAILS today. The second must still pass after Step 3.
- [ ] **Step 3: Implement** the column, the index, the writes and the filter. In `restoreInFlightTests`, replace `store.replayEvents(partition.sessionId(), 0, 0, …)` with `store.replayPartitionEvents(partition.sessionId(), partition.partitionId(), …)`.
- [ ] **Step 4: Run** the module tests, and the PostgreSQL IT with `shouldStorePartitionIdOnEvents` added. Expected: all PASS.
- [ ] **Step 5: Commit** `perf: replay partition events through an indexed column`

### Task 8: Split the OR join in the history detail query

**Files:**
- Modify: `…/store/JdbcDistributionStore.java` (the `sql` text block in `findHistoricalDurationsMs`)
- Test: `JdbcDistributionStoreTest`

Replace `JOIN dist_test_executions e ON (c.candidate_kind = 0 AND c.candidate_id = e.id) OR (c.candidate_kind = 1 AND c.candidate_id = e.session_id)` with a derived table of two `UNION ALL` branches: kind 0 joins on `e.id`, kind 1 on `e.session_id`, and each branch repeats the `work_unit_key` and status filter. The outer `GROUP BY`/`ORDER BY` and the selected columns don't change.

- [ ] **Step 1: Add** `shouldLookUpHistoryForManyKeysQuickly`: 2,000 keys × 20 sessions, `findHistoricalDurationsMs(all keys, 10, scope)` inside `assertTimeoutPreemptively(Duration.ofSeconds(5), …)`, returning all 2,000 keys. Run it on today's code and note the time. The existing history tests pin the results.
- [ ] **Step 2: Rewrite the join.**
- [ ] **Step 3: Run** `./mvnw test -Dtest=JdbcDistributionStoreTest -pl tools/citrus-test-distribution-coordinator` and the PostgreSQL IT. Expected: all PASS.
- [ ] **Step 4: Commit** `perf: let the history detail query use the session and id indexes`

### Task 9: Batch historical duration lookups on PostgreSQL

**Files:**
- Modify: `…/store/JdbcDistributionStore.java` (`findHistoricalDurationsMs` through `retainObservation`)
- Test: `JdbcDistributionStorePostgresIT`, `JdbcDistributionStoreTest`

**Interfaces:**
- Produces (private):
  - `record HistoryRow(String candidateId, int candidateKind, long upperAt, int runAttempt, boolean localRun, String uniqueId, String className, String testName, boolean timed, BigDecimal totalMs, long lastRecordedAt)`
  - `HistoryPage applyHistoryPage(List<HistoryRow> rows, String key, PriorityQueue<DurationObservation> recent, int runLimit)`: the row loop moved out of `collectHistoryPage` unchanged. `collectHistoryPage` only reads a `ResultSet` into rows.
  - `HistoryPage` gains `int pageSize`, and the `do/while` compares `candidateCount` with `page.pageSize()`.
  - Package-private `Map<String, Long> findHistoricalDurationsMsPerKey(Collection<String>, int, String)`: today's loop, kept as the HSQLDB path and as the test oracle.

On PostgreSQL with `historyScope != null`, read page 1 for chunks of 500 distinct keys in one query: `FROM unnest(CAST(? AS varchar[])) AS k(key) CROSS JOIN LATERAL (<today's per-key query, page size HISTORY_PAGE_SIZE, no cursor>)`, ordered by `k.key` and then today's order. Apply each key's rows, and continue paging per key only where the continuation condition still holds. HSQLDB, and PostgreSQL without a scope, keep the per-key path.

- [ ] **Step 1: Write the failing differential test** `batchedHistoryMatchesPerKeyLookup` in the PostgreSQL IT. Seed with `Random(42)`: 1,200 keys, 0–40 sessions per key, recorded-at ties, local and remote rows, attempts 1–3, and blank legacy session ids. Then:
  ```java
  var keys = new ArrayList<>(allKeys); keys.add(allKeys.get(0)); keys.add("never-ran");
  assertThat(store.findHistoricalDurationsMs(keys, 10, scope))
      .isEqualTo(store.findHistoricalDurationsMsPerKey(keys, 10, scope))
      .doesNotContainKey("never-ran");
  ```
- [ ] **Step 2: Run the IT.** Expected: FAIL to compile.
- [ ] **Step 3: Refactor** into `HistoryRow` / `applyHistoryPage` / `findHistoricalDurationsMsPerKey` with no behavior change, then run `JdbcDistributionStoreTest`. Expected: all PASS.
- [ ] **Step 4: Implement the PostgreSQL batch path.**
- [ ] **Step 5: Run** the IT and the module tests. Expected: all PASS. Add a PostgreSQL copy of `shouldLookUpHistoryForManyKeysQuickly` and note its time beside Task 8's.
- [ ] **Step 6: Commit** `perf: batch historical duration lookups on PostgreSQL`

### Task 10: Read latest test status only for the top N tests

**Files:**
- Modify: `…/store/JdbcDistributionStore.java` (`listTestHistory`)
- Test: `JdbcDistributionStoreTest`, `JdbcDistributionStorePostgresIT`

Use one query. The aggregate CTE adds `MAX(recorded_at) AS last_at` and ends with `ORDER BY avg_ms DESC FETCH FIRST ? ROWS ONLY`, replacing `setMaxRows`. The outer select joins `scoped_tests` on the four group columns (null-safe `COALESCE(…,'')`) with `recorded_at = last_at`, and orders by the aggregate order and then `attempt, id`. Java keeps the last row per group. `latestStatusSql` and the `wanted` set go away.

- [ ] **Step 1: Write tests:**
  - `shouldPickLatestStatusByAttemptThenIdOnRecordedAtTies`: two rows at the same `recorded_at`, attempt 1 FAILED and attempt 2 PASSED, give PASSED. With the same attempt, id `"a"` FAILED and `"b"` PASSED give PASSED.
  - `shouldReturnOnlyTheSlowestTestsWithTheirLatestStatus`: 50 tests with distinct averages; `listTestHistory(5)` returns the 5 slowest, in descending order, each with its correct last status.
  - Extend `shouldSummarizeLargeTestHistoriesQuicklyWithTheLatestOutcomePerTest` with `listTestHistory(10)` timed against 500 ms.
- [ ] **Step 2: Run them.** Expected: PASS today (they pin behavior). Record the `listTestHistory(10)` time: the gain grows with history size, so the before and after times are the evidence.
- [ ] **Step 3: Implement the single query.**
- [ ] **Step 4: Run** the module tests, and the PostgreSQL IT with the tie test added. Expected: all PASS.
- [ ] **Step 5: Commit** `perf: summarize test history in one bounded query`

## Part B — Locks above the store

### Task 11: Gap-free SSE subscribe off the event loop

**Files:**
- Create: `…/coordinator/SseSubscriber.java`
- Modify: `…/coordinator/CoordinatorEventStreamHub.java` (`subscribeSession`, `subscribeGlobal`, `broadcastEvent`, `broadcast`)
- Modify: `…/coordinator/DistributionCoordinatorVerticle.java` (`handleSessionEvents`, `handleGlobalEvents`)
- Test: `…/coordinator/CoordinatorEventStreamHubTest.java` (new), `DistributionCoordinatorServerTest`

**Interfaces:**
- Produces (package-private):
  ```java
  final class SseSubscriber {
      SseSubscriber(HttpServerResponse response, long afterSequence);
      void offer(CoordinatorEvent event);     // live: write if sequence > lastSent; catching up: buffer
      void replayed(CoordinatorEvent event);  // write during replay if sequence > lastSent
      void goLive();                          // write buffered events with sequence > lastSent, in order, then switch to live
      boolean closed();
  }
  ```
  Each method synchronizes on the subscriber itself and never on the hub.

Subscribe sequence:
1. Under the hub lock, create the subscriber in catching-up mode and register it. This step is short.
2. With no hub lock held, replay from the store through `replayed`.
3. Call `goLive()`.

`publish` keeps its hub lock and calls `offer`. An event committed before registration is visible to the replay. An event published after it reaches the buffer. Overlap is dropped by `lastSent`. A buffered or live `session.completed` or `session.aborted` is written and then ends the response, as today. The verticle runs both subscribe calls in `vertx.executeBlocking(…, false)`.

- [ ] **Step 1: Write failing tests** in `CoordinatorEventStreamHubTest`, with an in-memory HSQLDB store and a fake `HttpServerResponse` that records writes:
  - `shouldStreamEveryEventOnceWhileSubscribingDuringPublishing`: a thread publishes 5,000 events while another subscribes with `afterSequence` = the sequence of the 100th event. The subscriber receives exactly the events after it, each once, in increasing sequence.
  - `shouldNotHoldTheHubLockWhileReplaying`: a store whose `replayEvents` blocks on a latch; while one subscribe is blocked there, `publish` on another thread completes within 1 s.
  - `shouldEndTheStreamAfterABufferedCompletion`: `session.completed` published during replay is written last, and the response is ended.
- [ ] **Step 2: Run** `./mvnw test -Dtest=CoordinatorEventStreamHubTest -pl tools/citrus-test-distribution-coordinator`. Expected: FAIL (`SseSubscriber` doesn't exist; today `publish` waits for the replay).
- [ ] **Step 3: Implement** `SseSubscriber`, the hub changes and the verticle change.
- [ ] **Step 4: Run** `CoordinatorEventStreamHubTest` and `DistributionCoordinatorServerTest`, including its SSE replay assertions. Expected: all PASS.
- [ ] **Step 5: Commit** `perf: replay SSE history off the event loop without holding the hub lock`

### Task 12: Order worker messages per connection, not globally

**Files:**
- Create: `…/coordinator/SerialBlockingQueue.java`
- Modify: `…/coordinator/DistributionCoordinatorVerticle.java`: `handleWorkerWebSocket` (message and close handlers), `respond`, `deleteRecord` and every `handle*` method that calls `vertx.executeBlocking(callable)` without `ordered`
- Test: `…/coordinator/SerialBlockingQueueTest.java` (new), `DistributionCoordinatorServerTest`

**Interfaces:**
- Produces (package-private):
  ```java
  final class SerialBlockingQueue {
      SerialBlockingQueue(Vertx vertx);
      /** Runs task on a worker thread after every earlier task of this queue has finished, whether it succeeded or failed. */
      <T> Future<T> submit(Callable<T> task);
  }
  ```
  Implement it as a future chain inside a synchronized `submit`: `Future<T> next = tail.transform(ignored -> vertx.executeBlocking(task, false)); tail = next; return next;`. `transform` runs whether the earlier task succeeded or failed, and returns the new task's own result. Don't use `eventually`: it returns the earlier future's result.

Each WebSocket connection gets one queue, shared by its message handler and its close handler. Every other `executeBlocking` in the verticle passes `false`. REST calls get their atomicity from the coordinator's monitor, not from Vert.x ordering.

- [ ] **Step 1: Write failing tests** in `SerialBlockingQueueTest`:
  - `runsTasksOfOneQueueInSubmissionOrder`: 1,000 tasks appending to a list come out in order.
  - `runsTwoQueuesInParallel`: a task on queue A blocks on a latch that only a task on queue B releases; both complete within 2 s.
  - `continuesAfterAFailedTask`: task 1 throws, task 2 still runs, and its future succeeds.
- [ ] **Step 2: Run** them. Expected: FAIL to compile.
- [ ] **Step 3: Implement** the queue, then the verticle changes.
- [ ] **Step 4: Add** `shouldServeSessionDetailWhileAWorkerMessageIsBlocked` to `DistributionCoordinatorServerTest`. Make the store passed to the server a wrapper whose `appendTestEvents` waits on a latch. Send one `TEST_EVENTS` message, and assert that `GET /api/v1/sessions/{id}` answers within 2 s while the latch is still closed. Before this task the GET would queue behind the blocked message. Before Task 13 it can still wait on the coordinator monitor, so leave this test `@Disabled("enabled by Task 13")` until Task 13.
- [ ] **Step 5: Run** `./mvnw test -pl tools/citrus-test-distribution-coordinator`. Expected: all PASS.
- [ ] **Step 6: Commit** `perf: order worker messages per connection instead of one global queue`

### Task 13: Serve reads without the coordinator lock

**Files:**
- Modify: `…/coordinator/SessionCoordinator.java`: `getSessionDetail`, `listWorkers`, `sampleUsageNow`, `listRegistrationKeys` and `getAgentPoolDetail`. (`queryHistoricalUsage` already reads the store outside the lock upstream.)
- Test: `SessionCoordinatorTest`, `DistributionCoordinatorServerTest`

Rules:
- `getSessionDetail` drops `synchronized`; it reads only the store.
- `listWorkers` reads `store.listWorkers()` without the lock, then takes the lock only to merge slots from `connectionsByWorker`.
- `sampleUsageNow` builds the sample under the lock and calls `store.recordUsageSample` after releasing it.
- `listRegistrationKeys` and `getAgentPoolDetail` copy their in-memory inputs under the lock and run their store reads after releasing it.

- [ ] **Step 1: Enable** `shouldServeSessionDetailWhileAWorkerMessageIsBlocked` from Task 12, and run it. Expected: FAIL (`getSessionDetail` waits on the monitor).
- [ ] **Step 2: Apply the rules.**
- [ ] **Step 3: Run** `./mvnw test -pl tools/citrus-test-distribution-coordinator`. Expected: all PASS.
- [ ] **Step 4: Commit** `perf: serve coordinator reads without the coordinator lock`

### Task 14: Background writers for worker status and running summaries

**Files:**
- Create: `…/coordinator/LatestValueWriter.java`
- Modify: `…/store/DistributionStore.java`, `…/store/JdbcDistributionStore.java` (new method)
- Modify: `…/coordinator/SessionCoordinator.java`: `persistWorker`, `resetPersistedWorker`, `refreshRunningSessionSummary`, `listWorkers`, `deleteWorker`, `completeSession`, `abortSession`, and a new `close()`
- Modify: `…/coordinator/DistributionCoordinatorServer.java` (close the coordinator's writers before `store.close()`)
- Test: `…/coordinator/LatestValueWriterTest.java` (new), `SessionCoordinatorTest`, `JdbcDistributionStoreTest`

**Interfaces:**
- Produces:
  ```java
  // DistributionStore: new method
  /** Updates the running summary only while the session is RUNNING. Returns whether a row changed. */
  boolean updateRunningSessionSummary(String sessionId, SessionSummary summary);

  final class LatestValueWriter<V> implements AutoCloseable {   // package-private
      LatestValueWriter(String threadName, BiConsumer<String, V> write);  // one daemon thread
      void submit(String key, V value);   // replaces any pending value for key
      Map<String, V> pending();           // snapshot of values not yet written
      void flush();                       // returns once everything submitted before the call is written
      void discard(String key);
      @Override void close();             // flush, then stop
  }
  ```
  ```java
  // SessionCoordinator: private
  private record WorkerUpdate(WorkerRecord row, boolean publish) {}
  private final LatestValueWriter<WorkerUpdate> workerWriter;
  private final LatestValueWriter<SessionSummary> summaryWriter;
  ```
- The writer drains pending values to `write` one key at a time. If a write fails, it logs a warning and keeps the value, unless a newer one has replaced it. It retries after 1 s. This replaces `persistWorker`'s `conn.updatePending` retry: a failed upsert or publish is retried as a whole, and repeating the upsert is harmless.

Coordinator wiring:
- Workers: `persistWorker` builds the row and sets `conn.lastPersisted` under the lock as today, then calls `workerWriter.submit(workerId, new WorkerUpdate(row, publish))`. The write function calls `store.upsertWorker` and then, if `publish`, `eventHub.publish("worker.updated", …)`. When values for the same key merge, `publish` is OR-ed.
- `listWorkers` overlays `workerWriter.pending()` on the store rows.
- `deleteWorker` calls `workerWriter.flush()` before `store.deleteOfflineWorker`. Both happen under the coordinator lock, and `submit` only happens under that lock, so the flush can't miss a later write.
- Running summaries: `refreshRunningSessionSummary` calls `summaryWriter.submit(sessionId, summary)`, which writes through `updateRunningSessionSummary`. `completeSession` and `abortSession` call `summaryWriter.discard(sessionId)` before finishing.

- [ ] **Step 1: Write failing tests:**
  - `LatestValueWriterTest.writesOnlyTheLatestValuePerKey`: submit 1,000 values for one key while the write function blocks on its first call. After releasing it and calling `flush()`, at most 2 writes happened, and the last one was value 1,000.
  - `LatestValueWriterTest.retriesAFailedWriteUnlessReplaced`
  - `LatestValueWriterTest.flushWaitsForEarlierSubmissions`
  - `JdbcDistributionStoreTest.shouldNotReopenAFinishedSession`: `updateRunningSessionSummary` on a PASSED session returns false and leaves the row unchanged.
  - `SessionCoordinatorTest.shouldNotResurrectADeletedWorker`: a worker goes offline, a status write is pending (a store wrapper blocks `upsertWorker`), and `deleteWorker` runs. After the writer drains, `listWorkers()` doesn't contain the worker.
  - `SessionCoordinatorTest.shouldListTheLatestWorkerStateBeforeItIsWritten`: with `upsertWorker` blocked, `listWorkers()` already shows the new state.
- [ ] **Step 2: Run** them. Expected: FAIL to compile.
- [ ] **Step 3: Implement** the writer, the store method and the coordinator wiring. `SessionCoordinator.close()` closes both writers.
- [ ] **Step 4: Run** `./mvnw test -pl tools/citrus-test-distribution-coordinator`. Tests that check a worker or summary row straight after a message may now see it later. In those tests only, call `coordinator.flushWritesForTest()`, a package-private method that flushes both writers, before the check. List every test changed this way in the commit message. Expected: all PASS.
- [ ] **Step 5: Commit** `perf: write worker status and running summaries off the coordinator lock`

### Task 15: Commit test-event batches outside the coordinator lock

**Files:**
- Modify: `…/coordinator/SessionCoordinator.java`: `handleWorkerMessage`, `handleTestEvents`, `completeSession`, `abortSession`, and `SessionRuntime`
- Modify: `…/coordinator/CoordinatorEventStreamHub.java`: `publishTestEvents`
- Modify: `…/store/JdbcDistributionStore.java`: `appendTestEvents`
- Create: `…/store/DuplicateDeliveryException.java`
- Test: `SessionCoordinatorTest`, `JdbcDistributionStoreTest`

**Interfaces:**
- Produces:
  - `public final class DuplicateDeliveryException extends IllegalStateException`. `appendTestEvents` throws it when the insert fails with SQLState `23505` on `idx_dist_events_delivery`.
  - `SessionRuntime.pendingResultBatches` (an `int`, guarded by the coordinator monitor).

`handleWorkerMessage` stops being `synchronized`. For any type other than `TEST_EVENT`/`TEST_EVENTS`, it runs today's body inside `synchronized (this)`. Test events run in three phases:
1. **Phase 1, under the lock.** Today's prelude (`expireWarning`, `lastHeartbeatAt`, `wasSilent`, `wasCancelling`), validation, and the non-live lookups. Build `writes` and `keys` as today, and if `session != null` and any write carries a result, increment `session.pendingResultBatches`. The `hasDelivery` check runs before phase 1, without the lock.
2. **Phase 2, no coordinator lock.** `eventHub.publishTestEvents(deliveryId, writes)`. On any exception, enter the lock, undo the increment, and call `notifyAll()`. Then, for `DuplicateDeliveryException`, ack and return; for anything else, rethrow, so the worker resends as it does today.
3. **Phase 3, under the lock.** Re-check that the attempt is still live (`partitions.get(pid) == runtime && acceptsAttempt(runtime, conn, attempt)`) and apply the in-memory effects only if it is. Apply `session.recordExecution` whenever `session != null`, as today. Decrement `pendingResultBatches` and call `notifyAll()`. Then `refreshRunningSessionSummary`, `persistWorker` if live, the ack, and the `wasSilent`/`wasCancelling` dispatch check.

`completeSession` and `abortSession`: after `requireSession`, loop `while (session.pendingResultBatches > 0 && waited < 30_000) wait(remaining)`. Past the deadline, log a warning naming the session and continue.

- [ ] **Step 1: Write failing tests:**
  - `JdbcDistributionStoreTest.shouldThrowDuplicateDeliveryForAReusedDeliveryId`: a second `appendTestEvents` with the same `deliveryId` throws `DuplicateDeliveryException`, and the row count is unchanged.
  - `SessionCoordinatorTest.shouldCountResultsCommittedBeforeCompletion`: a store wrapper blocks `appendTestEvents` on a latch after committing. Send a 2-result `TEST_EVENTS` from a live worker on one thread, call `completeSession` on another, and release the latch after 200 ms. The finished summary counts both results.
  - `SessionCoordinatorTest.shouldAckADuplicateDeliveryRacingOnTwoConnections`: the same worker id on two connections sends the same `deliveryId` at the same time (`CountDownLatch`). Both connections get `RESULT_ACK`, `listTestExecutions` has one row per result, and `session.recordExecution` ran once (check the summary's passed count).
  - `SessionCoordinatorTest.shouldHandleOtherWorkersWhileATestBatchIsBeingWritten`: while worker A's `appendTestEvents` is blocked, worker B's heartbeat completes within 1 s.
- [ ] **Step 2: Run** them. Expected: the first, third and fourth FAIL today. The second passes today, because the lock covers everything, and must keep passing.
- [ ] **Step 3: Implement** the exception, the three phases and the completion wait.
- [ ] **Step 4: Run** `./mvnw test -pl tools/citrus-test-distribution-coordinator`. Expected: all PASS.
- [ ] **Step 5: Commit** `perf: commit worker test events outside the coordinator lock`

### Task 16: Final verification and benchmark comparison

- [ ] **Step 1: Run** `./mvnw clean verify -pl tools/citrus-test-distribution-coordinator -am` with Docker running. Expected: BUILD SUCCESS, with `JdbcDistributionStorePostgresIT` and `CoordinatorThroughputIT` run, not skipped.
- [ ] **Step 2: Run** `./mvnw verify -pl tools/citrus-test-distribution,tools/citrus-test-distribution-worker`. Expected: BUILD SUCCESS.
- [ ] **Step 3: Run** `CoordinatorThroughputIT` three times and take the medians.
- [ ] **Step 4: Write the PR summary:** a table of baseline vs final for `eventsPerSec`, `readP95Ms` and `readMaxMs` per store, the before and after times from Tasks 8, 9 and 10, and the out-of-scope items from Global Constraints.
