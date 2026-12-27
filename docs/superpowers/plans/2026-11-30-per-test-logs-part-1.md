# Per-test Logs (Part 1) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Every remotely executed test gets its own output in the Surefire reports, failed tests get a trimmed copy in
the coordinator UI, and coordinator blob uploads and SSE streams stop holding unbounded memory.

**Architecture:** The forked test JVM redirects `System.out`/`System.err` into a per-batch gzip log of tagged records
(one entry per test, class or partition) and carries a 64 KiB head/tail copy of a failed test's output in its result
event. The worker uploads the log once as a session-scoped blob; the coordinator streams it to disk and saves only
failure output, in its own table. The build downloads the blob, indexes it into a spool file, and prints each test's
output into Surefire while replaying it.

**Tech Stack:** Java 21, JUnit Platform launcher API, Vert.x 5 (coordinator), plain JDBC (HSQLDB 2.7 / PostgreSQL 16),
Jackson 3 (`tools.jackson`, annotations from `com.fasterxml.jackson.annotation`), JUnit Jupiter + AssertJ, plain JS UI.

**Spec:** `docs/superpowers/specs/2026-11-29-per-test-logs-part-1-design.md`

**Base:** `origin/incubator/test-distribution` at `4d75f4b`.

## Global Constraints

- Per-test cap 1 MiB (first 768 KiB written through, last 256 KiB kept in a ring, one gap record between).
- Per-batch log blob cap 50 MiB compressed; past it no more output is written and one batch-limit record is added.
- Failure output per failed test: first 32 KiB + last 32 KiB (64 KiB); budget 1 MiB per batch and per local module run.
- Log blob upload: 30 s timeout, no missing-digest check, empty logs not uploaded; any failure → batch completes without logs.
- Coordinator blob upload limit stays 256 MiB (`MAX_BODY_BYTES`); log blobs are refused above 64 MiB.
- SSE: at most 1 MiB written-but-unflushed per client, live and during replay; then disconnect, log, count.
- Failure output never appears in `dist_events.event_json`, `dist_test_executions`, SSE frames or `SessionDetailResponse`.
- Setting `citrus.test.distribution.output.capture` / `CITRUS_DIST_OUTPUT_CAPTURE`: `ALL` (default), `FAILED`, `NONE`.
- AUTO note text, verbatim: `output capture is not available for tests run inside the worker (forkMode=AUTO)`.
- Gzip level `Deflater.BEST_SPEED`. Schema changes additive (`CREATE TABLE IF NOT EXISTS`). New `DistributionStore`
  methods are `default` methods. New JSON fields are `@JsonInclude(NON_NULL)` so existing events keep their size.
- Every new Java file carries the Apache 2.0 header used across the repo.

## Review Focus

1. **Parallel tests in one batch** (`junit.jupiter.execution.parallel.enabled=true`): each test's output must contain only its own lines. → Task 4 `parallelTestsDoNotMixOutput`.
2. **Child JVM dies mid-test** (`System.exit`, `Runtime.halt`, OOM): the unfinished gzip must still yield every complete entry before the crash, and the batch must complete. → Task 2 `readsTruncatedLogUpToLastCompleteRecord`, Task 5 `uploadsPartialLogAfterCrash`.
3. **Hostile bytes in output** (`]]>`, NUL/control chars, invalid UTF-8): reports must stay well-formed XML. → Task 11 `escapesCdataTerminatorAndInvalidXmlChars`.
4. **Retried or requeued attempt:** only the completing attempt's blob is replayed; abandoned attempts' blobs are deleted with the session. → Task 10 `replaysOnlyCompletingAttemptLogs`.
5. **Blob gone on reconnect** (404 on download): tests replay without output, the build does not fail. → Task 10 `missingLogBlobReplaysWithoutOutput`.

---

### Task 1: Protocol models, payload fields and setting

**Files:**
- Create (done, uncommitted): `tools/citrus-test-distribution-protocol/src/main/java/org/citrusframework/distribution/model/{TestOutputState,TestFailureKind,OutputChunk,FailureOutput,TestLogRecord}.java`
- Modify: `.../model/WorkerTestEventPayload.java`, `.../model/PartitionCompletedPayload.java`, `.../config/DistributionSettings.java`
- Test: `tools/citrus-test-distribution-protocol/src/test/java/org/citrusframework/distribution/model/ProtocolModelSerializationTest.java`

**Interfaces:**
- Produces: `enum TestOutputState {CAPTURED, EMPTY, BUDGET_EXCEEDED, NOT_CAPTURED_IN_WORKER, DISABLED}`; `enum TestFailureKind {ASSERTION, ERROR; static of(Throwable)}`; `record OutputChunk(String stream, String text, Long droppedBytes)` with `OUT/ERR/GAP`, `out()`, `err()`, `gap()`; `record FailureOutput(TestOutputState state, List<OutputChunk> chunks, long totalBytes, long keptBytes, boolean truncated)`, `FailureOutput.of(state)`; `record TestLogRecord(String executionId, TestOutputState state, long totalBytes, long keptBytes, boolean truncated, String reportFile, List<OutputChunk> chunks)` with `summary()`, `reportFileOf(className)`.
- `WorkerTestEventPayload` gains trailing `TestFailureKind failureKind, FailureOutput output` (NON_NULL) plus a `withoutOutput()` copy; the 12-arg and 11-arg constructors stay.
- `PartitionCompletedPayload` gains trailing `ArtifactRef testLogs, TestOutputState outputCapture` (NON_NULL); the 7-arg constructor stays.
- `DistributionSettings.OUTPUT_CAPTURE_PROPERTY = "citrus.test.distribution.output.capture"`, `OUTPUT_CAPTURE_ENV = "CITRUS_DIST_OUTPUT_CAPTURE"`, `enum OutputCaptureMode {ALL, FAILED, NONE}`, `parseOutputCaptureMode(String)` defaulting to `ALL`, `getOutputCaptureMode()`.

- [ ] **Step 1: Write failing tests** in `ProtocolModelSerializationTest`:
  - `eventWithoutOutputSerializesWithoutNewFields`: JSON of a 12-arg event contains neither `"output"` nor `"failureKind"`.
  - `failureOutputRoundTrips`: event with `FailureOutput(CAPTURED, [out("a\n"), gap(10), err("b\n")], 14, 4, true)` and `failureKind=ERROR` survives `toJson`/`fromJson` equal; `withoutOutput().output()` is null and other fields equal.
  - `completedPayloadCarriesTestLogs`: round trip keeps `testLogs` and `outputCapture=NOT_CAPTURED_IN_WORKER`.
  - `outputCaptureModeDefaultsToAll`: `parseOutputCaptureMode(null) == ALL`, `"failed"` → `FAILED`, `"x"` throws `IllegalArgumentException`.
- [ ] **Step 2:** Run `./mvnw -q test -pl tools/citrus-test-distribution-protocol -Dtest=ProtocolModelSerializationTest` — expect compilation failure.
- [ ] **Step 3:** Add the fields, constructors and setting above.
- [ ] **Step 4:** Re-run — PASS. Then `./mvnw -q install -DskipTests -pl tools/citrus-test-distribution-protocol` so dependants compile.
- [ ] **Step 5:** Commit `feat(protocol): add per-test output models and capture setting`.

### Task 2: Log blob format, writer and reader

**Files:**
- Create: `tools/citrus-test-distribution-protocol/src/main/java/org/citrusframework/distribution/logs/{TestLogFormat,TestLogWriter,TestLogReader}.java`
- Test: `tools/citrus-test-distribution-protocol/src/test/java/org/citrusframework/distribution/logs/TestLogWriterReaderTest.java`

**Interfaces:**
- Format (`TestLogFormat`): gzip(`BEST_SPEED`) of `DataOutputStream` records, magic `"CTL1"` first. Record tags: `'E'` entry (int id, byte kind `TEST|CLASS|PARTITION`, UTF key, UTF className, UTF name), `'O'`/`'R'` chunk (int id, int len, bytes) for stdout/stderr, `'G'` gap (int id, long droppedBytes), `'F'` entry finished (int id, long totalBytes), `'L'` batch limit reached (long droppedBytes so far). Keys: test → JUnit unique id; class → class name; partition → `""`.
- `TestLogWriter implements Closeable`: `TestLogWriter(Path file, OutputCaptureMode mode, long perEntryCap, long batchCap)`; `int open(EntryKind kind, String key, String className, String name)`; `void write(int entry, boolean stderr, byte[] b, int off, int len)`; `void finish(int entry, boolean failed)`; `boolean hasOutput()`; `close()` deletes the file when nothing was written. Coalesces per entry up to 8 KiB until the stream changes or another entry flushes. `FAILED` mode spools each entry to a temp file next to `file` and appends it on `finish(id, true)`, deletes it otherwise. Constants `PER_ENTRY_CAP = 1 MiB`, `TAIL_BYTES = 256 KiB`, `BATCH_CAP = 50 MiB`.
- `TestLogReader implements Closeable`: `static TestLogReader index(Path gzFile, Path spoolDir)` — one pass, chunks copied to an uncompressed spool file, in-memory index only; tolerant to `EOFException`/`ZipException` at the end. `Optional<Entry> test(String uniqueId)`, `Optional<Entry> classEntry(String className)`, `Optional<Entry> partitionEntry()`, `boolean batchLimitReached()`. `Entry.copyTo(OutputStream out, OutputStream err)` streams segments in order and writes gap notes as `[output truncated, N bytes dropped]` on out; `Entry.text(boolean stderr)` returns one stream as a String (for the report writer).

- [ ] **Step 1: Write failing tests:**
  - `roundTripsTwoInterleavedTests`: writes for entries A and B interleave; `test(A).text(false)` equals A's bytes only.
  - `keepsHeadAndTailOfOversizedTest`: 3 MiB written to one entry with caps (1 MiB, 256 KiB) → text starts with the first 768 KiB, ends with the last 256 KiB, contains `[output truncated, 2097152 bytes dropped]`.
  - `stopsAtBatchCapAndRecordsIt`: batch cap 64 KiB with incompressible random output → `batchLimitReached()` true, gzip file ≤ cap + 16 KiB.
  - `emptyLogDeletesFile`: open/finish without writes, `close()` → file absent, `hasOutput()` false.
  - `failedModeKeepsOnlyFailedTests`: two entries, one finished failed → reader has only the failed one.
  - `readsTruncatedLogUpToLastCompleteRecord` (Review Focus 2): copy the file cut 100 bytes short of its end → `index()` succeeds and returns the entries completed before the cut.
- [ ] **Step 2:** Run `./mvnw -q test -pl tools/citrus-test-distribution-protocol -Dtest=TestLogWriterReaderTest` — compile failure.
- [ ] **Step 3:** Implement. Ring buffer: deque of `(stderr, byte[])` capped at `TAIL_BYTES`, allocated only once an entry passes the head size; trim the oldest chunk partially on overflow. Count compressed bytes with a counting stream under the `GZIPOutputStream` to enforce the batch cap.
- [ ] **Step 4:** Re-run — PASS.
- [ ] **Step 5:** Commit `feat(protocol): per-batch test log writer and streaming reader`.

### Task 3: Failure output collector and budget

**Files:**
- Create: `.../distribution/logs/{FailureOutputCollector,FailureOutputBudget}.java`
- Test: `.../logs/FailureOutputCollectorTest.java`

**Interfaces:**
- `FailureOutputCollector`: `FailureOutputCollector(int headBytes, int tailBytes)` (32 KiB each); `void write(boolean stderr, byte[] b, int off, int len)`; `FailureOutput toFailureOutput()` → `EMPTY` when nothing written, else `CAPTURED` with chunks (adjacent same-stream bytes merged, one `GAP` when truncated), `totalBytes`, `keptBytes`, `truncated`. Bytes decoded UTF-8 with replacement.
- `FailureOutputBudget`: `FailureOutputBudget(long bytes)` (1 MiB); `FailureOutput claim(FailureOutput output)` returns it unchanged while `keptBytes` fits, else `FailureOutput.of(BUDGET_EXCEEDED)`; thread-safe.

- [ ] **Step 1: Write failing tests:** `emptyCollectorReportsEmpty`; `keepsStreamsInPrintOrder` (out "a", err "b", out "c" → three chunks OUT/ERR/OUT); `trimsTo32KiBHeadAndTail` (200 KiB written → keptBytes 65536, truncated, gap droppedBytes 139264); `budgetStopsAfterOneMiB` (17 claims of 64 KiB → 16 CAPTURED, 17th BUDGET_EXCEEDED).
- [ ] **Step 2:** Run `-Dtest=FailureOutputCollectorTest` — fails.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run — PASS.
- [ ] **Step 5:** Commit `feat(protocol): trimmed failure output with per-batch budget`.

### Task 4: Output capture in the test JVM

**Files:**
- Create: `.../distribution/logs/TestOutputCapture.java`
- Test: `.../logs/TestOutputCaptureTest.java`

**Interfaces:**
- Consumes: `TestLogWriter`, `FailureOutputCollector`, `FailureOutputBudget`.
- Produces: `static TestOutputCapture install(TestLogWriter writer, OutputCaptureMode mode, PrintStream forwardStderr)` — replaces `System.out`/`System.err`; stdout is not forwarded, stderr is also written to `forwardStderr`. `void testStarted(String uniqueId, String className, String displayName)` and `void classStarted(String className)` bind the current thread (inheritable). `FailureOutput testFinished(String uniqueId, boolean failed)` — returns `null` when passed, else the budget-claimed collector output. `FailureOutput classFinished(String className, boolean failed)`. `close()` restores the original streams and closes the writer. Attribution for an unbound thread: the single running test, else the class bound on that thread, else the partition entry.
- Interface `TestOutputHooks` (same package) with those four methods and a `NONE` no-op, so `PartitionJUnitLauncher` depends on the interface only.

- [ ] **Step 1: Write failing tests:** `capturesPrintlnPerTest`; `stderrIsForwardedStdoutIsNot` (forward stream receives only the err line); `outputBetweenTestsGoesToClass`; `backgroundThreadAfterTestEndsGoesToClass`; `parallelTestsDoNotMixOutput` (Review Focus 1: 8 threads, each bound to its own test, 1000 lines each → each test text has exactly its 1000 lines); `failedTestReturnsTrimmedOutput`.
- [ ] **Step 2:** Run `-Dtest=TestOutputCaptureTest` — fails.
- [ ] **Step 3:** Implement with a `PrintStream(new OutputStream{...}, true, UTF-8)` per stream that resolves the entry per write.
- [ ] **Step 4:** Run — PASS; `./mvnw -q install -DskipTests -pl tools/citrus-test-distribution-protocol`.
- [ ] **Step 5:** Commit `feat(protocol): attribute captured output to the running test`.

### Task 5: Worker capture, upload and AUTO state

**Files:**
- Modify: `tools/citrus-test-distribution-worker/src/main/java/org/citrusframework/distribution/worker/{PartitionJUnitLauncher,ForkedPartitionMain,ForkedPartitionRunner,CoordinatorBlobClient,IsolatedPartitionRunner,DistributionWorkerClient}.java`
- Test: `.../worker/ForkedPartitionRunnerTest.java`, `.../worker/PartitionJUnitLauncherAndCwdGuardTest.java`

**Interfaces:**
- Consumes: Task 1 fields, Task 4 `TestOutputHooks`/`TestOutputCapture`.
- `PartitionJUnitLauncher.executeWorkUnits(..., Consumer<WorkerTestEventPayload> eventSink, TestOutputHooks hooks)` overload; the existing signature delegates with `TestOutputHooks.NONE`. Listener calls `testStarted`/`classStarted` in `executionStarted`, `testFinished`/`classFinished` in `executionFinished` before emitting the event, and sets `failureKind = TestFailureKind.of(throwable)` and `output` on FAILED events.
- `ForkRequest` gains `String testLogFile, String outputCapture`.
- `CoordinatorBlobClient.uploadTestLog(String sessionId, Path file) : ArtifactRef` → `PUT /api/v1/sessions/{sid}/test-log-blobs/{sha256}`, timeout 30 s, kind `REGULAR_FILE`, name `test-logs.gz`.
- `PartitionExecutionResult` gains `ArtifactRef testLogs, TestOutputState outputCapture`; `DistributionWorkerClient` copies both into `PartitionCompletedPayload`.
- Mode comes from `assignment.systemProperties().get(OUTPUT_CAPTURE_PROPERTY)`; in-process runs report `NOT_CAPTURED_IN_WORKER` unless mode is `NONE` (`DISABLED`).
- Failed-test events always carry an `output` object: under mode `NONE` it is `FailureOutput.of(DISABLED)`, for in-process (AUTO) runs `FailureOutput.of(NOT_CAPTURED_IN_WORKER)` (ledger ruling R1). Add test `inProcessFailedTestCarriesNotCapturedState`.

- [ ] **Step 1: Write failing tests** in `ForkedPartitionRunnerTest` (it already runs a real child JVM against a stub coordinator; extend the stub to accept the log PUT):
  - `uploadsOneLogBlobPerBatch`: two tests printing `"hello-A"` / `"hello-B"` → one PUT whose body, read with `TestLogReader`, has both tests with their own text; result `testLogs` sha matches; local log file gone.
  - `failedTestEventCarriesTrimmedOutput`: failing test printing `"boom-context"` → FAILED event `output.state == CAPTURED`, text contains it, `failureKind == ASSERTION`; a test throwing `IllegalStateException` → `ERROR`.
  - `uploadFailureCompletesWithoutLogs`: stub answers 500 → result success unchanged, `testLogs == null`.
  - `uploadsPartialLogAfterCrash` (Review Focus 2): test prints then `Runtime.getRuntime().halt(1)` → crash result, and the uploaded blob contains the printed line.
  - `noLogWhenCaptureNone`: mode `NONE` → no PUT, `outputCapture == DISABLED`.
  - In `PartitionJUnitLauncherAndCwdGuardTest`: `inProcessRunReportsNotCapturedInWorker`.
- [ ] **Step 2:** Run `./mvnw -q test -pl tools/citrus-test-distribution-worker -Dtest='ForkedPartitionRunnerTest,PartitionJUnitLauncherAndCwdGuardTest'` — fails.
- [ ] **Step 3:** Implement: log file at `<partitionRoot>/logs/test-output.gz`; upload after `awaitExit`/`killAll` on every path that reached launch (success, failed summary, crash), catching every exception; delete the file afterwards.
- [ ] **Step 4:** Run — PASS, then the whole worker module `./mvnw -q test -pl tools/citrus-test-distribution-worker`.
- [ ] **Step 5:** Commit `feat(worker): capture per-test output and upload one log blob per batch`.

### Task 6: Coordinator streaming blob upload (P1)

**Files:**
- Create: `tools/citrus-test-distribution-coordinator/src/main/java/org/citrusframework/distribution/coordinator/StreamingBlobUpload.java`
- Modify: `.../coordinator/DistributionCoordinatorVerticle.java`, `tools/citrus-test-distribution-protocol/.../cache/BlobCacheDirectory.java`
- Test: `.../coordinator/DistributionCoordinatorServerTest.java`

**Interfaces:**
- `StreamingBlobUpload.receive(Vertx vertx, RoutingContext ctx, String expectedSha256, long maxBytes, Callable<Path> tempFile) : Future<Path>` — pauses the request, opens the temp file off the event loop, pipes chunks into an `AsyncFile` with back-pressure while updating a `MessageDigest`, fails with `IllegalArgumentException` on size overrun (413) or digest mismatch (400) and deletes the temp file on every failure.
- `BlobCacheDirectory.moveVerifiedTempBlob(String sha256, Path tempFile) : Path` — moves into place without re-hashing (caller verified).
- Routes `PUT /api/v1/cache/blobs/:sha256` (and Task 7's log route) are registered after auth and **before** the `/api/*` `BodyHandler`.

- [ ] **Step 1: Write failing tests:** `putBlobStreamsToDisk` (8 MiB random body → 201, stored bytes equal); `putBlobRejectsDigestMismatch` (400, no blob, no temp file left in `<cacheDir>/tmp`); `putBlobRejectsOversizedBody` (verticle constructed with a 1 MiB limit for the test, 2 MiB body → 413, no temp file).
- [ ] **Step 2:** Run `./mvnw -q test -pl tools/citrus-test-distribution-coordinator -Dtest=DistributionCoordinatorServerTest` — fails.
- [ ] **Step 3:** Implement; make the limit a package-private constructor parameter defaulting to `MAX_BODY_BYTES`.
- [ ] **Step 4:** Run — PASS.
- [ ] **Step 5:** Commit `fix(coordinator): stream blob uploads to disk`.

### Task 7: Coordinator log blob store and routes (P5, P7)

**Files:**
- Create: `.../coordinator/TestLogBlobStore.java`
- Modify: `.../coordinator/{DistributionCoordinatorVerticle,DistributionCoordinatorServer,SessionCoordinator}.java`
- Test: `.../coordinator/TestLogBlobStoreTest.java`, `DistributionCoordinatorServerTest.java`

**Interfaces:**
- `TestLogBlobStore(Path root)` where root = `<cacheDir>/test-logs`: `Path newTempFile(String sessionId)`, `Path store(String sessionId, String sha256, Path verifiedTemp)`, `Optional<Path> find(String sessionId, String sha256)`, `boolean delete(String sessionId, String sha256)`, `void deleteSession(String sessionId)`, `void sweep(Predicate<String> sessionRunning)`. Session ids validated (`[A-Za-z0-9._-]{1,64}`).
- Routes: `PUT|GET|DELETE /api/v1/sessions/:sessionId/test-log-blobs/:sha256` (PUT limit 64 MiB, via Task 6).
- Cleanup: `SessionCoordinator` gets an `Consumer<String> sessionFinishedListener` invoked after a session completes, aborts or is deleted → `deleteSession`; `DistributionCoordinatorServer.start()` runs `sweep` for sessions not `RUNNING`.
- `SessionCoordinator.completePartition` adds `testLogs` (the `ArtifactRef`) and `outputCapture` to the `partition.completed` event data when the payload has them (ledger ruling R2). Add test `partitionCompletedEventCarriesTestLogs`.

- [ ] **Step 1: Write failing tests:** `TestLogBlobStoreTest.storesFindsAndDeletes`, `rejectsPathTraversalSessionId` (`"../x"` → `IllegalArgumentException`), `sweepKeepsRunningSessions`; server test `logBlobUploadDownloadDelete` (PUT 201, GET same bytes, DELETE 204, GET 404) and `logBlobsDeletedWhenSessionCompletes`.
- [ ] **Step 2:** Run `-Dtest='TestLogBlobStoreTest,DistributionCoordinatorServerTest'` — fails.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run — PASS.
- [ ] **Step 5:** Commit `feat(coordinator): session-scoped test log blobs`.

### Task 8: Failure output table, REST, and stripping from events (P2, P3, P8)

**Files:**
- Modify: `.../store/{DistributionStore,JdbcDistributionStore}.java`, `.../coordinator/{SessionCoordinator,DistributionCoordinatorVerticle}.java`
- Test: `.../store/JdbcDistributionStoreTest.java`, `.../coordinator/SessionCoordinatorTest.java`, `DistributionCoordinatorServerTest.java`

**Interfaces:**
- Table `dist_test_failure_output (execution_id VARCHAR(64) PRIMARY KEY, session_id VARCHAR(64) NOT NULL, state VARCHAR(32) NOT NULL, total_bytes BIGINT, kept_bytes BIGINT, truncated BOOLEAN, report_file VARCHAR(600), output_gz <binary>)` + index on `session_id`; binary type `BYTEA` (PostgreSQL) / `VARBINARY(4194304)` (HSQLDB) via `resolveBinaryType(jdbcUrl)`. Added to `deleteFinishedSessions`.
- `record TestEventWrite(CoordinatorEvent event, TestExecutionRecord result, FailureOutput output)` with the old 2-arg constructor kept; `appendTestEvents` inserts the output row in the same transaction. `appendEvent(event, deliveryId, result, partitions, FailureOutput output)` default overload (local tests).
- `List<TestLogRecord> listTestLogs(String sessionId)` (summaries, no blob read) and `Optional<TestLogRecord> findTestLog(String sessionId, String executionId)` — default methods returning empty.
- `SessionCoordinator`: event data built from `event.withoutOutput()`; output passed to the write only when `status == FAILED`. `reportLocalTests` does the same.
- REST: `GET /api/v1/sessions/:sessionId/test-logs` → summaries; `GET /api/v1/sessions/:sessionId/test-logs/:executionId` → full record or 404. Both off the coordinator lock (`unordered`).

- [ ] **Step 1: Write failing tests:**
  - Store: `savesFailureOutputCompressedAndDeletesWithSession`; `listTestLogsReturnsSummariesWithoutChunks`.
  - Coordinator: `failureOutputNeverReachesEventHistory` — after a FAILED event with 10 KiB output, every replayed event's JSON lacks `"output"` and the `TestExecutionRecord` has no output; `findTestLog` returns the chunks. `passedTestOutputIsNotStored`. `localFailedTestOutputIsStored`.
  - Server: `testLogsRestEndpoints` (list then detail, 404 for unknown id).
- [ ] **Step 2:** Run `-Dtest='JdbcDistributionStoreTest,SessionCoordinatorTest,DistributionCoordinatorServerTest'` — fails.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run — PASS. PostgreSQL IT (`JdbcDistributionStorePostgresIT`) if Docker is available.
- [ ] **Step 5:** Commit `feat(coordinator): save failed tests' output in its own table`.

### Task 9: Bounded SSE streams and WebSocket sizes (P9)

**Files:**
- Modify: `.../coordinator/{SseSubscriber,CoordinatorEventStreamHub,DistributionCoordinatorVerticle}.java`
- Test: `.../coordinator/CoordinatorEventStreamHubTest.java`

**Interfaces:**
- `SseSubscriber.MAX_UNSENT_BYTES = 1 MiB`; unsent = bytes written minus bytes whose write future completed. Live write past the limit → `close()` + `CoordinatorEventStreamHub.slowClientDisconnects` (`LongAdder`, getter `slowClientDisconnects()`) + WARN log. `replayed()` waits up to 10 s for unsent to drop below the limit, then disconnects. The catch-up buffer (`buffer` deque) is limited to the same byte count.
- HTTP server options: `maxWebSocketFrameSize = maxWebSocketMessageSize = 2 MiB`.
- Update the stale "64 KiB WebSocket frame" comment at `ForkedPartitionRunner.EVENT_BATCH_BYTES` (worker), and add `failedEventWithFullOutputPassesWebSocket` in `DistributionCoordinatorServerTest`: a worker WebSocket message carrying one FAILED event whose `output` holds 64 KiB of text (with characters that JSON-escape, e.g. `\u0001`) is accepted and the connection stays open (ledger ruling R10).

- [ ] **Step 1: Write failing tests** with a fake `HttpServerResponse` whose write futures stay pending: `liveClientBeyondOneMiBIsDisconnected` (counter 1, response ended); `catchUpBufferBeyondOneMiBDisconnects`; `drainingClientStaysConnected` (futures completed → 5 MiB written, still open); `reconnectResumesAfterLastEvent` (sequences continue from Last-Event-ID without gaps).
- [ ] **Step 2:** Run `-Dtest=CoordinatorEventStreamHubTest` — fails.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run — PASS, then the whole coordinator module.
- [ ] **Step 5:** Commit `fix(coordinator): disconnect SSE clients that fall 1 MiB behind`.

### Task 10: Build side download, index and replay (P6)

**Files:**
- Modify: `tools/citrus-test-distribution/src/main/java/org/citrusframework/distribution/junit/{DistributedLauncher,RemoteResultReplayer,CoordinatorHttpClient}.java`
- Test: `.../junit/RemoteResultReplayerTest.java`, `.../junit/DistributedLauncherTest.java`

**Interfaces:**
- `CoordinatorHttpClient.downloadTestLog(String sessionId, String sha256, Path target) : boolean` (false on 404) and `deleteTestLog(sessionId, sha256)` (best effort).
- `RemoteResultReplayer.complete(String partitionId, int attempt, Collection<String> unitKeys, PartitionLogs logs)`; `record PartitionLogs(TestLogReader reader, TestOutputState state)` with `NONE`. During replay of a test: after `start(id)`, `entry.copyTo(System.out, System.err)`, then `executionFinished`. A class entry is printed once, before that class's first replayed test. State `NOT_CAPTURED_IN_WORKER` prints the AUTO note (Global Constraints) to `System.out` per test.
- `DistributedLauncher` on `partition.completed`: download into a temp dir under `java.io.tmpdir`, delete on the coordinator, `TestLogReader.index`, pass to `complete`, close the reader after replay unless the report writer needs it (Task 11). Any exception → `PartitionLogs.NONE` and a WARNING log.
- `DistributedLauncher` puts `DistributionSettings.OUTPUT_CAPTURE_PROPERTY` = `getOutputCaptureMode().name()` into the submitted partition properties after the host-property filter, which drops every `citrus.test.distribution.*` key (ledger ruling R3). Add test `submitsOutputCaptureModeToWorkers`.

- [ ] **Step 1: Write failing tests:**
  - `replaysTestOutputBetweenStartAndFinish` — recording listener plus `System.setOut` capture: the test's text is printed after `executionStarted` and before `executionFinished`.
  - `printsClassOutputOncePerClass`.
  - `replaysOnlyCompletingAttemptLogs` (Review Focus 4): attempt 1 abandoned, attempt 2 completes with logs → only attempt 2 text printed.
  - `printsAutoForkModeNote`.
  - `DistributedLauncherTest.missingLogBlobReplaysWithoutOutput` (Review Focus 5): stub coordinator answers 404 for the log blob → tests reported, build passes.
- [ ] **Step 2:** Run `./mvnw -q test -pl tools/citrus-test-distribution -Dtest='RemoteResultReplayerTest,DistributedLauncherTest'` — fails.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run — PASS.
- [ ] **Step 5:** Commit `feat(launcher): replay remote test output into Surefire`.

### Task 11: Report writer output and errors

**Files:**
- Modify: `.../junit/SurefireReportWriter.java`, `DistributedLauncher.java` (keep readers open until `writeReports`, then close)
- Test: create `.../junit/SurefireReportWriterTest.java`

**Interfaces:**
- `record(WorkerTestEventPayload event, TestLogReader.Entry output)`; existing `record(event)` delegates with `null`. Also `recordNote(event, String note)` for the AUTO note.
- Failed events with `failureKind == ERROR` (or, when null, a stack trace whose first line's class name does not end in `AssertionError`/`AssertionFailedError`/`ComparisonFailure`/`MultipleFailuresError`) are written as `<error>` and counted in `errors=`; `failures=` counts the rest.
- `<system-out>`/`<system-err>` CDATA, `]]>` split as `]]]]><![CDATA[>`, characters illegal in XML 1.0 replaced by `�`.

- [ ] **Step 1: Write failing tests:** `writesSystemOutAndSystemErr`; `countsUnexpectedExceptionAsError` (`errors="1" failures="1"`); `escapesCdataTerminatorAndInvalidXmlChars` (Review Focus 3: output `"a]]>b\u0000c"` → document parses with `DocumentBuilderFactory`, text `"a]]>b�c"`).
- [ ] **Step 2:** Run `-Dtest=SurefireReportWriterTest` — fails.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run — PASS.
- [ ] **Step 5:** Commit `feat(launcher): report output and errors in Surefire XML`.

### Task 12: Failure output for tests run on the build machine

**Files:**
- Create: `.../junit/LocalOutputTee.java`
- Modify: `.../junit/LocalFallbackExecutor.java`
- Test: `.../junit/LocalOutputTeeTest.java`

**Interfaces:**
- `LocalOutputTee implements AutoCloseable`: `static LocalOutputTee install(OutputCaptureMode mode)` wraps `System.out`/`System.err` so everything still reaches the originals and a `FailureOutputCollector` per running test (thread-bound); `testStarted(uniqueId)`, `FailureOutput testFinished(uniqueId, boolean failed)` (budget 1 MiB per install); `close()` restores the originals. Mode `NONE` installs nothing and returns `DISABLED` for failures.
- `LocalFallbackExecutor.collectExecutions` installs one tee per local run and sets `output` and `failureKind` on FAILED results.

- [ ] **Step 1: Write failing tests:** `forwardsEverythingToOriginalStreams`; `failedLocalTestCarriesTrimmedOutput`; `passedLocalTestCarriesNoOutput`; `restoresStreamsOnClose`.
- [ ] **Step 2:** Run `-Dtest=LocalOutputTeeTest` — fails.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run — PASS, then the whole launcher module `./mvnw -q test -pl tools/citrus-test-distribution`.
- [ ] **Step 5:** Commit `feat(launcher): send failed local tests' output to the coordinator`.

### Task 13: UI Logs tab

Delegated to a separate agent against the REST contract of Task 8 (`TestLogRecord` JSON). Files: `tools/citrus-test-distribution-ui/src/main/resources/META-INF/resources/dist-ui/{app.js,styles.css}`, `DistributionUiResourcesTest.java`. Acceptance: every item of the spec's "Logs tab: UI and UX" section; `./mvnw -q test -pl tools/citrus-test-distribution-ui` passes; manual check in the browser against a coordinator holding one CAPTURED, one BUDGET_EXCEEDED and one 404 execution.

- [ ] Review the agent's diff against the spec section, run the UI module tests, check in the browser, commit `feat(ui): logs tab for failed tests`.

### Task 14: Documentation and full verification

**Files:** `src/manual/tools-test-distribution.adoc`

- [ ] **Step 1:** Document per-test output (what is captured, caps, `citrus.test.distribution.output.capture`, AUTO limitation, Logs tab, coordinator disk use).
- [ ] **Step 2:** Run `./mvnw -q install -pl tools/citrus-test-distribution-protocol,tools/citrus-test-distribution-worker,tools/citrus-test-distribution-coordinator,tools/citrus-test-distribution,tools/citrus-test-distribution-ui,tools/maven/citrus-test-distribution-maven-extension` — all tests pass.
- [ ] **Step 3:** Record that the release-gate measurements (spec "Release gate") still need a large suite with real workers; they are not part of this branch's automated checks.
- [ ] **Step 4:** Commit `docs: per-test logs in the test distribution manual`.
