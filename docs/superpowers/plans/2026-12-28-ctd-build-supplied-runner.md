# Build-supplied test runner Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The build sends the code that runs its tests, so one unchanged worker serves builds with different versions of it.

**Architecture:** A new module holds the test runner. The build packages it like the test classpath and names it in the
submission; the coordinator forwards it; the worker verifies it by hash and starts it in a separate process through a
small, versioned contract. The worker loses JUnit and its in-process mode.

**Tech Stack:** Java 21, Maven, JUnit Platform 6 (modules from 1.10), Jackson 3 (`tools.jackson`), Vert.x, WebSocket.

**Spec:** `docs/superpowers/specs/2026-12-28-ctd-build-supplied-runner-design.md`

## Global Constraints

- Build number `ProtocolVersion.CURRENT` = 3, worker number `ProtocolVersion.WORKER` = 3, runner contract = 1. The first two
  match exactly.
- Capability: `citrus.workspace.runner.v1=true`.
- The worker's packaged `lib/` contains no JUnit and no runner classes.
- Runner classes target Java 21. Modules need JUnit Platform 1.10 or newer.
- CTD uses no Citrus framework class, module or property, tests included. Outside the test-distribution modules only
  `tools/pom.xml` changes (module list). No other pom, test or config of Citrus changes.
- Docs, comments and commits describe the design on its own terms and name no other product as a model.
- No stubs, no hardcoded values, no temporary switches in the final state. Every commit builds and passes its tests.
- Commits stay on this branch. No push, pull request or merge.
- Show and explain a project `.sh` script in chat before running it.

## Paths and commands

`PR` = `tools/citrus-test-distribution-protocol`, `RU` = `tools/citrus-test-distribution-runner` (new),
`WO` = `tools/citrus-test-distribution-worker`, `CO` = `tools/citrus-test-distribution-coordinator`,
`LA` = `tools/citrus-test-distribution`, `EX` = `tools/maven/citrus-test-distribution-maven-extension`,
`MA` = `tools/citrus-test-distribution-manual`. Java packages below are relative to `org.citrusframework.distribution`.

- Unit test: `./mvnw -o -B -q test -pl <module> -am -Dtest='<Class>' -Dsurefire.failIfNoSpecifiedTests=false`
- Integration test: `./mvnw -o -B -q verify -pl <module> -am -Dtest=none -Dit.test='<Class>' -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false`
- "Module tests": the unit-test command without `-Dtest`, in the background. Expected each time: no failures.

## Review Focus

1. A module that ships its own older Jackson or CTD protocol jar: its tests see their own Jackson, the runner still starts. (Task 4)
2. A build without the Maven extension, with the launcher only as a dependency: the runner is found and sent. (Task 4)
3. A build run from an IDE or reactor, where the runner is a `target/classes` folder, not a jar: it is packed and works. (Task 4)
4. A test event or work unit with non-ASCII text, quotes, line breaks or a very long stack trace: it arrives unchanged. (Tasks 3 and 6)
5. A worker still configured with `AUTO` and `cwdCheck=FAIL`: it starts, warns once, and tests that write into their
   working folder pass. (Task 2)

---

### Task 1: Version numbers and contract types

**Files:**
- Create: `PR/.../config/RunnerContract.java`, `PR/.../model/RunnerBundle.java`, `PR/src/test/.../config/RunnerContractTest.java`
- Modify: `PR/.../config/ProtocolVersion.java`, `PR/.../model/{SubmitWorkRequest,PartitionAssignPayload}.java`,
  `CO/.../coordinator/SessionCoordinator.java` (worker check), `CO/.../store/JdbcWorkerReservationStore.java` (`refuseProtocol`),
  `WO/.../worker/DistributionWorkerClient.java` (registration, `registrationFailure`)
- Modify (number `2` to `3`): `LA/docker/tests/{authentication.py,rancher-bootstrap.py}` and the three
  `tools/citrus-test-distribution-ui/tests/screenplay/*.spec.ts` that send `X-CTD-Protocol`
- Test: `PR/src/test/.../ProtocolModelSnapshotTest.java`, `PR/src/test/resources/{protocol-model-build.txt,protocol-model-worker.txt}`
  (replace `protocol-model.txt`), existing protocol tests of the coordinator, worker and launcher

**Interfaces — Produces:**
```java
public final class ProtocolVersion {
    public static final int CURRENT = 3;   // build and coordinator
    public static final int WORKER = 3;    // worker and coordinator
    public static boolean matches(Object protocol);        // CURRENT, unchanged
    public static boolean matchesWorker(Object protocol);  // WORKER
}
public final class RunnerContract {
    public static final int CURRENT = 1;
    public static final Set<Integer> SUPPORTED = Set.of(1);         // what this release's worker can start
    public static final String CAPABILITY_PREFIX = "citrus.workspace.runner.v";
    public static final String MAIN_CLASS = "org.citrusframework.distribution.runner.TestRunnerMain";
    public static final String HELLO = "HELLO ", EVENT = "EVENT ", RESULT = "RESULT ";
    public static final int LAUNCH_ACK = 1;
    public static final String MISMATCH_CODE = "RUNNER_CONTRACT_MISMATCH";
    public static String capability(int contract);                  // "citrus.workspace.runner.v1"
    public static boolean isCapability(String key);
    public static SortedSet<Integer> supportedBy(Map<String, String> capabilities);
    public static String mismatch(int required, Collection<Integer> supported);
}
public record RunnerBundle(int contract, List<ArtifactRef> artifacts, List<ArtifactRef> libraries) {
    public List<ArtifactRef> all();       // artifacts, then libraries; null lists become empty
}
```
`SubmitWorkRequest` and `PartitionAssignPayload` get a last component `RunnerBundle runner`, plus a constructor without it
that passes `null`, so existing callers compile. The class comment of `RunnerContract` documents points 1 to 5 of the
spec's contract and the rule when the number rises.

- [ ] **Step 1: Failing tests.** `RunnerContractTest`:
```java
assertThat(RunnerContract.capability(1)).isEqualTo("citrus.workspace.runner.v1");
assertThat(RunnerContract.supportedBy(Map.of("citrus.workspace.runner.v1", "true", "citrus.workspace.runner.v2", "true",
        "citrus.workspace.runner.v3", "false", "jdk", "21"))).containsExactly(1, 2);
assertThat(RunnerContract.mismatch(2, List.of(1))).isEqualTo("RUNNER_CONTRACT_MISMATCH: this build's test runner needs "
        + "contract 2, the workers support contract 1. Upgrade the workers.");
assertThat(RunnerContract.mismatch(1, List.of(2, 3))).isEqualTo("RUNNER_CONTRACT_MISMATCH: this build's test runner needs "
        + "contract 1, the workers support contract 2, 3. Upgrade Test Distribution in the build.");
assertThat(RunnerContract.mismatch(1, List.of())).isEqualTo("RUNNER_CONTRACT_MISMATCH: this build's test runner needs "
        + "contract 1, the workers support none. Upgrade the workers.");
```
Also: a JSON round trip of both payloads with a `RunnerBundle`; JSON without `runner` gives `null`; a worker registering
with number 2 is refused with "Upgrade the worker"; a worker that gets number 2 back from the coordinator stops with
"Upgrade the coordinator".
- [ ] **Step 2:** Run them. Expected: compile failure, then FAIL.
- [ ] **Step 3: Implement** the types above. Worker registration, acknowledgement and `refuseProtocol` use `WORKER`; HTTP headers
  keep `CURRENT`.
- [ ] **Step 4: Split the snapshot.** The worker file starts with `worker=3` and holds every type reachable from
  `WorkerWsMessage` payloads, except `WorkUnitSpec`, `WorkerTestEventPayload`, `FailureOutput`, `OutputChunk` and
  `TestFailureKind`, which the worker passes through. The build file starts with `protocol=3` and holds all others. The
  test lists the worker types by name and fails for a type in neither or both files. Each failure text names the number to raise.
- [ ] **Step 5:** Module tests of `PR`, `CO`, `WO`, `LA`, `EX`. Commit `feat(ctd): separate version numbers for builds, workers and the test runner`.

### Task 2: Remove the in-process mode

**Files:**
- Delete: `WO/.../worker/IsolatedPartitionRunner.java`, `WO/src/test/.../{PartitionClassLoaderTest,NestedPartitionIsolationTest,PartitionIsolationCancellationTest}.java`
- Create: `WO/.../worker/PartitionExecutionResult.java`, `WO/.../worker/PartitionWorkspaceProperties.java`
- Modify: `WO/.../worker/{PartitionRunner,DistributionWorkerClient,DistributionWorkerConfig,DistributionWorkerMain,ForkedPartitionRunner,HostedPartitionRunner,PartitionJUnitLauncher}.java`, and every other user of the deleted class
- Test: `WO/src/test/.../{PartitionJUnitLauncherAndCwdGuardTest (rename to PartitionJUnitLauncherTest),DistributionWorkerClientTest,ForkedPartitionRunnerTest}.java`, `LA/src/test/.../{TestNgDistributionTest,DistributedLauncherTest}.java`

**Interfaces — Produces:** top-level package-private `record PartitionExecutionResult` with the components and `with…`
methods it has today; `PartitionWorkspaceProperties` with today's static `workspaceOverrides`, `workspaceLeaseRequested`
and `addWorkspaceLeaseTicket`, signatures unchanged.

- [ ] **Step 1: Measure first.** With the current code, run one partition with one empty test 10 times warm in `AUTO` and in
  `ALWAYS`, on the same worker. Write the median of both and the machine to
  `docs/superpowers/plans/2026-12-28-ctd-build-supplied-runner-measurements.md`. The measuring code is not committed.
- [ ] **Step 2: Failing tests** in `DistributionWorkerClientTest`:
  `workerConfiguredWithAutoRunsEveryPartitionInItsOwnProcess` (setting `AUTO`, assignment with `forkWorkspace=false`: the
  test's process id differs from the worker's), `workerWarnsOnceAboutRemovedSettings` (`forkMode=AUTO` and `cwdCheck=FAIL`: one
  warning naming both; none for `ALWAYS`), `writingIntoTheWorkingFolderPasses` with the same settings, and
  `unknownForkModeIsRefused` (`forkMode=SOMETIMES` still fails at start as today).
- [ ] **Step 3:** Run. Expected: FAIL.
- [ ] **Step 4: Implement.** Remove the runner choice, `requiresFork`, `cwdCheckMode`, the working-folder guard, thread-scoped
  properties and class loader. Move the two groups of shared helpers. Keep `TestOutputState.NOT_CAPTURED_IN_WORKER` with a comment that only
  old results have it. `citrus.test.distribution.fork` stays accepted.
- [ ] **Step 5: Sort the old tests.** Delete tests of deleted behaviour only. A test of behaviour that remains (class
  selection, overloads, nested classes, `@Isolated` lock, cancellation, vintage, interceptors) is kept or rewritten
  against the separate process. List every deleted test and its reason in the commit message.
- [ ] **Step 6:** Module tests of `WO`, `LA`. Commit `feat(ctd)!: run every partition in its own process`.

### Task 3: The runner module and its contract

**Files:**
- Create: `RU/pom.xml`, `RU/src/main/java/.../runner/{TestRunnerMain,PartitionJUnitLauncher,RunRequest,RunRequestReader,RunEventJson}.java`
- Create: `WO/.../worker/{RunRequestFile,RunResult}.java`, `RU/src/test/resources/contract-1/{request.json,event.txt,result.txt}`
- Delete from `WO`: `ForkedPartitionMain`, `PartitionJUnitLauncher`, `ForkAssignmentFile`, `ForkEventJson`
- Modify: `tools/pom.xml` (module between protocol and worker), `WO/pom.xml`, `PR/.../config/DistributionSettings.java` (add `of`)
- Test: `RU/src/test/.../runner/{RunnerContractFormatTest,PartitionJUnitLauncherTest,TestRunnerMainTest}.java` (the launcher test moves),
  `WO/src/test/.../RunRequestFileTest.java`

**Interfaces — Produces:**
```java
// runner module, package runner
record RunRequest(String partitionId, String sessionId, int attempt, String token, Map<String, String> systemProperties,
                  List<WorkUnitSpec> workUnits, String testLogFile) {}
static RunRequest RunRequestReader.read(Path file) throws IOException;      // streaming JsonParser, skips unknown fields
public static void TestRunnerMain.main(String[] args);                      // <request file> <port>
// worker module
static void RunRequestFile.write(Path file, PartitionAssignPayload assignment, String token,
        Map<String, String> systemProperties, List<Map<String, Object>> workUnits, Path testLogFile);
record RunResult(boolean success, String errorMessage, int eventCount, Timing timing) {
    record Timing(Long startupMs, Long executionMs, Long testSumMs, Long reportingMs) {}
}
// protocol module
static OutputCaptureMode OutputCaptureMode.of(Map<String, String> systemProperties);  // moved from PartitionJUnitLauncher
```
The request's JSON fields are the `RunRequest` component names. The runner derives the capture mode with
`OutputCaptureMode.of`. Without a log file and with a mode other than `NONE` it behaves as today.

- [ ] **Step 1: Failing contract tests.** `request.json` holds two work units; one has every field set, non-ASCII text, quotes and line
  breaks, plus an unknown field `"futureField": {"a": [1]}` at the top level and in a unit. Assert that the reader returns exactly the expected
  `RunRequest`; that a truncated file throws `IOException`; that `RunEventJson` writes exactly `event.txt` and
  `result.txt`; that `RunRequestFile.write` produces JSON equal to `request.json`, unknown unit field included.
  Both modules read the same recorded files; the worker gets them through the runner's test-jar.
- [ ] **Step 2:** Run. Expected: compile failure.
- [ ] **Step 3: Implement.** Move the four classes, change only names, visibility and the request format. Constants come from
  `RunnerContract`. The runner must not start a logging framework before the output capture is installed; keep today's comment and
  test for that. The runner module depends on protocol and `junit-platform-launcher`; Jupiter, vintage and TestNG engines are test
  scope. For this task only, the worker has the runner at compile scope and starts `RunnerContract.MAIN_CLASS` from it.
- [ ] **Step 4:** Start time check: the separate-process measurement of Task 2 repeated 10 times. Expected: median within 10% of the
  recorded `ALWAYS` value. Add it to the measurements file.
- [ ] **Step 5:** Module tests of `PR`, `RU`, `WO`, `LA`. Commit `refactor(ctd): move the test runner into its own module`.

### Task 4: The build packages the runner

**Files:**
- Create: `LA/.../junit/RunnerPackage.java`, `LA/src/test/.../junit/RunnerPackageTest.java`
- Modify: `LA/pom.xml` (runner, compile scope), `LA/.../junit/DistributedLauncher.java` (`prepareAndSubmit`, remove
  `olderJUnitLauncher`), `LA/.../junit/TestJvmClasspath.java`, `EX/.../TestDistributionLifecycleParticipant.java` (`resolveInterceptorClasspathJars`)
- Test: also `LA/src/test/.../DistributedLauncherTest.java`, `EX/src/test/.../{TestDistributionMavenExtensionTest,IndependenceTest}.java`

**Interfaces**
- Consumes: `RunnerBundle`, `RunnerContract.CURRENT`, `TestRunnerMain`.
- Produces: `record RunnerPackage(List<Path> artifacts, List<Path> libraries)` with
  `static RunnerPackage resolve(List<Path> testClasspath, ClassLoader tests)`.

`artifacts` = code sources of `TestRunnerMain` and `ProtocolVersion`. `libraries` = this process's code source of each anchor
the test classpath lacks: Jackson databind, core and annotations, JUnit launcher, engine and commons, opentest4j, slf4j-api (the
worker's `RUNTIME_ANCHORS` list moves here). An anchor whose JUnit version differs from the module's Platform is never added.

- [ ] **Step 1: Failing tests** in `RunnerPackageTest`, one per line:
  - classpath without the JUnit launcher: `libraries` is exactly that jar;
  - classpath with everything: `libraries` is empty;
  - classpath with Jackson 2 and an older Jackson 3 of its own: no Jackson jar is added;
  - module on Platform 1.14 without launcher: the 1.14 launcher of the running process is added; on 1.9:
    `IllegalStateException` containing "JUnit Platform 1.10 or newer";
  - runner loaded from a `target/classes` folder: the folder is in `artifacts` and is packed as `DIRECTORY_ZIP`.
  
  In `DistributedLauncherTest`: the submission's `runner().contract()` is 1; every runner digest was offered to the coordinator and
  uploaded when missing; the runner's class files count towards the required Java version; it also works when only
  `citrus-test-distribution` is a dependency and no extension ran. In `TestDistributionMavenExtensionTest`: the test process gets the runner jar.
  `IndependenceTest` covers the runner module.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3: Implement.** Artifacts reuse `ClasspathPackager` and the existing upload path. Remove the "older JUnit" reason
  for `forkWorkspace`.
- [ ] **Step 4:** Module tests of `LA`, `EX`. Commit `feat(ctd): send the test runner with the build`.

### Task 5: The coordinator checks and forwards the runner

**Files:**
- Modify: `CO/.../coordinator/DistributionCoordinatorVerticle.java` (`handleSubmitWork`), `CO/.../coordinator/SessionCoordinator.java`
  (worker download check, assignment)
- Test: `CO/src/test/.../coordinator/{DistributionCoordinatorServerTest,SessionCoordinatorTest}.java`

**Interfaces — Consumes:** `RunnerBundle.all()`. **Produces:** `PartitionAssignPayload.runner()` equals the submitted value.

- [ ] **Step 1: Failing tests:** `submissionWithRunnerFileOfAnotherCallerIsRefused` (same status as for a classpath file);
  `workerMayDownloadTheRunnerOfItsPartitionOnly` (200 for its own, today's refusal status for another session's);
  `assignmentCarriesTheSubmittedRunner`; `assignmentAfterACoordinatorRestartCarriesTheRunner`.
- [ ] **Step 2:** Run. Expected: FAIL. **Step 3:** Implement. **Step 4:** Module tests of `CO`. Commit `feat(ctd): forward the test runner to workers`.

### Task 6: The worker runs the supplied runner

**Files:**
- Create: `WO/.../worker/{WorkerAssignment,TestEventMessage,CancellationSignal}.java`
- Modify: `WO/.../worker/{PartitionRunner,ForkedPartitionRunner,HostedPartitionRunner,HostedEventStream,DistributionWorkerClient,DistributionWorkerConfig,ActiveAssignmentTracker,WorkerAttemptTiming}.java`, `WO/pom.xml`
- Test: `WO/src/test/.../{ForkedPartitionRunnerTest,ForkedPartitionRunnerClasspathCacheTest,HostedPartitionRunnerTest,DistributionWorkerClientTest,CoordinatorBlobClientCacheTest,LauncherJarLayoutIT}.java`

**Interfaces — Produces:**
```java
record WorkerAssignment(PartitionAssignPayload payload, List<Map<String, Object>> workUnits) {
    static WorkerAssignment from(Map<String, Object> message);            // work units keep unknown fields
}
record TestEventMessage(Map<String, Object> fields) {                     // forwarded unchanged
    static TestEventMessage parse(String json, PartitionAssignPayload expected) throws IOException;
}
final class CancellationSignal { boolean isCancellationRequested(); void cancel(); }
interface PartitionRunner {
    PartitionExecutionResult execute(WorkerAssignment assignment, CancellationSignal cancellation,
                                     Consumer<TestEventMessage> eventSink, WorkerAttemptTiming timing);
}
```
`parse` throws `IOException` when partition, session or attempt differ from the assignment or `status` is missing.
The hosted `assignment.json` holds the raw message, so unknown fields reach the executor too.

- [ ] **Step 1: Failing tests** in `ForkedPartitionRunnerTest`:
  - `childClasspathIsRunnerThenTestsThenLibraries`: exact order; a path present twice keeps its first place;
  - `runsTheSuppliedRunner`: the runner comes only from the assignment, and a protocol jar on the test classpath does not win;
  - `corruptedRunnerIsDownloadedAgainThenFailsThePartition`: bad bytes twice: failed, message contains the digest, no process
    started; bad bytes once: passes;
  - `missingRunnerFileFailsWithItsDigest`;
  - `secondPartitionDownloadsNothing`: `downloads` = 0 and every runner file counted in `cacheHits`;
  - `runnerFilesStayPinnedWhileTheProcessRuns`: cache clean-up during the run evicts none of them;
  - `unsupportedContractFailsBeforeAnyDownload`: contract 2: message equals `RunnerContract.mismatch(2, SUPPORTED)`, 0 requests;
  - `assignmentWithoutRunnerFailsClearly`: "The assignment names no test runner. Upgrade the coordinator.";
  - `unknownEventFieldsAndLongTextReachTheCoordinator`: an event with `"futureField"`, non-ASCII text and a 200,000-character stack
    trace is forwarded equal, single and batched.
  
  In `HostedPartitionRunnerTest`: runner files are in `/inputs`; the unknown field passes through; a wrong contract and a
  missing runner file give the same texts as above. In `DistributionWorkerClientTest`: registration reports
  `citrus.workspace.runner.v1=true`, for hosted workers too. In `LauncherJarLayoutIT`: no `lib/` jar contains
  `org/junit/` or `org/citrusframework/distribution/runner/` (replaces the fork-main test).
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3: Implement.** Delete `WORKER_RUNTIME`, `RUNTIME_ANCHORS`, the resource scan with its cache, `verifyJUnitPlatform` and
  the matching hooks for tests. Hosted errors: only the contract, missing-runner and corrupted-runner texts pass through;
  every other error keeps today's text. In `WO/pom.xml` the runner and all JUnit dependencies become test scope.
- [ ] **Step 4:** Module tests of `WO`, `LA`; then `LauncherJarLayoutIT`. Commit `feat(ctd): run the test runner that the build sent`.

### Task 7: Refuse what cannot work

**Files:**
- Modify: `LA/.../junit/DistributedLauncher.java` (requirement), `CO/.../coordinator/{DistributionCoordinatorVerticle,SessionCoordinator,PoolDemandCalculator}.java`,
  `CO/.../store/JdbcWorkerReservationStore.java` (`Placement`), `PR/.../scheduler/CapabilityMatcher.java`
- Test: `CO/src/test/.../coordinator/{SessionCoordinatorTest,DistributionCoordinatorServerTest,PoolDemandCalculatorTest,ProvisionedWorkerRegistrationIT}.java`,
  `CO/src/test/.../store/JdbcDistributionStoreTest.java`, `LA/src/test/.../DistributedLauncherTest.java`

**Interfaces — Produces:** `static Map<String, String> CapabilityMatcher.withoutRunnerContract(Map<String, String> requirements)`.

Rules:
1. The build requires `RunnerContract.capability(CURRENT)=true` for every remote unit.
2. A submission with work units but no `runner`, or with an empty `artifacts` list, is refused with HTTP 400:
   "This submission names no test runner. Upgrade Test Distribution in the build."
3. Self-managed pools: after `requireOfferingPool`, for each requirement group look at connected workers that match it without the
   runner key. If there are any and none matches with it, refuse with `RunnerContract.mismatch(required, union of their contracts)`.
4. Remembered values: `Placement.observedRuntimes` compares the runner key only when `connectedBuiltIns` is not empty.
   `PoolDemandCalculator.canGrowFor` compares it only when a worker of the pool is connected.
5. On-demand pools: the failure reason of a build refused at registration for its runner contract is the `mismatch` text.
6. At start, a session with unfinished partitions whose submission has no `runner` is aborted with reason
   "This build was started before the coordinator was upgraded. Run it again with the new version."

- [ ] **Step 1: Failing tests**, one per rule and side: only a worker with contract 2 connected: refused, with the exact text;
  one with contract 1 and one with contract 2: accepted, and only the first gets work; none connected: accepted and waiting;
  a connected worker that lacks another capability is ignored by rule 3; an on-demand revision remembering an old worker: accepted,
  and demand asks for one worker; the same with an old worker still connected: refused; a new worker without the contract
  registers: build fails with the text; an autoscaled pool with 0 workers and an old memory: wanted workers = 1; restart with old
  unfinished work: session ended with the reason, finished sessions untouched.
- [ ] **Step 2:** Run. Expected: FAIL. **Step 3:** Implement. Existing tests that submit without a runner get one from a shared test
  helper, not a production default.
- [ ] **Step 4:** Module tests of `PR`, `CO`, `LA`, `EX`; then `ProvisionedWorkerRegistrationIT`. Commit `feat(ctd): refuse builds whose test runner no worker can start`.

### Task 8: One worker, two runner versions

**Files:**
- Create: `EX/src/test/.../TwoRunnerVersionsIT.java`, `EX/src/test/.../SecondRunnerJar.java`
- Modify: `EX/pom.xml` only if the packaged worker is not yet available to its tests

`SecondRunnerJar` compiles a changed copy of the runner with the JDK compiler: its events carry the extra field
`"runnerBuild": "second"`, and it prints its own jar's path to the test log. The worker is started once as
`java -jar citrus-test-distribution-worker.jar`.

- [ ] **Step 1: Write the test** `oneWorkerRunsBuildsWithDifferentRunners`. Two real Maven builds, one after the other, each with one passing, one
  failing and one skipped test. Assert: same worker process id and worker id for both; the two submissions have different runner digests;
  both builds report 1 passed, 1 failed, 1 skipped; a listener on the coordinator's incoming messages saw `runnerBuild` only for the
  second build; each build's log names its own runner jar. Then a third build with the first runner: `downloads` = 0 for runner files.
- [ ] **Step 2: Prove the test can fail:** give both builds the same runner. Expected: FAIL on the digest check. Restore.
- [ ] **Step 3:** Run it. Expected: PASS. Record first and second download (files, bytes, ms) in the measurements file.
- [ ] **Step 4:** Commit `test(ctd): one worker runs builds with two runner versions`.

### Task 9: Manual, images and container tests

**Files:**
- Modify: `MA/src/main/asciidoc/{index,web-ui}.adoc`, `LA/docker/Dockerfile` and `LA/docker/tests/*` where they name removed settings or
  submit work, `.github/workflows` of the on-demand worker only if its pinned image is set in this repository

- [ ] **Step 1: Manual.** Update the sections the spec lists. State: what the build sends; the three numbers and when each part needs an
  upgrade; this release's joint upgrade, running builds first; the removed `AUTO` and `cwdCheck`; the troubleshooting entries for the messages
  of Tasks 1, 6 and 7 with their exact text; an outdated on-demand image costs one worker start; the measured numbers.
- [ ] **Step 2:** `grep -rn "cwdCheck\|cwd-check\|forkMode=AUTO\|ForkedPartitionMain\|IsolatedPartitionRunner" tools --include='*.adoc' --include='*.java' --include='*.py' --include='*.sh' --include='*.yml' --exclude-dir=target`.
  Expected: only the warning about removed settings, its test, and the manual's upgrade note.
- [ ] **Step 3:** Build the manual module and the worker image. Run `HostedExecutorIT` and `DistributedLauncherHostedIT` with
  `CTD_EXECUTOR_IT_IMAGE` set to that image, then `LA/docker/tests/authentication.py`. Expected: PASS.
- [ ] **Step 4:** Commit `docs(ctd): describe the build-supplied test runner and the upgrade rules`.

### Task 10: Full verification

- [ ] Unit and integration tests of `PR`, `RU`, `CO`, `WO`, `LA`, `EX`, split into independent runs in the background, at most three at
  once. Name every skipped test and why.
- [ ] Coverage, output capture, reruns, factory shares, Quarkus and TestNG each have at least one passing test named in the report.
- [ ] `git diff --stat 4db4a53267..HEAD`: only test-distribution modules, `tools/pom.xml`, `docs/superpowers`, and the workflow of Task 9 if changed.
- [ ] Read all added docs, comments and commit messages: none names or compares with another product.
