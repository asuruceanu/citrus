# Per-test Logs (Part 1): rulings and deferred follow-ups

Recorded while executing [the plan](2026-11-30-per-test-logs-part-1.md). Rulings are decisions taken on the spec's behalf during execution; deferred items are review findings judged not to block merge (the final whole-branch review triaged them).

## Rulings

- R1: TestOutputHooks returns, for a FAILED test, `FailureOutput.of(DISABLED)` when capture mode is NONE and `FailureOutput.of(NOT_CAPTURED_IN_WORKER)` for in-process (AUTO) runs; T5 owns it — spec's UI empty states need the state per failed test — cost if wrong: two extra small fields on failed events.
- R2: T7 adds `testLogs` (ArtifactRef) and `outputCapture` to the `partition.completed` event data in SessionCoordinator.completePartition (only when present) — T10 consumes it, spec says the completion message carries the blob reference — cost: small event size increase only when logs exist.
- R3: T10 puts `OUTPUT_CAPTURE_PROPERTY = getOutputCaptureMode().name()` into the submitted partition properties explicitly (after the host filter) — global constraint says build reads it and passes it to workers — cost: none.
- R4: implementers may build or extend a test harness (stub HTTP server, fake coordinator) or move a named test to the narrowest class that can host it, keeping the test name and assertions — the plan's harness assumptions were not verified — cost: test location differs from plan.
- R5: StreamingBlobUpload uses a dedicated exception (or status-carrying failure) for the size overrun so the verticle answers 413 vs 400 — keeps the plan's status codes — cost: one small class.
- R6: Task 13 fix round runs concurrently with Task 1 implementer — files disjoint (UI vs protocol), both commit via pathspec — cost if wrong: an index race, visible in git log and fixable.
- R7: Task 3 adds a `.gitignore` exception for `**/src/main/java/**/distribution/logs/` and `**/src/test/java/**/distribution/logs/` so later files need no -f — cost: none.
- R8: attribution order becomes thread's live test → thread's live class → single running test → partition — spec attaches class-setup output to the class; the dispatch-time order (single running test before class) mis-attributed concurrent @BeforeAll output — cost if wrong: an app thread bound to a class (rare) prints to the class instead of the single running test.
- R9: accept the TestLogWriter.flush() addition in Task 5 — Review Focus 2 (crash keeps completed entries) cannot pass without it; flushing per finished entry + once per second is bounded cost — cost if wrong: slightly worse compression ratio.
- R10: Task 5 Important 2 (WebSocket frame size) is owned by Task 9, which raises maxWebSocketFrameSize/MessageSize to 2 MiB; Task 9's brief must also update the stale "64 KiB frame" comment at ForkedPartitionRunner EVENT_BATCH_BYTES and add an end-to-end test sending a failed event with full trimmed output over the real coordinator WebSocket — cost if wrong: between Task 5 and 9 an oversized failed event can drop a worker connection (no release in between).
- R11: after a 413/400 the upload reads and discards up to 16 MiB of the remaining body before closing, so clients see the status instead of a reset — bandwidth only, no memory/disk; inherited by log blob uploads (Task 7) — cost if wrong: up to 16 MiB wasted transfer per refused upload.
- R12: the log PUT's session-RUNNING check reads the session row by primary key, off the coordinator lock — needed for the 404 rule; spec intent (no parsing, lock or writes) holds — cost if wrong: one PK read per batch upload. ⚠️ confirmed for Task 10: the build downloads each log on partition.completed, before completing the session.
- R13: keep separate 1 MiB bounds for unsent and catch-up buffer (≤2 MiB during catch-up) — a combined bound would stall replay against a buffer that only drains after replay ends — cost if wrong: 1 MiB more per catching-up client than the spec's memory table.
- R14: a single frame over 1 MiB is written when nothing is pending, on all paths — otherwise one large event disconnects healthy clients forever — cost if wrong: one oversized frame per idle client.
- R15: the 1 MiB local failure budget applies per executeLocally call (pinned local units, and separately the local re-run of lost units) — each is a "local run" in the spec's sense — cost if wrong: up to 2 MiB of local failure output per module run.
- R16: attribution order becomes thread test → (thread's live class with exactly one running test of that class → that test) → thread class → single running test → partition — final review showed R8 sent server/container thread output (the logs failures need) to the class during sequential runs — cost if wrong: in a class whose single running test overlaps background output from its own @BeforeAll threads that is not about that test, the test gets it (as local Surefire does).

## Deferred to Part 2 (final review)

- retention of all downloaded logs until writeReports without the extension (heap/disk grows with output); log download on the SSE thread.
- Fix-wave minors: lone surrogates counted as 3 bytes in server-side trim; events produced before a reconnect to a newer coordinator lose output; batch-limit note repeated when two capped batches share a first class.

## Deferred minor findings from task reviews

- Task 13: search re-renders whole log per keystroke (debounce)
- Task 13: stderr/ERROR/WARN markers are colour-only (stderr has a title tooltip) — spec says colour never the only signal
- Task 13: opening a passed test writes the execution id into the hash
- Task 13: DistributionUiResourcesTest uses brittle substring checks
- Task 13: app.js grew ~530 lines; consider extracting a logs module like usage-chart.js
- Task 1: no tests for TestFailureKind.of, TestLogRecord.summary/reportFileOf, getOutputCaptureMode env path, PartitionCompletedPayload NON_NULL absence
- Task 1: double blank line after license header in new model files
- Task 2: single shared coalescing buffer → parallel tests produce tiny records; reader index grows per record (P6 memory claim weakened) — consider per-entry 8 KiB buffers
- Task 2: reader GZIPInputStream not closed (Inflater native memory)
- Task 2: UTFDataFormatException on corrupt E record aborts index()
- Task 2: spool delete failure fails the whole batch log
- Task 2: gap note count misleading when batch limit hit during finish
- Task 2: close() failure inside deflater finish may leave file handle open
- Task 2: missing tests (FAILED oversized, NONE IAE, corrupt length, unfinished entry, concurrency, many cut points; conditional assertion in truncation test)
- Task 3: per-byte ring copy with long modulo — skip to last tailBytes, arraycopy
- Task 3: missing tests — stream tags across boundary, ring wrap content, budget after rejection, concurrency, split UTF-8 at cut
- Task 4: global-stream tests could flake on stray stderr in the surefire JVM
- Task 4: close() restores System.out/err even if a third party replaced them after install
- Task 4: CaptureStream.write(int) allocates per byte
- Task 4: no budget-across-failures test at capture layer; TestOutputHooks Javadoc silent on EMPTY for unknown keys
- Task 4: create() factory takes no explicit streams (deviation from dispatch wording, intent met)
- Task 5: success-path upload happens before output staging; later Throwable/cancel results drop testLogs (orphan blob); post-launch Throwable paths don't upload and report outputCapture=null
- Task 5: in-process cache-open failure result has no outputCapture state
- Task 5: no test for bearer token on uploadTestLog; upload warn log has no stack trace
- Task 5: parent reports CAPTURED when the child fell back to no capture
- Task 6: Content-Length 413 test not discriminating (passes without the pre-check)
- Task 6: untested >16 MiB close path, HTTP/2 reset branch, explicit back-pressure; no 401 test on the moved blob PUT route
- Task 6: moveVerifiedTempBlob javadoc should state caller enforces size; temp opened after failure; possible double end handler in discard
- Task 7: GET racing DELETE / PUT racing deleteSession → 500 instead of 404
- Task 7: redundant pre-store RUNNING check (3–4 store reads per upload)
- Task 7: no test for the 64 MiB log limit (413) or the upload-vs-finish race; listener ordering untested
- Task 7: public 4-arg verticle ctor builds a TestLogBlobStore without cleanup/sweep
- Task 8: duplicate-delivery rollback of the output row not proven by test (idempotent upsert masks it); 5-arg appendEvent relies on pool rollbackOnReturn
- Task 8: 4-arg appendEvent delegates to 5-arg (override trap); list ordered by execution_id not run order; null state stored as CAPTURED; 4 MiB guard untested
- Task 9: no test for >1 MiB single frame on live/buffer paths; no test for goLive waiting with pending writes; "memory stays flat" only gate-measurable (mocked responses)
- Task 9: replay budget is wall clock from replay start — a healthy client on a >10 s replay can be cut off once per 10 s and counted as slow; awaitRoom Javadoc misplaced above startReplay()
- Task 10: interrupt during download not logged; download failure drops the partition's output state (use PartitionLogs(null, state))
- Task 10: log download blocks the SSE consumer up to 2 min (lossless reconnect; consider size-based timeout or off-thread download)
- Task 10: DownloadedTestLogs.close catches only IOException; partition entry attributed to the first class's test set (document)
- Task 10: missing tests — print on SKIPPED-after-STARTED, never-started skip prints nothing, partition entry once, temp dir/spool cleanup
- Task 11: untested — unreadable entry path, recordPartition, skipped test with output, valid surrogate pair, hostile attribute; launcher retention/close-on-failure untested; unparseable first line → failure
- Task 12: LocalOutputTee's PrintStream encodes with the default charset and forwards raw bytes to Surefire's stream — non-ASCII output may change encoding when stdout.encoding is not UTF-8 (use the original stream's charset)
- Task 12: unbound-thread test doesn't exercise the fallback (thread inherits binding); no tests for BUDGET_EXCEEDED, two running tests, executor-level NONE/container paths; late inherited write may go to the next test
- Task 14: SSE rows lack the 1 MiB / Last-Event-ID note; mention -D for the capture setting; split blob/WS limits bullet; NOTE admonition for stdout no longer in worker output
