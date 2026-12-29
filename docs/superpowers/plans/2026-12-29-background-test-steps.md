# Background Test Steps (Part A) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Maven builds the next modules while the tests of finished modules still run, so the staircase in the waterfall goes away.

**Architecture:** The change lives in the CTD Maven extension. `DeferredTestFailures` already wraps the steps of every
module. It now asks `BackgroundTests` what to do with a module: run it beside other modules' tests, hand its test steps to
a background lane, or run it in the usual order. An execution listener in front of Maven's own waits for all lanes before
Maven prints the result.

**Tech Stack:** Java 21, Maven 3.9 core API (`MojosExecutionStrategy`, `MojoExecutor`, `ExecutionListener`), Sisu, JUnit
Jupiter, AssertJ, Mockito, Testcontainers PostgreSQL.

**Spec:** `docs/superpowers/specs/2026-12-10-background-test-steps-and-work-sharing-design.md`. Read its section "Update of
29 December 2026" first, then "Part A".

**Not in this plan:** Part B. The spec allows it only after the measurements of Task 6, and only with a plan of its own.

## Global Constraints

- Off by default. A build without the new setting behaves exactly as today and sends the same requests.
- The design does not use `-T`. A build started with `-T` keeps today's order.
- Settings, exactly: `citrus.test.distribution.backgroundTests` (default `false`),
  `citrus.test.distribution.backgroundTests.max` (default `4`, a positive whole number), launcher variable
  `CTD_BACKGROUND_TESTS_MAX`. Ask before adding any other setting, annotation or script.
- On only with `--fail-at-end`, goals exactly `verify`, a verified Maven version and Maven's single-threaded builder.
- Verified Maven versions: 3.9.8, 3.9.9, 3.9.16. Verified steps: the table in Task 1.
- One test JVM per lane. The queue holds at most one more module per lane.
- Changes stay in the CTD modules and `docs/superpowers`. No Citrus module, pom, test or config changes. CTD uses no Citrus
  class, tests included. No change to the coordinator, the worker or the protocol numbers.
- No throwaway code, stubs or hardcoded values. Every commit builds and passes its tests.
- Docs, comments and commits name no other product as a model.
- Commits stay on this branch. No push, pull request or merge unless the user asks.
- Show and explain a project script in chat before running it.
- Full-build measurements use local shards: `LA/docker/run-tests.sh -shards` on the workers of the local Docker setup.
- A new test that starts Maven carries `@LocalOnly(reason = "Runs the Maven installation of the build host")`, as
  `MavenRerunFailingTestsIT` does.

## Paths and commands

`PR` = `tools/citrus-test-distribution-protocol`, `EX` = `tools/maven/citrus-test-distribution-maven-extension`,
`LA` = `tools/citrus-test-distribution`, `MA` = `tools/citrus-test-distribution-manual`. Java classes in `EX` are in the
package `org.citrusframework.mvn.distribution`.

- Unit test: `./mvnw -o -B -q test -pl <module> -am -Dtest='<Class>' -Dsurefire.failIfNoSpecifiedTests=false`
- Integration test: `./mvnw -o -B -q verify -pl <module> -am -Dtest=none -Dit.test='<Class>' -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false`
  (needs Docker for PostgreSQL)

## Files

| File in `EX/src/main/java/...` | Responsibility |
|---|---|
| `VerifiedSteps.java` (new) | The list of steps we have checked, with versions and allowed configuration |
| `ModuleTestPlan.java` (new) | Decides for one module: beside, split or usual order. No threads, no Maven session |
| `BackgroundTestLanes.java` (new) | Threads, queue, waiting, stopping and counters. Knows nothing about Maven steps |
| `BackgroundTests.java` (new) | One per build: checks whether the build qualifies, hands over modules, ends the build |
| `EndOfBuildListener.java` (new) | Passes every Maven event on and waits before "session ended" |
| `DeferredTestFailures.java` (change) | Asks `BackgroundTests` first. Handling of failed tests stays as it is |
| `TestDistributionLifecycleParticipant.java` (change) | Reads the settings and switches the feature on |

> **Decision of 29 December 2026, after Tasks 1 to 5:** all scripts that run tests on workers switch background tests on:
> `run-tests.sh` in every mode and `run-citrus-full-shards-lpt.zsh`. This replaces the launcher default in Task 5 and the
> 15% condition in Task 6. The Maven setting itself stays off by default. `run-tests.sh -all` and `-module` now use
> `--fail-at-end` instead of `--fail-never`, and `CTD_BACKGROUND_TESTS_MAX=0` switches the feature off in the launcher.

## Review Focus

1. Two modules' test JVMs send work to the same build session at the same time: every result arrives once, under the right
   module. (Task 4)
2. A later module fails to compile while an earlier module's tests still run: those tests finish, their reports are written,
   and both modules show their own result. (Task 3)
3. A background test JVM hangs: `surefire.timeout` still ends it, and the build result is the same as without the feature. (Task 3)
4. `-DskipTests`, or a module without tests: nothing hangs and the summary is the same as today. (Task 3)
5. A plugin is upgraded to a version nobody checked: the module keeps the usual order, the log names the plugin and
   version, and a test in our own build fails so the list is not forgotten. (Task 1)

---

### Task 1: Decide what may run in the background

**Files:**
- Create: `EX/src/main/java/.../{VerifiedSteps,ModuleTestPlan}.java`, `EX/src/test/java/.../ModuleTestPlanTest.java`
- Create: `EX/src/test/resources/background-project/pom.xml` (parent pom only; Task 3 adds the modules)
- Modify: `EX/pom.xml` (filter `background-project/pom.xml`, as for `rerun-project/pom.xml`)

**Interfaces:**
- Produces:
  ```java
  record ModuleTestPlan(Mode mode, List<MojoExecution> foreground, List<MojoExecution> background, String reason) {
      enum Mode { BESIDE, SPLIT, USUAL_ORDER }
      /** The value a step will really use, after properties and defaults; null when it has none. */
      interface Parameters { String read(MojoExecution step, String... path); }
      static ModuleTestPlan of(List<MojoExecution> steps, String outputDirectory, Parameters parameters)
  }
  final class VerifiedSteps {
      static boolean isTestStep(MojoExecution step);            // by plugin and goal, any version
      static Optional<String> problemWith(MojoExecution step, String outputDirectory, ModuleTestPlan.Parameters parameters);
  }
  ```
  `reason` is set only for `USUAL_ORDER`. For `BESIDE` and `USUAL_ORDER`, `foreground` holds all steps in Maven's order.

The verified steps, all from `org.apache.maven.plugins`:

| Plugin and goal | Phase | Version | Allowed only when |
|---|---|---|---|
| `maven-jar-plugin:jar` | `package` | 3.5.1 | `classesDirectory` is the module's output directory and `archive/manifestFile` is not set |
| `maven-source-plugin:jar-no-fork` | `package` | 3.4.0 | always |
| `maven-javadoc-plugin:jar` | `package` | 3.12.0 | always |
| `maven-surefire-plugin:test` | `test` | 3.5.6 | `forkCount` is exactly `1`, no declared worker outputs |
| `maven-failsafe-plugin:integration-test` | `integration-test` | 3.5.6 | same |
| `maven-failsafe-plugin:verify` | `verify` | 3.5.6 | always |

The decision, in this order:

1. A step that is not marked thread-safe, is an aggregator, or starts another lifecycle (`getForkedExecutions()` not empty) → `USUAL_ORDER`.
2. No test step → `BESIDE`.
3. Background = the first `surefire:test`, all later steps of the `test` phase, and all steps of `pre-integration-test`,
   `integration-test`, `post-integration-test` and `verify`. Everything else is foreground. Both keep Maven's order.
4. Every background step must be in the table. When the module has a `surefire:test`, every `prepare-package` and
   `package` step must be too. Otherwise → `USUAL_ORDER`.

- [ ] **Step 1: Write the failing tests** in `ModuleTestPlanTest`. Build `MojoExecution`s from a `MojoDescriptor` with a
  `PluginDescriptor`; `Parameters` is a map-backed lambda. Tests and assertions:

  ```java
  @Test void jarModuleIsSplit()
      // resources, compile, testCompile, surefire:test, jar, source, javadoc, integration-test, verify
      assertThat(plan.mode()).isEqualTo(SPLIT);
      assertThat(goals(plan.foreground())).containsExactly("resources", "compile", "testCompile", "jar", "jar-no-fork", "jar");
      assertThat(goals(plan.background())).containsExactly("test", "integration-test", "verify");
  @Test void stepsBeforeSurefireInTheTestPhaseStayInFront()          // custom:prepare, surefire:test
  @Test void moduleWithOnlyFailsafeMayPackageAnything()              // antrun:run@package, integration-test, verify -> SPLIT
  @Test void moduleWithoutTestStepsRunsBeside()                      // BESIDE, all steps, reason null
  @ParameterizedTest void keepsTheUsualOrder(steps, parameters, expectedReason)
  ```
  Rows of `keepsTheUsualOrder`, with the exact reason:

  | Case | Reason |
  |---|---|
  | a compile-phase step without the thread-safe mark | `sample-plugin:1:generate is not marked thread-safe` |
  | an aggregator step | `sample-plugin:1:collect works on several modules` |
  | a step with a forked lifecycle | `sample-plugin:1:fork starts another Maven lifecycle` |
  | `maven-antrun-plugin:3.2.0:run` in `package` after Surefire | `maven-antrun-plugin:3.2.0:run in package may need test results` |
  | `maven-antrun-plugin:3.2.0:run` in `verify` | `maven-antrun-plugin:3.2.0:run in verify may change files other modules use` |
  | jar plugin 3.9.9 | `maven-jar-plugin:3.9.9 is not a verified version` |
  | jar with another `classesDirectory` | `maven-jar-plugin:3.5.1:jar has its own classesDirectory` |
  | `forkCount` `0`, `2`, `1C`, or an unresolved `${x}` | `maven-surefire-plugin:3.5.6:test uses forkCount <value>` |
  | `systemPropertyVariables/citrus.test.distribution.outputs` = `target/out` | `maven-surefire-plugin:3.5.6:test declares worker outputs` |

  Also `outputs` = `none` or blank → `SPLIT` (use `DistributionSettings.parseDeclaredOutputPaths`).

- [ ] **Step 2: Add the upgrade guard test.** `ourOwnPluginVersionsAreVerified()` reads the filtered
  `/background-project/pom.xml` with `MavenXpp3Reader` and asserts that `VerifiedSteps` accepts the jar, source, javadoc,
  surefire and failsafe versions in it. Its failure message: `Run BackgroundTestStepsIT with the new version, then add it to VerifiedSteps`.
  The pom takes the versions from `@maven.jar.plugin.version@`, `@maven.source.plugin.version@`,
  `@maven.javadoc.plugin.version@`, `@maven.surefire.plugin.version@`, `@maven.failsafe.plugin.version@`,
  `@maven.resource.plugin.version@`, `@maven.compiler.version@` and `@maven.antrun.plugin.version@`.

- [ ] **Step 3: Run** the unit-test command for `EX` with `ModuleTestPlanTest`. Expected: compilation fails, the classes do not exist.
- [ ] **Step 4: Implement** `VerifiedSteps` and `ModuleTestPlan` as above. The table is one constant in `VerifiedSteps`.
- [ ] **Step 5: Run** the same command. Expected: PASS.
- [ ] **Step 6: Commit** `feat(ctd): decide which test steps may run in the background`

---

### Task 2: The background lanes

**Files:**
- Create: `EX/src/main/java/.../BackgroundTestLanes.java`, `EX/src/test/java/.../BackgroundTestLanesTest.java`

**Interfaces:**
- Produces:
  ```java
  final class BackgroundTestLanes implements AutoCloseable {
      interface Work { void run() throws Exception; }
      record Outcome(MavenProject module, long elapsedMs, Throwable failure) {}        // failure null when it went well
      record Statistics(int modules, int mostRunning, int mostWaiting, long waitedForPlaceMs, long waitedForUsualOrderMs) {}
      BackgroundTestLanes(int maxLanes)
      void submit(MavenProject module, Work work) throws InterruptedException          // waits while running + waiting == 2 * maxLanes
      void drain() throws InterruptedException                                          // waits until nothing runs or waits
      List<Outcome> finish() throws InterruptedException                                // no new work, wait for all, in submit order
      void cancel()                                                                      // no new work, drop waiting work, interrupt running work
      Statistics statistics()
      void close()                                                                       // cancel() plus end of threads
  }
  ```
  `submit` after `finish`, `cancel` or `close` throws `RejectedExecutionException`. Threads are daemons named
  `ctd-background-tests-<n>`. Dropped work gets an `Outcome` with a `CancellationException`.

- [ ] **Step 1: Write the failing tests** with latches, no sleeps:

  ```java
  @Test void runsAtMostMaxLanesAtOnce()                 // 2 lanes, 4 works; mostRunning == 2, mostWaiting == 2
  @Test void submitWaitsWhileTheQueueIsFull()           // 1 lane, third submit blocks until the first work ends
  @Test void waitingSubmitCanBeInterrupted()            // InterruptedException, the work never runs
  @Test void drainWaitsForRunningAndWaitingWork()
  @Test void finishReturnsOutcomesInSubmitOrder()       // the second work fails with an AssertionError: outcome keeps it
  @Test void cancelInterruptsRunningAndDropsWaitingWork()
  @Test void refusesWorkAfterCancel()                   // RejectedExecutionException
  ```
- [ ] **Step 2: Run** `BackgroundTestLanesTest`. Expected: compilation fails.
- [ ] **Step 3: Implement** with a fixed `ThreadPoolExecutor` and a fair `Semaphore(2 * maxLanes)` that is released when a work ends or is dropped.
- [ ] **Step 4: Run** the test 20 times: add `@RepeatedTest(20)` to the first four. Expected: PASS.
- [ ] **Step 5: Commit** `feat(ctd): add bounded lanes for background tests`

---

### Task 3: Run the test steps in the background in a real Maven build

**Files:**
- Create: `EX/src/main/java/.../{BackgroundTests,EndOfBuildListener}.java`
- Modify: `EX/src/main/java/.../DeferredTestFailures.java`, `EX/src/main/java/.../TestDistributionLifecycleParticipant.java`
  (`afterProjectsRead`, after the modules are configured), `PR/src/main/java/.../config/DistributionSettings.java`
- Create: `EX/src/test/java/.../{BackgroundTestsTest,BackgroundTestStepsIT,SampleCluster}.java`, the modules of `EX/src/test/resources/background-project`
- Modify: `EX/src/test/java/.../SampleMavenBuild.java` (`copyProject(String name, Path target)`),
  `EX/src/test/java/.../MavenRerunFailingTestsIT.java` (use `SampleCluster`), `EX/src/test/java/.../TwoRunnerVersionsIT.java` (new `copyProject` signature)

**Interfaces:**
- Consumes: `ModuleTestPlan.of`, `BackgroundTestLanes`.
- Produces:
  ```java
  // DistributionSettings
  public static final String BACKGROUND_TESTS_PROPERTY = "citrus.test.distribution.backgroundTests";
  public static final String BACKGROUND_TESTS_MAX_PROPERTY = "citrus.test.distribution.backgroundTests.max";
  public static final int DEFAULT_BACKGROUND_TESTS_MAX = 4;
  public static boolean isBackgroundTests(UnaryOperator<String> prop)      // parseBooleanStrict
  public static int getBackgroundTestsMax(UnaryOperator<String> prop)      // IllegalArgumentException names the property

  final class BackgroundTests {
      interface ModuleRunner { void run(List<MojoExecution> steps) throws LifecycleExecutionException; }
      static final Set<String> VERIFIED_MAVEN_VERSIONS = Set.of("3.9.8", "3.9.9", "3.9.16");
      static Optional<String> whyOff(MavenSession session, boolean deferredFailures)
      static void enable(MavenSession session, int maxLanes)               // keeps itself in the repository session data, puts the listener in front
      static BackgroundTests of(MavenSession session)                      // null when off
      boolean insideModule()                                               // this thread already runs steps of a module
      void execute(List<MojoExecution> steps, MavenSession session, ModuleRunner runner, MojoExecutor maven) throws LifecycleExecutionException
      void finish(MavenSession session)                                    // safe to call twice
  }
  /** SampleCluster: PostgreSQL, coordinator, pool and workers; AutoCloseable; taken from MavenRerunFailingTestsIT. */
  ```

**How `execute` works.** `DeferredTestFailures.execute` calls it when `of(session)` is set and `insideModule()` is false.
In every other case it runs the steps as today. Its constructor takes `@Inject Provider<MojoExecutor>`.

| Mode | What happens |
|---|---|
| `BESIDE` | run all steps now |
| `USUAL_ORDER` | log the reason, `drain()`, run all steps now |
| `SPLIT` | run `foreground` now; then submit `maven.execute(copy, background, new ProjectIndex(session.getProjects()))` |

`copy` is `session.clone()` with the module as current project. The lane sets the Maven thread's context class loader, as it
was at hand-over, and puts its own back afterwards. When the foreground fails, nothing is handed over.

**How `finish` works.** For each outcome with a failure, add it to `session.getResult()` once and replace the module's
summary with `BuildFailure(module, foreground time + background time, failure)`. Otherwise use `BuildSuccess` with the same
sum. A deferred test failure is already in the result and stays `SUCCESS` in the module list, as today. An interrupted wait
calls `cancel()`, adds the `InterruptedException` to the result, so the participant aborts the session as it does today,
and sets the interrupt flag again. The same happens to a hand-over that is interrupted: it throws a
`LifecycleExecutionException` with that cause. A JVM shutdown hook calls `cancel()`; `finish` removes it.

**Log lines, exact:**

```
Background tests are off for this build: <reason>
Background tests are on, up to <max> at a time
Tests of <module> continue in the background
Background tests of <module> finished in <s> s
<module> runs in the usual order: <reason>
Background tests: <n> modules in the background, <m> in the usual order, at most <k> at once and <q> waiting. Maven waited <a> s for a free place and <b> s before modules in the usual order.
```

Reasons of `whyOff`: `Test Distribution is off` · `it needs --fail-at-end and verify as the only goal` ·
`Maven <version> is not verified` · `Maven builds modules in parallel (-T)`.

- [ ] **Step 1: Write the failing unit tests** in `BackgroundTestsTest` (Mockito for `MojoExecutor` and the listener):

  ```java
  @ParameterizedTest void saysWhyItIsOff(...)                    // the four reasons, and empty for a supported build
  @Test void listenerWaitsBeforeMavenSeesTheEnd()                // delegate.sessionEnded only after the lane's latch opens
  @Test void listenerPassesOnEveryOtherEvent()                   // all 17 methods of ExecutionListener, by reflection
  @Test void waitsAlsoWhenAnotherExtensionWrapsTheListener()     // outer wrapper -> ours -> Maven's
  @Test void laneUsesTheModulesClassLoaderAndSession()           // context class loader and copy.getCurrentProject()
  @Test void addsAnEscapedFailureOnce()                          // finish() twice: one exception, one BuildFailure
  @Test void interruptedWaitCancelsAndFailsTheBuild()            // result contains InterruptedException, lane was interrupted
  @Test void stepsStartedByAStepAreNotSplitAgain()               // insideModule() is true, runner used directly
  @Test void withoutTheSettingNothingChanges()                   // of(session) null, listener is the original object
  @ParameterizedTest void refusesInvalidSettings(...)            // max 0, -1, "two"; backgroundTests=yes -> MavenExecutionException naming the property
  ```
- [ ] **Step 2: Build the sample project.** Parent pom from Task 1 with `source:jar-no-fork`, `failsafe:integration-test` and
  `failsafe:verify` for all modules, and a profile `two-forks` that sets Surefire's `forkCount` to 2. Modules:

  | Module | Content |
  |---|---|
  | `library` | `Library`, `LibraryTest`, `LibraryIT`. With `-Dsample.handshake=true` the test waits up to 60 s for `../consumer/target/consumer-1.jar`. With `-Dsample.fail=unit` or `it` the matching test fails, with `crash` it calls `Runtime.halt(1)`, with `hang` it waits for ever |
  | `consumer` | depends on `library`; `ConsumerTest`, `ConsumerIT` use it. `maven.compiler.release` is `${sample.consumer.release}`, so `-Dsample.consumer.release=1` breaks its compilation |
  | `report-packer` | its test writes `target/by-test.txt`; `antrun:run` in `package` zips that file into `target/by-test.zip` |
  | `late-publisher` | `antrun:run` in `verify` attaches a jar with classifier `late` |
  | `late-consumer` | depends on that jar; its test reads it |
  | `untested` | no tests |

- [ ] **Step 3: Write the failing integration test** `BackgroundTestStepsIT`. All builds use `--fail-at-end verify` and
  `-Dcitrus.test.distribution.skip=true`, so tests run locally. `Reports of(Path project)` collects, per test in the
  `TEST-*.xml` files: module, class, name, status, failure type and message, and captured output; plus each module's line in
  the reactor summary without its time.

  ```java
  @Test void dependantsAreBuiltWhileTestsRun()                   // handshake; exit 0; log has "Tests of library continue in the background"
  @ParameterizedTest void resultIsTheSameAsWithoutTheFeature(String fail, boolean ignoreFailures)
      // "", unit, it x false, true: equal exit code, equal Reports, equal session status for off and on
  @Test void crashedTestJvmFailsTheBuild()                       // exit != 0, library FAILURE, consumer SUCCESS
  @Test void hangingTestJvmIsStillStopped()                      // sample.fail=hang, surefire.timeout=5: equal exit code for off and on
  @Test void compileErrorLaterDoesNotStopRunningTests()          // consumer.release=1: library reports exist, consumer FAILURE, library SUCCESS
  @Test void skippedTestsAndModulesWithoutTests()                // -DskipTests: exit 0, no TEST-*.xml, equal Reports
  @Test void modulesThatNeedTheUsualOrderKeepIt()                // by-test.zip has the file, late-consumer passes, log has both reasons
  @ParameterizedTest void staysOffWhenTheBuildDoesNotQualify()   // -T 2; goal package; no --fail-at-end: exit 0 and the "off" line
  @ParameterizedTest void otherForkCountsKeepTheUsualOrder()     // -DforkCount=0, -DforkCount=2, -Ptwo-forks: "library runs in the usual order: ... forkCount"
  ```
- [ ] **Step 4: Run** `BackgroundTestsTest` and `BackgroundTestStepsIT`. Expected: compilation fails; after the empty classes
  exist, `dependantsAreBuiltWhileTestsRun` fails because the consumer's jar never appears.
- [ ] **Step 5: Implement** the settings, `EndOfBuildListener`, `BackgroundTests`, the change in `DeferredTestFailures` and the call
  in `afterProjectsRead`. `Parameters` uses `PluginParameterExpressionEvaluator(session, step)` and falls back to the
  configuration element's `default-value`.
- [ ] **Step 6: Run** both, plus `TestDistributionMavenExtensionTest`, `MavenRerunFailingTestsIT` and `TwoRunnerVersionsIT`. Expected: PASS.
- [ ] **Step 7: Check the older Maven versions.** Run `BackgroundTestStepsIT` with the `mvn` of 3.9.8 and of 3.9.9 instead of
  `./mvnw`; the test starts its builds with the same Maven. Expected: PASS. Remove a version that fails from
  `VERIFIED_MAVEN_VERSIONS` and from the spec's update section.
- [ ] **Step 8: Commit** `feat(ctd): build the next modules while tests run in the background`

---

### Task 4: Prove it with workers, and when a build is stopped

**Files:**
- Create: `EX/src/test/java/.../DistributedBackgroundTestsIT.java`
- Modify: `EX/src/test/java/.../SampleMavenBuild.java` (`Running start(...)` with `Process process()` and `Path log()`; `run` uses it)
- Modify: `EX/src/test/resources/background-project` (`LibraryTest` and `ConsumerTest` write a marker file into `-Dsample.runs=<folder>`)

**Interfaces:**
- Consumes: `SampleCluster` with two workers, the settings of Task 3.

- [ ] **Step 1: Write the tests.** Workers run on the same machine, so they see the marker folder.

  ```java
  @Test void testsOfTwoModulesRunOnWorkersAtTheSameTime()
      // LibraryTest waits up to 60 s for ConsumerTest's marker. Without the feature it can never appear.
      assertThat(build.exitCode()).isZero();
      assertThat(build.session().status()).isEqualTo(SessionStatus.PASSED);
  @Test void everyResultArrivesOnceUnderItsModule()
      // 4 lanes, all modules remote: (module, test) pairs of the session equal those of a build without the feature, no duplicates
  @Test void failedRemoteTestGivesTheSameSessionResult()          // sample.fail=unit, off and on: equal status, passed and failed counts
  @Test @DisabledOnOs(OS.WINDOWS) void stoppedBuildLeavesNothingBehind()
      // start; wait for LibraryTest's marker; process.destroy()
      // Maven ends within 30 s, no descendant process is alive, the session is ABORTED
  ```
- [ ] **Step 2: Run** `DistributedBackgroundTestsIT`. Expected: PASS. To see the first test prove something, run it once with
  `backgroundTests=false`: it must fail after 60 s. Do not commit that change.
- [ ] **Step 3: Fix** what the tests show in `BackgroundTests` only. A needed change in the launcher, coordinator or worker is
  outside this plan: stop and ask.
- [ ] **Step 4: Run** all tests of `EX`: `./mvnw -o -B -q verify -pl tools/maven/citrus-test-distribution-maven-extension -am`. Expected: PASS.
- [ ] **Step 5: Commit** `test(ctd): cover background tests with workers and stopped builds`

---

### Task 5: Launcher option and manual

**Files:**
- Modify: `LA/docker/run-citrus-full-shards-lpt.zsh`
- Modify: `LA/docker/README.md` (the part about `-shards`)
- Modify: `MA/src/main/asciidoc/index.adoc` (settings table under "Build host settings"; new section `tools-test-distribution-background-tests`
  after "Failed tests and dependent modules"), `MA/src/main/asciidoc/web-ui.adoc` ("Reading gaps in the chart")

- [ ] **Step 1: Launcher.** `CTD_BACKGROUND_TESTS_MAX` unset: the command stays exactly as it is. Set to a positive whole number:
  each shard also gets `-Dcitrus.test.distribution.backgroundTests=true` and
  `-Dcitrus.test.distribution.backgroundTests.max=<value>`. Any other value: print
  `CTD_BACKGROUND_TESTS_MAX must be a positive whole number` to stderr and exit 2, before cloning. Name the variable in the
  comment at the top of the script.
- [ ] **Step 2: Check the launcher.** Show the commands in chat first.
  `zsh -n tools/citrus-test-distribution/docker/run-citrus-full-shards-lpt.zsh` → no output.
  `CTD_BACKGROUND_TESTS_MAX=0 zsh tools/citrus-test-distribution/docker/run-citrus-full-shards-lpt.zsh --list-modules` → the message and exit code 2.
- [ ] **Step 3: Manual.** The new section says, in short sentences: what the setting does; when it is on; which modules keep
  the usual order and that the log names the reason; that a module with a JaCoCo report step is one of them; that a crashed
  test JVM can leave dependent modules already built; how to choose the maximum (it applies per Maven build, so six shards
  with 4 can start 24 test JVMs). Limit to name: a module that reads a file written by *another module's tests* must not use
  this setting, because Maven's plan does not show it. Tests that stay on the build host must use free ports, because tests of
  several modules can run there at once. In `web-ui.adoc`: modules whose tests overlap show no "no worker job" band.
  In the Docker `README.md`, after the text about `-shards`: how to switch background tests on for local shards with
  `./tools/citrus-test-distribution/docker/run-tests.sh -shards -- -Dcitrus.test.distribution.backgroundTests=true`. The
  script itself needs no change for this.
- [ ] **Step 4: Build the manual:** `./mvnw -o -B -q package -pl tools/citrus-test-distribution-manual -am -DskipTests`. Expected: no warnings about the new anchor.
- [ ] **Step 5: Commit** `docs(ctd): describe background tests and add the launcher option`

---

### Task 6: Measure with local shards, then decide

Local shards run this checkout on the workers of the local Docker setup, so everything here happens before a merge. The
managed pool and its launcher are not used. The build needs an API credential in the terminal that starts it
(`CITRUS_DIST_CI_CLIENT_ID` and `CITRUS_DIST_CI_CLIENT_SECRET`). The user provides it; it is never written to a file, a log
or the chat. Prewarming needs a selected on-demand pool, so it is not part of this comparison.

**The three variants**, all with `./tools/citrus-test-distribution/docker/run-tests.sh -shards`:

| Name | Checkout | Options after `--` |
|---|---|---|
| before | a second worktree at the commit before Task 1 | none |
| off | this branch | none |
| on | this branch | `-Dcitrus.test.distribution.backgroundTests=true -Dcitrus.test.distribution.backgroundTests.max=4` |

**Files:**
- Create: `docs/superpowers/plans/2026-12-29-background-test-steps-measurements.md`
- Modify, only when the result is good enough: `LA/docker/run-tests.sh`, `LA/docker/README.md`

- [ ] **Step 1: Record the setup:** commits, Mac, Docker processors and memory, coordinator and worker image IDs, number of workers
  and slots. All runs use the same running containers. Close other heavy programs. No other build uses the workers.
- [ ] **Step 2: Warm up.** One run of `before` and one of `off` that do not count. After them every counted run finds the
  downloads, the compiled classes and earlier test times. Those times decide which tests stay on the Mac.
- [ ] **Step 3: Measure.** Three rounds, each with all three variants, starting with a different one each time. For each run note:
  the whole time of the script (`time`), the longest `Total time` of the six Maven builds, the `Background tests:` lines, and
  every 5 s the number of test JVMs, their memory and CPU from `ps -axo rss=,pcpu=,command=` lines that contain `surefire`.
  Copy the `TEST-*.xml` files of each run, since the next run replaces them.
- [ ] **Step 4: Compare the results.** Every test, status and shard result must be equal in all runs, apart from tests that
  also fail or flake in the `before` runs. No run may run out of memory, and no test may fail on a port that is in use. `off`
  must not be slower than `before`: this shows whether the new code costs time when it is not used.
- [ ] **Step 5: Decide by the spec's rule**, with the whole time of the script: `100 × (median off − median on) / median off`.

  | Result | What to do |
  |---|---|
  | At least 15% and all checks pass | `run-tests.sh -shards` switches the feature on with 4. Options after `--` still win |
  | Less than 15%, or a failed check | The script stays as it is. Record why |
  | No overlap, or the runs differ too much to tell | Repeat. Do not switch it on |

  The launcher for the managed pool keeps `CTD_BACKGROUND_TESTS_MAX` as an option that is off, because local runs say
  nothing about that pool.

- [ ] **Step 6: Look ahead to Part B.** From the best runs, note how long a worker was free while nothing waiting fitted it.
  Part B gets a plan only if the spec's estimate shows at least another 10%.
- [ ] **Step 7: Commit** `docs(ctd): record the background test measurements`
