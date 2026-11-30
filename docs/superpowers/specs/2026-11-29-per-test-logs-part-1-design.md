# Part 1: Per-test logs

## The problem today

When a test runs on your own machine, everything it prints (log lines, `System.out`, stack traces from the application
under test) ends up next to that test. Maven Surefire puts it in the report under `system-out` and `system-err`, and
IDEs and CI tools show it when you click on a failed test.

When the same test runs on a remote worker, that output is lost:

- The worker starts a separate Java process for each batch of tests. It reads everything that process prints, but keeps
  only the last 50 lines, and only to explain a crash.
- What travels back to the build for each test is just: passed or failed, how long it took, the error message and the
  stack trace.
- So the Surefire reports on the build machine have no output at all for remote tests.

In practice: a test fails remotely, you open the report, and you see the assertion error but none of the log lines that
would tell you why. You have to rerun it locally to find out.

## Decisions taken (2026-11-29)

| Topic | Decision |
|---|---|
| Live streaming | No. Nothing is shown while a test is running. |
| What is captured and sent to the build | All output of every test, passed or failed. It goes into the Surefire reports. |
| How it travels | As a file (blob), not inside the result messages. Each batch's logs are uploaded once, compressed, through the existing blob upload. Result messages stay as small as today. |
| What is saved in the coordinator database | Only the output of failed tests, trimmed to 64 KiB, carried in the failed test's result message within a 1 MiB failure-output budget per batch (P2). Saved in its own table, never in the test result row, the event history or the live event stream (P3). Output of passing tests never reaches the database. |
| What the web UI shows | Only the failure log. The UI loads it only when the Logs tab is opened (P3). |
| Tests run on the build machine | Surefire reports already have their output. For the UI, a failed local test's trimmed output (64 KiB) is sent with its existing result report and saved like a remote failure. |
| Build machine reconnects mid-run | Accept missing output. Failed tests keep their output. If a batch's log blob has already been deleted, its passing tests come back without output. |
| Fork modes | Output is captured for every batch that runs in its own process (`citrus.test.distribution.worker.forkMode` / `CITRUS_DIST_WORKER_FORK_MODE`). `ALWAYS` (default): every batch captured. `AUTO`: batches run inside the worker get no captured output; their Surefire reports carry the note "output capture is not available for tests run inside the worker (forkMode=AUTO)". |
| Size caps | 1 MiB per test (beginning and end kept), 50 MiB per batch blob (compressed), 64 KiB of trimmed output per failed test saved in the database. |
| Disk space on the coordinator | Log blobs are deleted soon after the build downloaded them, or with the session. Kept apart from the classpath/input cache (P7). |
| Coordinator memory fixes | Every blob upload streams to disk (P1); live event streams to slow clients have a fixed limit (P9). |
| Performance | P1–P9 are all part of the first delivery. The feature ships only when the release-gate checks pass. |

## What "done" looks like

- `target/surefire-reports/TEST-SomeIT.xml` shows each remote test's output, passed or failed, as if it ran locally.
- A failed test's detail panel in the web UI has a Logs tab. Passed tests have none.
- Output from two tests that ran at the same time never gets mixed together.
- A test printing a huge amount is cut to a sensible size with an "output truncated, N bytes dropped" note.
- The coordinator's message handling, event history, SSE stream and session detail carry the same load as before;
  the only addition is trimmed failure output, at most 1 MiB per batch.
- Coordinator memory does not grow with log size; a run with logs on takes at most 3% longer than with logs off.
- A log problem (failed or slow upload) never fails or holds back a test; the batch completes without logs.

## How it works

1. **Capture per test, on the worker, to disk (P4).** In the test process, everything a running test prints goes
   through a buffered writer into a log file on the worker's disk, tagged with the test. Compressed while written (fast
   level). Captured output is no longer sent through the pipe, except standard error, which still feeds the 50-line
   crash tail. Keeping the end of an oversized test log uses a fixed 256 KiB buffer per running test.
2. **Failed tests: a trimmed copy goes with the result (P2, P3).** Trimmed to beginning and end (64 KiB). At most
   1 MiB of failure output per batch; later failures send none, and the UI says "output available in the Surefire
   report". The coordinator saves it in its own table, keyed by test — never in the result row, event history, live
   stream or session detail.
3. **When the batch finishes: one compressed upload (P1, P5).** The worker uploads the compressed file once. The
   coordinator streams it to disk in small chunks, no parsing, no lock, no database. Empty logs are not uploaded. No
   missing-check. 30-second limit; after that or on any error the batch completes without logs. "Batch completed"
   carries only a reference to the blob.
4. **The build downloads it and hands it to Surefire.** With the Maven extension, `RemoteResultReplayer` prints each
   test's output into Surefire while replaying it, so Surefire records it in `system-out`/`system-err`. Without it,
   `SurefireReportWriter` writes the elements itself. The blob is read as a stream, one test at a time (P6).
5. **Clean up (P7, P8).** Worker deletes its local file right after upload. Coordinator deletes the blob soon after the
   build has it, leftovers with the session. Saved failure output is stored compressed and deleted with its session.
6. **Show failures in the UI (P3).** Logs tab fetches the saved output through a small new REST call when opened.

Output printed between tests (class setup, background threads after a test finished) is attached to the test class, as
Surefire does.

**Safety limits** (applied on the worker while writing): 1 MiB per test (beginning and end kept, "output truncated, N
bytes dropped" note); 50 MiB per batch blob (compressed) — past that, passing tests' output is no longer added and this
is recorded; failed tests' trimmed output still goes in their result messages. A switch to send all output (default),
failed tests' output only, or none.

## Logs tab: UI and UX

- Test Execution Detail: failed tests get tabs **Failure** (unchanged) and **Logs**, opening on Failure. Passed tests
  unchanged.
- Failing Tests tab: **View logs** button next to Copy Trace, opening the detail on Logs.
- Test Executions list: small log icon for failed tests with saved output.
- Link `#session/<sessionId>/tests/<executionId>/logs` opens the test on the Logs tab.
- Toolbar: All / Output / Errors, search with "3 of 12", ↑ ↓ / Enter / Shift+Enter, Wrap (off by default, remembered),
  Copy, Download as `<TestClass>-<testName>.log`.
- Trimmed note (amber): how much is shown and dropped, that more (up to 1 MiB) is in the Surefire report file, with a
  copy button. The gap is one line "··· 2.3 MiB not kept ···".
- Opens scrolled to the end, Jump to top. stderr lines get a rose bar; ERROR/Exception/Caused by lines a rose marker,
  WARN amber. ANSI colour codes removed; plain text only.
- Empty states: "This test printed no output." / "Output was not saved for this test because many tests in its batch
  failed. Its output is in the Surefire report TEST-….xml." / "Output capture is not available for tests run inside the
  worker (forkMode=AUTO). Batches that run in their own process are captured." / "Output capture is turned off for this
  build." / skeleton while loading / "Could not load the log." with Try again.
- Fetched only when opened, kept while the window is open. Keyboard-accessible tabs, labelled log area, contrast in both
  themes, colour never the only signal.

## Coordinator fixes delivered with this feature

- **P1:** every blob upload (classpath files, inputs, outputs, logs) is written to disk piece by piece with the checksum
  computed on the way; incomplete or mismatched uploads are discarded; the 256 MiB limit stays.
- **P9:** each SSE stream may fall behind by at most 1 MiB, then it is disconnected and resumes from its last event
  (Last-Event-ID). The history-replay buffer gets the same limit. Disconnections are logged and counted.

## Tests that run on the build machine

Surefire already captures their output. For the UI, a failed local test's report (`ReportLocalTestsRequest`) also
carries its output trimmed to 64 KiB, within a 1 MiB budget per local run of a module, saved like remote failures.
Passing local tests send no output.

## Performance review (2026-11-29)

| # | Where | Risk | Measure | Severity |
|---|---|---|---|---|
| P1 | Coordinator, any blob | `handlePutBlob` buffers the body and copies it again | Stream all uploads to disk with checksum on the way | high |
| P2 | Failure output in messages | Mass failure floods WebSocket, result path, DB | 1 MiB failure-output budget per batch | high |
| P3 | SSE + history | Output in events stored twice, replayed, session detail grows | Own table, own REST call, loaded on demand | high |
| P4 | Worker capture | Slow writes, memory for tail, pipe doubles work | Buffered, compressed while written, no pipe for stdout, 256 KiB tail per running test | medium |
| P5 | Worker end of batch | Upload delays results | Already compressed, skip empty, no missing-check, 30 s limit, never fails tests | medium |
| P6 | Build replay | Surefire channel is slow for heavy output | Accept (same as local); caps; stream one test at a time | low |
| P7 | Disk | Blobs and files pile up | Delete after download / with session; separate from cache; worker deletes after upload | low |
| P8 | DB growth | Failure output accumulates | Budget, own table, compressed, deleted with session | low |
| P9 | SSE to slow clients | Unsent events pile up in memory | 1 MiB per client incl. replay buffer, then disconnect; logged and counted | high |

Memory bounds: test process — 256 KiB per running test for the tail, a few hundred KiB write buffer/compressor, 64 KiB
per failure (≤1 MiB per batch); worker — nothing new (streams file), 50-line stderr tail; coordinator — one chunk per
upload, 1 MiB unsent per SSE client, ≤1 MiB failure output per batch in transit, 64 KiB per Logs request; build — up to
1 MiB for the test being replayed.

**Release gate:** same large suite three times (logs off, logs on, noisy suite). Run time with logs ≤ +3%; coordinator
peak memory independent of log size (a 50 MiB upload is not a 50 MiB jump; 256 MiB and many concurrent uploads too);
"finished on worker → shown in UI" latency unchanged; noisy run: no crash, no timeout, every report opens; stalled SSE
client disconnected at 1 MiB behind, memory flat, catches up without missing events.

## Smaller things

- The report writer always writes `errors="0"`; a test failing with an unexpected exception must count as an error.
- The 50-line crash tail stays.

## Deferred

- Capture for batches run inside the worker (`forkMode=AUTO`).
- Sensitive data and cleanup policy for saved failure output (deleted with its session until then).
