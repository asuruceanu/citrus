# Citrus Test Distribution

A maintainer study of execution fidelity, worker scheduling and build time

26 November 2026 · Citrus 5.3.0-SNAPSHOT · Engineering research paper

## Abstract

Citrus can move eligible JUnit Platform tests from a Maven build to a shared set of workers while the build host retains responsibility for discovery, reports and the Maven lifecycle. The maintainer’s decision is where this extra machinery earns its cost. Two comparisons answer different parts of that question. In a 104-project local `test` comparison, direct Maven finished in **10m 04.9s** and six warm workers took **17m 38.0s**. The recorded comparison reconciled all 17,758 case identities and outcomes. In a separate Core and Camel pilot, both configurations used eight workers. Starting the two Maven invocations together reduced median time to both successful exits from **6m 01.0s to 4m 33.6s**. An independent recount matched 13,455 passing cases in each of four trials. [E2, E4]

The mechanism is visible in the execution records. Maven controls when a module can submit tests. Citrus controls how ready tests share workers. In a serial Docker reactor, eight available workers averaged 2.31 active partitions. A second Maven thread exposed work from different modules for 534 seconds. In the concurrent Core/Camel pilot, workers moved from completed Core partitions to already queued Camel work 16 times across two trials. These observations explain how a pool can help one workload and add overhead to another. [E3, E4]

**Decision requested.** Continue the feature as an opt-in pilot for long, independent suites on trusted workers. Keep direct Maven and the existing CI matrix as comparison points. Before recommending distribution for general use, require a complete, case-equivalent verification on the proposed deployment, and compare its elapsed time and resource use against direct Maven at the same concurrency. The latest two-slot full reactor failed with 99 projects successful, one failed and five skipped. A separate pool capability mismatch can prevent an explicitly Docker-tagged test from receiving an assignment. [E1–E7]

### Reader’s guide

Sections 1–4 follow a test through the implementation. Sections 5–8 examine the benchmarks and observed failures. Sections 9–12 cover the uncommitted work, operating limits, alternatives and adoption criteria. The appendices give the evidence locations, replay procedure and primary references. The accompanying archive contains the editable manuscript and the data needed to recalculate the headline results.

<!-- page -->

## 1  Research questions and evidence

**Which contract would Citrus maintain?** A build should preserve test selection, placement requirements, observable results and declared outputs when eligible tests move to a worker. **When does that help?** The performance endpoint is time until the developer has every required Maven result, including failures and skips. **What could a maintainer safely conclude today?** The answer depends on which results used the same tests, hardware, lifecycle and timing boundaries.

### Source boundary

The subject is the `codex/test-distribution-docker` worktree at `7cf27b06f1b5`, including its working files on 26 November. At the final source cut (13:58 EET), 36 tracked files had unstaged changes and seven files were untracked. The index contained no staged changes. The incubator reference `ac5b090dae70` precedes nine branch commits. The common ancestor with the local upstream main reference is `137d02de8f81`. The much larger upstream-to-branch diff includes earlier work across the fork. Attributing that whole diff to the Docker changes would overstate their scope. [E1]

| Evidence | Basis | Question it can answer |
|---|---|---|
| E1 · working source | Java, POMs, Docker files, UI, manual, designs and full dirty-file inventory | What the inspected implementation does and which pieces are still local |
| E2 · historical controls | 104-project paired case audit, 95-project thread series and 105-project full verification | Cost on one host, effects of reactor threads, feasibility of a complete run |
| E3 · Docker traces | Two session windows, 462 partition intervals and Maven outcomes | How much work reached the pool and when |
| E4 · shared-pool pilot | Four paired Core/Camel trials, monotonic process clocks, XML, coordinator identities and assignments | Time to both successful exits, equality of cases and worker handoffs |
| E5 · six local shards | Three related configurations with separate Maven exits and fresh case counts | Coverage loss, contention and effects of changing the lifecycle |
| E6 · CI reference | Pinned workflow, job timestamps and archived report counts for run 54 | End-to-end behavior on separate hosted runners |
| E7 · latest observations | Local coordinator, pool and worker registrations, focused test logs and full-reactor log | What the checkout’s later operating configuration actually exercised |

The underlying runs predate this analysis. For this paper the trial XML and coordinator identities were re-extracted, interval and process clocks recomputed, CI job times checked, and the current pool configuration read directly. The 104-project identity result comes from its archived reconciliation. The adjacent experiments directory is an evidence source for this same checkout. Its custom harnesses are separate from the shipped CLI. [E1–E7]

<!-- page -->

## 2  What crosses the build boundary

Consider a Maven invocation verifying the Citrus HTTP endpoint. Maven resolves its dependencies and compiles the module on the host. When Surefire reaches its test goal, a host-side JUnit launcher has a discoverable selection. A later Failsafe execution can create another selection for the same module. Requesting the whole reactor at startup does not make every module’s tests eligible at that instant. Maven’s ordering and project dependencies determine when submissions arrive. [E1, R1]

| Stage | Owner | Work and visible outcome |
|---|---|---|
| 1. Open the build | Maven core extension | Reads selected projects, configures the relevant test plugins, opens or resumes a reactor session, and records the build result at session end. |
| 2. Discover and classify | Launcher interceptor and work extractor | Discover with the module’s engines and filters. Identify local and remote selections, class or method boundaries, source-based cases and required capabilities. |
| 3. Make inputs available | Build host and coordinator | Represent classpath files, directories and declared workspace inputs by content digest. Ask which blobs are missing, upload those, then submit work referring to the artifacts. |
| 4. Assign ready work | Coordinator | Persist the submission, estimate durations, partition work, then match pending partitions to live, eligible worker connections. |
| 5. Execute and return | Worker | Fetch missing artifacts, prepare the execution environment, run the selected JUnit units, journal and deliver outcomes, and return declared output artifacts. |
| 6. Report and finish | Host launcher and Maven | Replay results to listeners, reconcile outputs and complete the plugin execution. Maven continues to downstream phases and projects as their dependencies allow. |

A **work unit** is a selection the launcher can dispatch independently. It can encompass several reported tests. A **partition** is a batch of work units assigned to a worker attempt. A **slot** admits one partition at a time. A **shard** in this study is a Maven invocation with its own project selection and exit code. A **session** is the coordinator’s view of a build. These distinctions matter when a dashboard shows many workers but Maven has submitted only one partition. [E1]

The six distribution artifacts separate the Maven extension, JUnit launcher, shared protocol, coordinator, worker and static UI. The coordinator uses Vert.x for HTTP and WebSocket traffic, JDBC for durable records and a filesystem store for blob contents. Workers connect outward over WebSocket. The build host uses the REST API and session event stream. Operators can start workers through JBang or the packaged Citrus Agent. The Docker deployment packages the JBang startup path. [E1]

<!-- page -->

## 3  Selection and scheduling

The unit boundary protects test semantics. Whole classes are efficient when they can move together. Method-level placement, discovery filters and nested classes can require finer selections. Citrus Jupiter source factories can expose multiple executable units. Rerunning an entire class after Maven selected one method can add cases silently. A useful parity check therefore retains class, test identity, outcome, phase and multiplicity. For TestNG, the module uses the JUnit Platform provider and a test-scoped TestNG engine. Group filters, repeated invocations and data-provider cases must survive that bridge. Native provider executions outside the intercepted launcher may appear only in Maven reports. [E1, E2]

| Placement decision | Effect on the build |
|---|---|
| Distribution disabled or module skipped | Ordinary Maven test execution. An explicitly skipped module can have complete XML while contributing no worker partitions. |
| `@LocalOnly` or `@RemoteOnly` | Pins eligible selections to the host or to workers respectively. Effective remote-only work prevents local fallback. Explicit class and method overrides can relax selected local pins. |
| `@AgentRequirement` | A worker must satisfy the requested capability. A pooled worker’s pool must also satisfy the job’s requirements. Waiting for an eligible worker can dominate execution. |
| Small eligible selection | The warm local shortcut requires history for every remote unit and a total below the default 2,000 ms threshold. Cold bypass defaults to zero. Required capabilities, declared inputs/outputs and explicit workspace forking constrain eligibility. |

**How the coordinator forms batches.** Under longest-processing-time-first scheduling (LPT), it groups work units by requirements, orders units by estimated duration, then puts each into the least-loaded partition with room. The default estimate for unknown units is 1,000 ms. Project-scoped history uses up to ten recent observations. With no explicit maximum batch size and no declared outputs, adaptive sizing can consolidate batches using a 5,000 ms duration target and a target of two waves per eligible worker. Explicit configuration changes these tradeoffs. [E1]

**When one batch is intentional.** The `SINGLE` policy preserves submission order in one partition and combines compatible requirements. A second plugin execution can still create a second partition for the same project. The Testcontainers connector uses this policy to limit contention on the engine. In the serial Docker trace its 23 units had a 23s estimate and occupied one worker for 225.4s. The scheduler cannot parallelize the inside of that partition. Better history can improve queue order, while an independent module can fill the other slots. [E1, E3]

<!-- page -->

## 4  What makes a remote result trustworthy

**Filesystem and JVM.** A test may read `src/test/resources` by pathname, spawn a Java process, rely on a reactor output directory, or write files consumed by another phase. Citrus transfers declared inputs, reconstructs classpaths and maps module-relative paths into a worker workspace. It forwards supported assertion, module-access and preview settings to compatible JVMs. A worker-specific heap, executable or environment variable still belongs to the worker deployment. Quarkus adds a generated application model and path remapping. JBang requires an executable and usable dependencies. Each is a portability contract that a plain JUnit test may never exercise. [E1]

**Isolation and cost.** The default `ALWAYS` mode starts a fresh partition JVM. `AUTO` can use an isolated class loader when workspace or JVM requirements permit. Forking limits static-state and thread leakage but makes small partitions expensive. Workers cache blobs under a single-owner directory, can evict least-recently-used files and reserve a free-space buffer (default 2 GiB). Cache hits avoid transfers. They still leave discovery, packaging, worker assignment, JVM startup and result handling to pay for. Workspace leases let cooperating same-host helpers hold a workspace beyond test completion. [E1]

**Outputs.** Workers collect new or changed files under explicitly declared paths. The host waits for the partitions and stages the combined output. Identical content from multiple partitions can be written once. Divergent content at one path or case-colliding names fail the operation. The host checks destinations, serializes commits and can roll back replaced files on failure. The transfer policy limits a blob to 256 MiB compressed and a directory archive to 50,000 entries and 2 GiB uncompressed. A test generating a large output needs a decision about that artifact before it can move. [E1]

**Retries and durable delivery.** The coordinator records submissions and attempts, tracks worker heartbeats and can requeue interrupted work within the retry budget (default one). Workers retain result deliveries on disk until acknowledged. Delivery IDs support duplicate suppression. Persisting the database, blobs, worker identity and journal permits recovery across selected process failures. Maven can resume a running session using the same checkout, goals, options and session ID. Replaying a recorded notification and re-executing a partition have different effects on an external service. A test that already published a message may publish it again on another attempt. [E1]

**Reports.** The host reconciles returned identifiers with its discovery tree and replays events to Maven’s listeners. A partition crash can leave cases missing from XML and still fail the build. A completed partition can contain failed test outcomes. Count outcomes from fresh Surefire and Failsafe XML, check Maven’s exit and skipped projects, then join coordinator attempts to explain placement. No single total answers all three questions. [E1–E5]


<!-- page -->

## 5  Direct Maven and distributed controls

The strongest direct comparison selected 104 projects at `d53a0b0dfc` with four worker-parity edits. It used Java 21, Maven 3.9.8, one reactor thread, a 98-project main invocation and a six-project distribution follow-on. The goal was `test`. It excluded `runtime/citrus-testng` and gives no direct estimate for Failsafe integration testing. Both sides exited successfully. The measured direct run excluded an earlier laptop sleep interruption. The distributed side reused coordinator and worker caches and disabled local fallback. [E2]

| Process clock | Direct Maven | Six warm workers | Difference |
|---|---:|---:|---:|
| Main 98 projects | 537.03s | 981.67s | +444.64s |
| Six distribution projects | 67.89s | 76.33s | +8.44s |
| Combined | **604.92s** | **1,058.00s** | **+453.08s** |

The archived comparison matched **17,756 passes and two skips**, with 68 projects producing test reports. It recovered 11,352 blank distributed XML names using coordinator identities. That reconciliation strengthens the membership claim while exposing a reporting issue for downstream tools that read only the XML. The main session recorded 16,896 worker executions, 389 local-host passes and five additional JUnit 4 passes visible only in Maven. The coordinator counted 5,823 of 5,824 main blob references as cache hits. High reuse coexisted with a 74.9% longer elapsed time. The comparison cannot allocate the 453 seconds to transfer, JVM startup or other stages individually. [E2]

### Holding the worker pool fixed

A separate 95-project comparison on the same historical revision used six workers and the same 1,250 units. Each configuration ran once, produced 16,858 passing cases and completed 143 partitions. Elapsed time fell from **18m 08s** with a serial reactor to **14m 16s** with two Maven threads and **13m 39s** with four. Cross-module worker overlap rose from zero to 546.5s and 641.2s respectively. The last two threads bought another 37 seconds in this run. The experiment had no direct-Maven arm at those thread counts. [E2]

### Full verification has succeeded on an earlier revision

At `69cebd1454bc` with recorded fixture fixes and harness overrides, an eight-worker serial `verify` passed all 105 projects in **30m 04.4s**. Its 209 partitions completed with zero retries. Fresh XML contained 19,004 passes and three skips. An older CI comparator at `6fc097db1c` produced 18,883 passes and nine skips. TestNG Failsafe reporting accounted for 100 of the 121 additional XML passes. This establishes full-reactor feasibility under the recorded configuration. It cannot certify today’s Docker images or establish case equivalence to that CI run. [E2]

<!-- page -->

## 6  Why eight workers could be idle

Two 105-project Docker attempts based on `7c50437c2aef` expose the boundary between the Maven reactor and the worker scheduler. The host had 14 logical CPUs. Eight Linux workers shared one ARM64 Rancher Desktop VM with four CPUs and 7.75 GiB RAM. The session clock starts after Compose and extension bootstrap. Both builds failed. Fixtures, image contents, history and browser placement changed between them. The interval data support a concurrency explanation without isolating a causal thread-count speedup. [E3]

![Active partition assignments over the common session timescale](occupancy.png)

*Figure 1. Height is the number of assigned partitions, including time spent waiting in a worker. Orange marks work from at least two modules at once. The vertical marks end each session. The horizontal axis uses the same minutes in both panels. Source E3.*

| Measured quantity | One Maven thread | Two Maven threads |
|---|---:|---:|
| Session elapsed | 27m 54.6s | 16m 14.4s |
| Projects passed / failed / skipped | 80 / 3 / 22 | 93 / 3 / 9 |
| Partitions / submitting modules | 226 / 60 | 236 / 70 |
| Mean occupied slots out of eight | 2.31 (28.8%) | 4.08 (51.0%) |
| No active partition / exactly one | 239.6s / 840.4s | 38.3s / 179.2s |
| All eight active / cross-module overlap | 141.5s / 0s | 219.6s / 534.1s |

**A bound on rescheduling the serial trace.** Let W be a module’s sum of observed partition durations and L its longest partition. With eight identical, immediately available slots it needs at least max(W/8, L). Summing the module bounds under serial admission gives **19m 01.6s**. Placing observed partitions longest-first on the least-loaded slot, separately per module, constructs a **19m 08.5s** replay. Releasing every module at once instead gives an **8m 02.6s** lower bound and an **8m 02.9s** constructed schedule. The 3,860.9 assigned seconds include waits. Durations, partition boundaries and the serial constraint are fixed only for this calculation. The 19-minute bound therefore limits within-module reordering of this trace. It cannot predict elapsed time on a different host or with redesigned tests. [E3]

<!-- page -->

## 7  Core and Camel on a shared pool

The pilot selected the 16 projects in the CI Core shard and the Camel endpoint project. It installed prerequisites once in 28.8 seconds, then used one host reactor thread per invocation, eight eligible workers and disjoint project selections. The same two distributed `verify` commands ran back-to-back or concurrently. Each opened its own session. The measured interval ran from the first Maven process start to the last exit. Setup is excluded on both sides. [E4]

| Trial in execution order | Time to both exits | Core / Camel process | Worker overlap | Core → queued Camel handoffs |
|---|---:|---:|---:|---:|
| Serial 1 | 356.85s | 152.73s / 204.12s | 0.00s | — |
| Concurrent 1 | 279.07s | 275.99s / 279.07s | 138.96s | 7 |
| Concurrent 2 | 268.17s | 268.17s / 263.69s | 144.18s | 9 |
| Serial 2 | 365.14s | 147.93s / 217.21s | 0.00s | — |

**What the 24.2% measures.** The median of the two serial observations was 360.99s. The concurrent median was 273.62s, a reduction of 87.37s. Both individual shard processes took longer when concurrent than in either serial control. Their overlap still brought the pair of results home sooner. All eight workers participated in each trial, with 13,125 Core passes and 330 Camel passes. An independent comparison of XML multisets and coordinator test identities found zero differences across all four trials. The cohort and the timing boundaries make this the strongest positive result for the particular arrangement. [E4]

**A handoff visible in the event record.** In concurrent trial 2, a Camel batch was submitted at 00:24:37.394 local time. One worker finished Core partition `part-c7928af2-9e1` at 00:24:48.921. That worker received a partition from the waiting Camel batch at 00:24:48.922. The one-millisecond difference is a coordinator timestamp difference. Across both concurrent trials, each counted handoff required a prior Camel submission, adjacent assignments on the same worker, and the correct ordering of finish and assignment. Every Camel partition had already started by the time Core finalized. [E4]

**What remains open.** This design compares two ways of feeding an existing distributed pool. It contains no two-process direct-Maven control. Four trials in serial/concurrent/concurrent/serial order reduce some ordering bias but leave cache warming, timing history and contention. A confidence interval or a projected six-shard saving would attach unwarranted precision to two observations per condition. [E4]

<!-- page -->

## 8  Six local shards and hosted CI

The checked-in CI workflow compiles and installs reactor artifacts, then verifies disjoint module selections on separate runners. Its selector assigned 89 non-aggregator projects to Core (16), Runtime (12), Endpoints (15), Camel (1), Connectors (10) and Tools (35). That is a different unit of parallelism from eight worker processes in one VM. Run 54 at `ac5b090dae70` passed all nine jobs in **12m 52s**. Compile took 1m 58s, the longest shard, Camel, took 10m 32s, and reporting took 13s. Scheduling gaps account for the remaining nine seconds. The summed 45m 16s of job time is an allocation measure. Billing and CPU consumption require other data. [E6, R2]

| Local configuration | Prep | Verification | Shards passing | Fresh XML pass / fail or error / skip |
|---|---:|---:|---:|---:|
| First six-shard run | 49.0s | 12m 03s | 4 of 6 | 19,022 / 5 / 10 |
| CI profile and named sessions | 47.9s | 13m 27s | 5 of 6 | 19,061 / 2 / 10 |
| Experimental test-goals-only lifecycle | 48.1s | 11m 32s | 4 of 6 | 18,642 / 2 / 1 |
| Hosted CI reference | Included | 12m 52s total | 6 of 6 | 19,083 / 0 / 9 |

All eight local workers served all six shards in the first configuration. Partitions from all six overlapped for 13.4s. Camel lost a transfer and produced 316 of the 330 cases seen in CI. Five JDBC scenarios failed in Tools, and downstream modules were skipped. The 19,037 local XML entries were 55 below CI. Camel’s 14 missing cases, Cucumber Testcontainers’ 42 missing cases and one additional JBang case reconcile that difference. A failed prerequisite can shorten a run by removing downstream work. [E5]

The CI-shaped follow-up passed Camel and JDBC. Tools failed in Cucumber Testcontainers’ Start container scenario, where an HTTP probe addressed worker loopback. Two failure entries describe attempts. A focused follow-up completed two Maven executions of 21 cases after the fixture change. The full matrix still requires its own result. In the test-goals-only trial, a custom extension suppressed other lifecycle bindings. Runtime’s Quarkus test failed during discovery, Tools failed, and 428 XML cases disappeared relative to the named-session run. Several downstream projects produced no reports. This is evidence that repeating compilation costs time and that skipping lifecycle work can change what gets tested. [E5]

Compared with the two-thread Docker run, the first six-shard run reported 313 more XML entries despite an earlier finish. Six independent Maven invocations propagate failures differently from one fail-at-end reactor. Aggregate counts and clock time are especially weak proxies for coverage across those two designs. [E3, E5]


<!-- page -->

## 9  What the uncommitted changes contribute

The earlier study predates several important implementation changes. The current diff combines test portability, worker registration, optional capacity and dashboard changes. They have different release implications. The supplement records the path and SHA-256 digest of every modified and untracked input, including the earlier manuscript, metrics, interval dataset and chart. [E1]

| Change in the reviewed tree | Consequence for maintainers |
|---|---|
| Compose deployment and pool bootstrap | A one-shot provisioner finds or creates the Local Docker pool and reuses or replaces its registration key. Workers wait for provisioning, read credentials from a read-only volume and derive stable replica IDs. A fresh container can retain its logical ID while starting with an empty cache. |
| Worker runtime and network | The image includes Git, JBang, Docker CLI and Compose/Buildx plugins. Socket-group detection and a host-gateway alias let tests launch sibling containers and reach their published ports. The runner accepts a display name and selects one module or the full reactor. |
| Two slots per replica | An opt-in second JVM has its own working directory, cache and durable journal. Both sockets advertise one worker identity with distinct slot roles. Registration and worker records gain slot fields, including a list of active partition IDs. Older records receive defaults. |
| Coordinator and dashboard | A dashboard-specific SSE mode coalesces changed event types on a one-second timer and prompts snapshot refreshes. Session events remain available for detailed replay. Workers gain slot views, pools gain health information, and a searchable picker supports navigation. |
| Retention controls | New delete routes protect running sessions and online workers. The JDBC store removes finished session detail transactionally. Deletion changes which drill-down evidence remains available. Preserve the run evidence used in a comparison before exercising the control. |
| Fixtures and transport | HTTP, SOAP and REST Docs declare test resource inputs. Both Playwright modules run on the host. The JDBC fixture consumes the container’s JDBC URL. Compose cases use the exposed web service address. LocalStack uses its resolved endpoint outside Kubedock. Cleartext blob downloads request HTTP/1.1. |

The JDBC change removes an assumption that PostgreSQL lives at a fixed loopback port. The Compose fixture also removes a worker-local bind source that the sibling engine could not resolve. These changes address concrete differences between a host JVM, a worker container and a container started by that worker. The Testcontainers project documents this namespace and mount behavior. [E1, E3, E5, R3]

The HTTP/1.1 regression test exercises cleartext blob negotiation. It supports the scope of the code change. It cannot identify the origin of an earlier malformed HTTP/2 frame or explain a separate idle-read timeout. The serial Cucumber partition’s lone diagnostic, “closed”, is likewise insufficient to assign cause. Capture the digest, bytes received, connection protocol, worker and attempt together when investigating recurrence. [E1, E3, E7]

<!-- page -->

## 10  Pool behavior and operating limits

**An explicit Docker requirement can wait despite eight connected workers.** The local provisioner seeds Java and Citrus workspace capabilities. Its default pool map omits `docker=true`. Compose advertises that tag on each worker. The coordinator’s eligibility predicate checks the partition against both maps. Inspection of the live fleet found all eight online workers advertising Docker and two slots each, while their Local Docker pool lacked the Docker tag. A selection explicitly requiring that tag has no eligible worker in that pool. Ordinary Docker-using tests without that requirement can still run. This conclusion follows from configuration and code; the study did not submit a deliberately unschedulable test. [E1, E7]

Before a pilot with capability-tagged suites, decide which tags the local pool promises, then verify both registration and an actual assignment with those tags. Adding a default to the initializer alone would leave existing nonempty pool definitions untouched. A migration or explicit configuration path must preserve operator-supplied capabilities. The acceptance case should cover both a newly provisioned and a pre-existing pool. [E1]

**Worker count, slots and cores.** Compose starts eight workers with one slot each by default. A maximum of two slots creates a second process for overflow. The scheduler first prefers eligible identities with no occupied slot. An overflow connection needs a busy compatible primary on the same host and pool. A duplicate connection for a slot that is still occupied cannot create extra capacity. Adaptive partition sizing counts distinct eligible worker IDs. It can therefore plan for eight identities while the UI shows sixteen connected slots. Neither count measures available physical cores. Historical usage charts likewise track connected/utilized workers and active/pending partitions as different quantities. [E1, E7]

**Trust and persistence.** Pool registration keys are stored hashed by the coordinator. A worker receives the secret when issued and must present its pool credentials. Bearer authentication is a separate optional protection for coordinator endpoints. The development Compose stack binds to loopback and mounts the Docker socket. Code receiving that socket can control the developer’s engine. A shared deployment needs trusted workloads, controlled access to the service and separate treatment of hosts that execute untrusted changes. The database can contain forwarded system properties, test names, paths and diagnostics. Blob access can expose test artifacts. These are concrete deployment boundaries for a maintainer to document. [E1, R3]

**Recreation and retention.** The local stack persists its PostgreSQL database, coordinator blobs and registration material in named volumes. Worker writable-layer caches survive an ordinary stop and start, but replacement containers start fresh. A stable ID across replacement does not restore an old local result journal. Production recovery needs deliberate storage per worker. Historical usage is sampled, by default every 15 seconds with seven-day retention; short assignments can disappear from a sampled view. Use event intervals for occupancy and explicit process clocks for build latency. [E1]

<!-- page -->

## Field check on the two-slot Docker run

A full-reactor verification on the reviewed branch finished at 13:56 local time on 26 November. All eight registered Local Docker workers participated in session `sess-f13c1e3f-ec4`. Maven reported **29m 53s**. The coordinator session covered **29m 47.8s**. All 237 partition attempts completed on their first attempt, yet **the Maven build failed**. A returned assertion failure in the coordinator’s own lease test caused five downstream projects to be skipped. [E7]

| View of the same run | Observed result |
|---|---|
| Maven reactor summary | 99 projects succeeded, one failed and five were skipped. Worker, launcher, Maven extension, JBang and Agent projects were among the downstream skips. |
| Coordinator summary | 17,997 passes, one failure and one skip. All 237 attempts completed, with no lost or failed partition. |
| Fresh Surefire and Failsafe XML | 18,649 passes, one failure and one skip across 1,803 report files in 74 project directories. The file window includes two seconds of tolerance at each session boundary. |
| Interval replay | Peak 16 active partitions, mean 2.60. More than eight were active for 169.5s. At least one worker held two assignments for 221.3s. Distinct modules overlapped for zero seconds. |

Overflow capacity was real. Its two slots could execute work on a single worker at once. The host still admitted remote work from only one module at a time in this run. Three smaller Local Docker sessions selecting only API, Base and Spring each recorded 11,907 passes, with a median session time of 104.6s (range 100.6–106.4s). Those three projects are a smaller workload than the 16-project CI Core shard. Neither series isolates the benefit of adding the second slot. [E4, E7]

**A failure that changed during review.** The full run’s lease test expected an assignment on its first connection and received none. During this study the working test changed from sleeping against a 50 ms lease to advancing a controlled clock. The supplement fingerprints both snapshots. The full-run result belongs to the earlier fixture. On the updated test file, a fresh direct-Maven run of that method passed, and a run of all 68 tests in its class passed. Running the overflow-slot dispatch test alone, however, failed its first-worker assignment assertion. The same overflow assertion had also failed in a focused two-method run on the earlier snapshot. A fresh direct test of the cleartext blob fix passed. [E1, E7]

These checks support hardening the clock-dependent fixture and exercising both isolated and full-class invocation orders. They do not establish that the production scheduler lost work. The observed green class run also does not supersede the failed full-reactor run. Record a new complete verification against the final fixture before changing the readiness assessment.

<!-- page -->

## 11  Which architecture fits which workload

| Execution model | Where it can improve time | Evidence and price |
|---|---|---|
| Direct Maven with reactor threads or local forks | Ready projects and independent tests share host resources with minimal distribution setup. | The matched serial 104-project control favored direct execution. Direct controls at two and four threads still need measurement on the intended machine. |
| Host Maven with a Citrus pool | Independent tests in an expensive goal use eligible workers. Multiple Maven invocations can share the same capacity. | Core/Camel demonstrated equal coverage and lower time to both results. Packaging, JVM startup, replay, history management and worker operations add cost. |
| Prebuild once and shard ordinary Maven | A compile handoff lets disjoint project selections verify simultaneously on separate runners. | Run 54 passed on hosted CI. Static shard balance, artifact compatibility and the slowest shard determine overall latency. |
| Distribute whole build actions | Ready compilation, generation and test actions can move across hosts. | Requires a build dependency model, artifact identity, isolation and invalidation rules. This changes the maintenance scope well beyond a JUnit interceptor. |

### Related work and implications

Maven’s reactor documentation explains dependency-ordered project execution. Candido, Melo and d’Amorim’s study of open-source Java projects found that concerns about concurrency errors affected adoption of parallel testing. Citrus exhibits concrete versions of that concern in shared ports, stateful fixtures and test discovery. Develocity’s distribution documentation describes static state, undeclared source directories and the tradeoff between class isolation and startup overhead. It provides a useful comparator for the execution model, but this study contains no head-to-head product benchmark. [R1, R4, R5]

Esfahani and colleagues’ CloudBuild system schedules broader build-related tasks and relies on a file-I/O contract and content-based caching. Citrus already deduplicates input bytes. Computing which Maven build actions may be skipped safely requires additional knowledge of plugins and their effects. The test-goals-only experiment illustrates the distinction through changed coverage and a Quarkus discovery failure. A whole-build scheduler is a separate proposal with a different correctness obligation. [E5, R6]

### Limits on inference

The local traces share a small VM, a Docker engine and external fixtures. Occupancy includes waits. No aligned CPU, memory, network or disk-pressure series establishes saturation. The hosted runners use a different architecture, revision, allocation and clock. Small trial counts and evolving caches constrain generalization even within one machine. Full CI cost, WAN latency, heterogeneous fleets, sustained recovery and fairness between competing builds remain unmeasured. Conversely, an earlier green full reactor and reproducible cross-shard handoffs establish that the mechanism can work. Neither should be discarded because a later environment failed. [E2–E7]

<!-- page -->

## 12  What would justify adoption

**Approve a bounded pilot.** Use a long, portable suite and a second independent selection with disjoint report directories. Publish the setup, evidence bundle and known placement limits. Keep the normal Maven path as a control. The adoption decision should be made per target environment. A local four-core VM, independently provisioned CI runners and a shared remote fleet answer different cost and latency questions.

| Decision | Proposed evidence before expanding |
|---|---|
| Can this configuration preserve verification? | Both sides exit zero. Compare fresh XML by module, phase, class, identity, outcome and multiplicity. Explain every skipped module and every case difference. Check remote-only assignments, retries, local placements and output hashes. |
| Does the pool reduce feedback time? | Compare direct and distributed execution at identical Maven thread counts, at least one and two. For the pair pilot, add two direct Maven processes with the same selections. Rotate order, separate cold and warm runs, and retain each observation. |
| Does shared CI benefit? | Start with equal runner capacity, JDK, profiles, fixture placement and cache preparation. Measure time to the last green exit and total allocated runner-minutes. Record queue wait and provisioning separately. |
| Can it be operated? | Exercise worker replacement, a coordinator restart with persistent state, Maven session resume, stale registration, a missing capability, and conflicting outputs. Establish expected reports and cleanup behavior before each trial. |

Minimum observations for the next experiment are three warm repetitions per condition plus separately recorded cold runs. This is a proposed starting point. Increase repetitions if run-to-run spread approaches the measured difference. Record preparation, Maven process time, discovery and packaging, missing bytes and transfer time, queue delay, fork startup, test execution, output reconciliation, and the final active partition. Sample host and VM resources against the same timestamps. Publish medians and ranges with case parity. A claimed win must exceed ordinary variability and meet the team’s acceptable resource cost. [E2–E6]

**Order the work by what could change the decision.** First resolve the default pool’s capability contract and produce a complete result for the intended configuration. Next make case identity consumable from standard Maven reports or document the reconciliation required by external consumers. Then compare equivalent direct and distributed configurations. Tune partition sizes or overflow slots only when traces attribute material time to a queue or a long partition. Retain tests for lifecycle bindings and generated artifacts before expanding into build-level scheduling. [E1–E7]

The implementation warrants continued evaluation because it demonstrates correct shared execution and a measured benefit for the Core/Camel pair. A general recommendation to enable it in Citrus builds requires a current full-success comparison with matched results, clocks and resources.


<!-- page -->

## Appendix A  Reproducing the analysis

Unpack the companion archive and run `python3 reproduce.py` from its directory. Python 3.9 or newer is sufficient. The replay uses the included evidence files and needs no running coordinator. It computes the trace occupancy and scheduling bounds, the shared-pool medians and transitions, the per-trial equality of hashed identities, the 104-project timing sums and the six-shard outcomes. The 104-project case reconciliation is reported from the archived audit. A replay of historical data is distinct from a new benchmark.

### How to check the measurements

**Partition time.** Use start-inclusive, end-exclusive intervals, with simultaneous starts and finishes applied together. Include each session’s leading and trailing idle intervals. Sum occupied slots times interval length, then divide by session duration for mean occupancy. Accumulate an interval as cross-module overlap only when at least two distinct module labels are active. Keep partition failures in the trace because they occupied workers. Use a common time axis for Figure 1.

**Pair latency and identity.** For each trial, subtract the earliest monotonic process start from the latest finish. Preserve one count per occurrence when a test name repeats. XML identity contains module, report phase, reported class, name and outcome. The independent coordinator identity includes shard, module (or local placement), JUnit unique ID where available, and outcome. The supplement replaces each identity with its SHA-256 fingerprint but preserves per-trial multiplicities. Duplicate or missing events therefore remain detectable at the granularity of each identity scheme. XML fields can be blank; agreement in both representations is more informative than equal totals.

**Replication on another machine.** From this source tree, the local entry points are `tools/citrus-test-distribution/docker/start.sh` and `tools/citrus-test-distribution/docker/run-tests.sh`. The latter accepts `-module citrus-api` or `-all` and an optional `-name`. It bootstraps the extension into a checkout-local Maven repository and selects strict remote settings for eligible tests. For a two-thread reactor use `MAVEN_CONFIG='-T 2'`. Record the actual coordinator address and port printed by the launcher, JDK and worker image identity. Verify the intended capability and session before timing.

For the two-shard pilot, generate Core and Camel selections with `.github/scripts/test-shards.py`, install both selections and their prerequisites once with tests skipped, and load the distribution extension in each invocation. Verify the two disjoint selections with `-pl` and one Maven thread each. Run the commands back-to-back and concurrently, holding the prepared artifacts, pool and flags fixed. Save each exit code, log, session and newly written XML before another run. A `clean`, `install` or overlapping `-am` in the measured commands changes the experiment. [E1, E4]

**Publication boundary.** The manifest identifies the working files exactly. A commit hash alone cannot recover unpublished edits. Some original inputs reside in sibling experiment or temporary harness directories. The archive contains compact extracts sufficient for its replay procedures. It does not require the maintainer to have access to a developer’s localhost dashboard.

<!-- page -->

## Appendix B  Evidence and references

### Project evidence

**E1 · Source snapshot.** Branch `codex/test-distribution-docker` at `7cf27b06f1b5e5bef336d70cf51c6d146b123a70` plus the digest inventory in `source-manifest.csv`. `source-map.csv` identifies the implementation, tests and documentation by repository-relative path and line. Start with `src/manual/tools-test-distribution.adoc`, then follow the Maven extension, launcher, scheduler, coordinator, worker and host output committer.

**E2 · Maven controls.** `docs/superpowers/metrics/2026-11-24-full-repo-partition-overhead-reduction-comparison.md`, the matched harness reconciliation and earlier full-reactor audit. The supplement includes `matched-control.json` and `earlier-full-verify.json`.

**E3 · Docker traces.** The worktree’s 25 November study and metrics note, and `docs/superpowers/research/citrus-test-distribution/partition-intervals.csv`. The supplement preserves the intervals for sessions `sess-a5f71577-697` and `sess-66ef7640-40d` in `docker-intervals.csv`.

**E4 · Pair pilot.** The committed Core/Camel design and the adjacent `experiments/core-camel-20261126` directory contain process clocks, archived XML, compressed session detail and handoff evidence. The four `pilot-*.csv` files are the portable extracts for the independent recount.

**E5 · Matrix experiments.** Adjacent experiment directories `six-shards-20261126`, `ci-matrix-20261126-110941` and `test-only-Dp6UPg` supply the three result sets and their per-shard clocks. The comparable fields are retained in `matrix.csv`.

**E6 · Hosted workflow.** GitHub Actions run 54, attempt 1. Its workflow and successful test report remain identifiable independently of local dashboards. `ci-jobs.csv` captures the job timestamps. [Run record](https://github.com/asuruceanu/citrus/actions/runs/45677059201) · [Test report](https://github.com/asuruceanu/citrus/actions/runs/45677059201/job/139434706295) · [Workflow at the tested revision](https://github.com/asuruceanu/citrus/blob/ac5b090dae70fdb75e2f38831b6d2808fe9e12b5/.github/workflows/build.yml)

**E7 · Current operating evidence.** See `pool-observation.json` and `field-check.json` for the registered pool, latest reactor and smaller Core cohort. The 237 final-run partition intervals are in `two-slot-intervals.csv`. Focused verification outcomes are in `focused-checks.json`. The worktree’s focused regression tests are indexed in `source-map.csv`.

### Primary external references

**R1.** Apache Maven Project. Guide to Working with Multiple Modules. [Maven reactor guide](https://maven.apache.org/guides/mini/guide-multiple-modules.html)

**R2.** Citrus fork build authors. Matrix selection rules at the revision used for run 54. [Shard selector](https://github.com/asuruceanu/citrus/blob/ac5b090dae70fdb75e2f38831b6d2808fe9e12b5/.github/scripts/test-shards.py)

**R3.** Testcontainers for Java. Patterns for running tests inside a Docker container. [Sibling container guidance](https://java.testcontainers.org/supported_docker_environment/continuous_integration/dind_patterns/)

**R4.** Candido, J., Melo, L. and d’Amorim, M. Test Suite Parallelization in Open-Source Projects: A Study on Its Usage and Impact. ASE, 2017. [Authors’ paper](https://www.cin.ufpe.br/~damorim/publications/candido-etal-ase17.pdf)

**R5.** Develocity. Test Distribution User Manual, version 3.5. [Execution and compatibility guidance](https://docs.develocity.ai/test-distribution/3.5/)

**R6.** Esfahani, H. et al. CloudBuild: Microsoft’s Distributed and Caching Build Service. ICSE Software Engineering in Practice, 2016. [Microsoft Research publication](https://www.microsoft.com/en-us/research/publication/cloudbuild-microsofts-distributed-and-caching-build-service/)

