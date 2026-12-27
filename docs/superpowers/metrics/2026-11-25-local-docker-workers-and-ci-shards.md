# Why eight local workers took longer than six CI shards

**Citrus Test Distribution · 25 November 2026**

This measurement report accompanies the [research study on Maven scheduling, Docker workers and CI shards](../research/2026-11-25-citrus-test-distribution.md).

The local Docker session took **27m 54.6s**. A follow-up with two Maven threads took **16m 14.4s** and reached 93 successful modules out of 105. GitHub Actions completed a successful build in **12m 52s**. All eight workers executed tests in the first local session. Tests from different Maven modules overlapped for **zero seconds** in that session and for **8m 54s** with two Maven threads. CI started six independent Maven test jobs on separate Ubuntu runners within one second of each other. Camel illustrates the difference. Its 330 tests passed in both environments. In the first local run, the Camel module finished in **4m 56s**, while the CI Camel verification step took **10m 01s**. CI still finished first because five other shards made progress alongside Camel. [Local waterfall](http://127.0.0.1:18765/ui/index.html#session/sess-a5f71577-697/waterfall) · [CI workflow run](https://github.com/asuruceanu/citrus/actions/runs/45677059201) · [CI Camel job](https://github.com/asuruceanu/citrus/actions/runs/45677059201/job/139428467227)

## What each clock covers

| Measurement | Local Docker session | GitHub Actions run 54 |
| --- | --- | --- |
| Revision and outcome | Checkout based on `7c50437c2aef`, with local changes. Maven returned failure. | Push at `ac5b090dae70`. All nine jobs succeeded. |
| Clock | Coordinator session from 20:59:38.200 to 21:27:32.812 UTC. Maven reported 27m 55s for verification. Starting Compose and bootstrapping the extension preceded this clock. | Workflow from 18:37:31 to 18:50:23 UTC, including compile, job setup, test shards and reporting. |
| Execution environment | One Maven host with 14 logical CPUs. Eight Linux workers shared a Rancher Desktop ARM64 VM configured for 4 CPUs and 7.75 GiB RAM. | Each shard ran on its own `ubuntu-latest` runner. The compile log identified Ubuntu 26.04, AMD64 and Temurin 21. Physical CPU load and per-job CPU usage were unmeasured. |
| Module coverage | Maven selected 105 projects. **80 succeeded, 3 failed, 22 were skipped.** The coordinator saw partitions from 60 modules. | The compile job built all 105 projects with tests skipped. The shard generator selected 89 non-aggregator modules for verification. 78 module directories produced test XML. |
| Test results | Coordinator session totals were **18,414 passed, 2 failed, 10 skipped**. | The CI test reporter and the six artifacts agree on **19,083 passed, 0 failed, 9 skipped**. |

The two clocks differ by 15m 02.6s. Different revisions, machine allocations, Maven options, placement of browser tests and incomplete local coverage prevent interpreting the ratio as an engine speedup. The session summary and CI reporter also use different counting conventions. The CI count above uses individual XML test case elements, the same unit used by its published test report. [Coordinator session data](http://127.0.0.1:18765/api/v1/sessions/sess-a5f71577-697) · [CI compile log](https://github.com/asuruceanu/citrus/actions/runs/45677059201/job/139427281458) · [CI test report](https://github.com/asuruceanu/citrus/actions/runs/45677059201/job/139434706295)

## Where the local workers spent their time

Each partition represents a batch of tests assigned to one worker. Grouping periods by the number of assigned partitions gives the following distribution across the entire session.

| Concurrent worker partitions | Elapsed | Share of session |
| --- | ---: | ---: |
| 0 | 3m 59.6s | 14.3% |
| 1 | 14m 00.4s | 50.2% |
| 2–7 | 7m 33.1s | 27.1% |
| 8 | 2m 21.5s | 8.5% |

The coordinator recorded 226 partitions, all on their first attempt. Across eight worker slots, the session accumulated 3,860.9 partition-seconds. That yields an average of **2.31 occupied slots**, or **28.8% slot occupancy**. This measure includes waiting inside a partition. It cannot establish CPU consumption. When occupancy reached zero, Maven could still compile, package, run local work or prepare the next assignment. The waterfall cannot price those activities separately. [Partition timestamps](http://127.0.0.1:18765/api/v1/sessions/sess-a5f71577-697)

| Module | Partitions | First assignment to last finish | Time it alone occupied exactly one worker |
| --- | ---: | ---: | ---: |
| Camel | 12 | 4m 53.7s | 1m 38.4s |
| Testcontainers | 1 | 3m 45.4s | 3m 45.4s |
| HTTP | 6 | 1m 48.7s | 1m 34.5s |
| OpenAPI | 5 | 1m 30.5s | 1m 17.2s |

Testcontainers put 23 work units in one partition. Its POM explicitly selects `SINGLE` to limit pressure on the shared Docker engine. The partition estimate was 23s and the observed duration was 225.4s. Adding workers or improving the duration estimate alone cannot split that assignment. Scheduling an independent module alongside it could use the idle slots. Camel already exploited parallelism within its module. Its 12 partitions accumulated 24m 00.5s of assigned time inside a 4m 53.7s span. That sum includes concurrent waiting and does not predict serial execution time. [Testcontainers policy](../../../connectors/citrus-testcontainers/pom.xml) · [Local waterfall](http://127.0.0.1:18765/ui/index.html#session/sess-a5f71577-697/waterfall)

Three different failures reduced coverage. The Playwright partition returned no test outcomes for three browser classes on a worker without Chromium. The XML and YAML Testcontainers Compose tests both reported that the Docker CLI was missing. A Cucumber partition ended with the message `closed`. Its cause remains undetermined. Maven's fail-at-end policy continued with independent modules and skipped 22 downstream projects, including Cucumber Steps and JBang. The Testcontainers partition completed and returned two failed tests. Playwright and Cucumber failed at the partition level. This accounts for three failed modules alongside two failed test outcomes. [Session failures and partition details](http://127.0.0.1:18765/api/v1/sessions/sess-a5f71577-697)

## Where CI gained elapsed time

CI first installed the reactor artifacts and made them available to every shard. Each runner then invoked its own Maven `verify -pl` for its assigned modules, using Java 21, the `playwright-runtimes` profile, and disabled source and Javadoc generation. The push selected the full shard matrix. Aggregator POMs were compiled in the first job. The shard JVMs ran the tests directly on their assigned runners. [Workflow at the tested revision](https://github.com/asuruceanu/citrus/blob/ac5b090dae70fdb75e2f38831b6d2808fe9e12b5/.github/workflows/build.yml) · [Shard selection](https://github.com/asuruceanu/citrus/blob/ac5b090dae70fdb75e2f38831b6d2808fe9e12b5/.github/scripts/test-shards.py)

| Shard | Modules assigned | Full job | Maven verification step | Reported cases, including skips |
| --- | ---: | ---: | ---: | ---: |
| Core | 16 | 2m 19s | 1m 51s | 13,125 |
| Runtime | 12 | 3m 31s | 3m 06s | 634 |
| Endpoints | 15 | 8m 43s | 8m 17s | 1,811 |
| Camel | 1 | 10m 32s | 10m 01s | 330 |
| Connectors | 10 | 8m 13s | 7m 19s | 1,722 |
| Tools | 35 | 9m 43s | 9m 20s | 1,470 |

The critical path ran through compile (1m 58s), Camel (10m 32s) and reporting (13s), with 9s of workflow and scheduling gaps. The six test jobs used 43m 01s of aggregate job time. Across all nine jobs GitHub reported **45m 16s of aggregate run time**. The developer waited **12m 52s**. The usage page shows job durations. Determining charges would require separate billing data. [Job and step timestamps](https://api.github.com/repos/asuruceanu/citrus/actions/runs/45677059201/attempts/1/jobs) · [GitHub usage](https://github.com/asuruceanu/citrus/actions/runs/45677059201/usage)

## What changed with two Maven threads

The completed two-thread run took **16m 14.4s** (Maven reported 16m 15s). Independent modules had tests on workers together for **8m 54.1s**, or 54.8% of the session. It was **11m 40.2s shorter** than the first local run and **3m 22.4s longer** than CI. Both local runs failed with different coverage. Changes to the worker image, Compose fixtures and Playwright placement also took effect between them. This is an observed improvement in wall time, with evidence that the requested cross-module concurrency occurred. A matched rerun is necessary to attribute a fraction of the improvement to Maven threads. [Two-thread waterfall](http://127.0.0.1:18765/ui/index.html#session/sess-66ef7640-40d/waterfall)

| Metric | One Maven thread | Two Maven threads |
| --- | ---: | ---: |
| Maven projects succeeded / failed / skipped | 80 / 3 / 22 | 93 / 3 / 9 |
| Remote partitions / distinct modules submitting them | 226 / 60 | 236 / 70 |
| Mean occupied worker slots out of 8 | 2.31 | 4.08 |
| Time with work from different modules on workers | 0s | 8m 54.1s |
| Time with no active partition | 3m 59.6s | 38.3s |
| Time with exactly one active partition | 14m 00.4s | 2m 59.2s |
| Time with all eight active | 2m 21.5s | 3m 39.6s |

The second session's coordinator recorded **18,078 passed, 5 failed, 10 skipped**. Across 73 modules, fresh Maven Surefire and Failsafe XML contained **18,709 passed, 5 failed, 10 skipped**. The latter count uses individual test case elements from report files written during the measured run, with a two-second tolerance at each boundary. It includes host executions. Both Playwright modules passed on the host, accounting for 536 connector unit cases, 39 connector integration cases and 31 Cucumber cases. The Testcontainers connector and the base Cucumber module also succeeded. Comparing coordinator totals alone therefore gives the misleading impression that fewer tests ran than in the first session. [Two-thread session data](http://127.0.0.1:18765/api/v1/sessions/sess-66ef7640-40d) · [Playwright connector configuration](../../../connectors/citrus-playwright/pom.xml) · [Cucumber Playwright configuration](../../../tools/cucumber-steps/citrus-cucumber-playwright/pom.xml)

Three failures still blocked a full pass. WebSocket reported a blob download with no progress for one minute. Knative reported an HTTP/2 frame exceeding the maximum frame size. Each failed a partition. Five Cucumber JDBC scenarios reported connection refusal from the configured PostgreSQL endpoint, `localhost:5432/testdb`. Inside a worker, that address resolves back to that worker. The two transport messages establish what the clients observed. Their underlying causes require additional evidence. [Two-thread failures](http://127.0.0.1:18765/ui/index.html#session/sess-66ef7640-40d/failures) · [JDBC fixture configuration](../../../tools/cucumber-steps/citrus-cucumber-jdbc/src/test/resources/secrets.properties)

## Which change to measure first

A previous controlled local comparison ran the same 95-module selection with six workers. Maven's serial reactor took 18m 08s. Two Maven threads took 14m 16s and produced 546.5s of cross-module overlap. Four threads took 13m 39s. Each setting had one measurement. A separate 104-module comparison on that revision matched all 17,758 case identities and outcomes. Direct host execution took **10m 04.9s**, while the serial distributed reactor took **17m 38.0s** across the same two invocations. These results support the concern that distributing tests on one developer machine can cost more than it saves. [Prior controlled measurements](2026-11-24-full-repo-partition-overhead-reduction-comparison.md)

For a measured decision, use a single checkout after the environment fixes. Run direct Maven and distributed Maven at one and two reactor threads, with three warm repetitions per setting, rotating the order. Keep the JDK, Maven profiles, scope, browser availability, VM allocation and caches consistent. Save fresh Surefire and Failsafe XML per run. Compare outcomes and normalized case identities by module and test phase before comparing times. This separates the benefit of Maven parallelism from the benefit of adding the worker protocol.

Measure total launcher-to-exit time, test verification time, time with two modules on workers, the longest single-worker tail, and sampled host/VM CPU and memory pressure. Report the median and range per setting. A useful local win requires a faster median than *direct Maven at the same thread count*, with equivalent results. A CI deployment calls for a separate comparison with equal total runner capacity and comparable cache state.

## Reproducing the measurements

Retrieve the coordinator record while the local session database is available. GitHub job timestamps, the commit-pinned workflow and its six test artifacts supply the CI measurements. GitHub configured seven-day retention for these reports. Its test report job records the summary independently.

```sh
curl -fsS http://127.0.0.1:18765/api/v1/sessions/sess-a5f71577-697 > session.json
gh api repos/asuruceanu/citrus/actions/runs/45677059201/attempts/1/jobs > jobs.json
gh run download 45677059201 -R asuruceanu/citrus --pattern 'test-reports-*' --dir ci-reports
```

To recover occupancy, sort all partition start and finish timestamps together with the session boundaries. For each interval, accumulate its length under the number of active partitions and separately under the number of distinct active module names. Treat intervals as start-inclusive and end-exclusive, applying simultaneous changes together. Sum partition durations and divide by session duration for mean occupied slots. Use the session's summary fields for coordinator test totals. For CI, count each `testcase` element in Surefire and Failsafe `TEST-*.xml`, retaining its shard, module and phase. GitHub's artifact counts and reporter summary provide independent checks on the CI table.
