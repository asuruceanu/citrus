# Adaptive LPT scheduling on a shared Citrus worker pool

**Design for review · 28 November 2026 · implemented on `codex/test-distribution-docker`**

Six Maven shards can draw from eight workers on one VM. A free slot is valuable only if it can start useful work and shorten the build. Two observations motivated this design. A JMS partition waited 151.4 seconds for its first test event after assignment. On a different run, two well-balanced OpenAPI codegen partitions took about 109 seconds while the earlier six-way split finished in about 51 seconds. The first case calls for better placement. The second calls for flexibility after a phase starts. Neither warrants a module-specific rule.

## How a phase runs

1. **Maven decides what is ready.** Each shard runs its own reactor. Surefire and Failsafe submit separately when Maven reaches their phases. The host discovers test work units, preserves nested-class and source identity, and attaches the required worker capabilities. The benchmark permits local execution when historical estimates meet the 5,000 ms local threshold. That decision is independent of fallback after a remote failure.
2. **LPT decides how much to split.** For eligible adaptive submissions, the coordinator groups units by compatible requirements. Historical unit durations supply the packing weights. A separate measure, the elapsed time of a matching whole partition, tells LPT whether additional JVM forks are worthwhile. The coordinator looks back through up to 128 completed partitions and uses the median of up to three matching successful first attempts. Without one, it estimates the elapsed time from the per-class shares of the latest 512 finished partitions of the phase, so an added or renamed class, a failed shard or split-only history keeps the phase measured. A group with shares for fewer than half of its classes stays together to collect a new observation. A single slow class offers little benefit from more forks if little other work can move.
3. **The coordinator chooses an initial share.** Eligible workers, current availability, other active shards and their estimated remaining wall time limit the initial width. A measured short phase can run in one partition under LPT. An explicit maximum partition size uses its own sizing path. Adaptive submissions declaring shared outputs keep a single owner and workspace.
4. **Long phases can leave work available for later.** When workers are occupied at submission, LPT compares candidate widths using the longest predicted batch and the extra fork cost. If extra batches pay for themselves, it packs disjoint work units and records every partition ID at submission. The initial batches can start immediately. Extra batches stay in the coordinator queue and have lower dispatch priority. While initial work remains active or pending, an extra batch can use a fully idle worker that was occupied at submission or has received another assignment since. A worker that was busy at submission can also lend a compatible free overflow slot. Initial batches retain dispatch priority and the same isolation checks apply to both slots. After the initial batches finish, remaining work can drain normally.
5. **Placement accounts for isolation.** The Maven host checks each selected class and its enclosing classes using the worker’s isolation detection logic. A partition containing an isolated unit requires the lock for its selection. The coordinator checks occupied sibling slots under the same worker ID before assigning another isolated partition. Compatible work can still use another slot. The worker retains the actual lock, including when it receives older submissions without the scheduling hint. Deployments with distinct worker IDs sharing a home directory also rely on that file lock across worker IDs.

This design moves pending batches at class or discovered-work-unit boundaries. A started fork keeps its full selection. A worker cannot take half of an already running class or reach into a running JUnit launcher to remove tests. This preserves the existing JUnit execution and Maven result-replay contracts.

## Ownership, retries and reporting

The coordinator persists the submission, its partitions and the work-unit mapping before dispatch. Lending gives a worker an existing partition ID. Worker disconnects and retries use the existing attempt lifecycle. Pending partitions survive a coordinator restart. The initial-share and lending preference of each extra batch is stored with the submission in the same transaction and restored on startup, so the recovery path places pending batches under the same rule. Partition membership remains durable.

Workers journal events on disk until acknowledgment. With batch delivery enabled, the coordinator commits an event batch in one JDBC transaction and recognizes a replayed delivery ID. Delivering the same results again and executing a partition again are distinct operations. In the green benchmark every recorded result came from attempt one. That run verifies the ordinary path. Retry and restart behavior require their own tests.

JUnit4 Citrus sources receive separate identities. Surefire and Failsafe selections must be disjoint for this benchmark. Session and shard-group summaries show local and worker results so coverage can be reconciled independently of partition counts. A green comparison requires matching the baseline identity and outcome of each result across all six shards.

## Why these choices

| Choice | Benefit | Cost or limit |
|---|---|---|
| One partition for an unmeasured phase | Establishes a whole-phase baseline and pays for one fork | A first run can leave idle workers |
| Adaptive LPT with queued batches | Releases long, independent work to another worker while preserving ownership | Every additional batch costs a fork and the width decision depends on prior observations |
| Split across currently available workers | Simple comparator for measuring how much width helps | A snapshot at submission can miss workers released later |
| Transfer selections out of a running fork | Could offer finer-grained balancing | Would require a new ownership and acknowledgment protocol across worker loss, retries and result replay |

## Six-shard benchmark and evidence

The comparison used the same six Maven module lists on the same Docker VM with six CPUs, eight workers, two slots per worker and warm disk caches. Each shard ran regular Maven `verify` with `--fail-at-end`, one Surefire fork, the adaptive LPT default, local threshold 5,000 ms, cold-unit threshold zero and remote fallback disabled. The Maven commands used no reactor threading option. Wall time spans launch of the six Maven commands to exit of the last one.

| Run | Wall time | Outcome |
|---|---:|---|
| Previous profiled LPT baseline | 7m 33.76s | Six green shards, 19,126 distinct results |
| Isolation and lending, first run | 7m 30.36s | Tools failed the worker-shutdown cleanup test. Dependent modules were skipped |
| Second run | 7m 21.36s | Core failed a date assertion across a one-second boundary |
| Green confirmation | **7m 26.85s** | Six green shards, 19,126 distinct results |

The green confirmation recorded **1,328 local + 17,798 worker = 19,126**. All identities and outcomes matched the baseline, including **19,116 passes and 10 skips**. The coordinator placed **80 isolation-marked partitions** with zero same-worker overlaps between marked partitions. Three additional Camel batches started 4.3s, 8.0s and 9.3s after submission while earlier Camel work was still running.

The observed improvement was **6.91s (1.5%)**. The baseline had profiling enabled, the scheduler history evolved, and only one new run completed the full suite successfully. These measurements establish that lending occurred and the suite finished intact. They leave the repeatable wall-time gain uncertain.

The baseline group is `citrus-green-single.gWmZ6S-citrus-lpt-profile.TvcGb2`. The confirmation group is `citrus-green-single.gWmZ6S-six-cpu-lpt-loans-confirm`. Its six shards recorded 13,129 Core, 666 Runtime, 330 Camel, 1,723 Connectors, 1,813 Endpoints and 1,465 Tools results.

The baseline coordinator assigned 95% of partitions within 40ms of recorded submission. PostgreSQL had no active application session in 1,315 of 1,514 samples. Some samples caught transaction-log syncs, including worker heartbeat writes. Those measurements explain why placement and long batches were investigated first. They do not quantify database costs at larger scale.

## What the charts establish

The utilization chart’s connected line counts workers. Its desired line derives from active and pending partitions. A busy worker can host two slots and can spend time waiting inside a test. The chart alone cannot establish CPU saturation or identify a Maven plugin.

Tools was the final shard in both green runs. Its time alone at the end fell from 36.76s to 10.39s. In the confirmation run, 8.13s of that final interval had zero active remote partitions. Eliminating the entire interval would save at most 8.13s on that execution. Its breakdown among local tests, Maven plugins and coordinator communication remains unmeasured. The evidence supports keeping this as an open measurement question and prioritizing improvements that can move the full build by more.

## How to validate a future change

- Compare identical six-shard Maven commands and module selectors on the same CPU allocation. Record cache state, worker slots, local thresholds, profiling and scheduler history for each run.
- Match result identities, outcomes, attempts and per-shard totals with the green baseline. Report failed attempts separately because Maven can skip dependent modules after a failure.
- Check for overlaps between marked partitions per worker and for late assignments that start while another batch from the same submission is running. Exercise a disconnect, redelivery and coordinator restart independently.
- For a performance claim, compare repeated complete builds and report the median and spread. Inspect the shard finishing last and distinguish queue time, assignment-to-first-event time, execution and intervals with no active remote work.

## Implementation and regression coverage

- Host selection and worker lock semantics are in [DistributedLauncher](../../../tools/citrus-test-distribution/src/main/java/org/citrusframework/distribution/junit/DistributedLauncher.java) and [IsolatedTestLock](../../../tools/citrus-test-distribution-protocol/src/main/java/org/citrusframework/distribution/workspace/IsolatedTestLock.java).
- Historical packing, width selection and sibling-slot placement are in [LptPartitionScheduler](../../../tools/citrus-test-distribution-coordinator/src/main/java/org/citrusframework/distribution/scheduler/LptPartitionScheduler.java) and [SessionCoordinator](../../../tools/citrus-test-distribution-coordinator/src/main/java/org/citrusframework/distribution/coordinator/SessionCoordinator.java). [JdbcDistributionStore](../../../tools/citrus-test-distribution-coordinator/src/main/java/org/citrusframework/distribution/store/JdbcDistributionStore.java) supplies timing history and durable coordinator records.
- [SessionCoordinatorTest](../../../tools/citrus-test-distribution-coordinator/src/test/java/org/citrusframework/distribution/coordinator/SessionCoordinatorTest.java) exercises isolation, overflow slots and lending as workers finish. [LptPartitionSchedulerTest](../../../tools/citrus-test-distribution-coordinator/src/test/java/org/citrusframework/distribution/scheduler/LptPartitionSchedulerTest.java) checks estimated duration, fork cost and indivisible work.

The implementation contract and operating options are in the [distribution manual](../../../src/manual/tools-test-distribution.adoc). The earlier experiments and deployment context are in [Six Citrus shards on one Docker VM versus six GitHub runners](../research/2026-11-26-local-docker-vs-github-shards.md) and the [shared-pool design](2026-11-26-local-core-camel-shared-pool-design.md).
