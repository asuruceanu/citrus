# Six Citrus shards on one Docker VM versus six GitHub runners

## 27 November follow-up — one partition per test phase

Six local shards finished in **10m 59s including preparation**, the fastest end-to-end result in this experiment. Using the same policy in one sequential Maven reactor took **31m 36s**. Both ran on the same four-CPU, 16 GB Docker VM with eight workers and two slots per worker. The coordinator journal confirmed that each of the **130 distributed submissions** produced exactly one partition in each run. Unit-test and integration-test submissions remained separate.

| Configuration | Partition policy | Slots per worker | Verification | Including preparation | End-to-end difference from GitHub CI |
|---|---|---:|---:|---:|---:|
| One local reactor | Adaptive partitioning | 2 | 25m 02s | 25m 50s | 12m 58s slower |
| One local reactor | One partition per test phase (A) | 2 | 30m 46s | 31m 36s | 18m 44s slower |
| Six local shards | Adaptive partitioning | 2 | 13m 03s | 13m 51s | 59s slower |
| Six local shards | One partition per test phase (A) | 2 | **10m 13s** | **10m 59s** | **1m 53s faster** |
| One local reactor | Adaptive partitioning (B) | 1 | 26m 15s | 27m 02s | 14m 10s slower |
| Six local shards | Adaptive partitioning (B) | 1 | 12m 55s | 13m 42s | 0m 50s slower |
| Six GitHub CI shards | CI reference | — | 10m 33s shard window | 12m 52s full workflow | Reference |

With one Maven reactor, the policy added **5m 44s (23%)** to verification. Maven reached one module at a time, so one partition per phase left the other worker slots available but gave them no work from that phase. With six shards, the same policy saved **2m 50s (22%)**. Independent Maven processes could submit different modules concurrently while each phase incurred only one partition JVM launch. Each configuration was measured once. [Single-reactor waterfall](http://127.0.0.1:18765/ui/index.html#session/sess-3cb10be4-103/waterfall) · [Tools waterfall, the last local shard to finish](http://127.0.0.1:18765/ui/index.html#session/sess-646bd9a7-add/waterfall)

Both new runs were green with **19,117 executions** each: **19,107 passed, 10 skipped, zero failures and zero errors**. The earlier local runs recorded 19,116. The additional execution was the coordinator regression test for observed work-unit concurrency. All other module counts matched.

The six local shards finished their verification window **20 seconds ahead** of the GitHub shard window. The **1m 53s** difference compares local preparation plus verification with the full GitHub workflow, which also handled artifacts and reporting. The GitHub run used a different revision and recorded 19,092 cases. [GitHub workflow](https://github.com/asuruceanu/citrus/actions/runs/45677059201)

## 26 November baseline — adaptive partitioning

On 26 November 2026, six local Maven shards sharing eight Docker workers finished verification in **13m 03s**. All six passed. Maven reported **19,116 executions** across 90 selected modules, with **19,106 passed, 10 skipped, zero failures, and zero errors**. Each worker had two slots. The entire worker pool shared one Rancher Desktop VM configured with four CPUs and 16 GB RAM.

## What the timing comparison shows

| Measurement | Local Docker, 16 GB | GitHub Actions | Difference |
|---|---:|---:|---:|
| First shard start to last shard finish | 13m 03s | 10m 33s | Local took 2m 30s longer |
| Local preparation and verification / full CI workflow | 13m 51s | 12m 52s | Local took 59s longer |

The often-quoted **11 seconds (1.4%)** is the arithmetic difference between **local verification alone** and the **whole GitHub workflow**. For a developer waiting from preparation through completion, the closer comparison is **13m 51s versus 12m 52s**, about 8% longer locally. The CI workflow also included artifact handling and reporting. Its published report covered a different revision, with 19,092 cases across 89 selected modules. The exact local comparison is with the previous 8 GB run, which had the same 19,116 executions and took 14m 12s for verification. The 16 GB run saved **1m 09s (8%)** in that comparison. Each configuration was measured once. [GitHub workflow](https://github.com/asuruceanu/citrus/actions/runs/45677059201) · [Earlier research and CI report sources](2026-11-25-citrus-test-distribution.md)

## What the capacity comparison establishes

The GitHub Jobs API confirms that all six test jobs used `ubuntu-latest` in a public repository. They started within one second of one another and overlapped from 18:39:35 to 18:41:54 UTC. Each standard x64 runner had an allocation of four vCPUs, 16 GB RAM and 14 GB SSD. At peak overlap, the six VMs therefore represented **24 vCPUs and 96 GB RAM**. The local Docker workers had **one-sixth of that allocated CPU count and memory**. Their 16 execution slots shared four CPUs. [GitHub job records](https://api.github.com/repos/asuruceanu/citrus/actions/runs/45677059201/jobs) · [GitHub runner specifications](https://docs.github.com/en/actions/reference/runners/github-hosted-runners#standard-github-hosted-runners-for-public-repositories)

**One shared test-worker VM came within a minute of the six-runner CI workflow in overall elapsed time.** That is evidence that Citrus can complete this workload with a small worker allocation. The six local Maven processes also consumed CPU and memory on the Mac host for compilation, packaging and orchestration. GitHub ran Maven inside its runner allocation, and its jobs finished at different times. Quantifying whole-build efficiency would require CPU-seconds and memory measurements for both the Mac and VM on one side and the individual CI jobs on the other.

## One Maven reactor versus six local shards

On the same four-CPU, 16 GB Docker VM, one Maven reactor using `-T 1` verified all 105 modules in sequence. Citrus could distribute the current module’s tests across eight workers with two slots each. With six Maven shards, independent modules could submit tests at the same time. The shard matrix selected 90 modules for verification after the 105-module install. Both configurations finished green with **19,116 executions**, including **10 skipped tests**. [Single-reactor waterfall](http://127.0.0.1:18765/ui/index.html#session/sess-f211c6c2-2e3/waterfall)

| Configuration | Verification | Including preparation |
|---|---:|---:|
| One local Maven reactor | 25m 02s | 25m 50s |
| Six local Maven shards | 13m 03s | 13m 51s |

With the same worker capacity and test count, six shards saved **11m 59s** of verification time, a **48% reduction** from the single-reactor run. Each configuration was measured once.

## Before sharding

The maintainer recalls **approximately 45 minutes** for the full reactor on one machine, with JUnit already running test classes in parallel. Against that estimate, the **25m 02s** single-reactor verification finished roughly **20 minutes sooner**, and the **13m 03s** six-shard verification finished roughly **32 minutes sooner**. Including local preparation, the six-shard run saved roughly 31 minutes against the same estimate. The historical revision, hardware, test count and timing boundaries are unknown, so these differences are approximate.

## Adaptive six-shard verification record

| Shard | Modules | Executions | Skipped tests | Maven time |
|---|---:|---:|---:|---:|
| Core | 16 | 13,125 | 0 | 7m 33s |
| Runtime | 12 | 648 | 0 | 9m 04s |
| Endpoints | 15 | 1,811 | 0 | 12m 33s |
| Camel | 1 | 330 | 0 | 9m 17s |
| Connectors | 10 | 1,722 | 1 | 12m 25s |
| Tools | 36 | 1,480 | 9 | 13m 00s |
| **Total** | **90** | **19,116** | **10** | **13m 03s wall time** |

Tools finished last. Its 13-minute duration largely determined how long the developer waited while the other shards ran alongside it. [Local Tools waterfall](http://127.0.0.1:18765/ui/index.html#session/sess-761a1de0-d91/waterfall)

## 27 November research — where adaptive partitions can beat fixed shards

**Give Citrus one queue of ready work for the whole build.** In the 10m 13s verification, Core finished its list in 3m 19s and Tools took 10m 11s. Core's Maven process could finish, but it could never pick up the next module on the Tools list. The Docker workers were already shared. The opportunity is to share the work that *feeds* them as well.

### What a split based on live demand means

Suppose Maven reaches 12 independent test classes. Each takes one minute on a worker, and preparing a batch takes one minute. Assume each worker runs its classes in sequence and the VM can sustain the parallel work. These are illustrative numbers.

| What Citrus sees when the tests arrive | How it could send the tests | When the last test finishes |
|---|---|---:|
| Four suitable workers are free | Four batches of three, starting together | 4 minutes |
| Two are free and the others have long jobs | Two batches of six | 7 minutes |
| One is free and the others will stay busy | One batch of twelve | 13 minutes |

In the last row, four batches would all queue for the same worker. The 12 minutes of tests would need four minutes of setup, bringing the finish to 16 minutes. In a real run the coordinator would also consider a busy worker that will finish soon, other modules already waiting, and whether a second fork actually runs faster on the shared VM. Making this choice when a phase arrives is one feature. Giving a worker that frees up *later* permission to claim unstarted tests is a further feature.

### Can scheduling whole modules differently help?

I replayed the Maven timings for the 90 selected modules using six execution lanes. The fixed-list alternative assigns modules to six lists before the build using historical durations. The shared-queue alternative uses the same historical ordering, longest first, but hands the next module to whichever lane actually finishes first. Both keep every module's unit and integration tests together. This isolates the value of giving up fixed ownership even before changing partition size.

| Six-lane replay using recorded module durations | Original lists | Six lists balanced using history | One queue, next free lane |
|---|---:|---:|---:|
| November 27 two-slot run, using the earlier adaptive run to predict durations | 10m 09s | 9m 40s | 8m 26s |
| Later one-slot run, using the two-slot run to predict durations | 10m 15s | 8m 11s | 8m 11s |

These are model results. The replay assumes all modules are ready after preparation, holds each duration fixed as neighbors change, and adds no per-module Maven startup or handoff cost. Each multi-module duration comes from its reactor summary. Single-module Camel uses its Maven total. The original-list column is reconstructed on that same basis. In both replays Camel sets the floor for any approach that keeps modules whole. In the second replay, timing history alone let fixed lists reach that floor. This makes a history-balanced static matrix an important control. [Earlier adaptive shard logs](/tmp/citrus-six-16gb.FemgHk) · [Two-slot shard logs](/tmp/citrus-single-policy.DvYa1M/six) · [Later one-slot shard logs](/tmp/citrus-six-verify.dugYku)

**First live experiment.** Use the existing preparation step and one queue of eligible modules. Give at most six Maven executions work at once and leave partition policy fixed. Offer a module only when its inputs and upstream results are ready, and account for Maven startup on every handoff. Once whole-module scheduling reaches a long module such as Camel, test a second change independently: allow its remaining, unstarted work to use spare capacity. The module that receives help should emerge from each run.

### Which phases benefit from a split?

These are worker wall times from the original six-shard, two-slot runs above. For a split phase, the clock starts at the first partition assignment and ends at the last partition finish. Both runs used the same four-CPU, 16 GB worker VM. They changed the policy for the whole build, so the differences include contention from other shards.

| Integration-test phase | One partition | Adaptive LPT | What the scheduler can learn |
|---|---:|---:|---|
| OpenAPI codegen on Tools | 199.4s | 82.1s across 6 | This phase can benefit from extra workers. Both runs recorded the same 56 work-unit keys and the same 194 test identities and outcomes. |
| HTTP on Endpoints | 97.1s | 96.4s across 3 | Keep one for now. Three forks bought less than a second in this pair. |
| GraphQL on Endpoints | 43.3s | 27.8s across 2 | Two workers shortened this phase in the observed run. |
| JMS on Endpoints | 42.1s | 76.4s across 3 | Keep one for the next comparison. Extra partitions coincided with a longer phase. |

For codegen, the six partitions occupied workers for **427.9 partition-seconds** in total, compared with **199.4** for one. It finished sooner while consuming more than twice the occupied slot time. CPU consumption needs a separate measurement. Tools finished only **32 seconds after Endpoints** in the one-partition build. With the other shard timings held fixed, even removing the entire codegen phase could save at most 32 seconds on that build. Improving both Tools and Endpoints is the next opportunity. [Tools adaptive run](http://127.0.0.1:18765/api/v1/sessions/sess-761a1de0-d91) · [Tools single-partition run](http://127.0.0.1:18765/api/v1/sessions/sess-646bd9a7-add) · [Endpoints adaptive run](http://127.0.0.1:18765/api/v1/sessions/sess-4a64b909-052) · [Endpoints single-partition run](http://127.0.0.1:18765/api/v1/sessions/sess-bc09464c-7ba)

### What Citrus can decide during the run

1. **Choose the partition count from the work waiting across shards.** Today the coordinator sizes each submitted capability group using work-unit counts, historical durations and limits on duration and waves per eligible online worker. The dispatcher then finds idle slots for those partitions. At submission, compare one, two and four partitions using expected queue delay, fork and input preparation time, and the observed wall time for that phase at each split. Include the wait this would impose on other ready phases. Prefer the smallest split when the estimates overlap. With little history, start with one compatible group per partition and try a two-way split on a long, independent phase when capacity is spare. Learn from measured phase time because JUnit can run several work units inside one fork. Honor explicit module policy, worker capabilities, fixture isolation and output ownership. [Partition scheduler](../../../tools/citrus-test-distribution-coordinator/src/main/java/org/citrusframework/distribution/scheduler/LptPartitionScheduler.java) · [Coordinator submission and dispatch](../../../tools/citrus-test-distribution-coordinator/src/main/java/org/citrusframework/distribution/coordinator/SessionCoordinator.java) · [Observed concurrency inside Citrus partitions](2026-11-26-single-reactor-work-units.md)
2. **Use workers that become free late.** If submit-time sizing still leaves an idle worker beside a long queue, let it claim a batch of unstarted, independently movable work. Keep fixture-sharing units together. The current launcher waits for the partition IDs returned at submission. A later split therefore needs a stable submission-level completion record and an atomic claim so retries cannot lose a unit or report it twice. This is a second experiment after measuring how often that idle time occurs. The same scheduling approach is used by pytest-xdist for uneven tests. [Citrus launcher](../../../tools/citrus-test-distribution/src/main/java/org/citrusframework/distribution/junit/DistributedLauncher.java) · [pytest-xdist work stealing](https://pytest-xdist.readthedocs.io/en/stable/distribution.html)
3. **Avoid remote startup for very short, eligible phases.** In the one-partition run, **54 of 130 partitions finished in under five seconds**. The benchmark explicitly set both local-bypass thresholds to zero. Run a separate comparison with the existing warm-history threshold enabled, counting which phases actually qualify and measuring Maven host CPU as well as VM CPU. Remote-only tests and declared workspace requirements keep their placement. Only the eligible subset can benefit, and the host still pays to execute those tests. [Citrus placement and bypass settings](../../../src/manual/tools-test-distribution.adoc) · [Develocity’s guidance on measuring startup, transfers and long classes](https://docs.develocity.ai/test-distribution/3.8/)

### Should Surefire and Failsafe overlap?

**Start with unit tests from one module and integration tests from another.** The current extension configures both plugins. Each launcher waits for its submission, and Maven controls when the next phase starts. A single dependency-aware reactor with `-T 2` can make independent modules ready together. Measure it with the selective partition policy as an alternative to maintaining six shard lists. A previous 95-module distributed run improved from 18m 08s with one Maven thread to 14m 16s with two. The full-suite comparison still needs its own run. [Maven reactor ordering](https://maven.apache.org/guides/mini/guide-multiple-modules.html) · [Maven parallel builds](https://cwiki.apache.org/confluence/display/MAVEN/Parallel+builds+in+Maven+3) · [Earlier Citrus measurements](../metrics/2026-11-25-local-docker-workers-and-ci-shards.md)

**Same-module overlap is worth a narrower pilot.** Camel's unit and IT partitions occupied 358.4s and 136.5s in the fast six-shard run, but Camel finished before both Tools and Endpoints. In the later eight-shard run Camel finished last. Its phases took 487.2s and 107.1s, and Tools had already finished 73s earlier. With execution rates and other shards held fixed, up to 107s of Camel test execution could overlap, with at most **73s** coming off the whole run. That is a ceiling for this trace. Check Camel’s packaged inputs, ports and fixtures before selecting it. [Six-shard Camel record](http://127.0.0.1:18765/api/v1/sessions/sess-21dd09d2-381) · [Eight-shard Camel record](http://127.0.0.1:18765/api/v1/sessions/sess-ff118e7d-8bd) · [Eight-shard comparison](2026-11-27-citrus-test-distribution-product-evaluation.md)

For an opt-in pilot, the extension would need to submit an eligible IT execution once its complete inputs exist, keep its results separate, and consume them once at the normal Failsafe execution. Preserve Surefire failure behavior, cancel speculative work on a failed unit phase, and let Maven own IT teardown and failure reporting at `verify`. A plain `mvn test` must still run only its requested tests. Modules with IT setup or generated inputs stay on their ordinary lifecycle. One concrete example is `citrus-maven-plugin-integration`, which generates and compiles tests during `pre-integration-test`. [Citrus plugin configuration](../../../tools/maven/citrus-test-distribution-maven-extension/src/main/java/org/citrusframework/mvn/distribution/SurefirePluginMutator.java) · [Generated IT module](../../../tools/maven/citrus-maven-plugin-integration/pom.xml) · [Apache Maven Failsafe lifecycle](https://maven.apache.org/surefire/maven-failsafe-plugin/)

### How to decide whether the change wins

- **Measure each scheduling decision separately.** Compare the shared module queue against both the original and history-balanced shard lists at the same concurrency. Then enable adaptive splitting across eligible phases. For each split, record how many suitable workers were available, what else was waiting and when the last test finished. Count Maven launches as well as worker forks. [Configuration precedence](../../../src/manual/tools-test-distribution.adoc)
- **Use two controls.** Compare the same six shards with one partition per phase, and with ordinary Maven sharding and distribution disabled. Match revision, tests, services, hardware allowance, JDK, profiles and cache state. Give direct Maven the same browser and Docker capabilities. Rotate configurations through at least five warm repetitions each and report cold runs separately. For the one-reactor experiment also compare direct Maven at the same thread count.
- **Judge the whole build.** Record median and range for verification and for preparation through final reporting. Record host and VM CPU-seconds without double-counting the VM, peak memory, fork count, queue delay and occupied partition-seconds. Reconcile fresh Surefire/Failsafe results by module, plugin execution, test identity and outcome, including skips and repeats. Check every shard's actual Maven result. Promote a policy when it repeatedly shortens the full run at the agreed resource budget with equivalent test coverage. Keep the GitHub timing as a separate external reference.

## Design for starting ready tests together on one VM

In the two-thread run, the first worker started at 0.0s and the second at 0.9s. Protocol and API overlapped. UI started at 4.0s and the coordinator at 7.5s, after its protocol and UI prerequisites had finished. Later, one worker held the 214-unit `citrus-base` batch from 24.6s to 78.0s. From 31.7s to 78.0s it was the only assigned partition. The next base submission had just one unit. These are elapsed times from first assignment and include preparation inside a partition. [Two-thread waterfall](http://127.0.0.1:18765/ui/index.html#session/sess-4104b682-0f9/waterfall)

1. **Let Maven decide when a module is ready.** Keep one reactor and two Maven build threads for the first experiment. A module reaching Surefire or Failsafe can offer its eligible tests immediately. This preserves upstream dependencies, generated inputs and IT setup.
2. **Make parallel assignments when a phase arrives.** For an opt-in adaptive policy, compare one batch with two and four, using historical wall time, input preparation, current competing submissions and measured CPU and memory headroom on the shared VM. Reserve eligible slots for the chosen batches together and send their assignments immediately. Workers can begin as their inputs arrive. Waiting for all workers at a common starting line would delay the first test.
3. **Keep the split within the execution contract.** Preserve explicit single-partition requirements, host-only tests, fixture groups and declared outputs. Hand each partition a disjoint set of work-unit keys. Keep submission and attempt IDs stable across reconnects and reconcile the final per-test outcomes with Maven.
4. **Test the mechanism before developing a new scheduler.** The current LPT policy already supports parallel batches. Compare a matched `-T2` LPT run with the `-T2` single-partition run, preserving explicit module isolation. Measure first-to-second assignment delay for eligible phases, time with only one partition running, total JVM launches, VM CPU and complete verification time. The 214-unit base phase and the one-unit base phase are useful checks for whether the planner treats different submissions differently. Within-phase overlap can increase even as the four-CPU VM gets slower, so use full-build time and equivalent test results to judge the outcome.

### Focused two-worker result for citrus-base

The full two-thread single-partition session was stopped at the maintainer’s request. On the same four-CPU VM, two subsequent single-module `-T2 verify` invocations used the same prepared artifacts and eight two-slot workers. The first used LPT with a 107-unit cap. The second used SINGLE. Both returned success with identical multisets of 11,336 test IDs and outcomes, all passed.

| Measurement | Two partitions | One partition |
|---|---:|---:|
| Unit-phase assignment to last partition finish | 43.30s | 46.65s |
| Module verification, including Maven startup | 61.99s | 63.03s |
| Unit work per partition | 107 + 107 | 214 |

Workers 7 and 1 were assigned their batches 2ms apart. The two batches finished at 17.94s and 43.30s from first assignment. The separate one-unit IT phase stayed in one partition in both runs. The two-worker configuration saved 1.03s across module verification in this single pair. This demonstrates concurrent assignment with existing settings. Repeated alternating runs would be needed to establish a repeatable speedup. [Two-worker waterfall](http://127.0.0.1:18765/ui/index.html#session/sess-5aa5628a-538/waterfall) · [Single-worker waterfall](http://127.0.0.1:18765/ui/index.html#session/sess-70fa9163-829/waterfall)

### Why the two base partitions finished 25 seconds apart

In the original submission the launcher supplied 1,000ms for every unit. The coordinator replaced that value for all 214 unit-test work units using scoped execution history. LPT produced estimates of 90.523s and 90.517s. The observed sums of individual test durations were also close at 49.671s and 52.240s. Wall time diverged at 17.938s and 43.293s. The fast partition returned 584 results and the slow one returned 10,751, of which 10,210 came from AdvancedRandomNumberFunctionTest. One parameterized method produced 8,800 cases. Input preparation took 113ms and 99ms respectively. The estimator averages sums of test durations over recent observations. It does not price each invocation's discovery, execution-event handling and reporting separately. These observations locate the long tail in the high-volume class. They do not apportion the time among JUnit, worker and coordinator. [Original partitions](http://127.0.0.1:18765/api/v1/sessions/sess-5aa5628a-538)

Four warm module verifications on the same four-CPU Docker VM compared two concurrent partitions each. A benchmark-only loopback relay passed both configurations through the same path and applied an existing pool capability to the high-volume class only for the isolated layout. This gave the two groups distinct scheduling keys while retaining the same eligible workers. A preliminary placement attempt used a worker capability missing from the pool declaration and was aborted before comparison. All four completed runs reproduced the original multiset of 11,336 test IDs and outcomes.

| Run order and layout | Unit partition durations | Complete module verify |
|---|---:|---:|
| [1. High-volume class alone](http://127.0.0.1:18765/ui/index.html#session/sess-810591d5-39f/waterfall) | 34.48s / 42.14s | 59.66s |
| [2. Ordinary LPT](http://127.0.0.1:18765/ui/index.html#session/sess-79f9ae95-e55/waterfall) | 21.48s / 42.71s | 58.47s |
| [3. Ordinary LPT](http://127.0.0.1:18765/ui/index.html#session/sess-b2e2816f-a71/waterfall) | 20.88s / 41.53s | 58.03s |
| [4. High-volume class alone](http://127.0.0.1:18765/ui/index.html#session/sess-5bb44b15-7a7/waterfall) | 34.69s / 44.12s | 60.20s |

Moving all 106 companions away from the class narrowed the finish gap by lengthening the other worker's batch. The isolated class still occupied its worker for 42–44s. The next experiment should profile its invocation and reporting costs or evaluate splitting its 8,800-case method into disjoint, verifiable ranges. A module-specific grouping rule has no demonstrated speed benefit here.

### Splitting the 8,800 parameterized cases

A benchmark-only edit exposed eight contiguous ranges of 1,100 cases as independently discoverable JUnit nested classes. Each range used the original argument table and assertions. All runs used the same four-CPU Docker VM and verified the whole citrus-base module. After mapping nested range and local invocation numbers back to the original index, all 8,800 argument lists and outcomes matched. The other 2,536 test IDs and outcomes also matched.

| Run | Workers executing the 8,800 cases | Unit-phase wall time | Complete verify |
|---|---:|---:|---:|
| [Split, first build](http://127.0.0.1:18765/ui/index.html#session/sess-eac8febc-798/waterfall) | 8 | 57.78s | 76.15s |
| [Warm, using updated history](http://127.0.0.1:18765/ui/index.html#session/sess-ef67ab37-975/waterfall) | 5 | 55.40s | 71.14s |
| [Warm, fresh timing-history scope](http://127.0.0.1:18765/ui/index.html#session/sess-4c628ab2-197/waterfall) | 8 | 60.59s | 75.61s |
| [Warm two-worker control, original method](http://127.0.0.1:18765/ui/index.html#session/sess-5b724262-687/waterfall) | 1 of 2 | 44.09s | 60.04s |

Splitting addressed the long tail but increased full verification time. The warm eight-way run cost an additional 15.57s against the fresh two-worker control. The experiment did not measure CPU, GC or event-processing time separately. The original test source was restored after the split runs.

### Where the 42 seconds went in AdvancedRandomNumberFunctionTest

Two warm, class-only distributed runs on the same four-CPU Docker VM reproduced all 10,210 passing JUnit unique IDs from the original 42.141s partition. The repeats took 37.043s and 37.923s with no competing test partition. In the original run, the coordinator timestamped the first and last completed case records 41.016s apart. [Original waterfall](http://127.0.0.1:18765/ui/index.html#session/sess-810591d5-39f/waterfall) · [First repeat](http://127.0.0.1:18765/ui/index.html#session/sess-d8d1905e-4c3/waterfall) · [Second repeat](http://127.0.0.1:18765/ui/index.html#session/sess-d83f87d9-16a/waterfall)

| Same-VM control | First | Second | What the timer includes |
| --- | ---: | ---: | --- |
| JUnit with a counting listener | 1.723s | 1.637s | Open launcher, discover and execute all cases, count outcomes |
| Citrus partition launcher with a counting sink | 1.833s | 1.728s | JUnit plus the worker listener creating 20,420 events |
| Production child sending to a local reader | 2.530s | 2.217s | Fresh child JVM startup, real event serialization, socket writes and child exit |
| Full distributed partition | 37.043s | 37.923s | Assignment start through coordinator completion, including durable reporting |

Controls reused the first worker's captured fork classpath, workspace and forwarded properties, in fresh JVMs, in forward then reverse order. Timings are elapsed seconds. The first two controls start timing inside the JVM. The local reader consumes every event immediately. Each real run persisted 20,420 test events. Compared with that local-reader control, the full path adds roughly 35s. This includes input preparation, worker journaling and transport, coordinator processing, database work and acknowledgments. These operations overlap. During the second Maven invocation PostgreSQL reported 20.39 cumulative active backend seconds for the database, including background traffic and diagnostic reads. This is a load measure, not an exclusive share of the 37.923s. A batch delivery experiment could preserve all case IDs and outcomes while amortizing durable writes and acknowledgments.

### Batched delivery and PostgreSQL recording

The worker journals fork events already available on the child socket together, sends one delivery ID per envelope and reuses it on replay. The coordinator commits the events, their individual result rows and the envelope receipt in one transaction. It updates the live session summary and worker status once per envelope. Each start and finish still has its own event sequence.

All measurements used the same four-CPU VM, one forked partition and the original Maven class selector. Times below cover partition start through coordinator completion. The two-slot pool had eight workers, with one partition executing the class. Each measured run matched the original multiset of 10,210 JUnit IDs and passing outcomes.

| Worker configuration | Run 1 | Run 2 | Deliveries for 20,420 events |
| --- | ---: | ---: | ---: |
| Previous per-event reporting | 37.043s | 37.923s | 20,420 each |
| Batched, one registered slot per worker | 6.397s | 5.810s | 1,092 / 1,059 |
| Batched, two registered slots per worker | 5.097s | 5.639s | 1,043 / 1,032 |

The two-slot runs averaged 5.368s, down from 37.483s. The first pair was measured immediately after restarting the worker containers, which started one slot each. The second pair restored the earlier two-slot configuration. [Two-slot run 1](http://127.0.0.1:18765/ui/index.html#session/sess-2680e582-8d3/waterfall) · [Two-slot run 2](http://127.0.0.1:18765/ui/index.html#session/sess-5450c01a-dff/waterfall)

**Delivery retry.** A separate run produced 999 deliveries. We restored 972 captured multi-event journal files and restarted the worker. The coordinator acknowledged them and the database fingerprints stayed identical. We then replayed all 999 deliveries, covering every start and finish. Of those envelopes, 998 matched the captured worker payloads exactly. We reconstructed the remaining envelope from its stored receipt and ordered events. After the worker received every acknowledgment, PostgreSQL still contained exactly 10,210 result rows, 10,210 distinct passing JUnit IDs and 20,420 events. Fingerprints covering all result columns and the sequenced event history matched before and after. This exercises duplicate delivery after a commit. A separate JDBC regression test forces an insert failure inside the transaction and checks that the receipt, events and partial results roll back together. [Retry run](http://127.0.0.1:18765/ui/index.html#session/sess-eb4683b5-f17/waterfall)

**Database-only comparison.** We replayed those same events and results from the coordinator container into four fresh scratch databases on the same PostgreSQL instance, alternating single/batch/batch/single. Each path performed its delivery lookup and used its production JDBC store methods. Per-event recording took 9.827s and 13.191s. Using the original 999 groups took 3.700s and 3.271s. Each database contained all 10,210 results. This measures a substantial saving in the storage path alone. Worker journaling, WebSocket traffic, summary/status writes and acknowledgments were outside this timer, and the scratch databases started with empty indexes. The end-to-end saving includes those effects.

### Gap between session wall time and the single partition

The screenshot's 9.448s session consisted of 2.629s before assignment, 5.097s assigned to the worker, and 1.722s after the worker finished. Work submission preceded assignment by 4ms. The 123ms input preparation was inside the partition interval. Maven opens the session before it runs resource processing, compilation and Surefire. The launcher prepares the classpath and submits work. Maven closes the session after remote result reporting and the remaining verify goals. The displayed serial sum of 1.456s is a third measurement, the sum of recorded case durations.

| Same-VM warm verify | Before assignment | Partition | After partition | Session wall |
| --- | ---: | ---: | ---: | ---: |
| [Screenshot](http://127.0.0.1:18765/ui/index.html#session/sess-2680e582-8d3/waterfall) | 2.629s | 5.097s | 1.722s | 9.448s |
| [Fresh default control](http://127.0.0.1:18765/ui/index.html#session/sess-ca57ddc5-297/waterfall) | 2.191s | 5.345s | 1.683s | 9.219s |
| [Surefire in the Maven JVM, run 1](http://127.0.0.1:18765/ui/index.html#session/sess-dd263a38-9b7/waterfall) | 1.942s | 5.025s | 1.386s | 8.353s |
| [Surefire in the Maven JVM, run 2](http://127.0.0.1:18765/ui/index.html#session/sess-b331213b-e9a/waterfall) | 1.987s | 5.248s | 1.379s | 8.614s |

Adding only `-DforkCount=0` removed the extra local Surefire JVM. For each run, the coordinator recorded one forked remote partition and the same multiset of 10,210 passing JUnit IDs. The initial non-forking run recompiled the module and took 12.087s. An additional pair limiting the Maven JVM to tier-one compilation took 9.310s and 9.102s. The local Surefire setting is a focused benchmark option, since other modules can depend on fork-specific settings and isolation. Exact equality would require both intervals outside the partition to be zero.

### Profiling the host and reducing end-to-end session time

On the Maven host with distribution disabled, two warm runs of the same class under `-T2 -DforkCount=0 verify` passed all 10,210 cases. Surefire reported 2.157s and 1.913s for the class. The commands took 5.21s and 4.64s from launch to exit. The 1.590s serial sum in the earlier dashboard control used millisecond-resolution worker timings: 8,920 of its 10,210 cases recorded zero milliseconds.

A diagnostic run combined timestamped Maven output with HTTP timings. Of the 2.128s before assignment, 0.97s elapsed before the missing-artifacts check, which took 5ms. Work submission took 1.147s. A separate PostgreSQL execution plan measured 1.156s for the history query alone. It scanned approximately 725,000 case rows while identifying recent runs, then aggregated 326,720 rows from 32 runs for a ten-run estimate. Of the 1.506s after the partition, 1.124s elapsed before Surefire printed the class result and the remaining 0.382s included packaging and session close. Java Flight Recorder in a separate run showed repeated JUnit identifier parsing under Citrus replay and Surefire reporting.

The scoped PostgreSQL lookup now uses a partial index to find the most recent eligible case in each session and sizes the history page to the requested limit. The revised query took 0.180s and returned identical observations for the ten-run comparison. The actual submission request dropped from 1.147s to 0.329s in the follow-up HTTP trace. The launcher prepares and reuses test identifiers while the worker runs and delivers listener callbacks when the successful attempt is confirmed. Worker envelopes now use their actual UTF-8 byte size. PostgreSQL can combine insert statements, and the coordinator asks for only the generated event sequence numbers. An experiment coalescing outgoing SSE writes gave a slower median and was reverted.

| Warm run, one remote partition | Before assignment | Partition | After partition | Session wall | Command wall |
| --- | ---: | ---: | ---: | ---: | ---: |
| [Previous matched control](http://127.0.0.1:18765/ui/index.html#session/sess-dd263a38-9b7/waterfall) | 1.942s | 5.025s | 1.386s | 8.353s | 10.60s |
| [Updated run 1](http://127.0.0.1:18765/ui/index.html#session/sess-9be09226-b25/waterfall) | 1.408s | 4.202s | 0.990s | 6.600s | 8.95s |
| [Updated run 2](http://127.0.0.1:18765/ui/index.html#session/sess-2463417f-c86/waterfall) | 1.416s | 4.060s | 1.032s | 6.508s | 8.85s |
| [Updated run 3](http://127.0.0.1:18765/ui/index.html#session/sess-b1839583-0bd/waterfall) | 1.347s | 3.891s | 1.053s | 6.291s | 8.54s |

The three timed runs were consecutive, used the same four-CPU Docker VM, and followed a coordinator warm-up run (8.085s session wall). All three matched the baseline multiset of 10,210 distinct passing JUnit IDs. The median session wall was 6.508s, 1.208s above the 5.3s target. Shell-to-exit measurements also include Maven startup and teardown outside the coordinator session.

### Three distributed sessions below 5.3 seconds

The same four-CPU VM ran one forked worker partition per session for AdvancedRandomNumberFunctionTest. Host-side Surefire used the existing no-fork configuration with `-T2 verify`. The earlier 6.508s median used a fresh Maven process for every invocation.

On a new control run, Java Flight Recorder placed 33 of the coordinator's 48 test-event execution samples in the live summary refresh. Each refresh walked every previously recorded case and reread the session and module list. The coordinator now maintains live totals as records arrive, subtracting superseded results on retry. Restart recovery rebuilds the totals through the same path. The worker reads its bounded fork protocol in character blocks and gives a partial batch up to 2ms to fill after the first immediate event. This reduced the number of durable deliveries for the warmed daemon runs from 809–990 to 440–455 for the same 20,420 events.

| Maven host | Session wall, three consecutive runs | Median |
| --- | --- | ---: |
| Fresh wrapper JVM, Maven 3.9.8, updated Citrus | 6.138s, 6.174s, 5.766s | 6.138s |
| Warm Maven Daemon 1.0.6, Maven 3.9.16, updated Citrus | 4.725s, 4.914s, 4.953s | 4.914s |

For the warm-host comparison, invoke `mvnd` with the same Citrus extension, Maven repository, no-fork setting, worker URL, test selector and verify goals as the preceding experiment. Reuse the daemon between invocations. In the experimental checkout the daemon used `-Dmaven.multiModuleProjectDirectory=/tmp/citrus-core-two-slots.4cLA22` to load the same extension as the wrapper. This comparison includes both the change in host Maven version and daemon reuse. The worker topology, class selection, reports and coordinator wall-time calculation were unchanged.

| Run | Before assignment | Worker partition | After partition | Session wall | Command wall |
| --- | ---: | ---: | ---: | ---: | ---: |
| [1](http://127.0.0.1:18765/ui/index.html#session/sess-b3998e29-c7e/waterfall) | 0.827s | 3.313s | 0.585s | 4.725s | 5.14s |
| [2](http://127.0.0.1:18765/ui/index.html#session/sess-c2631853-b97/waterfall) | 0.860s | 3.442s | 0.612s | 4.914s | 5.34s |
| [3](http://127.0.0.1:18765/ui/index.html#session/sess-4a6c97d8-462/waterfall) | 0.844s | 3.499s | 0.610s | 4.953s | 5.32s |

For every row, the recorded IDs and outcomes matched the original multiset, the partition completed on attempt one, and PostgreSQL contained 10,210 result rows with 10,210 distinct passing IDs. Grouping the event journal by JUnit ID also returned exactly one start and one pass for each case. The median session improvement over 6.508s was 1.594s, or 24.5%.

### Fresh Maven wrapper and the 5.3s target

All measurements below used a new Maven 3.9.8 process for each invocation and one isolated JDK 21 test fork on the same four-CPU Docker VM. Maven selected only `AdvancedRandomNumberFunctionTest` in `core/citrus-base` with `-T2 -DforkCount=0 -DskipITs=true verify`. The extension and artifact caches were already in place. The Maven host used JDK 25.0.2 unless indicated.

The instrumented fresh-wrapper control spent 1.559s before assignment, 3.583s on the worker and 1.096s after the partition. The host profile sampled plugin loading and classpath preparation before assignment. After completion, 31 of 42 host execution samples were in result replay, including Surefire's report entries and repeated JUnit ID parsing. These are sample counts. They do not assign an exact elapsed duration to each method.

Citrus now indexes the discovered JUnit identifiers once. Looking up each runtime repetition in that index avoids constructing an exception for an expected lookup miss. The existing retry path still dispatches listeners only for the completed attempt. The Docker Compose worker now accepts the existing `CITRUS_DIST_WORKER_FORK_JVM_ARGS` setting. For this short-lived test fork it was set to `-XX:TieredStopAtLevel=1 -XX:+UseSerialGC`. The default remains empty. The running benchmark containers received the same setting at startup so their caches, worker images and slot counts were preserved.

| JDK 25 host configuration | Session wall, three consecutive runs | Median |
| --- | --- | ---: |
| Earlier fresh-wrapper control | 6.138s, 6.174s, 5.766s | 6.138s |
| Disk JVM cache and tuned worker, before indexing test IDs | 5.419s, 5.234s, 5.425s | 5.419s |
| Disk JVM cache and tuned worker, with indexed test IDs | 5.122s, 5.006s, 4.935s | 5.006s |
| Tuned worker and indexed test IDs, without a custom JVM cache | 5.426s, 5.371s, 5.325s | 5.371s |

| Fresh wrapper, with disk cache | Before assignment | Worker | After worker | Session wall | Command wall |
| --- | ---: | ---: | ---: | ---: | ---: |
| [1](http://127.0.0.1:18765/ui/index.html#session/sess-7b335b34-eff/waterfall) | 1.021s | 3.144s | 0.957s | 5.122s | 7.07s |
| [2](http://127.0.0.1:18765/ui/index.html#session/sess-8fc1b42d-b41/waterfall) | 1.014s | 3.032s | 0.960s | 5.006s | 6.84s |
| [3](http://127.0.0.1:18765/ui/index.html#session/sess-be063f4c-72a/waterfall) | 1.002s | 3.012s | 0.921s | 4.935s | 6.73s |

To reproduce the disk cache, run the same wrapper and benchmark arguments once with `MAVEN_OPTS="-XX:AOTCacheOutput=/absolute/path/verify.aot"`, then run with `MAVEN_OPTS="-XX:AOTCache=/absolute/path/verify.aot"`. On this host training took 10.40s end to end and wrote a 66 MiB file. The three timed runs followed a separate post-build warm-up. Every run used a fresh Maven JVM. Each produced the original 10,210 distinct passing JUnit IDs in PostgreSQL, one result row per ID, one start and one pass per ID in the event journal, and a single successful partition attempt. Surefire's XML at the end contained the same 10,210 case names and classes, with multiplicities, as the control.

A separate three-run check using a fresh JDK 21.0.12.1 Maven host without a custom JVM cache produced 5.509s, 5.300s and 5.396s. The same database and event checks passed for all three.

A separate experiment packaged independent classpath entries concurrently, with up to four threads per submission and the original Maven classpath order. In a fresh JDK 25 wrapper without a custom JVM cache, the three consecutive session times were **5.063s, 5.107s and 5.446s** (median 5.107s). Before assignment took 1.218s, 1.181s and 1.194s. The longest run had a 3.233s worker partition, compared with 2.907s and 2.887s on the other two. All three sessions passed the database identity and event checks. With the disk cache, the same experiment took 5.716s, 4.877s and 5.636s and passed all identity checks. The extra parallelism did not consistently improve the cached run, so it was reverted.

With the Citrus Maven extension installed and the worker settings described above, the focused invocation is:

```sh
./mvnw -B -T2 -pl core/citrus-base verify \
  -Dtest=AdvancedRandomNumberFunctionTest -DskipITs=true -DforkCount=0 \
  -Dcitrus.test.distribution.enabled=true \
  -Dcitrus.test.distribution.coordinatorUrl=http://127.0.0.1:18765 \
  -Dcitrus.test.distribution.fallbackLocal=false \
  -Dcitrus.test.distribution.minRemoteDurationMs=0 \
  -Dcitrus.test.distribution.minRemoteColdUnits=0 \
  -Dmaven.javadoc.skip=true -Dmaven.source.skip=true
```

The benchmark checkout used its staged Maven extension and repository. For the timed runs the wrapper's `MAVEN_BASEDIR` was `/tmp/citrus-core-two-slots.4cLA22`, `maven.repo.local` was `$PWD/target/citrus-distribution/maven-repository`, and `maven.repo.local.tail` was `$HOME/.m2/repository`.

After restoring the sequential packager, a second set of three consecutive runs with the same disk cache confirmed the retained configuration.

| Final verification | Before assignment | Worker | After worker | Citrus wall | Command wall |
| --- | ---: | ---: | ---: | ---: | ---: |
| [1](http://127.0.0.1:18765/ui/index.html#session/sess-3496e55d-519/waterfall) | 1.061s | 2.943s | 0.960s | 4.964s | 6.78s |
| [2](http://127.0.0.1:18765/ui/index.html#session/sess-fe960643-e11/waterfall) | 1.011s | 2.901s | 0.954s | 4.866s | 6.67s |
| [3](http://127.0.0.1:18765/ui/index.html#session/sess-03a43e8c-b4e/waterfall) | 1.155s | 3.215s | 0.914s | 5.284s | 7.15s |

Each final session matched the baseline set of JUnit IDs, with 10,210 passing rows, 10,210 distinct IDs and one start and one pass per ID on the first attempt.

### Unsharded core reactor with a single Maven build thread

Each timed run used a fresh Maven 3.9.8 wrapper process, the same JDK 25 on-disk cache, default Surefire forking and the same four-CPU Docker VM with eight two-slot Citrus workers. Maven ran the core parent, API, Base and Spring in dependency order. Each build ran unit and integration tests. Remote fallback was disabled. Both remote selection thresholds were zero, and partition sizing was left to the coordinator. An untimed SINGLE run warmed the build before three timed rounds in rotated order.

| Policy | Citrus session wall, in run order | Median session wall | Median command wall | Partitions per run | Peak concurrent partitions |
| --- | --- | ---: | ---: | --- | --- |
| LPT | [52.173s](http://127.0.0.1:18765/ui/index.html#session/sess-32bca69c-4a9/waterfall), [50.274s](http://127.0.0.1:18765/ui/index.html#session/sess-c7ad7b97-cdb/waterfall), [50.132s](http://127.0.0.1:18765/ui/index.html#session/sess-0abf7b3e-757/waterfall) | 50.274s | 52.42s | 30, 31, 32 | 16 |
| AVAILABLE_WORKERS | [46.239s](http://127.0.0.1:18765/ui/index.html#session/sess-67e72c25-25e/waterfall), [46.601s](http://127.0.0.1:18765/ui/index.html#session/sess-c413e581-832/waterfall), [46.912s](http://127.0.0.1:18765/ui/index.html#session/sess-47ae3050-bc4/waterfall) | 46.601s | 48.64s | 26 | 8 |
| SINGLE | [54.913s](http://127.0.0.1:18765/ui/index.html#session/sess-a3fae286-86e/waterfall), [55.785s](http://127.0.0.1:18765/ui/index.html#session/sess-7a92959c-238/waterfall), [55.567s](http://127.0.0.1:18765/ui/index.html#session/sess-b03ef7fa-3db/waterfall) | 55.567s | 57.57s | 5 | 1 |

Every reported session passed exactly the same 11,911 test IDs and outcomes as the warm-up: 474 API, 11,336 Base and 101 Spring. Database rows were checked for uniqueness by module and JUnit ID. Each partition completed on its first attempt. SINGLE groups each module phase into one partition. The five submissions across the reactor therefore produce five partitions under SINGLE.

The wrapper invocation used `./mvnw -pl core,core/citrus-api,core/citrus-base,core/citrus-spring verify` with the distribution extension, on-disk cache, and `-Dcitrus.test.distribution.partitionPolicy=<policy>`. Maven had no thread flag. The initial series using `-T2` was stopped and excluded.

### Reducing the estimated Maven time between core modules

The waterfall counts elapsed time from the last active partition in one module finishing to the first partition in the next module starting. The two intervals include host reporting, Maven goals, submission and assignment. Same-module transitions from unit to integration tests are excluded from these gap measurements.

| AVAILABLE_WORKERS configuration | API → Base | Base → Spring | Combined gap | Citrus session wall | Full command wall |
| --- | ---: | ---: | ---: | ---: | ---: |
| Original, default Surefire forks | 6.103s | 2.393s | 8.426s | 46.601s | 48.640s |
| Original, host Surefire in Maven JVM | 5.191s | 1.652s | 6.774s | 41.192s | 43.420s |
| Resource fix, default Surefire forks | 3.382s | 1.679s | 5.065s | 43.283s | 46.920s |
| Resource fix, host Surefire in Maven JVM | 2.409s | 0.904s | 3.315s | 37.747s | 39.770s |

Every column is the median of three consecutive runs per configuration. Controlled runs used one Maven build thread, the JDK disk cache, eight two-slot workers and the complete core verify lifecycle. All runs passed the same 11,911 distinct JUnit IDs with one result per test.

API previously copied its version resource both as an unfiltered template and as a filtered file. Its timestamp changed on repeated builds, the API JAR was recreated and Maven recompiled 219 main and 189 test sources in Base plus 209 main and 71 test sources in Spring. The API POM now filters that file once and copies the remaining resources unfiltered. With unchanged sources, the version file and API JAR kept their timestamps through all four verification builds. The JAR retained the same 915 application entries and bytes, including the resolved version. This comparison excludes embedded Maven metadata, which contains the changed POM. Genuine source and dependency changes still invoke normal Maven build checks.

The optional host setting was `-DforkCount=0`. All remote partitions still ran in isolated worker JVMs. These timings describe warm incremental builds of the selected core modules.

Original, default Surefire forks — [46.239s](http://127.0.0.1:18765/ui/index.html#session/sess-67e72c25-25e/waterfall), [46.601s](http://127.0.0.1:18765/ui/index.html#session/sess-c413e581-832/waterfall), [46.912s](http://127.0.0.1:18765/ui/index.html#session/sess-47ae3050-bc4/waterfall).
Original, host Surefire in Maven JVM — [40.734s](http://127.0.0.1:18765/ui/index.html#session/sess-65153217-f7e/waterfall), [41.192s](http://127.0.0.1:18765/ui/index.html#session/sess-bdc4afe3-e30/waterfall), [41.534s](http://127.0.0.1:18765/ui/index.html#session/sess-e6991138-b2c/waterfall).
Resource fix, default Surefire forks — [42.081s](http://127.0.0.1:18765/ui/index.html#session/sess-2384e704-805/waterfall), [44.695s](http://127.0.0.1:18765/ui/index.html#session/sess-1b1d0ffa-d66/waterfall), [43.283s](http://127.0.0.1:18765/ui/index.html#session/sess-cc9f0eba-ced/waterfall).
Resource fix, host Surefire in Maven JVM — [37.747s](http://127.0.0.1:18765/ui/index.html#session/sess-94e4b67c-dde/waterfall), [36.261s](http://127.0.0.1:18765/ui/index.html#session/sess-b75b1cc2-72c/waterfall), [38.313s](http://127.0.0.1:18765/ui/index.html#session/sess-e398797d-afe/waterfall).

### Opt-in overlap of core unit and integration tests

The core Base and Spring POMs declare one early integration-test class each. With `-Dcitrus.test.distribution.overlapITs=true`, Surefire submits the ready integration test separately while the unit partitions are running. Each submission uses the selected partition policy. Failsafe discovers tests normally, checks its test IDs against the committed attempt, and forwards the stored outcomes to its listeners. The same session and execution identity is used for submission retries.

The launch configuration was the preceding warm incremental core benchmark: a fresh Maven wrapper, on-disk JDK cache, a single Maven build thread, host Surefire and Failsafe in Maven’s JVM, four Docker CPUs, eight two-slot workers, full unit and integration test selection and no CI shards. Each round used a new session. Three rounds rotated the policy order. The warm-up and any incomplete attempts are excluded.

| Policy | Three Citrus session times | Median session | Median wrapper | Peak concurrent partitions |
| --- | --- | ---: | ---: | ---: |
| AVAILABLE_WORKERS | [33.569s](http://127.0.0.1:18765/ui/index.html#session/sess-2c1d303d-f79/waterfall), [36.015s](http://127.0.0.1:18765/ui/index.html#session/sess-6e9044b6-e9a/waterfall), [36.484s](http://127.0.0.1:18765/ui/index.html#session/sess-dae33e48-c9c/waterfall) | 36.015s | 38.07s | 9 |
| LPT | [39.252s](http://127.0.0.1:18765/ui/index.html#session/sess-ea3ae5bf-501/waterfall), [40.191s](http://127.0.0.1:18765/ui/index.html#session/sess-4217659e-cce/waterfall), [40.147s](http://127.0.0.1:18765/ui/index.html#session/sess-312d2ac6-9e1/waterfall) | 40.147s | 42.20s | 16 |
| SINGLE | [45.214s](http://127.0.0.1:18765/ui/index.html#session/sess-eda889a2-04e/waterfall), [45.404s](http://127.0.0.1:18765/ui/index.html#session/sess-901b8340-e01/waterfall), [45.044s](http://127.0.0.1:18765/ui/index.html#session/sess-22cc2b3a-088/waterfall) | 45.214s | 47.27s | 2 |

All nine successful sessions matched the baseline set of 11,911 module/JUnit IDs and outcomes. For each session the durable event journal contained exactly one start and one pass for every case, with one result row per ID. Every partition completed on attempt one. The Base IT and Spring IT partitions each overlapped unit partitions in every timed session. Each Failsafe XML contained its expected cases (one for AskQuestionIT, three for ReporterConfigIT), all passed. Peak concurrency counts running partitions on the VM, including its second worker slots.

Before the event stream optimization, the same overlap implementation recorded these session times:

- AVAILABLE_WORKERS: 40.215s, 38.413s, 37.053s.
- LPT: 43.643s, 40.685s, 47.053s.
- SINGLE: 45.263s, 46.789s, 82.367s.

The final launcher starts the event stream at the durable cursor returned for its submission. For overlapping submissions it uses the earlier cursor. The coordinator records the cursor atomically with the submission and returns it again on replay. Older submission receipts start at zero. This avoids transferring events from earlier modules to the current module.

With the final launcher and the cursor change, turning overlap off for three subsequent AVAILABLE_WORKERS controls produced [39.354s](http://127.0.0.1:18765/ui/index.html#session/sess-86df0ead-0d4/waterfall), [35.386s](http://127.0.0.1:18765/ui/index.html#session/sess-df4baf11-7e7/waterfall), [35.850s](http://127.0.0.1:18765/ui/index.html#session/sess-9dcf7a1b-01e/waterfall) (median 35.850s). These controls also passed the original 11,911 IDs. The historical pre-overlap reference was 37.747s. The historical comparison includes both implementation changes. Overlap-on and overlap-off controls used the same final binaries, but ran in separate groups.

Additional incomplete run excluded from passing-run timing: b3-clock-retry.log.
Additional incomplete run excluded from passing-run timing: b3-clock-retry2.log.


## Completed modules in the two interrupted full-reactor runs

Maven finished 47 projects successfully in both runs. Nine had no worker partitions. gRPC reached a terminal outcome in both builds but failed in the pilot with a port binding error and passed in the control. ZooKeeper was still running in the control when the build stopped.

For the 38 successfully completed projects with worker partitions, the sum of module spans was 984.1s with the two-class pilot and 886.3s with overlap off. The difference includes 49.4s in Testcontainers and 26.9s in Camel, neither of which used early ITs in the pilot. For the control, those 886.3s comprise 463.7s of unit partition activity, 374.5s of IT partition activity, and 48.1s inside the module spans with no active partition. The pilot recorded 11.0s of simultaneous unit and IT partition activity in Base and Spring combined.

Each span runs from first partition assignment to last completion within a module. Active times count concurrent workers once. Maven's interrupted logs contain no timestamped project boundaries or final reactor timing summary, so these measurements exclude build steps outside the partition intervals. Rows with a dash have no worker timing. [Pilot waterfall](http://127.0.0.1:18765/ui/index.html#session/sess-acace53c-16f/waterfall) · [Control waterfall](http://127.0.0.1:18765/ui/index.html#session/sess-00950d84-79d/waterfall)

| Module | Pilot span | Off span | Off unit active | Off IT active | Off between partitions |
|---|---:|---:|---:|---:|---:|
| citrus-camel | 258.1s | 231.2s | 136.5s | 93.2s | 1.5s |
| citrus-openapi | 50.3s | 52.1s | 9.1s | 41.3s | 1.7s |
| citrus-testcontainers | 95.9s | 46.5s | 22.9s | 21.3s | 2.3s |
| citrus-vertx | 42.2s | 43.0s | 34.9s | 6.9s | 1.2s |
| citrus-jms | 42.4s | 42.5s | 21.9s | 18.9s | 1.7s |
| citrus-http | 36.3s | 34.5s | 10.5s | 22.1s | 2.0s |
| citrus-ftp | 34.3s | 29.4s | 8.6s | 19.5s | 1.4s |
| citrus-ws | 26.5s | 26.0s | 10.3s | 13.8s | 2.0s |
| citrus-kubernetes | 27.1s | 24.2s | 11.0s | 11.1s | 2.1s |
| citrus-jbang-connector | 40.3s | 22.9s | 22.9s | 0.0s | 0.0s |
| citrus-playwright | 27.4s | 22.6s | 6.7s | 14.7s | 1.3s |
| citrus-graphql | 20.5s | 21.8s | 6.5s | 13.6s | 1.7s |
| citrus-kafka | 20.2s | 19.2s | 6.3s | 11.5s | 1.4s |
| citrus-knative | 20.4s | 18.5s | 8.7s | 8.0s | 1.7s |
| citrus-groovy | 17.4s | 17.3s | 9.5s | 6.3s | 1.5s |
| citrus-selenium | 17.8s | 16.5s | 9.4s | 5.7s | 1.4s |
| citrus-base | 13.5s | 16.4s | 14.1s | 0.7s | 1.6s |
| citrus-validation-xml | 14.9s | 14.4s | 8.0s | 5.0s | 1.5s |
| citrus-sql | 14.3s | 14.3s | 6.4s | 6.5s | 1.5s |
| citrus-spring-integration | 14.2s | 14.3s | 9.8s | 3.2s | 1.2s |
| citrus-validation-json | 10.9s | 13.0s | 6.3s | 5.1s | 1.6s |
| citrus-rmi | 12.9s | 12.5s | 3.7s | 7.8s | 0.9s |
| citrus-mail | 11.1s | 11.8s | 5.5s | 4.9s | 1.4s |
| citrus-xml | 11.6s | 11.6s | 8.5s | 1.9s | 1.2s |
| citrus-yaml | 10.6s | 11.2s | 8.3s | 1.7s | 1.2s |
| citrus-websocket | 11.3s | 10.9s | 5.1s | 4.6s | 1.2s |
| citrus-api | 8.3s | 10.8s | 10.8s | 0.0s | 0.0s |
| citrus-validation-hamcrest | 8.4s | 10.4s | 5.1s | 4.1s | 1.1s |
| citrus-jmx | 9.5s | 9.9s | 3.1s | 5.8s | 0.9s |
| citrus-spring | 8.4s | 9.6s | 7.0s | 1.3s | 1.2s |
| citrus-docker | 9.6s | 9.6s | 6.7s | 1.5s | 1.3s |
| citrus-validation-groovy | 9.2s | 9.2s | 4.6s | 3.2s | 1.4s |
| citrus-ssh | 9.7s | 9.2s | 4.9s | 3.0s | 1.2s |
| citrus-junit-jupiter | 8.4s | 8.9s | 2.6s | 4.7s | 1.5s |
| citrus-validation-text | 4.1s | 4.5s | 1.8s | 1.5s | 1.2s |
| citrus-agent-connector | 3.3s | 2.7s | 2.7s | 0.0s | 0.0s |
| citrus-test-distribution-protocol | 2.2s | 2.3s | 2.3s | 0.0s | 0.0s |
| citrus-validation-binary | 0.7s | 0.6s | 0.6s | 0.0s | 0.0s |
| citrus-tools | — | — | — | — | — |
| citrus-endpoints | — | — | — | — | — |
| citrus-connectors | — | — | — | — | — |
| citrus-validation | — | — | — | — | — |
| citrus-runtime | — | — | — | — | — |
| citrus-core-parent | — | — | — | — | — |
| citrus-test-support | — | — | — | — | — |
| citrus-utils | — | — | — | — | — |
| citrus | — | — | — | — | — |

### Focused Camel benchmark with automatic same-module overlap

All runs used the same VM, eight registered workers, one host test fork, the on-disk JDK cache, AVAILABLE_WORKERS, one Maven reactor thread, and no CI shards. Maven selected only endpoints/citrus-camel. Its requested playwright-runtimes profile did not activate in the isolated module. The first overlap run preceded a final refactor and stricter configuration checks. The second used the final extension and launcher.

| Run | Maven command elapsed | Citrus session wall | Unit and IT partitions active together | Estimated concurrent unit and IT case execution |
|---|---:|---:|---:|---:|
| [Off](http://127.0.0.1:18765/ui/index.html#session/sess-c84e699d-5f5/waterfall) | 214.80s | 211.60s | 0s | 0s |
| [On, first build](http://127.0.0.1:18765/ui/index.html#session/sess-94ce483c-5f4/waterfall) | 198.43s | 196.67s | 126.45s | 48.54s |
| [On, final build](http://127.0.0.1:18765/ui/index.html#session/sess-e55193d6-dce/waterfall) | 196.25s | 194.64s | 158.77s | 123.52s |

Each Maven run passed 308 unit cases and 22 integration cases. All three coordinator result sets contained the same 330 unique JUnit IDs and outcomes, each recorded once. Event journals had one start and one pass per ID. Failsafe reported all 22 IT cases from the 14 classes. In the final Surefire XML, 36 cases from CamelVerifyIntegrationActionTest had blank display names. The coordinator's unique JUnit IDs distinguish them. Case-level concurrency is estimated by aligning recorded case durations with coordinator terminal event timestamps and intersecting the unions of the unit and IT intervals. Event transport and batching can shift these estimates.

The final command saved 18.55s (8.6%) against the one isolated control. In the first overlap run, 118.3s elapsed from assignment of the CamelCliIT partition to its first recorded case event, compared with 4.9s in the control. In the final run the last partition to finish contained unit tests. The full-reactor performance effect remains unmeasured.

The exact invocation used the following environment and command. Set `overlap=false` for the matched control.

```bash
cd /Users/asuruceanu/.codex/worktrees/citrus-distribution-docker/citrus || exit 1
export JAVA_HOME=/Users/asuruceanu/Library/Java/JavaVirtualMachines/openjdk-25.0.2/Contents/Home
export MAVEN_BASEDIR=/tmp/citrus-core-two-slots.4cLA22
export MAVEN_OPTS="-XX:AOTCache=/tmp/citrus-wall.9OAgpa/verify.aot"
overlap=true
/usr/bin/time -p ./mvnw -B -ntp --fail-at-end -Pplaywright-runtimes -pl endpoints/citrus-camel verify \
    -DforkCount=1 \
    -Dmaven.repo.local="$PWD/target/citrus-distribution/maven-repository" \
    -Dmaven.repo.local.tail="$HOME/.m2/repository" \
    -Dmaven.javadoc.skip=true -Dmaven.source.skip=true \
    -Dcitrus.test.distribution.enabled=true \
    -Dcitrus.test.distribution.coordinatorUrl=http://127.0.0.1:18765 \
    -Dcitrus.test.distribution.fallbackLocal=false \
    -Dcitrus.test.distribution.minRemoteDurationMs=0 \
    -Dcitrus.test.distribution.minRemoteColdUnits=0 \
    -Dcitrus.test.distribution.partitionPolicy=AVAILABLE_WORKERS \
    -Dcitrus.test.distribution.overlapITs="$overlap" \
    '-Dcitrus.test.distribution.projectName=Citrus full reactor overlap comparison'
```

## Six-shard comparison after removing same-module overlap

Each policy selected 105 distinct projects across the same six Maven shards. The historical 90-project matrix was extended with its 15 missing projects. Each shard used one Maven reactor thread, one host test fork, the on-disk JDK cache and fail-at-end. The shared dependency install took 45.121s in Maven and preceded the timed windows. Verification time runs from the first shard launch to the last shard exit. [Commands and environment](/tmp/citrus-shard-policies.85y47z/run.py) · [Exact module lists](/tmp/citrus-shard-policies.85y47z/matrix.json)

| Policy | Verification | Successful / failed / skipped projects | Coordinator passed / failed / skipped cases | Distributed submissions |
|---|---:|---:|---:|---:|
| AVAILABLE_WORKERS | 13m 45.68s | 103 / 2 / 0 | 19103 / 2 / 10 | 130 |
| LPT | 10m 41.69s | 100 / 1 / 4 | 18809 / 1 / 10 | 125 |
| SINGLE | 8m 12.09s | 100 / 1 / 4 | 18809 / 1 / 10 | 125 |

The AVAILABLE_WORKERS run failed in RmiYamlIT (registry port 1099 in use) and Knative SendEventIT (two-second receive timeout). LPT and SINGLE failed the same worker configuration test, which expected empty fork JVM options and received two options from the worker environment. Their timed runs recorded identical multisets of module, work unit, test identity and outcome. SINGLE finished 149.60 seconds earlier. Each policy was timed once.

* LPT supplemental verification ran the four skipped modules individually against the staged install. All passed in 62.10s total. Coordinator passes/failures/skips were 294 / 0 / 0.
* SINGLE supplemental verification ran the four skipped modules individually against the staged install. All passed in 58.39s total. Coordinator passes/failures/skips were 294 / 0 / 0.

An initial AVAILABLE_WORKERS attempt was excluded after the worker runtime protocol JAR was found to lack methods used by the current coordinator tests. All eight worker JARs were updated and verified before the measured series.

## Green six-shard SINGLE run and focused LPT comparison

The worker configuration test now checks that the worker inherits the configured fork JVM options. It passed with an empty configuration and with the two JVM flags used on the Docker VM. All six single-threaded Maven shards finished successfully with the same eight workers, disk cache, fail-at-end and `SINGLE`. Verification took **9m 26.26s**. All 105 projects succeeded. Maven reported zero failures, zero errors and ten skipped cases. The coordinator recorded 19,105 passes and ten skips across 130 submissions. The tools shard finished last at 9m 23s Maven time. The previous 8m 12.09s run failed one project and skipped four. [Shard commands and logs](/tmp/citrus-green-single.gWmZ6S/SINGLE) · [Verified module totals](/tmp/citrus-green-single.gWmZ6S/comparison.json)

For the scheduler comparison, a fresh Maven wrapper verified the core aggregator, API, Base and Spring in one reactor on the same Docker VM with a warm disk cache. Each completed control and revised run recorded the same 11,911 distinct test identities and outcomes. The table gives elapsed seconds from wrapper launch to process exit.

| Core policy | Run 1 | Run 2 | Run 3 | Median |
|---|---:|---:|---:|---:|
| Original LPT | 48.07 | 43.36 | 45.32 | 45.32 |
| Revised LPT | 39.20 | 38.54 | 38.86 | 38.86 |
| SINGLE reference | 47.79 | | | |

Original LPT used historical class times, but the sum can count concurrent JUnit work multiple times. In the SINGLE reference, Base had 180.3s of estimated work and finished in 14.12s. Revised LPT uses recent whole-partition elapsed time and available eligible workers for sizing, then packs independent classes longest first. In the last original run and first final run, Base went from 16 batches on eight workers (19.48s) to four batches on four workers (12.44s). Spring went from seven to one (5.97s to 3.34s). API went from seven to two and took longer (8.00s to 11.36s). These measurements cover core in isolation. Width is chosen at submission. Explicit limits, workspace output constraints and indivisible classes still apply.

The first exploratory attempt hit an existing second-boundary assertion in CurrentDateFunctionTest and is excluded from timings. Original control 1 overlapped a local coordinator build for part of its duration. Original controls 2 and 3 ran separately, as did the final three runs. [Core identity checks and session times](/tmp/citrus-green-single.gWmZ6S/core-results.txt) · [Core benchmark harness](/tmp/citrus-green-single.gWmZ6S/core.py)

## Unified LPT with a 2,000 ms remote threshold

LPT now starts an unmeasured phase in one partition per compatible group. It uses previous whole-partition wall time, independent class durations and live capacity to justify splitting. Shards in the same run group share the matching worker pool. The allocation increases as sibling shards finish. Maven accepts `LPT` and `AVAILABLE_WORKERS`. Historical protocol records labeled `SINGLE` remain readable. Core/Base and Testcontainers use the default.

Each timed full run used the same six shards, eight workers, two slots per worker, on-disk cache, `./mvnw --fail-at-end verify`, one Maven reactor thread per shard, and `minRemoteColdUnits=0`. The LPT runs omitted the policy flag and used `minRemoteDurationMs=2000`. Time includes all six wrapper processes from first start to last exit.

| All 105 projects | Wall | Kept together / split remote submissions | Maven total / failures / errors / skips |
|---|---:|---:|---:|
| Previous explicit SINGLE, 0 ms | 9m 26.26s | 130 / 0 | 19147 / 0 / 0 / 10 |
| LPT before sharing capacity between shards, 2000 ms | 10m 51.83s | 80 / 28 | 19151 / 0 / 0 / 10 |
| LPT with capacity shared between shards, 2000 ms | 9m 15.07s | 94 / 13 | 19152 / 0 / 0 / 10 |

The full-run comparison combines routing and policy changes and includes the new regression tests. With the final build the recorded result rows by origin and status were Maven host|PASSED|306, worker|PASSED|18836, worker|SKIPPED|10. [Full commands and logs](/tmp/citrus-green-single.gWmZ6S/full-fair-LPT-2000) · [Verification](/tmp/citrus-green-single.gWmZ6S/full-fair-LPT-2000/verified.json)

For the threshold-only core comparison the same isolated reactor ran three paired trials. With a zero threshold the times were 41.93, 38.21, 38.11 seconds (median 38.21s). At 2,000 ms the times were 38.24, 37.72, 39.22 seconds (median 38.24s). The final isolated core check took 38.37s. [Final core test identity check](/tmp/citrus-green-single.gWmZ6S/core-fair-2000/verified.json)
