# When does distributing a Citrus test suite make the build faster?

An engineering case study of Maven scheduling, Docker workers and GitHub Actions shards  
25 November 2026 · Citrus Test Distribution

## Abstract

Eight Citrus workers ran Camel tests concurrently, yet the local build still took longer than the sharded CI workflow. The reason is a boundary between two schedulers. Maven releases test work as each project's lifecycle reaches Surefire or Failsafe. Citrus can divide that work among workers. The serial Docker build exposed work from one module at a time for its entire 27m 55s run. GitHub paid an up-front compile cost and then released six independent groups to separate runners. Its workflow finished successfully in 12m 52s.

This study reconstructs 462 partition intervals, examines the code and build configurations that produced them, derives a lower bound for the serial run, and compares the results with published studies of Maven and industrial build systems. Holding module order, partition boundaries and observed durations fixed, even an ideal eight-worker scheduler would require **at least 19m 01.6s** for the remote work in the serial run. Changing how Maven exposes work has greater potential than retuning assignment alone. The two-thread run demonstrated that mechanism: it overlapped modules for 8m 54s and finished in 16m 15s. Both Docker runs failed, and other inputs changed. The open question is whether distributing a *complete* build beats direct Maven with the same thread count and resources. [Local measurements][metrics] · [Partition dataset][csv] · [GitHub workflow][ci]

## 1. Research questions and evidence

1. **What runs where?** Does an eight-worker pool build eight modules, or can it only execute tests Maven has already made available?
2. **What limited the observed builds?** How much can be attributed to the order in which work became available, the size of individual partitions, or machine capacity?
3. **Did the faster configurations do equivalent work?** What do missing test results, local Playwright execution, and Maven's skipped modules mean?
4. **What should Citrus change first?** Which improvements fit the current test-distribution architecture, and what would require a distributed build system?

The unit of comparison for developer feedback is elapsed time to a trustworthy verification result. A **module** is one Maven reactor project, including projects that only aggregate others. A **work unit** is an independently selected part of a JUnit test plan. A **partition** is a batch the coordinator assigns to one worker. One partition can execute many reported test cases. A **shard** in the GitHub workflow is an independent Maven invocation covering one or more modules. Counting workers, projects, partitions and test cases answers four different questions.

| Evidence | Result | What it establishes |
| --- | --- | --- |
| Original screenshot session, 15m 35s | 60 modules passed, 4 failed, 41 skipped. The coordinator counted 15,957 passed, 31 failed and 9 skipped tests. | The apparent stop around 16,000 came from an incomplete reactor. That count was passed tests, not a processing limit. [Session][original] |
| Serial Docker session, 27m 55s | 80 passed, 3 failed, 22 skipped. Eight workers received 226 partitions from 60 modules. | Detailed trace of real within-module parallelism and zero cross-module overlap. [Waterfall][serial] |
| Two-thread Docker session, 16m 15s | 93 passed, 3 failed, 9 skipped. Eight workers received 236 partitions from 70 modules. | Independent modules overlapped on the same pool. Worker tooling, fixtures, history and browser placement also differed. [Waterfall][t2] |
| GitHub Actions run 54, 12m 52s | Compile built 105 projects with tests skipped. Six shards selected 89 non-aggregator modules. Reports contained 19,083 passes and 9 skips. | A successful full workflow on a different revision and resource allocation. [Workflow][ci] · [Report][ci-report] |
| Earlier controlled local comparison, 104 modules | Across two Maven invocations, direct execution took 10m 04.9s and six-worker distributed execution took 17m 38.0s. All 17,758 case identities and outcomes matched. | The strongest evidence here for a local developer choosing direct Maven. It used another revision and a serial reactor. [Controlled comparison][controlled] |

The Docker observations came from a working checkout based on `7c50437c2aef`. GitHub tested `ac5b090dae70`. Local session clocks exclude starting Compose and bootstrapping the Maven extension. GitHub's clock includes provisioning, compile, shard setup, reporting and scheduling gaps. Source inspection establishes execution boundaries. Partition intervals establish concurrency. Neither measures CPU saturation, disk pressure, time spent inside each fixture, or the causal effect of a configuration change in isolation. [Launcher script][script] · [Pinned CI workflow][workflow]

## 2. Following one test from the checkout to its Maven report

Consider a test in `citrus-http`. The developer launches Maven on the host. Maven resolves reactor dependencies, runs the module's generators and compiler, and invokes its test plugins. The distribution extension opens a coordinator session for the build. When the JUnit launcher intercepts a test invocation, it discovers the work available **in that invocation**. A later integration-test goal can submit a different batch from the same module. The `-all` argument selects the reactor. It does not put 105 module jobs into a queue at startup. [Maven reactor guide][maven] · [Citrus extension][extension] · [Citrus launcher][launcher]

The launcher packages compiled test classes, dependency jars and declared workspace inputs. It checks content hashes with the coordinator and sends missing content. The coordinator records sessions and timing history in PostgreSQL and serves artifact content from its blob storage. A worker obtains its assigned partition, fetches content missing from its own cache, prepares its execution environment and runs the selected tests. Results return to the host, where Surefire or Failsafe receives them. The submitting test goal must resolve its assigned work before Maven can complete that lifecycle phase. Locally pinned tests can execute alongside a remote submission. A module whose POM sets distribution `skip=true` uses the host test plugins directly. [Execution flow and placement][manual] · [Launcher implementation][launcher] · [Local deployment][docker]

| Scheduler or process | Work it controls | What limits its concurrency |
| --- | --- | --- |
| Host Maven reactor | Compile, package, test and verify for a project | Ready projects, reactor dependencies and Maven thread count. `-T 2` permits two concurrently building projects. Either may be compiling or running host tests. |
| Citrus coordinator | Partitions from submitted test goals | Available work units, estimated durations, required capabilities, partition policy and eligible workers. |
| Rancher Desktop engine | Worker containers and sibling containers created by tests | The shared VM had four CPUs and 7.75 GiB of memory. Eight worker processes and their fixtures contend for those resources. Some waiting tests can overlap efficiently. |
| GitHub matrix | A separate Maven process and runner for each shard | Compile artifact availability, module selection and the slowest shard before reporting. |

### Where LPT helps

Longest-processing-time-first scheduling (LPT) happens **at the coordinator**. It groups submitted units by required capabilities, orders the units in a group by estimated duration, and gives each unit to the least-loaded eligible partition with room. Batch sizing and the configured limits on duration or waves influence how many partitions exist. Historical estimates can improve balance when costs repeat. A worker executes the partition it receives. Under `SINGLE`, a submission becomes one partition. Two test phases of the same `SINGLE` module can therefore produce two partitions over the life of the build. [Scheduler implementation][lpt] · [Testcontainers policy][tc-pom]

For `citrus-camel`, the serial session distributed 12 partitions carrying a total of 24m 00.5s of assigned time within 4m 53.7s. For the Testcontainers connector, 23 units in one submission produced one partition that ran for 3m 45.4s. Its estimate was 23s. Better estimates might change when the coordinator serves that work relative to other ready work. The entire submission still occupies one slot. Repartitioning it would change the module's deliberate policy for limiting pressure on the shared engine. Releasing an independent module alongside it preserves that policy. [Partition dataset][csv] · [Testcontainers POM][tc-pom]

## 3. Analyzing the scheduling constraint

We swept the partition start and finish events and counted active partitions and distinct active modules on each interval. Adjacent events with an identical timestamp were applied together. Intervals include their start and exclude their finish. The figure uses a common elapsed-time axis. A vertical dashed line marks the session end. White space before that line means no remote partition was active; Maven could still be doing useful work.

![Active worker partitions plotted against elapsed minutes. The one-thread trace has long single-partition stretches. In the shorter two-thread trace, orange segments show simultaneous assignments from two modules.](citrus-test-distribution/worker-occupancy.png)

*Figure 1. Assigned worker slots reconstructed from all 462 partition intervals. Height measures concurrent assignments. A busy slot can be waiting for a container, file transfer or network response.* [Download the underlying intervals][csv]

In the serial session the average was 2.31 occupied slots. Exactly one slot was occupied for 14m 00.4s and zero for 3m 59.6s. In the two-thread session the average rose to 4.08. For 8m 54.1s at least one partition from each of two modules was active. All eight slots were occupied for 1m 49.9s of that overlap. Zero-slot time fell to 38.3s. These observations show that a second source of ready work actually reached the workers. They leave open how much a third source could contribute on the same four CPUs. [Session measurements][metrics]

### How far could partition scheduling alone go?

Take the original 226 serial-run partitions as fixed jobs. For a module, let `W` be the sum of its observed partition durations and `L` its longest partition. Even granting eight immediately available workers, perfect knowledge, no deployment cost and immediate eligibility for every partition in the module, the module needs at least `max(W/8, L)` elapsed time. A partition must finish on one worker, and eight workers can supply at most eight seconds of assigned time per elapsed second. This is a lower bound on a deliberately optimistic replay. The measured durations include waiting as well as execution.

| Fixed-duration calculation for the serial trace | Result |
| --- | ---: |
| Sum of all partition durations | 3,860.9 worker-seconds |
| Divide by eight with every module available at once | 8m 02.6s lower bound |
| Construct a schedule with all partitions eligible at the start | 8m 02.9s |
| Sum of the per-module bounds with serial module admission | **19m 01.6s** |
| Construct a schedule one module at a time | 19m 08.5s |
| Actual coordinator session, including host intervals | 27m 54.6s |

The 8m 02.6s figure is the tempting estimate behind “eight workers should be faster.” It uses only total work and ignores module release order. To check whether either bound is attainable in its relaxed model, we sorted whole partitions by observed duration and repeatedly assigned the longest remaining one to the least-loaded worker. With all modules eligible, this constructs an 8m 02.9s schedule. Repeating it separately inside each serial module constructs a 19m 08.5s schedule. Thus the best possible schedules lie within 0.3s and 7s of their respective lower bounds. Relaxing the admission constraint changes the modeled finish by about eleven minutes. In a real reactor, module dependencies, phase order and artifact availability determine which overlap is legal. The 19m bound already exceeds the successful CI workflow's 12m 52s. **Reordering these same fixed partitions inside each module cannot close that gap.** To go below the bound, at least one assumption must change: overlap modules, subdivide a long partition safely, shorten its execution, or give the workload a different environment. The difference between the bound and observed elapsed time cannot be assigned wholesale to scheduler overhead. Successive test phases, capability constraints, host work and changes in contention all matter. [Interval data and reproduction method](#appendix-reproducing-the-scheduling-bound)

### How GitHub gets a different critical path

CI first installs artifacts from the checkout, then makes them available to the shard runners. Six Maven processes started within one second of one another. The Camel job took 10m 32s and the Tools job 9m 43s. Most of the latter fit inside the former. Compile (1m 58s), Camel (10m 32s), reporting (13s) and nine seconds of gaps explain the 12m 52s users waited. GitHub lists 45m 16s of summed job time. That sum answers a resource-usage question; it does not measure charges or developer waiting time. The local machine had a single shared Docker engine. The CI jobs had distinct runner environments. [Run usage][usage] · [Shard-level evidence][metrics]

The local and CI commands both request Maven `verify`. The host wrapper uses `--fail-at-end`, enables Citrus distribution and points the build at the local coordinator. The two-thread invocation additionally supplied `-T 2`. Each CI test job uses `verify -pl <assigned modules> -Pplaywright-runtimes`, skips source and Javadoc generation, and reads its upstream artifacts from the compile job. The local Playwright POMs use the installed browser on the Maven host. These commands exercise different placement and provisioning paths even when their test identities agree. [Local launcher][script] · [CI commands at the tested revision][workflow]

An instructive counterexample is Camel itself. Its 330 cases passed in both environments. The local serial reactor's Camel module took 4m 56s, compared with 10m 01s for the CI Camel verification step. Their environments and measurement boundaries differ, but a fast local module and a slower overall build clearly coexisted. Improving the largest module helps the developer only insofar as it shortens the chain determining the finish time. [Camel job][camel-job] · [Serial waterfall][serial]

## 4. What related research explains

**Scheduling theory.** Graham's LPT analysis asks how closely a schedule approaches the best assignment of a known set of independent jobs to identical processors. The classical bound is a factor of `4/3 − 1/(3m)` for `m` processors. Its assumptions matter here. Citrus sees estimated durations, capability groups, batch limits, and submissions arriving at different times. Several workers share physical CPUs and one container engine. The theorem explains the rationale for placing long units first. It supplies no approximation guarantee for the whole Maven build. [Graham, SIAM Journal on Applied Mathematics, 1969][graham]

**Empirical Java evidence.** Candido, Melo and d'Amorim compared sequential execution with project-configured parallel execution. Among 13 projects in their comparison, Log4J2 saw essentially no gain because the time-dominant modules remained serial. Chaos obtained 1.03× with one expensive class. Takes obtained 10.53× with expensive work spread across many independent classes. The relevance to Citrus is the contrast within the study. Compare the distribution of time over runnable units before deciding between more workers and different partition boundaries. [ASE 2017, Table II and discussion][candido]

**A Maven test-distribution deployment.** In a published Jetty experiment, Develocity's team reduced a serial Maven build from 51m 35s to 22m 35s with ten remote agents. Splitting six slow classes brought it to 20m 12s. Jetty had enough remotely executable work within goals to benefit even under a serial reactor. The agents supplied remote capacity. Citrus's local containers shared one machine. Develocity 3.5 also describes transfer of declared inputs and the need to provide external services at the execution site. Both performance and portability depend on what the test goal can make explicit. [Jetty experiment][jetty] · [Develocity 3.5 manual][develocity]

**Distributed builds and shared resources.** Microsoft's CloudBuild schedules dependency-ready build work and considers critical paths, placement and data movement. It must model build outputs and dependencies to move that boundary beyond the test process. Research on industrial test scheduling by Mossige and colleagues separately models machine compatibility and shared resource limits. For Citrus this suggests two different questions: can a worker access Docker, and how many simultaneous fixture starts can this particular engine sustain? A Boolean capability answers the first. Measuring startup latency, memory pressure and throughput at different concurrency levels would answer the second. [CloudBuild, ICSE 2016][cloudbuild] · [Time-aware test scheduling][shared]

## 5. Correctness is part of the performance result

**Why the dashboard showed 15,957.** The earliest run had four failed modules: HTTP, Docker, Camel and the Test Distribution Maven extension. Maven's fail-at-end behavior allowed independent work to finish and skipped 41 projects downstream. As a result, the coordinator never had the full suite to count. In the two-thread run there was a second reason why counts differed. The coordinator recorded 18,078 passing cases, while fresh Maven XML on disk contained 18,709 passes, five failures and ten skips. Both Playwright modules contributed host results: 536 connector unit cases, 39 connector integration cases and 31 Cucumber cases. The remaining count difference cannot be explained from Playwright alone. Reconciliation needs test identities and outcomes across both reporting paths. [Original session][original] · [Maven fail-at-end semantics][cli] · [Report accounting][metrics]

**Why a host test passes and its worker equivalent fails.** Citrus can transfer a classpath and declared inputs. This does not reproduce a developer's filesystem layout, installed programs, browser cache or loopback network. HTTP tests that open a path below the module working directory need that path in the worker workspace even if Maven has also copied the same file onto the classpath. Git and JBang are executables that invoked test code expects to find. Chromium is a platform-specific runtime; this checkout keeps both Playwright modules on the Maven host through their POMs. All 606 host cases passed in the two-thread run. Each is a different dependency with a different remedy. [Workspace guidance][manual] · [Worker runtime and Playwright placement][docker]

**Why the PostgreSQL service in the stack did not fix JDBC.** The coordinator's database stores run history. The JDBC integration suite explicitly starts a separate PostgreSQL container with its own database and schema. Its setup binds port 5432 on the Docker engine host, but the test configuration connects to `localhost:5432/testdb`. Inside a worker, loopback reaches the worker itself. Five scenarios reported connection refusal. The precise repair to evaluate is to let Docker choose an available port and supply the connection information from the started Testcontainers instance to the scenario. Verify both host and worker execution, including concurrent independent fixtures. This also removes a fixed-port collision risk. [Fixture setup][jdbc-setup] · [Scenario configuration][jdbc-config]

**What the Docker socket changes.** A containerized worker can ask Rancher's engine to launch sibling containers. The permission gives access to the engine; it does not put siblings on the worker's loopback interface or make worker-private paths visible on the daemon host. The Compose fixture was changed to serve its test content without depending on a worker-only bind source, and to use an exposed service address. Its Java, XML and YAML cases passed in the focused 40-test connector run. The Testcontainers connector also succeeded in the two-thread reactor. That success can coexist with failures in a different module's JDBC fixture. [Testcontainers sibling-container pattern][siblings] · [Develocity agent deployment guidance][agent] · [Compose fixture][fixture]

**Why retries and timeouts require diagnosis.** The serial run's Cucumber partition reported only `closed`. In the two-thread run a WebSocket module partition received no progress on a blob download for one minute and a Knative module partition reported an oversized HTTP/2 frame. Those are different observations. No trace here identifies the origin of the malformed frame or proves that CPU or bandwidth caused the stall. Capture worker and coordinator logs over the same interval, digest, bytes received, protocol, worker identity and attempt. Replay the same artifact transfer with one and two simultaneous requests, then vary cache warmth. Track repeat failures by worker and digest. Retrying a transfer before test execution has different consequences from replaying tests that have already created external state. [Session failures][t2-failures] · [Worker cache and stall behavior][manual]

## 6. Which architecture fits the goal?

| Option | How it changes elapsed time | What it costs or requires | Evidence-based use |
| --- | --- | --- | --- |
| Direct Maven on the developer host | Avoids packaging, transfer, remote JVM startup and replay. Maven threads can still overlap independent modules. | Shares the host's resources and installed tools. May require fixture isolation for parallel execution. | Primary local control. The prior matched 104-module case favored it by 7m 33s. |
| Host Maven with distributed test goals | Overlaps partitions within a long goal, as observed for Camel. More than one Maven thread can feed those workers. | Pays a fixed cost per submission and partition. The eight local workers still share one VM. | Useful for testing distribution itself and suites with enough work to amortize setup. Establish an end-to-end win against direct Maven before choosing it for speed. |
| Prebuild once, shard modules onto runners | Releases whole groups concurrently after artifact installation. Each shard retains Maven's ordinary verification behavior. | Requires compatible artifacts, balanced shard assignments and runner capacity. The longest shard sets the finish time. | Demonstrated by CI run 54. A comparable local design would need isolated workspaces and an artifact handoff as well as separate processes. |
| Schedule whole module builds dynamically | Could select ready modules by downstream critical path and move compile, generation and tests together. | Requires a dependency graph, an artifact and generated-output contract, placement, duplicate-work handling and consistent failure propagation. | Separate build-system design if module execution across machines is the product goal. Test-partition fairness or a larger worker pool cannot implement these contracts. |
| Combine shards with selective test distribution | A shard with a dominant splittable goal can offload that goal while other shards progress. | Adds another scheduling layer, data transfers and possibly more runner time. A shared worker pool can become the bottleneck. | Future controlled CI experiment for a shard proved to determine completion. The local case offers no evidence to replace the existing CI workflow. |

A concrete break-even question for any one module is whether the reduction in its test execution time exceeds the added discovery, packaging, dispatch, staging, JVM and result-return time **on the build's critical path**. The local launcher disables duration-based local bypass for this verification run. That is useful for exercising worker compatibility across modules, but gives even a small eligible suite an opportunity to incur remote overhead. Measure direct and distributed goal time with warm and cold caches before choosing a bypass threshold. Cache-hit counts alone omit bytes and which worker actually had the content. The two runs saw 9,352 of 9,749 and 11,661 of 11,743 digests already cached in the coordinator's session accounting; they still had different worker-side behavior. [Launcher options][script] · [Distribution settings][manual] · [Recorded sessions][metrics]

## 7. Experiments that would settle the remaining questions

**First establish one complete workload.** Freeze the checkout, working-tree changes, JDK, Maven version, profiles, test selection, worker image and VM resources. Make the JDBC endpoint portable and investigate both transport failures. Keep host browser placement explicit and run the same browser cases in all arms. Save Maven's 105 reactor statuses and fresh XML indexed by module, phase, test identity and outcome. Declare in advance how repeated and dynamic cases are identified. A run with a missing module, extra failure or unexplained difference in skips is a reliability result. Preserve it separately from timings for successful full verification.

| Question | Controlled comparison | Observation that would change the decision |
| --- | --- | --- |
| Does remote execution beat direct Maven on this machine? | Cross direct/distributed with one/two Maven threads. Same checkout, fixture state, 105 modules, profiles and XML contract. Use the same timed verification boundary; also measure the complete user command. | Compare distributed against direct *at the same thread count*. Matching outcomes and a repeatable reduction in the developer's wait would support using distribution locally for speed. |
| Is the bottleneck work availability or the VM? | Start with the same two-thread setup. Change worker count at fixed VM resources. Separately change VM CPU or memory at fixed worker count. | Idle registered workers alongside an empty ready queue point toward release order. A persistent ready queue plus CPU throttling, memory pressure or growing startup times points toward resource contention. |
| Is partition setup worth paying for short suites? | Pair warm and fresh worker-cache executions of the same module and keep coordinator cache state explicit. Compare remote and direct timings over the same selections. | Large fixed staging/fork times support local bypass or coarser batching. One dominant test with otherwise idle workers supports investigating a safe split. |
| Could a distribution-assisted CI shard beat the current matrix? | On the same revision and total runner capacity, compare current sharding with distribution on the critical shard. Match artifact reuse, profiles, browser installation and case outcomes. | Require a lower full-workflow median and disclose aggregate runner time. A faster shard that finishes before the existing critical shard may save resources without improving feedback time. |

Use at least three interleaved warm repetitions per arm as an exploratory series and publish every result. Rotate the order, record competing workloads and separate cold-start costs. Report medians and ranges; if results change sign between repetitions or the range approaches the claimed improvement, collect more paired runs before changing a default. An earlier same-revision, 95-module experiment held six workers fixed: one Maven thread took 18m 08s, two took 14m 16s, four took 13m 39s. Each setting had one measurement. Those numbers justify testing two threads first. They do not establish a production default. [Earlier experiment][controlled]

### Trace fields needed for attribution

For each module record when its prerequisites completed, when Maven started it, and when each test phase entered and returned. For each submission record test discovery, hashing, missing **bytes** and upload time. For each partition record eligibility, queue delay, assignment, worker-local cache hits and bytes fetched, workspace materialization, JVM startup, first test, last test and report acknowledgement. Join these records by session, module, phase, partition, worker and attempt. Measure durations on a common clock or use process-local monotonic intervals with correlated events. Sample CPU use, throttling, memory pressure, disk and container startup on the engine VM alongside the host Maven process.

These observations discriminate between explanations that look identical in a waterfall. A long bar with a late first test points to staging or startup. A long bar with prompt first execution and a slow fixture points to the tests or their services. Many idle workers before Maven submits anything point to an upstream release constraint. A long ready queue with eligible idle workers points to dispatch. A long ready queue with all eligible workers busy calls for examining work granularity and resource capacity. [CloudBuild's scheduling and placement measurements][cloudbuild] · [Develocity execution metrics][develocity]

### Base case study, 26 November 2026

Two changes can affect startup independently. Increasing the unit partition size to 27 lets Base run its unit suite in eight isolated JVMs instead of sixteen. Sharing input preparation lets two slots on a worker use one verified, unpacked copy of the compiled classes and resources. Each partition still gets private writable files and starts a fresh JVM. JAR handling remains per slot.

All trials ran local Maven `verify` on `core/citrus-base` with eight Local Docker workers and two available slots each. The earlier pair used private preparation. The next four trials alternated scheduling with sharing enabled, starting with size 27. The first also recompiled Base after building the worker. For the final controls, both groups used the same image and precompiled Base. Each group began with freshly recreated workers and the default schedule, then ran size 27 on warmed workers. A default retry followed the shared size-27 run.

| Session in execution order | Unit + IT partitions | Median before first unit test | Median shared input wait | Maven verify | Passed / failed |
| --- | ---: | ---: | ---: | ---: | ---: |
| [Earlier default](http://127.0.0.1:18765/ui/index.html#session/sess-505c64b0-51c/waterfall) | 16 + 1 | 10.3s | — | 1m 18s | 11,332 / 0 |
| [Earlier size 27](http://127.0.0.1:18765/ui/index.html#session/sess-4755e469-878/waterfall) | 8 + 1 | 5.1s | — | 1m 04s | 11,332 / 0 |
| [Alternating 1 · size 27](http://127.0.0.1:18765/ui/index.html#session/sess-c95ba388-4fe/waterfall) | 8 + 1 | 7.8s | 1.10s | 1m 15s | 11,332 / 0 |
| [Alternating 2 · default](http://127.0.0.1:18765/ui/index.html#session/sess-bb72d258-b45/waterfall) | 16 + 1 | 13.0s | 0.60s | 1m 10s | 11,332 / 0 |
| [Alternating 3 · size 27](http://127.0.0.1:18765/ui/index.html#session/sess-7f07969c-a4a/waterfall) | 8 + 1 | 5.3s | 0.46s | 1m 03s | 11,332 / 0 |
| [Alternating 4 · default](http://127.0.0.1:18765/ui/index.html#session/sess-0947683d-6f2/waterfall) | 16 + 0 | 12.7s | 0.34s | 1m 07s | 11,330 / 1 |
| [Control · default](http://127.0.0.1:18765/ui/index.html#session/sess-3c87a5ed-f47/waterfall) | 16 + 1 | 16.9s | — | 1m 23s | 11,332 / 0 |
| [Control · size 27](http://127.0.0.1:18765/ui/index.html#session/sess-06b52972-147/waterfall) | 8 + 1 | 5.6s | — | 1m 40s | 11,332 / 0 |
| [Shared · default](http://127.0.0.1:18765/ui/index.html#session/sess-d9f0488a-204/waterfall) | 16 + 0 | 14.5s | 0.87s | 1m 20s | 11,330 / 1 |
| [Shared · size 27](http://127.0.0.1:18765/ui/index.html#session/sess-5fa4bc95-971/waterfall) | 8 + 1 | 5.9s | 0.51s | 1m 09s | 11,332 / 0 |
| [Shared · default retry](http://127.0.0.1:18765/ui/index.html#session/sess-be479ff6-595/waterfall) | 16 + 0 | 9.5s | 0.41s | 1m 04s | 11,330 / 1 |

Median time before the first test uses the earliest recorded test finish minus that test’s duration, measured from partition start. The shared wait uses worker timestamps and covers only the time until the worker’s input snapshot is ready. On the 16-partition shared runs each worker prepared the unit inputs once and supplied both slots. The integration partition needed its own input set. The waterfall shows both preparations on the corresponding worker’s Inputs lane. Adding waits across slots would count overlapping time twice.

The earlier pair favored larger partitions by 14s. In the final size-27 comparison, private preparation took 100s and shared preparation took 69s. With eight unit partitions spread over eight workers, a second unit partition never consumed those prepared inputs. That difference therefore cannot be credited to reuse between slots. The 16-partition runs demonstrated reuse directly. Their total time also includes copying private directories, launching test JVMs, reporting results and Maven packaging.

Three default-scheduled shared runs failed in `CurrentDateFunctionTest.testFunction`. The test reads the expected calendar and the function reads the clock again. Each failure differed by one second. Maven stopped before Failsafe, so those three times are excluded from full-run comparisons. Each successful run passed 11,331 unit cases and one integration case with zero skips. The experiment supports keeping size 27 as a Base-specific tuning option. The small sample, worker cache order and variation between full runs limit any claim about the wall-time benefit of shared preparation.

## 8. Conclusions and limits

For local developers, the available matched evidence favors direct Maven for full-suite speed. The Docker stack has independently demonstrated value for validating worker portability, reporting and execution of expensive test goals. For the Citrus distribution implementation, the next performance decision is whether two-thread distributed Maven wins against two-thread direct Maven on a fully passing, identical checkout. For shared CI, the six-shard result establishes a strong baseline with real concurrent capacity. A change there needs its own matched study.

Three limits govern those conclusions. First, both November 25 Docker runs failed, with different subsets of modules reaching verification. Second, worker images, Playwright placement, execution history and cache state changed between runs. Third, local ARM64 and CI AMD64 environments had different resource allocations and measurement boundaries. The interval reconstruction proves concurrency; the lower bound proves a constraint under fixed durations. Neither estimates the speedup of an untested CI design or the CPU time lost to any one cause.

## Appendix: reproducing the scheduling bound

The [interval dataset][csv] preserves one row per partition from the two completed coordinator sessions, including failed partitions. Start and finish offsets use milliseconds relative to the coordinator session opening. The session duration includes the leading and trailing intervals with no assignments. The CSV can be analyzed without access to the original localhost dashboard. From the directory containing this paper, the following standard-library Python program reproduces the serial bound, occupancy and cross-module overlap.

```python
import csv
from collections import Counter, defaultdict

sessions = defaultdict(list)
with open("citrus-test-distribution/partition-intervals.csv", newline="") as source:
    for row in csv.DictReader(source):
        sessions[row["session"]].append(row)

def pack(times):
    loads = [0] * 8
    for duration in sorted(times, reverse=True):
        least_loaded = min(range(8), key=loads.__getitem__)
        loads[least_loaded] += duration
    return max(loads)


for session, rows in sessions.items():
    wall = int(rows[0]["session_ms"])
    events = defaultdict(list)
    durations = defaultdict(list)
    for row in rows:
        start, finish = int(row["start_ms"]), int(row["finish_ms"])
        module = row["module"]
        durations[module].append(finish - start)
        events[start].append((module, 1))
        events[finish].append((module, -1))

    active = Counter()
    overlap = previous = 0
    for time in sorted(set(events) | {0, wall}):
        if len(+active) >= 2:
            overlap += time - previous
        for module, change in events[time]:
            active[module] += change
        previous = time

    work = sum(sum(values) for values in durations.values())
    print(session, len(rows), "partitions", round(work / wall, 2), "mean occupied",
          round(overlap / 1000, 1), "seconds of module overlap")
    if session == "sess-a5f71577-697":
        floor = sum(max(max(values), sum(values) / 8) for values in durations.values())
        print(round(floor / 1000, 1), "seconds, fixed partitions and serial modules")
        print(pack(t for values in durations.values() for t in values) / 1000,
              "seconds, constructed all-ready schedule")
        print(sum(pack(values) for values in durations.values()) / 1000,
              "seconds, constructed serial-module schedule")
```

The [measurement report][metrics] contains the shard table, run clocks, CI artifact retrieval commands and test-count conventions. Its local source links point to the checkout used for this study. The GitHub workflow link below is pinned to the commit that produced run 54.

[metrics]: ../metrics/2026-11-25-local-docker-workers-and-ci-shards.md
[controlled]: ../metrics/2026-11-24-full-repo-partition-overhead-reduction-comparison.md
[csv]: citrus-test-distribution/partition-intervals.csv
[original]: http://127.0.0.1:18765/ui/index.html#session/sess-e4525352-1f9/waterfall
[serial]: http://127.0.0.1:18765/ui/index.html#session/sess-a5f71577-697/waterfall
[t2]: http://127.0.0.1:18765/ui/index.html#session/sess-66ef7640-40d/waterfall
[t2-failures]: http://127.0.0.1:18765/ui/index.html#session/sess-66ef7640-40d/failures
[ci]: https://github.com/asuruceanu/citrus/actions/runs/45677059201
[ci-report]: https://github.com/asuruceanu/citrus/actions/runs/45677059201/job/139434706295
[workflow]: https://github.com/asuruceanu/citrus/blob/ac5b090dae70fdb75e2f38831b6d2808fe9e12b5/.github/workflows/build.yml
[camel-job]: https://github.com/asuruceanu/citrus/actions/runs/45677059201/job/139428467227
[usage]: https://github.com/asuruceanu/citrus/actions/runs/45677059201/usage
[maven]: https://maven.apache.org/guides/mini/guide-multiple-modules.html
[cli]: https://maven.apache.org/ref/3.9.8/maven-embedder/cli.html
[manual]: ../../../src/manual/tools-test-distribution.adoc
[extension]: ../../../tools/maven/citrus-test-distribution-maven-extension/src/main/java/org/citrusframework/mvn/distribution/TestDistributionLifecycleParticipant.java
[launcher]: ../../../tools/citrus-test-distribution/src/main/java/org/citrusframework/distribution/junit/DistributedLauncher.java
[lpt]: ../../../tools/citrus-test-distribution-coordinator/src/main/java/org/citrusframework/distribution/scheduler/LptPartitionScheduler.java
[script]: ../../../tools/citrus-test-distribution/docker/run-tests.sh
[docker]: ../../../tools/citrus-test-distribution/docker/README.md
[tc-pom]: ../../../connectors/citrus-testcontainers/pom.xml
[jdbc-setup]: ../../../tools/cucumber-steps/citrus-cucumber-jdbc/src/test/java/org/citrusframework/cucumber/steps/jdbc/SetupSteps.java
[jdbc-config]: ../../../tools/cucumber-steps/citrus-cucumber-jdbc/src/test/resources/secrets.properties
[fixture]: ../../../connectors/citrus-testcontainers/src/test/resources/org/citrusframework/testcontainers/integration/compose/compose.yaml
[graham]: https://doi.org/10.1137/0117039
[candido]: https://www.cin.ufpe.br/~damorim/publications/candido-etal-ase17.pdf
[jetty]: https://develocity.ai/blog/test-distribution-for-maven/
[develocity]: https://docs.develocity.ai/test-distribution/3.5/
[agent]: https://docs.develocity.ai/test-distribution/3.5/test-distribution-agent/#docker
[siblings]: https://java.testcontainers.org/supported_docker_environment/continuous_integration/dind_patterns/
[cloudbuild]: https://doi.org/10.1145/2889160.2889222
[shared]: https://arxiv.org/abs/1902.04627
