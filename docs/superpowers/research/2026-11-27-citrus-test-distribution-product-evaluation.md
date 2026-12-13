# Is Citrus Test Distribution worth keeping?

**Product evaluation · 27 November 2026 · Decision for Citrus maintainers**

**Yes. Keep Citrus Test Distribution as an opt-in capability and pilot it with trusted teams that run large integration suites.** The strongest reason is that independent Maven builds can share a prepared pool of test environments and still give developers one place to find a failed test, its worker, and its partition. The local full-suite runs demonstrate that this works at Citrus scale. The performance case for replacing ordinary CI sharding is still open. The most valuable next experiment is a same-machine comparison with distribution switched off.

## What problem does it solve?

A developer changing a Citrus connector may need PostgreSQL, a Docker engine, Chromium, Git or JBang to reproduce a failure. Setting up those dependencies on every Maven host creates friction. A maintainer running the whole repository has a different problem. Maven can spend minutes in one module while other workers wait, and six independent Maven logs give a fragmented view of the build.

Citrus addresses the first problem by letting Maven submit eligible tests to workers with the required capabilities. A worker can reuse cached inputs and execute a partition in an isolated JVM. It addresses the reporting problem by linking shard sessions under a run group while preserving each Maven process’s own lifecycle and failure result. Maven still owns compilation, packaging, module dependencies and when a phase submits work. The pool can schedule only the work Maven has submitted. [Execution model and placement rules](../../../src/manual/tools-test-distribution.adoc) · [Local Docker setup](../../../tools/citrus-test-distribution/docker/README.md)

| Who benefits | Concrete benefit | When it matters |
|---|---|---|
| Developer reproducing an integration failure | Reuse a known worker image with Chromium and Testcontainers support. Open the failing partition from the session. | The failure depends on tools or services that differ across developer machines. |
| Maintainer verifying several modules | Multiple Maven commands can draw from the same pool. Capacity becomes available to another shard when a partition ends. | Independent modules have eligible phases ready at overlapping times. |
| Build engineer investigating slow feedback | Compare elapsed time, worker occupancy, work assigned to partitions, and test outcomes in one dashboard. | A slow module could be waiting on Maven, paying JVM startup costs, or spending most of its time in tests. The remedies differ. |

A short, self-contained unit suite already running quickly on a laptop gains little from adding a coordinator, database and worker image. A team already satisfied with CI sharding has a stronger reason to adopt if it also needs reproducible environments, shared specialist workers or better diagnostics.

## What the runs establish

In the two post-rebase runs, Maven first built **105 reactor projects** with tests skipped during preparation. Shard verification then covered the same **90 selected projects**. Both runs reported **19,142 Maven test executions**, including **10 skipped tests**, with zero failures and errors. Each used eight Docker workers, one slot per worker and one partition per distributed test-phase submission. The coordinator recorded 130 such submissions per run. Counts here refer to executions, so a test invoked by two configured Maven executions can contribute twice.

| Post-rebase configuration | Verification wall time | Peak workers executing partitions | Last shard to finish |
|---|---:|---:|---|
| Six local Maven shards | 10m 21s | 6 of 8 | Tools, 10m 18s |
| Eight local Maven shards | 10m 11s | 8 of 8 | Camel, 10m 08s |

Moving six web endpoint modules and seven generator/documentation modules into two additional shards brought all eight workers into use at peak. It saved **10 seconds, about 1.6%**, in this pair of runs. Camel alone occupied almost the entire eight-shard verification window. Peak occupancy tells us the pool accepted concurrent work. It says little about average utilization or how quickly the longest module finished. The eight-shard arrangement remains an experiment. [Six-shard module assignments](/tmp/citrus-six-verify.dugYku/shards.tsv) · [Eight-shard module assignments](/tmp/citrus-eight-verify.swfpmj/shards.tsv)

**The best partition policy depended on how work arrived.** In earlier two-slot runs, changing from adaptive partitioning to one partition per phase *increased* single-reactor verification from **25m 02s to 30m 46s**. With six Maven shards, the same change *reduced* verification from **13m 03s to 10m 13s**. A sequential reactor can benefit from spreading the current module over several workers. Concurrent reactors already supply independent work, so splitting every phase can add JVM launches and preparation without shortening the build. These were individual observations. They justify keeping the policy selectable. [Partition-policy benchmarks](2026-11-26-local-docker-vs-github-shards.md)

**GitHub CI is a useful reference for developer wait time.** Its six shards spanned **10m 33s** and the entire workflow took **12m 52s**, including additional workflow operations. Its revision reported 19,092 cases. The older roughly **45-minute** unsharded reactor is a maintainer recollection with unknown timing boundaries. Neither comparison isolates the effect of distribution. The local workers shared a four-CPU, 16 GB VM, while the Maven processes also used the Mac host. A cost or energy claim requires measurements from both. [Benchmark methodology and CI run evidence](2026-11-26-local-docker-vs-github-shards.md)

## What remains outstanding

| Decision or risk | What we know today | Evidence needed to close it |
|---|---|---|
| Does distribution itself improve feedback time? | Local distribution plus sharding ran the suite in about ten minutes. Maven sharding, cache state and the worker pool all affect that number. | Run the same six Maven selections on the same revision and hardware with distribution on and off. Alternate order and record preparation separately. |
| Can a green group stand in for a green build? | Each Maven process owns its exit status. The umbrella displays registered shards. A shard that never started cannot report failure. A crashed partition can also leave missing individual Surefire results. | Have the launcher declare expected shards and reconcile their final Maven results and counts. Exercise a missing shard, a killed fork, a worker disconnect and a coordinator restart. Verify the outer build fails visibly in each applicable case. |
| How portable are the tests? | Playwright and Testcontainers ran on Local Docker. Earlier failures exposed assumptions about localhost, test resources and available executables. | Run a second repository on freshly provisioned workers. Document required inputs, outputs, tools and network addresses. Compare local and remote outcomes for the same selections. |
| Can a team safely operate a shared pool? | The local setup grants workers access to a Docker engine socket for sibling containers. It is intended for trusted code. | Before shared deployment, define who may submit code, which secrets a worker can read, who can view results and how workers are isolated. Exercise credential rotation and database restore. |
| Is the operating cost justified? | A pool adds worker images, a coordinator, PostgreSQL, caches and retained test data. Eight busy slots produced only a small improvement over six in the latest pair. | Record host and VM CPU time, peak memory, disk growth, image maintenance and operator time. Compare cost per successful verification, including failed attempts and retries. |

For dashboard users, three distinctions matter. A Maven execution total can include local tests and skips. Slot lanes in historical waterfalls are inferred from time intervals. Maven build-time delimiters are also estimates. Keeping those labels visible, and letting users hide the delimiters, makes the chart useful for investigation without implying profiler-level precision. [Dashboard and reporting semantics](../../../src/manual/tools-test-distribution.adoc)

## What would change the decision?

1. **Run the controlled benchmark first.** Use the same six shard lists, Maven profiles, JDK, external services and allowed hardware. Give the local-only configuration the tools it needs to execute the same tests. Separate cold and warm caches. Run at least five alternating pairs and publish individual times, median, range, skips and failures. Record how long a developer waits for the first actionable failure as well as for a green build.
2. **Pilot with a second team.** Ask a maintainer unfamiliar with the implementation to onboard a module, reproduce one failing integration test and identify the slowest phase. Measure setup and diagnosis time. This tests the product’s strongest non-performance claim.
3. **Use the results to choose the scope.** Broaden adoption if teams reproduce a meaningful saving in feedback time or debugging effort at an acceptable operating cost, and failure reporting survives interruption. Keep the capability optional if its main value is access to specialist environments. If ordinary Maven sharding gives comparable feedback and the second team sees little diagnostic benefit, prioritize maintaining the existing feature over building autoscaling or deeper CI integration.

For the next iteration, **six shards are a sensible reference configuration**. The evidence supports investing in trustworthy results and easier diagnosis before investing in more workers. Those improvements help a team decide whether to trust a build, even on days when the suite runs no faster.
