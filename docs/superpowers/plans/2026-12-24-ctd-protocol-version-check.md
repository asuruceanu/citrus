# CTD Protocol Version Check Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans. Steps use checkbox (`- [ ]`) syntax.

**Goal:** Refuse a worker or build whose protocol number differs from the coordinator's.

**Architecture:** One constant in the protocol module. Workers exchange it in the registration messages; builds and the coordinator exchange it in HTTP headers.

**Spec:** `docs/superpowers/specs/2026-12-24-ctd-protocol-version-check-design.md`

## Global Constraints

- `ProtocolVersion.CURRENT = 1`; rejection code `PROTOCOL_MISMATCH`; HTTP headers `X-CTD-Protocol`, `X-CTD-Version`; HTTP status 409.
- A missing number is a mismatch. A build mismatch never falls back to local execution.
- Commit only if the user asks.

## Review Focus

- A header value that is not a number is refused, not a 500.
- A 401 or 503 from the coordinator is reported as itself, not as a mismatch.

### Task 1: Protocol number

**Files:** create `protocol/.../distribution/ProtocolVersion.java`, `protocol/src/test/.../model/ProtocolModelSnapshotTest.java`, `protocol/src/test/resources/protocol-model.txt`

**Produces:** `int CURRENT`; `String PROTOCOL_HEADER`, `VERSION_HEADER`, `MISMATCH_CODE`; `String releaseVersion()`; `String mismatch(String coordinatorProtocol, String coordinatorVersion, String peer, String peerProtocol, String peerVersion)` (names both numbers and versions, says which side to upgrade; null or non-number reads as "none").

- [ ] Test: `mismatch("2","5.4.0","worker","1","5.3.0")` contains `protocol 2 (version 5.4.0)`, `protocol 1 (version 5.3.0)`, `Upgrade the worker`; with a null peer number it says `Upgrade the worker`; with coordinator null it says `Upgrade the coordinator`.
- [ ] Snapshot test: render record components, enum constants and public String constants of every class in the model package, headed `protocol=1`, and compare with the resource.

### Task 2: Workers

**Files:** `WorkerRegisterPayload` (new last component `Integer protocolVersion`; existing constructors pass `CURRENT`), `SessionCoordinator.register` and its acknowledgement, `DistributionWorkerClient.registrationFailure`, `DistributionWorkerConfig` (use `releaseVersion()`).

- [ ] Tests in `SessionCoordinatorTest`: a payload with protocol 2 or null gets `worker.rejected` with code `PROTOCOL_MISMATCH` and no worker is listed; a current one gets `protocolVersion` 1 in `worker.registered`.
- [ ] Tests in `DistributionWorkerClientTest`: an acknowledgement without or with another `protocolVersion` sets `rejectionReason().code()` to `PROTOCOL_MISMATCH`. Existing fake coordinators send the number.

### Task 3: Builds

**Files:** `DistributionCoordinatorVerticle` (reply header on every response; check on create and submit), `WorkerProvisioningRoutes` (check on resume), `CoordinatorHttpClient`, new `ProtocolMismatchException extends IOException`, `DistributedLauncher`, `TestDistributionLifecycleParticipant`.

- [ ] Coordinator tests: create without the header, with `2`, and with `abc` returns 409 with `code=PROTOCOL_MISMATCH`; with `1` returns 201; every reply has `X-CTD-Protocol: 1`.
- [ ] Client and launcher tests: a coordinator answering 201 without the header makes `createSession` throw `ProtocolMismatchException` after calling `/abort`; a 409 mismatch does the same without abort; the launcher throws with fallback enabled and runs no test locally; the Maven extension throws `MavenExecutionException`.
- [ ] Update fake coordinators and raw API calls in tests and `docker/tests/rancher-bootstrap.py`.

### Task 4: Manual and Web UI tests

- [ ] `index.adoc`: replace "They do not compare versions" in the upgrade section; add a troubleshooting row; fix the mixed-versions note.
- [ ] Add the header to the Web UI screenplay calls that create sessions.

### Task 5: Verify

- [ ] `./mvnw verify` for the Test Distribution modules; all pass.
