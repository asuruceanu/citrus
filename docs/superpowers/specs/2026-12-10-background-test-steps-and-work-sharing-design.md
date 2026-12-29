# Background test steps and sharing running work with new workers

**Design dated 10 December 2026 · reviewed 13 December 2026 against
[`incubator/test-distribution` at `97f583848b`](https://github.com/asuruceanu/citrus/commit/97f583848b69e7a2c356b0b561a0a4ca9527cfcf)**

## In short

Today a shard build moves one module at a time. Maven compiles a module, then stops at its test step and waits until the
workers have finished that module's tests. Only then does it start the next module. On the dashboard this shows up as a
staircase: each module's pieces start only after the previous module's pieces end, and the gaps between them are labelled
"Maven build time (estimated)".

**Prioritize Part A. Defer Part B until benchmarks justify it.** Both features default to off.

- **Part A, background test steps (Maven extension).** For eligible modules, Maven compiles and packages the module,
  then moves on while the same test plugins run with the same settings in a background lane. Other modules run in
  normal lifecycle order. Maven waits for every background lane before it prints the result.
- **Part B, sharing running work (coordinator and worker).** When a slot is idle and no queued piece fits it,
  the coordinator can ask a busy worker to give up untouched test groups. The scheduler assigns the new
  piece to an eligible worker. Groups that have started stay with the busy worker.

Start by measuring worker preparation and startup costs. Then prove that Maven can safely overlap test steps.
Part A can ship with the current coordinator and workers. Its target is **at least 15% less whole-build wall time**.

Before starting even a Part B prototype, benchmark smaller initial partitions and existing scheduling options.
Proceed only if the remaining long-running pieces offer a credible **additional 10% reduction** in whole-build
time. Require a measured gain of that size before adopting Part B. These are decision thresholds for the
reference workload. No performance gain has been demonstrated yet.

## Update of 29 December 2026

The code moved on after the review of 13 December. This section was checked against `0d671e8891` and wins where the text
below says something else. No decision changes.

**Part A**

- **Maven.** The project now builds with Maven 3.9.16. A trial on a small five-module build ran the test steps from the
  extension's own thread on 3.9.8, 3.9.9 and 3.9.16. Dependants started before the tests ended, a failing test still
  failed the build, and the wait came before Maven's final result.
- **Spike A becomes tests.** That trial was the spike, and none of its code is kept. The remaining questions of Spike A
  are answered by integration tests that stay in the project.
- **Steps that may run before the tests.** The list needs `jar:jar`, `source:jar-no-fork` and `javadoc:jar`. The last two
  are in the plan of all 110 modules, also when they are switched off. With these three, 105 of 110 modules can overlap.
  The others keep today's order: `citrus-quarkus-it`, `citrus-mcp-server`, `citrus-maven-plugin-integration`,
  `citrus-test-distribution-coordinator` and `citrus-test-distribution-worker`.
- **Coverage.** Workers now send JaCoCo data back. A JaCoCo report step is not on the list, so a module that has one keeps
  today's order. The Citrus build has none by default.
- **Measuring.** The reference launcher for the benchmarks is now `run-tests.sh -shards`, which runs all six shards of the
  current checkout on local workers (`5bb004e49b`). The benchmark can therefore run before a merge. Prewarming needs a
  selected on-demand pool, so it is not part of the baseline. The launcher for the managed pool keeps the option
  `CTD_BACKGROUND_TESTS_MAX`, off by default.

**Part B, to be reworked before any prototype**

- Workers no longer run tests inside their own process, so the text about in-process runs and `forkMode=AUTO` is obsolete.
- The build now sends the code that runs the tests. A new message from the worker to that code needs a new runner
  contract number.
- Build, coordinator and worker must now have the same protocol number, so the text about mixed versions is obsolete.

## Why

The screenshot that started this work is the `tools` shard of the 9 December local run (session `sess-bbf68f1a-258`):

- The session took 665 s. The partitions band shows 9 m 58 s of worker activity arranged as a staircase over 10 workers.
- The biggest gap, 1 m 35 s between `citrus-restdocs` and `citrus-schema-generator`, is not idle Maven. It is the
  test-generator module (4 s), the docs-generator module including its local tests (about 66 s), and about 25 s of
  schema-generator work before its tests were sent.
- `citrus-schema-generator` has 26 tests that take about 0.06 s in total, yet its worker bar is about 50 s wide.
  The gap warrants measuring input preparation, transfer, executor startup and discovery separately. The bar
  alone cannot tell us how much of that time another worker or a background lane could save.

The macOS launcher (`tools/citrus-test-distribution/docker/run-citrus-full-shards-lpt.zsh`) runs each shard with
`--fail-at-end ... verify` and no `-T`, so a shard uses one Maven thread. Maven waits at each test step because the test
step is part of the module, and a module is "done" only after its last step. This design keeps the single Maven thread
and does not use `-T`.

When a new worker joins in the middle of a phase, it can only take pieces that are still waiting. A piece that already
started is never split or moved (`SessionCoordinator.dispatchPendingPartitions`). So when one long piece is left
running, the new worker sits idle. The 28 November design
(`2026-11-28-adaptive-lpt-and-worker-lending-design.md`) chose not to move work out of a running piece because it
"would require a new ownership and acknowledgment protocol across worker loss, retries and result replay". Part B is
that protocol.

## Words used in this document

| Word | Meaning |
|---|---|
| Shard | One Maven run over a group of modules, for example `tools`. The launcher runs six shards at once on one Mac. |
| Module | One Maven project, for example `citrus-restdocs`. |
| Step | One Maven plugin goal bound to the lifecycle, for example `surefire:test` or `jar:jar` (a "mojo"). |
| Test step | `surefire:test`, `failsafe:integration-test` or `failsafe:verify`. |
| Main lane | The Maven thread that builds a module: compile, package and so on. |
| Background lane | A thread owned by the extension that runs a module's test steps after the main lane has finished the module. |
| Test JVM | The JVM Surefire or Failsafe starts. The Citrus JUnit launcher inside it finds the tests, keeps short ones local and sends the rest to the coordinator. |
| Work unit | The smallest thing the coordinator can place: a test class, a test method or a Citrus test source. |
| Shareable group | For Part B, the units in a piece that fall under one outermost Jupiter class container, or one independently run Citrus test-source unit. The group moves as a whole. |
| Piece | A group of work units assigned to one worker. The code calls it a partition. |
| Donor | The worker currently running a piece from which the coordinator requests work. |
| Waiting, running | A piece is waiting (`PENDING`) until a worker takes it, then running (`ASSIGNED` or `RUNNING`). |
| Give up | Part B: a busy worker promises not to start some of its work units, so they can move to another worker. |

## Goals

1. **Part A.** A shard with background test steps on can build past the test steps of eligible modules. Dependants of those
   modules can start after compilation and packaging.
2. Everything that works today keeps working. The test steps are the same plugins with the same configuration. The
   build result, the test reports and the dashboard data are the same as today for the same test outcomes. The list in
   "Everything that keeps working" is the checklist.
3. **If Part B qualifies**, an idle worker can take some of a busy worker's untouched shareable groups.
4. Each test appears once in the final report, even when a worker, the coordinator or the network fails in the middle
   of a move. Unrecoverable work is reported through the existing lost-work path.
5. Both parts are off by default. Builds that leave them off keep the existing behaviour and request bytes.

## Enterprise implementation and portability requirements

Both parts must meet the following enterprise requirements. Scheduling and ownership must be agnostic to the
project, CI provider, operating system and test engine. The Citrus reactor, six-shard Mac run, GitHub Actions
workflow and its worker pool are benchmark fixtures. Other projects using supported integrations must be able to
enable the features through configuration alone.

| Responsibility | Required boundary | Acceptance check |
|---|---|---|
| Build lifecycle | Keep Maven internals, phase classification and plugin versions in the Maven extension. Choose eligibility from the effective plan and settings. | Run a small unrelated Maven reactor with different module names and paths. Unknown goal configurations take the serial path. |
| Discovery and execution | The host and worker map engine descriptors to opaque group IDs and unit keys. Only the execution integration decides where it can prevent a group from starting. | Exercise Jupiter, independent Citrus sources and an unsupported engine in one submission. The coordinator operates on group membership and negotiated operations. |
| Scheduling and deployment | Reuse the existing placement, lending, isolation and retry policies. Keep provider APIs, executor commands, mount paths, credentials and machine sizing in their existing integrations or deployment settings. | Use self-managed and provisioned workers, a custom capability, different slot counts and both hosted network modes. Changing the pool, OS or provider requires no scheduler changes. |
| Persistence and upgrades | Use the existing store and migrations. Persist split ownership, membership and events atomically on HSQLDB and PostgreSQL. Existing submissions use their original receipts. | Upgrade a database containing active and finished sessions, restart during a split, and replay from both old and new receipts. |
| Operations | Bound queues, retries and message sizes. Emit structured reasons for serial fallback, declined moves and recovery. Correlate logs by session, submission, partition, attempt and request where applicable. | Under load, measure queue depth, wait time, accepted and declined requests, committed splits, recoveries and resource use. Keep IDs out of metric labels and credentials, environment values and test payloads out of control logs. |

Use existing extension, worker, protocol and store interfaces where they fit. Keep scheduling decisions independent
of CI provider names, repository paths, deployment-specific capability keys, pool IDs, shard counts and hard-coded
timings from the reference run.
Support for each Maven version, engine or execution mode depends on the checks below. Unsupported combinations
keep their existing execution path. Adding an engine or executor must require no change to the ownership transaction.

Keep the runtime switches independent. To disable sharing for new work, omit the opt-in on new submissions. Finish
or recover accepted submissions with split-aware components. Keep the split-aware coordinator and read path
while any retained submission needs descendant replay. Block a downgrade to a static receipt reader until the
last such submission expires under the existing retention policy. Disabling the switch preserves history.

## Non-goals

- `install` or `deploy` builds. They would publish a jar before its tests finished, so they keep today's behaviour.
- The CI workflow (`.github/workflows/build.yml`). It does not use Test Distribution today.
- Maven 4. The extension switches background test steps off on any Maven other than 3.9.x and logs why.
- Finding every test of a shard before Maven starts (option 2 below).
- Building a new worker warm-up mechanism. The baseline can use existing `prewarm` settings.
- Moving part of a Jupiter class group or moving a group that has already started preparation.
- Renaming the "Maven build time (estimated)" band or rebalancing shards.

## Anti-goals: what would make this a failure even if it works

- A test result is reported twice, or a test silently disappears from the reports.
- The Maven exit status or the launcher's final verdict differs from the baseline for the same failure policy.
- A build that did not switch the feature on behaves differently in any way.
- The build host exhausts memory or CPU because too many test JVMs run at once.
- Surefire or Failsafe XML reports differ in test identity, status, failure details or captured output for the same
  outcomes. Comparisons ignore expected timing, timestamp and run-specific environment differences.

## Facts from the code that shape the design

These were checked against the code and against the Maven 3.9.8 jars the wrapper downloads.

1. **Maven builds one module at a time and passes the same session to every module.** In a build without `-T`,
   `SingleThreadedBuilder` hands one session object to `LifecycleModuleBuilder.buildProject`. That method sets the
   session's current project when a module starts and resets it when the module ends. The step runner Maven gives
   `DeferredTestFailures` is tied to that shared session. So a background step cannot use the shared session or that
   runner once Maven has moved on. It needs its own copy of the session (`MavenSession.clone()`, with the module as its
   current project) and has to call Maven's step runner itself: `MojoExecutor.execute(session, steps, projectIndex)`,
   which maven-core exports to extensions.
2. **In a one-thread build, Maven does not guard plugins that are not thread-safe.** Part A can overlap background
   goals with each other and with foreground goals. The extension needs to check the entire execution plan of each
   module before it lets any of that module's goals overlap with a lane.
3. **Maven prints the final result before the extension's end hook runs.** `LifecycleStarter.execute` fires the
   `SessionEnded` event, which prints the reactor summary and `BUILD SUCCESS` or `BUILD FAILURE`. `DefaultMaven` then
   checks the result for errors and only afterwards calls `afterSessionEnd` on the extension. Waiting in
   `afterSessionEnd` would be too late, so the wait has to happen before `SessionEnded` reaches Maven's logger.
4. **Downstream modules read a module's jar as soon as the module is done.** Packaging must therefore stay in the main
   lane. If it ran in the background, a downstream module could look for the jar while it was half written.
5. **There is already a hook around every module's steps.** `DeferredTestFailures`, a `MojosExecutionStrategy` in the
   Maven extension, wraps the steps of every module and turns test failures into a deferred build failure. It is only
   switched on with fail-at-end and goals exactly `verify`. Part A builds on this hook and on this condition.
6. **A worker runs a piece's class and method units in one JUnit run.** `PartitionJUnitLauncher.executeWorkUnits` puts every class and
   method unit into a single launcher request, so the module's `junit-platform.properties` (for example parallel
   execution) applies across the piece. Citrus test-source units run one by one afterwards. The primary Part B path
   keeps that execution order and skips released groups.
7. **The execution path varies by assignment.** `DistributionWorkerClient` selects a hosted, directly forked or
   in-process runner. Hosted executors use a read-only root, read-only inputs and a writable output exchange.
   `ExecutorOptions` can attach a launcher-provided network, environment and per-attempt work directory. The default
   is no network. The GitHub Actions workflow can provide a separate Docker service for tests. In both forked paths
   the parent and child use an authenticated loopback socket. After startup the child watches it for parent loss.
   With `forkMode=AUTO`, a self-managed worker can run an assignment in the worker JVM.
8. **The submission receipt is a fixed list of the original pieces.** `DistributedLauncher` tracks those IDs.
   `CoordinatorEventStreamHub` also uses them to scope live events and replay, and `SessionCoordinator` uses them to
   recover work at startup. Part B needs durable submission membership for split descendants in all three paths.
9. **Completion events list the piece's work units from the coordinator's record**, not from the worker. When a piece
   gives up units, its record must shrink in the same database transaction that creates the new piece.
10. **Coordinator, workers and build hosts can run different versions.** Workers announce capabilities when they
    register, and the coordinator answers with its own (for example `test.events` batches). Part B uses the same
    handshake, so old workers and old build hosts are never asked to give up work.
11. **Lifecycle bindings vary by module.** For example, `tools/maven/citrus-maven-plugin-integration` binds compile
    and resource steps to `pre-integration-test`. Those must stay in front of Failsafe. Eligibility must also
    account for third-party projects with report consumers, attached artifacts or declared worker outputs.
12. **Current work units carry no engine ID.** The worker rediscovers class and method selectors without restricting
    them to one engine. Share eligibility needs evidence from both the host plan and worker discovery. In Jupiter
    6.1.3, method preparation can construct or post-process an instance before an execution condition is evaluated.
13. **Placement uses effective requirements.** `DistributedLauncher` adds `citrus.test.distribution.requires` to
    remote units. A test's `@AgentRequirement` takes precedence for the same key. Required units lose automatic
    duration-based local placement. The coordinator checks managed pool revisions and observed runtimes, or the
    capabilities offered by self-managed pools and eligible unpooled workers.
14. **Finished sessions store distinct test counts per location.** `JdbcDistributionStore` persists local and
    worker counts at session close and invalidates them for late results. A test seen at both locations contributes
    to both counts. These counts answer a different question from the final test verdict.

## Approaches considered

### For the staircase (Part A)

| Option | What it does | Trade-off | Decision |
|---|---|---|---|
| 1. Background test steps | Maven finishes an eligible module and moves on. The module's test steps run later in a background lane. | Uses the existing test steps and keeps the single Maven thread. Needs a goal eligibility check, a session copy per module and a wait at the end. | **Picked.** It removes the wait for modules whose lifecycle can be reordered safely. |
| 2. Find every test first | Discover all tests of the shard at the start and submit them in one go. Each test step only collects results. | Needs a second copy of Surefire's test selection (includes, excludes, groups, `-Dtest`). If the two copies disagree, tests run twice or not at all. | Rejected: too easy to break the "nothing missing, nothing twice" rule. |
| 3. Warm workers early | Ask the pool for workers when Maven starts, so the first pieces start faster. | May reduce startup time while modules still wait on tests. | Evaluate existing `prewarm` settings before Benchmark A. |

### For new workers (Part B)

| Option | What it does | Trade-off | Decision |
|---|---|---|---|
| a. Skip released groups before preparation | The busy worker keeps its JUnit run and skips whole groups it gave up. | Needs a hook in the test JVM and a careful move protocol. The busy worker keeps its warm JVM. | Preferred prototype if benchmarks justify Part B. |
| b. Stop and split | Drain groups already admitted, then stop and split untouched groups into two new pieces. | Needs a gate that can hold new starts before cancellation. The busy worker has to start a new JVM and rebuild Spring or Quarkus contexts. | Fallback for Jupiter only if the spike proves the same safety rules. |
| c. More, smaller pieces up front | Tune initial partition sizing and scheduling with existing options such as `splitAheadWorkers`. | More pieces can keep late workers busy but add startup cost. Once all pieces start, new slots cannot take one. | **Benchmark first.** Keep this approach alone if the remaining benefit of sharing is too small. |

## The big picture

Part A uses the existing dispatcher. The dashed path shows the proposed Part B extension. Without it,
an idle worker waits for the next compatible queued piece.

```mermaid
flowchart LR
    subgraph HOST["Build host: one Maven run per shard"]
        direction TB
        ML["Maven thread, one per shard as today<br/>compile and package each module"]
        BL["Background test lane<br/>runs Surefire and Failsafe later"]
        TJ["Test JVM with the Citrus JUnit launcher<br/>finds tests, keeps short ones local,<br/>sends the rest"]
        ML -->|"eligible module packaged: hand over its test steps"| BL
        BL -->|"starts"| TJ
    end
    subgraph COORD["Coordinator"]
        direction TB
        Q["Waiting pieces"]
        D["Dispatcher<br/>gives waiting pieces to free workers"]
        S["Conditional Part B<br/>asks a busy worker to give up<br/>untouched test groups"]
        R["Event stream<br/>results and piece changes"]
        Q --> D
        D -.->|"nothing waiting fits"| S
        S -.->|"new piece"| Q
    end
    subgraph WORKERS["Workers"]
        W1["Busy worker"]
        W2["Free or new worker"]
    end
    TJ -->|"1. tests to run"| Q
    D -->|"2. run a piece"| W1
    W2 -->|"3. I am free"| D
    S -.->|"4. give up these groups"| W1
    D -->|"5. run a queued piece"| W2
    W1 -->|"results"| R
    W2 -->|"results"| R
    R -->|"6. live results"| TJ
```

```mermaid
gantt
    title Three modules of a shard, illustrative timings in seconds
    dateFormat X
    axisFormat %M:%S
    section Today
    A build                 :a1, 0, 30
    A tests wait on workers :a2, after a1, 60
    B build                 :b1, after a2, 30
    B tests wait on workers :b2, after b1, 60
    C build                 :c1, after b2, 30
    C tests wait on workers :c2, after c1, 60
    section Background test steps
    A build                 :d1, 0, 30
    B build                 :d2, after d1, 30
    C build                 :d3, after d2, 30
    A tests in background   :e1, after d1, 60
    B tests in background   :e2, after d2, 60
    C tests in background   :e3, after d3, 60
```

## Part A: background test steps

### When it is on

Part A is on only when all of these hold. If an opted-in invocation fails an eligibility check, the extension logs
the reason once and runs the normal lifecycle.

1. `-Dcitrus.test.distribution.backgroundTests=true` is set (default `false`).
2. The Maven extension is active and has switched on `DeferredTestFailures`: fail-at-end and goals exactly `verify`.
3. Maven is a verified 3.9.x version, initially 3.9.8. Part A calls Maven's internal step runner.
4. Maven uses its single-threaded reactor builder. An invocation that selects the parallel builder with `-T` stays
   on the normal lifecycle. The extension checks the build request because the session's parallel flag can be set
   later by the builder.

### Which modules can overlap

Before running any goal of a module, the extension checks its resolved lifecycle plan, including executions added
by active profiles. Every goal in both lanes must be marked thread-safe for the module to overlap with background
work. A missing thread-safety declaration and an aggregator goal each require serial execution.
The initial release also requires each Surefire and Failsafe test goal to resolve to exactly one fork, including
command-line and profile overrides. An in-process test run can change Maven's JVM-wide state, and multiple forks
per goal would exceed the per-lane JVM budget. A zero, multiple or unresolved effective fork count takes the
serial path.

For a module's tests to move, each foreground goal that would cross ahead of a deferred goal must also match a
known-safe execution. The initial list covers the standard jar packaging sequence verified in Spike A. It identifies
goals by plugin, version, goal, phase and supported configuration. A goal qualifies only when its inputs are
available before tests and deferred goals leave them intact, and when moving it leaves test inputs and discovery
intact. The deferred suffix may produce reports and module-private outputs for later goals in that lane. A goal
that creates or changes a published reactor artifact or another module's inputs must finish before dependants can
start. Unclassified executions that cross a test goal or might publish reactor outputs keep their original order.

If a module needs serial execution or its plan cannot be split safely, the Maven thread waits for every already
queued or running lane and then executes the entire module in its original order. The single reactor thread queues
no new lane during that module. The extension logs the module and the first reason it took this path. A module
without test goals can overlap with existing lanes if it passes the concurrency check. Its goal order stays intact.

### What changes for one module

```mermaid
flowchart TB
    subgraph TODAY["Today: the Maven thread does everything in order"]
        direction LR
        t1["compile"] --> t2["test-compile"] --> t3["surefire test<br/>Maven waits"] --> t4["package jar"] --> t5["pre-integration-test steps"] --> t6["failsafe integration-test<br/>Maven waits"] --> t7["failsafe verify"] --> t8["module done<br/>dependent modules may start"]
    end
    subgraph NEW["With background test steps"]
        direction LR
        n1["compile"] --> n2["test-compile"] --> n3["package jar"] --> n4["module done<br/>dependent modules start now"]
        n3 -.->|"hand over"| b1["surefire test"] --> b2["pre-integration-test steps"] --> b3["failsafe integration-test"] --> b4["post-integration-test steps"] --> b5["failsafe verify"] --> b6["result kept for the end"]
    end
```

The rule for which step goes where after the module passes the eligibility checks:

| Step | Lane | Why |
|---|---|---|
| Goals before the first `surefire:test`, and eligible goals in `prepare-package` and `package` | Main | Dependant modules need the compiled classes and the jar. |
| The first `surefire:test` and all remaining goals in the `test` phase | Background | These goals keep their planned order and can read the test results. |
| Steps in `pre-integration-test`, `integration-test`, `post-integration-test` and `verify` | Background, in their original order | Failsafe needs its set-up steps before it and its tear-down steps after it. |

For the first row, “before” refers to goals in phases through `test` only. If a module has Failsafe but no Surefire,
the foreground runs through `package` and the remaining phases move together. The order inside each lane is the
order Maven planned.

In code, `DeferredTestFailures.execute` changes as follows when Part A is on:

1. It checks the module's full plan and takes the serial path when required. Otherwise it splits the step list by
   the rule above.
2. It runs the main-lane steps through the runner Maven passed in.
3. It clones the session with the module as the current project, queues that copy with the background steps, and
   returns so Maven can move on.
4. A background lane later calls `MojoExecutor.execute(copy, backgroundSteps, projectIndex)`. This is the same call
   Maven makes for every module, so steps get the same dependency checks, plugin set-up and log headers.
5. That call comes back into `DeferredTestFailures.execute`. The strategy recognises the call as coming from a
   background lane and runs the steps directly, inside the same failure handling as today.

### Waiting at the end

```mermaid
sequenceDiagram
    participant T as Maven thread
    participant L as Background lane
    participant J as Test JVMs
    participant C as Coordinator
    T->>T: build module A, compile and package
    T->>L: A's test steps
    L->>J: Surefire for A
    J->>C: A's tests
    T->>T: build module B, without waiting for A's tests
    T->>L: B's test steps
    L->>J: Surefire for B, a second test JVM
    J->>C: B's tests
    C-->>J: results for A and B as workers finish
    T->>T: build module C
    Note over T: Maven has built every module
    T->>L: SessionEnded: wait for every background lane
    L-->>T: all done, failures collected
    T->>T: Maven prints the reactor summary and the final result
```

The extension puts its own listener in front of Maven's execution listener in `afterProjectsRead`. Maven fires every
build event through `session.getRequest().getExecutionListener()`, so the extension sees `SessionEnded` first. When it
does, it:

1. Closes admission and joins every queued and running lane. Normal execution respects the build's configured
   timeouts. The distribution stream timeout covers remote waiting only. An interrupted join cancels queued work,
   interrupts running lanes and follows the managed-session abort path. A cancelled or failed join must fail the build.
2. Registers each background failure exactly once. The cloned Maven session shares the execution result with the
   reactor. The join records failures that escaped the lane and leaves already-recorded deferred test verdicts in
   that result.
3. Updates each module's line in the reactor summary with the outcome and time spent running its background steps.
   Maven's earlier project-level success event means the foreground lifecycle finished and dependants may start.
   The final module summary and build verdict include the deferred work.
4. Passes `SessionEnded` on to Maven's own listener, which prints the summary and the final result.

`afterSessionEnd` then completes the distribution session as it does today, after every test has finished.

### Limits

- At most `citrus.test.distribution.backgroundTests.max` lanes run per Maven session (proposed default 4, positive
  integer). Each lane runs at most one test JVM at a time. The queue holds at most one more module per lane in
  reactor order. When full, the Maven thread waits interruptibly for space. The executor belongs to the session
  and shuts down on success, failure and interruption. A rejected handoff must surface as a build failure.
- Operators size the limit for the number of simultaneous builds and the available host resources. The reference
  launcher passes the opt-in per shard and accepts `CTD_BACKGROUND_TESTS_MAX` as an override. Six shards at the
  proposed default can start 24 background test JVMs. Benchmark A must establish whether that fits the reference host.

### Failures and stopping

| Situation | Today | With background test steps |
|---|---|---|
| A test fails and the plugin raises a test verdict | `DeferredTestFailures` records it. Dependent modules still build. Build fails at the end. | The same. |
| The plugin ignores test failures by configuration | The reference launcher uses `-Dmaven.test.failure.ignore=true` and fails the shard on failures or errors in fresh Surefire or Failsafe XML. | Preserve Maven's configured verdict and finish all reports before the launcher checks them. |
| A test step breaks, for example the test JVM crashes | The module fails and fail-at-end skips modules that depend on it. | A crash in a deferred step can leave dependants already built or tested. The module is shown as failed and the build fails at the end. |
| An upstream module fails to compile | Dependants are skipped. | The same. Their test steps are never queued. |
| Ctrl+C | The Maven extension aborts the managed session through its interruption or shutdown path. | The extension also stops admitting queued work, interrupts the active lanes and lets the test plugin clean up its forks. The Maven extension still owns the session abort. |

### What you see in the log

Background steps print while the Maven thread builds later modules, so the log mixes lines from different modules.
Background steps print the usual `--- surefire:...:test (default-test) @ module ---` header, so each block still names
its module. The extension logs one
line when it hands a module's test steps to the background lane, and one line per module when they finish.

## Part B: sharing running work with a new worker

**Deferred.** The following protocol describes a candidate design. The [benchmark decision](#decision-before-spike-b)
comes before any Part B prototype, wire changes, database migrations or worker hooks. None is required by Part A.

### When the coordinator shares

```mermaid
flowchart TB
    A["A slot becomes free or a donor becomes ready"] --> B{"Does a waiting piece fit the idle slot?"}
    B -->|"yes"| C["Dispatch as today"]
    B -->|"no"| D{"Did the build of a running piece<br/>switch work sharing on?"}
    D -->|"no"| E["Worker stays free, as today"]
    D -->|"yes"| F["Find running pieces this worker could have taken:<br/>same requirements, same lending and isolation rules"]
    F --> G{"Do untouched groups meet the configured<br/>duration threshold, and do the donor<br/>and host support sharing?"}
    G -->|"no"| E
    G -->|"yes"| H["Pick the piece with the most time left in eligible groups"]
    H --> I["Choose whole groups so both workers<br/>should finish at about the same time,<br/>counting the recipient's startup cost"]
    I --> J["Ask the busy worker to give them up"]
```

Rules, in plain terms:

- **Waiting work comes first.** On slot availability or an attempt's first readiness message, dispatch ordinary
  waiting pieces first. Then reconsider all compatible idle slots, including those idle since before discovery.
  Duplicate readiness messages leave pending requests intact.
- **Only untouched groups.** The coordinator uses test events to estimate progress. Events for individual tests can
  lag behind class preparation, so the donor checks eligibility and decides at the group boundary.
- **Only if it is worth it.** The estimated duration of untouched eligible groups must meet the configured
  minimum (60 s by default).
  Before making a request, the coordinator estimates that the proposed move would let both workers finish sooner
  than the busy worker would alone, including the new piece's start-up cost. The donor can accept a smaller
  subset in the normal skip path. The coordinator honors every accepted release even when the smaller move is
  projected to save less time. Use comparable attempt timings for the recipient's expected execution mode, including
  preparation, executor and JUnit startup where applicable. A missing timing is unknown. Defer the move if the
  available measurements cannot justify it. Managed pools use their existing placement capacity at submission,
  so Part B must also work without the self-managed adaptive LPT width calculation.
- **Same eligibility as today.** Check the proposed recipient before requesting a release and use normal dispatch
  again after commit. Preserve the submission's admission decision and each unit's resolved requirements, including
  module, annotation, JDK and workspace requirements. Enforce the active worker's capabilities, authorization,
  reservation generation, lease, slot, lending and isolation rules at assignment. If the original recipient has
  become ineligible, queue the child for another matching worker. A split cannot broaden placement or bypass an
  `UNSATISFIABLE_POOL_CAPABILITIES` error.
- **Only pieces that can move safely.** Submissions with declared `outputs` are ineligible even with an explicit
  partition-size cap. The first supported groups are whole Jupiter class groups and independent Citrus sources.
  The scheduler selects among verified groups using their keys and estimated durations.
- **One request per piece at a time.** The coordinator can resend an unanswered request with the same ID while
  the attempt remains active, with bounded backoff and a finite retry limit. After that limit it waits for the
  answer, completion snapshot or attempt loss. It never treats silence as a release. An answer or terminal
  attempt clears the request. Either piece can share again when it next qualifies. A release must leave the
  donor with at least one retained group. This bounds the number of pieces by the original number of units and
  keeps empty parents out of the lost-work path. Allow at most one outstanding request per idle recipient slot.

Work sharing is switched on by the build with `-Dcitrus.test.distribution.shareRunningWork=true` (default `false`).
The opt-in assumes that the suite's outermost class groups and independent Citrus sources can run in separate JVMs.
The extension passes the setting to the test JVM with its other shared properties. The 60 s minimum is a coordinator
setting (`citrus.test.distribution.coordinator.shareMinRemainingMs`, default `60000`).

### The move, step by step

```mermaid
sequenceDiagram
    autonumber
    participant N as Free worker
    participant C as Coordinator
    participant B as Busy worker
    participant J as Test JVM on the busy worker
    participant H as Build host
    N->>C: I am free
    C->>C: Nothing waiting fits. Piece P has 4 min of tests not started.
    C->>B: Please give up groups K, L and M of piece P
    B->>J: Request release of groups K, L and M
    J-->>B: Gave up K and L. M had already started preparation.
    B-->>C: Piece P gave up K and L
    C->>C: Move K and L to P2 and record P2's submission membership atomically
    C-->>H: Event: P2 was split from P with K and L
    H->>H: Add P2 to the pieces it waits for
    C->>N: Run piece P2
    N-->>C: Results for K and L, then P2 completed
    C-->>H: Results of P2, P2 completed
    J-->>B: P finished. K and L never ran here.
    B-->>C: P completed
    C-->>H: P completed with its remaining tests
```

Message by message:

1. **Request.** The coordinator sends `partition.release` with the piece ID, attempt number, request ID and the
   groups it wants to move. Each group names its complete set of unit keys on that piece. Stop-and-split uses a
   distinct request mode and two proposed child group lists. Before sending, persist the offer against the active
   attempt. After restart, recover the offer and its retry budget if the attempt remains active. Resends use the
   original request ID, mode and group lists. Close the offer atomically with its decision or attempt loss.
2. **Promise.** The worker forwards the request to the test JVM. The JVM accepts only whole groups still eligible
   at its execution gate. Under the same lock used for starts and completion, it marks each accepted group as
   given up. In the normal skip path it returns the accepted groups and their unit keys, which may be an empty set.
   A duplicate request returns the same answer. Stop-and-split records a successful release only in completion.
3. **Answer.** The worker sends `partition.released` with the attempt, request ID and the accepted groups through its
   durable result outbox. The coordinator acknowledges the delivery after it records the move or determines the
   message is a duplicate, an empty answer or stale.
4. **Commit.** In one database transaction the coordinator checks that the attempt still owns the units, removes
   those units from P, creates P2, persists P2's membership in the same submission, and appends `partition.split`.
   The event identifies the submission, parent attempt and ordered list of child IDs with the unit keys assigned to
   each. An accepted group can move at most once from that attempt. P2 inherits the execution inputs, classpath,
   properties, working directory, fork mode, requirements, isolation need and retry limit. Recompute the estimates
   for both pieces. A child retains any active lending restrictions on its parent, including after restart.
5. **Dispatch.** P2 goes through the ordinary queue. The scheduling policy resolves priority and eligibility
   using current capacity. The worker that triggered the request has no reservation on P2.
6. **Completion.** The donor sends its final list of releases with its attempt completion. The coordinator sends
   the build host a completion listing the units P still owns after reconciling the releases.

### Following split pieces on the build host

The submission receipt still identifies the original pieces and starting event cursor. Durable submission membership
also includes each descendant, even when the piece itself has given up work. The coordinator uses that membership
for startup recovery and submission-scoped event delivery. Startup joins each descendant's latest attempt to its
original submission request. Pending descendants are queued and active attempts follow the existing recovery policy.

The event hub registers the subscriber and captures a replay boundary under the same ordering it uses for publication.
Replay selects events by durable submission membership through that boundary. Buffer subsequent live events for
that submission, then deliver them by sequence, ignoring duplicates. This closes the gap between reading membership
and subscribing. Reconnect from the last delivered sequence on buffer overflow. Replay-only mode uses the same
durable scope. Order the split before all child events and before any subsequent parent completion or loss.
Dispatch a child only after its split commits. Both the normal launcher and the drain path after a local
failure add the children to their pending set before processing a terminal event for the parent. Replaying a split
adds each child once, including descendants of descendants, and leaves already finished children finished.

An existing launcher retains this state while reconnecting from its last event ID. A fresh launcher resuming a
submission starts at the original receipt's cursor and rebuilds the pending set by replaying its events. The receipt
itself remains stable across retries of the submission request.

### How the request reaches the test JVM

The worker chooses the control path from the runner selected for this assignment. The coordinator uses the same
messages for every supported runner.

```mermaid
flowchart LR
    C["Coordinator"] -->|"partition.release<br/>over the worker's WebSocket"| S["Worker or supervisor"]
    subgraph EX["Hosted executor"]
        direction LR
        F["Request file under the<br/>read-only input mount"] --> P["Piece runner inside<br/>the container"]
    end
    S -->|"hosted: writes"| F
    S -->|"direct fork: loopback socket"| J
    P -->|"new message on the<br/>existing loopback socket"| J["Test JVM"]
    J -->|"release response via the runner"| S
    S -->|"partition.released"| C
```

- **Direct fork.** Extend the authenticated parent-to-child socket after the startup acknowledgement. Preserve
  parent loss detection and cancellation during a request. Install child output capture before initializing any
  logger in the control path. Finish the log before delivering the final result.
- **Hosted executor.** The supervisor publishes a complete request by atomic rename under the attempt's read-only
  input mount. The runner reads it and forwards it over the same socket. Keep control files in the supervisor's
  private exchange, outside the optional shared work directory. Preserve the configured network, environment,
  memory and process limits, read-only root and credential isolation. The deployment supplies any test services.
  A fresh attempt gets a fresh exchange. Stop watching it and clean it up with the existing executor lifecycle.
- **In-process execution.** An assignment running inside the shared worker JVM keeps its original selection in
  the first release. A worker using `forkMode=AUTO` can still share a different assignment that runs in a fork.
- **Response.** Use distinct, versioned control frames. In hosted mode extend `HostedEventStream` to recognize
  these frames in `/outputs/events.jsonl`, preserving the existing test event format. Flush preceding test batches
  before handling a control frame. Keep the pinned-file, size and attempt checks. Journal valid responses separately
  from test events. A release never counts as a test or heartbeat. The final release snapshot travels with the
  ordinary runner result, including the hosted executor's `result.json`.

**Authority to move work.** The supervisor treats the output exchange as untrusted. The executor runner must
authenticate readiness, release decisions and the final snapshot to the supervisor. For the hosted adapter use a
fresh per-attempt key passed privately to the runner at startup, for example over its standard input before starting
the test JVM. Keep the key out of mounts, arguments, environment, logs and child processes. The runner authenticates
the complete control payload, including frame type, session, piece, attempt, sequence and request ID where applicable.
The supervisor verifies the authentication tag and rejects conflicting or replayed frames. An ordinary test event
cannot authorize a move. Validate each answer against the outstanding offer and its whole groups at both the worker
and coordinator. The direct runner receives control messages over its authenticated child channel.

The execution gate runs inside the test JVM. Enabling sharing assumes that project code cooperates with that gate.
Authenticating the runner protects against injected exchange records and cross-attempt confusion. Deployments that
cannot trust an in-process gate or isolate the runner's key must withhold release support for that execution mode.

Before requesting work, bound the encoded request, response and cumulative completion snapshot to the smallest
limit on the negotiated path, including the hosted result file. If a complete group cannot fit, keep it on the
donor. Reject malformed or unrelated frames without changing ownership. An inconsistent final snapshot triggers
the lost-attempt path for the units still owned by the donor.

### Who owns a group at each moment

```mermaid
stateDiagram-v2
    [*] --> InP: piece P is created
    InP --> RunningOnP: busy worker admits the group to preparation
    InP --> GivenUp: test JVM promises not to start it
    GivenUp --> InP2: coordinator commits the move
    GivenUp --> InP: donor is lost before the commit, so P's retry still has it
    InP2 --> RunningOnP2: a worker runs P2
    RunningOnP --> Reported
    RunningOnP2 --> Reported
    Reported --> [*]
```

**Worker.** Under one lock the test JVM arbitrates between starting a whole group, recording a terminal outcome
such as a natural skip, and releasing an untouched group. A release is permanent for that attempt. Before emitting
completion, the JVM closes release admission under that lock and takes a cumulative snapshot of the releases it
accepted, with request IDs and group unit keys. Duplicate requests can return the recorded answer. A new request
after closure cannot release any units. The worker passes the snapshot through its durable outbox with the completion,
including on failed runs that produced an authoritative snapshot.

**Coordinator.** Early release answers, donor completion and worker loss serialize against the same current attempt.
Bind each decision to the session, partition, attempt and request ID. Validate the active connection and original
offer, record the accepted group set with the split and acknowledge only after commit. Duplicate decisions replay
the recorded outcome. A conflicting response cannot change the recorded move.
If completion arrives first, one transaction reconciles its cumulative snapshot, persists any outstanding children
and their split event, then records P's terminal state and appends P's completion with only the retained units. A
failed transaction leaves the attempt open for the outbox to retry. An answer that arrives after that commit is a
duplicate or stale and changes no ownership. When a release may have been accepted, a missing authoritative
snapshot triggers the lost-attempt path for units P still owns. Attempts without release requests use the
existing completion contract. The coordinator retries lost units or reports them lost when the retry limit is
exhausted. A committed child keeps its units through donor loss, restart or late donor messages.

**Results.** A unit belongs to one piece in the coordinator's database. The coordinator validates test events against
ownership as it writes results, and the launcher replays a unit from its owning piece and completing attempt. The
lost-piece event carries the retained units for local fallback. If an attempt is requeued, replay discards its partial
results using the existing retry rules.

### How the busy worker skips a test without stopping

Jupiter groups move as a whole. Group membership follows the outermost class descriptor
under the Jupiter engine, including nested classes and methods, templates, and factory units that run in the same
JUnit invocation. For each donor piece the group includes all units it owns under that descriptor. If discovery
can make a selector reach beyond the mapped group, the group stays on the donor.

The gate runs before any node in the group enters preparation that can run user code, including fixture creation,
extension callbacks and test-instance construction or post-processing. Once admitted, the entire group stays on
the donor until it finishes, even if some methods are still queued. The spike chooses the hook. Jupiter evaluates
an ordinary method execution condition after preparing the method, so that condition alone cannot enforce the
boundary. The selected hook must preserve module extensions and within-piece parallelism. A group whose boundary
cannot be verified, including one affected by an extension that runs its fixtures before the gate, stays on the donor.

The worker suppresses only synthetic skips caused by releasing a group. A genuine skip or failure closes the
release window for the affected group and is reported as usual. The "work units matched no tests" check in
`PartitionJUnitLauncher` excludes released units. For independent Citrus test sources, the worker can apply the
same gate before starting each source's separate invocation.

If the skip hook fails the spike, option b ("stop and split") is available for Jupiter only if the spike proves it
can hold all new group starts before preparation, let all admitted groups finish, and use JUnit's
`CancellationToken` to end the run without interrupting or misreporting retained groups. The coordinator proposes
two nonempty sets of whole groups in one request. The worker may accept only if those sets cover all remaining
unstarted groups in the run, all of them are eligible and at least one group stays on P. Otherwise it declines
and continues its run. The worker
reports a successful stop through its completion snapshot, after all admitted groups finish. Reconciliation commits
both child pieces and announces both in the same split event before P completes. The normal scheduler assigns them,
and the estimate includes both startups. If the spike cannot prove either Jupiter path, Jupiter units stay with
their original piece. Independent Citrus source units can still share when their gate is verified.

### Versions and switches

- Negotiate release protocol support separately from user-defined worker and pool capabilities. A pool tag alone
  cannot enable release. A compatible worker advertises supported operations and execution modes on its connection.
  The coordinator sends sharing metadata only after both peers negotiate support. After discovery the worker
  confirms the selected execution mode, protocol version and eligible group IDs for this attempt. It sends
  this readiness message over the same control path as release answers. Until then the coordinator treats the
  piece as ineligible. An older worker
  can still run an ordinary assignment. It receives only the existing assignment fields.
- An opted-in host adds submission-level eligibility metadata keyed by unit key. For Jupiter units it derives the
  engine ID and outermost class descriptor from the selected test plan before any work-unit deduplication. It
  includes a unit only when that mapping is unambiguous. For Citrus source units it records that the worker uses
  an independent source invocation. The coordinator forwards the relevant metadata on compatible assignments.
  The worker checks that its discovery agrees with the mapping and that the group can move safely. Missing,
  mixed-engine or uncertain mappings stay on the donor. Metadata follows the moved units and is checked again
  on later release requests.
- An opted-in host discovers support before submitting work. The coordinator advertises it in an optional HTTP
  response header on the authenticated session lookup. An absent header selects the existing request format for
  new submissions. Authentication and authorization errors follow the normal failure path. The host sends
  eligibility metadata only when sharing is enabled and supported. Opted-out builds make no capability lookup.
- A recovered share-enabled submission requires a launcher that can follow split events. A launcher declares its
  support when streaming that submission. The coordinator rejects replay or receipt recovery by older or
  opted-out launchers with an explicit incompatibility error for that submission.
- A busy worker may belong to a sibling shard's build and still run a piece of a sharing build. What decides is the
  piece's build, not the worker's.

### Retries, history and the dashboard

- P2 has its own retry count, starting from zero, with P's retry limit.
- Record duration history per unit as usual. Exclude donors and split descendants from whole-piece timing samples
  and the class shares derived from those samples. Keep attempt timings visible in the dashboard.
- The waterfall shows P2 as its own bar. The tooltips of P and P2 say "moved N units to P2" and "moved from P".
- A split preserves the submitted unit count. The final report uses the winning attempt or local fallback for
  each test identity. A class group can contain many test identities. The dashboard counts distinct identities
  per execution location, so a test observed remotely and rerun locally contributes to both location counts.
  Persist those counts at session close and preserve invalidation on late results. Replaying a split or a release
  message must never create a test execution or invalidate counts.

## Everything that keeps working

Check every row in the applicable column before releasing that part. Part A requires no Part B implementation.

| Feature today | With Part A | With Part B |
|---|---|---|
| Duration-based local placement | Keep the launcher's effective requirements and explicit local pins | Preserve the original placement and `@AgentRequirement` precedence for each unit |
| `fallbackLocal` when the coordinator is unreachable | Preserve the configured policy | Preserve the configured policy |
| Lost units | Respect `fallbackLocal` and the existing remote-only restriction | Apply the same rules to each lost descendant's retained units |
| Live result replay and Surefire XML reports | Written when the test step ends | A unit is replayed once, from its owning piece and completing attempt |
| Worker outputs copied back (`HostOutputCommitter`) | Unchanged | Pieces with outputs never move |
| Failsafe `integration-test` and `verify`, with set-up and tear-down steps | Move together, in order | Unchanged |
| `DeferredTestFailures` verdict | Same handling, now also in background lanes | Unchanged |
| Session resume (`RESUME_SESSION_ID`) | Unchanged | Durable membership scopes descendant events, and replay rebuilds the pending set from stored splits |
| `maxRetries` | Unchanged | Per piece, P2 included |
| Abort, shutdown hook, interruption | Maven extension owns abort and stops the background lane executor | Unchanged |
| Quarkus bootstrap inputs | Unchanged | Copied to P2 |
| `-Dtest`, `-Dit.test`, `skipTests`, `citrus.test.distribution.skip` | Unchanged: read by the same steps | Unchanged |
| `rememberPlacement` | Unchanged | Unchanged |
| Isolated tests (`IsolatedTestLock` and the coordinator's isolation check) | Unchanged | P2 carries P's isolation need |
| `prewarm` | Unchanged | Unchanged |
| Shared and borrowed workers across sibling shards | Unchanged | Recheck pool, slot, lending and isolation rules when assigning P2 |
| Waterfall and session summary | Measure overlap and serial waits | Show child bars and distinct test counts per location |
| Builds without the new settings | Exactly as today | Exactly as today |

## Risks and how we check them

| Risk | Check |
|---|---|
| Running a step from our own thread after Maven marked the module done breaks something inside Maven 3.9.8, for example plugin class loading or log context | The Part A spike runs Surefire and Failsafe this way on a small reactor and on the `tools` shard, then compares reports with a normal run. |
| A foreground goal overlaps even though it needs serial execution | The extension checks both lanes and drains earlier lanes before a serial module. The spike runs a non-thread-safe foreground goal and a module with ineligible test goals while test work is pending, and checks that neither overlaps a lane. |
| Several local test JVMs per shard compete for ports | The CI workflow already runs Citrus test modules in parallel, which relies on tests using free ports. The benchmark watches for port clashes. |
| The build host runs too many JVMs | Record peak memory, CPU, active forks and queue depth across simultaneous builds. Verify that a saturated queue applies backpressure and interruption releases all lanes. |
| A `prepare-package` or `package` goal consumes test output | Only recognized safe executions can cross ahead of tests. A fixture binds a package goal that includes a file generated by Surefire, and compares the resulting artifact contents with and without Part A. |
| A JUnit hook changes how kept tests run or lets the donor run fixtures for a moved group | Spike B compares a normal run with a split run using parallel execution, Spring and Quarkus. It also records fixture and constructor calls from released groups and verifies that only the recipient runs them. |
| A release races with group preparation, a natural skip or final completion | The test JVM arbitrates those transitions under one lock. The coordinator commits any remaining split before marking the donor terminal. |

## Delivery order and how we prove it

### Benchmark method

Use the six-shard reference launcher on the same Mac and worker pool. Time the entire invocation from launcher
start through the final report checks. Use at least three paired runs per comparison, alternating which variant
runs first. Record individual times, spread and medians. Calculate the reduction as
`100 × (median baseline time − median candidate time) / median baseline time`. Shard durations, idle slot
seconds and waterfall gaps help explain the result. Only elapsed time for the whole build determines the gain.

Within each on/off comparison, hold the source revision, Maven goals, test selection, hardware, worker image digest,
capacity, capabilities, initial history and cache state constant. Restore the starting state before each run.
Change only the setting under test. Record peak memory, CPU, test JVM counts, queue depth and startup timings.
If variation obscures a decision, repeat the comparison and retain all results. Inconclusive evidence cannot
advance a feature.

Require every test identity, outcome, report and verdict to match under the comparison rules above. Reject
resource exhaustion or any failed applicable enterprise check. Separately compare each candidate with its
pre-change build, keeping the new feature off. Check both switches off. If Part A shipped, also compare
Part B revisions with Part A on and sharing off. Require unchanged behaviour and request bytes, with no reproducible performance
regression. A faster run cannot compensate for a failed check.

### Baseline and Part A

Measure the current build with both features off. Break down preparation, input transfer, JVM or executor
startup, discovery and test execution where timings exist. Mark missing measurements as unknown. Evaluate
existing ways to reduce the largest costs, including `prewarm` where supported. Keep only reproducible
improvements that preserve correctness. Freeze that configuration for Benchmark A so startup savings are
accounted for separately.

1. **Spike A (throwaway).** On Maven 3.9.8 without `-T`, run a small reactor where one module's test steps run from the
   extension's own thread after the module is done, and where the end waits in front of `SessionEnded`. Confirm the
   reports, the final result and the reactor summary. Verify that the parallel builder keeps the normal lifecycle,
   that foreground goals requiring serial execution wait for background lanes, and that the test-output packaging
   fixture produces the same artifact contents. Verify that profile or command-line overrides disabling forks or
   setting multiple forks take the serial path. Include a downstream module that consumes an artifact added in
   `verify` and keeps the producer on the normal lifecycle. Identify the standard jar executions that can move
   ahead of tests. The spike must also settle how running a step from our own thread works:
   - the module's session copy keeps that module as its current project after Maven resets the shared session and
     moves on;
   - `MojoExecutor.execute` with that copy runs Surefire and Failsafe as Maven would, including dependency checks,
     plugin set-up and the log header;
   - the thread has the context class loader and Maven execution context needed for the deferred goals;
   - the end wait runs before Maven's own logger sees `SessionEnded`, including when other extensions wrap the listener.
2. **Part A.** Proceed only if Spike A proves safe lifecycle handling. Implement behind `backgroundTests`,
   add the launcher options and document the settings in the manual.
   Exercise the lane rule, queue saturation, interruption and end wait in Citrus and an unrelated Maven reactor.
   Inject a failing unit test and integration test with failure ignoring on and off. Compare the Maven verdict,
   fresh reports, launcher exit status and distribution session outcome separately against each baseline.
3. **Benchmark A.** Compare `backgroundTests=false` with `true`, with sharing off and no `-T`. Record eligible
   modules, actual overlap and time waiting at serial modules. Without observed overlap the result is inconclusive.
   Adopt Part A in the reference launcher only if **median whole-build time falls by at least 15%** and
   all checks pass. Otherwise keep the normal lifecycle and record the reason.

### Decision before Spike B

Resolve Part A first. Keep its selected setting fixed for all further comparisons. A failed Part A spike or
benchmark leaves Part A off and does not by itself justify sharing. If Part A is still under evaluation, wait.

1. With sharing off, compare the selected configuration against smaller initial partitions, adaptive sizing
   where supported and existing scheduling options such as lending. Measure extra startup costs and select
   the fastest repeatable configuration that passes the checks. This becomes the baseline for Part B.
2. In those baseline runs, identify intervals when a compatible slot is idle, no queued piece fits and a
   running piece delays the build's finish. Estimate which whole groups could still move under Part B's
   eligibility and timing rules. Use observed preparation boundaries from benchmark traces or instrumented
   fixtures. A missing test-start event alone cannot prove a group was untouched. Exclude uncertain groups.
3. Replay the observed schedule offline with those moves. Charge dispatch, transfer and recipient startup,
   respect actual slot availability and preserve dependencies. Recalculate the finish time of the entire build,
   including other shards that could become the slowest. Count each group once and avoid adding concurrent
   idle intervals together. Record assumptions, uncertainties and projected times alongside measured times.

**Start Spike B only if** repeated runs show this bottleneck and a conservative replay projects at least
**10% additional whole-build time reduction** against the selected baseline. Use the same median calculation
with projected times as the candidate. If the opportunity is smaller, uncertain or absent, retain the simpler
configuration and stop. Revisit only when new workload or capacity measurements change the decision.

For example, if the median falls from 1,000 s to 850 s with Part A and then to 800 s with smaller partitions,
Part B must project a finish in 720 s or less to warrant a prototype. With the same 800 s baseline, a measured
740 s would save only 7.5%, so sharing would stay off. These numbers illustrate the decision.

### Conditional Part B

1. **Spike B (throwaway).** Prove the pre-preparation gate for whole groups, including a nested class with multiple
   selected methods, a parameterized or dynamic test, and a case with observable constructor and fixture calls.
   Verify that mixed-engine or ambiguous selectors stay on the donor and that natural skips and fixture failures
   still report. Exercise direct forks and hosted executors with default isolation and with a configured network
   and shared work directory. Confirm `AUTO` in-process attempts stay ineligible. Trigger a logged failure on each
   forked path and compare the captured output and report with a run without sharing.
   If the Jupiter skip hook fails, apply the stop-and-split criteria or keep Jupiter ineligible. Verify the Citrus
   source boundary independently. Recheck the projection using only groups and modes proven safe by the spike.
   Stop if they no longer meet the 10% threshold.
2. **Part B.** Implement the messages, durable membership, atomic split and completion, host handling and dashboard
   labels behind `shareRunningWork`. Tests cover:

   - a live subscriber connected before the split, reconnect after the split, and a fresh launcher replaying from the
     stable receipt, including the drain path after local failure;
   - legacy and opted-out launchers attempting to recover a share-enabled receipt, plus opted-in submission to a
     coordinator that lacks split support;
   - a second-generation split and coordinator restart after the child commits but before dispatch;
   - donor loss before and after split commit, including the exhausted-retry path;
   - a group preparing or naturally skipping while a release is requested, and a new request after completion freezes
     the release snapshot;
   - completion arriving before the release answer, coordinator restart with an unanswered offer or during
     reconciliation, duplicate deliveries and stale answers from a previous attempt;
   - partial acceptance below the original payoff estimate, with every released group still assigned to a child,
     and repeated requests that would otherwise empty the donor;
   - mixed worker versions, a custom requirement and an annotation overriding a module requirement, including
     a recipient becoming ineligible between the offer and dispatch and a borrowed slot losing its reservation;
   - a worker idle before donor discovery, a matching queued piece arriving just before readiness, and duplicate
     readiness messages. Verify that queued work wins and a remaining idle slot can still trigger a move;
   - a forged frame matching a real offer, a tampered completion snapshot, oversized, partial and duplicate frames,
     cancellation during a request and cleanup with the optional shared work directory enabled;
   - switching sharing off while replaying a finished split submission, and refusing an incompatible coordinator
     downgrade while its history is retained;
   - upgrade, split rollback, restart and replay on HSQLDB and PostgreSQL, including a test observed remotely
     before local recovery, late results after close and matching session list and detail counts.

3. **Benchmark B.** Rerun the selected baseline on the candidate revision with `shareRunningWork=false` and
   compare it with `true`. Keep Part A, partition sizing and scheduling identical. Verify worker negotiation
   and record accepted releases, committed moves and startup costs. Include enabled runs with zero moves in
   the median. Without a committed move across the comparison the result is inconclusive. Adopt Part B in
   the reference launcher only if all checks pass and **measured whole-build time falls by at least another
   10%**. Otherwise keep sharing off. A projection alone cannot justify rollout.

## Left to the builder

- Class and method names, and where the new code lives inside the extension, coordinator and worker.
- The worker hook for honoring the group boundary, chosen in Spike B within the rules above.
- How the coordinator picks which tests to move, within "both workers should finish at about the same time".
- The exact log wording and dashboard tooltip text.
- Database schema for durable submission membership and atomic split and completion records, following the existing
  migration pattern.

## Calls made in this document

The first delivery targets Part A alone. Both switches default to off. The reference launcher can opt in
after the corresponding benchmark passes.

- Part A uses `citrus.test.distribution.backgroundTests` and `citrus.test.distribution.backgroundTests.max`,
  with a proposed default of four lanes.
- Part A checks the full module plan. A serial or unclassified plan drains pending lanes and runs in normal
  lifecycle order. Foreground goals that move ahead of tests start with verified standard jar executions, and
  background test goals start with one fork per execution.
- Part A targets Maven 3.9.8's single-threaded builder and internal step runner (`MojoExecutor`) for Spike A.
- A crash in a deferred test step can leave dependent modules already built and tested. The final result is
  still a failure.

The following choices apply only if the benchmark evidence justifies Part B.

- Part B proposes `citrus.test.distribution.shareRunningWork` and
  `citrus.test.distribution.coordinator.shareMinRemainingMs`, with a 60 s minimum before sharing.
- Each build opts in to sharing. That decision applies to its own submissions, including on a shared pool.
- Work sharing supports direct forks and hosted executors. The hosted adapter reuses the existing read-only input
  mount. Deployment configuration supplies the pool, launcher, network and optional test services.
- Part B starts with whole, untouched Jupiter class groups and independent Citrus sources. The Jupiter fallback
  can ship only if it proves the same boundary and preserves outcomes for kept groups.
- The split transaction persists the descendants' submission membership. Completion closes release admission and
  reconciles any remaining release before the parent becomes terminal.
