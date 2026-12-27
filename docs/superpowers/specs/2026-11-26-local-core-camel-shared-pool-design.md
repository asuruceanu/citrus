# Two local Maven shards sharing eight Citrus workers

## Decision

Run two Maven `verify` invocations on the developer's machine from the same checkout. One selects Core, the other Camel. Both submit eligible tests to the existing local Compose coordinator backed by PostgreSQL. All eight registered Docker workers are available to both sessions from the start. The pilot asks whether making Camel and Core work available concurrently reduces the elapsed time to two complete, correct Maven results.

## Execution

1. **Prepare once.** Use the checkout's shard selector to obtain the full Core and Camel lists and verify that they are disjoint. Today Core has 16 projects and Camel is `endpoints/citrus-camel`. Use one preparation build with tests skipped and distribution disabled to install the extension, both selections and their prerequisites from this checkout into the local pilot Maven repository. Finish preparation before either timed command starts. Use the existing Compose stack and its published coordinator address. For comparable measurements, begin with eight idle eligible workers and an otherwise idle pool.
2. **Launch both host commands.** Each uses the checkout's Maven wrapper, the distribution extension, the prepared artifacts, its own `-pl` selection and `--fail-at-end verify`. Use one Maven reactor thread per invocation for this experiment. Both use the same coordinator URL and the current local runner's strict distribution and remote-duration settings. Local placement rules still apply. Preparation satisfies upstream dependencies, so the concurrent verification commands omit `-am`, `clean` and `install`. This gives the two processes disjoint module output and report directories. Give each invocation its own temporary extension descriptor and log. The current `run-tests.sh` supports one module or the full reactor; the pilot deliverable is a documented one-time preparation followed by two independently runnable Maven verification commands. The local Docker README is the home for those instructions.
3. **Let the coordinator assign work.** Each Maven invocation opens its own session. When a test goal submits work, the coordinator partitions that submission and dispatches pending partitions across sessions in descending estimated duration order to eligible idle workers. No worker belongs to a shard. A worker can switch at any partition boundary, even while Core is still building later modules. The eight slots can all serve one shard when the other is compiling or has finished. A running partition stays on its assigned worker through normal completion.
4. **Collect both outcomes.** Each launcher receives its own partition results, and its Maven process owns its reports and exit status. Finishing Core closes the Core session; Camel continues independently. The developer reads each exit status in its terminal. Both must succeed. Interrupting one command aborts that Maven session independently; to stop the entire pilot, interrupt both active commands. An automated two-process launcher is outside this pilot. The coordinator, PostgreSQL history and eight workers retain their usual local lifecycle.

After preparation, the two verification commands have this shape. The shared arguments represented below load the prepared extension, select the prepared repository and enable distribution against the same local coordinator. Each terminal can run its command independently.

~~~text
Terminal 1    ./mvnw <distribution arguments> -pl <Core module list> --fail-at-end verify
Terminal 2    ./mvnw <distribution arguments> -pl endpoints/citrus-camel --fail-at-end verify
~~~

Example of a valid assignment sequence, with times omitted:

~~~text
Core Maven   submits C1, C2 …          submits more Core work       completes
Camel Maven       submits M1, M2 …                                 continues
Worker 3     executes C1         →     executes M2
~~~

The transition happens because M2 is pending when worker 3 becomes available. Core's exit triggers no scaling step. If all Camel partitions have already been assigned, there is nothing extra to give the freed worker. The current dispatch order provides no reserved slots or guarantee of an even split.

## Alternatives considered

Two local Maven commands with Core executing locally and starting a worker afterward would measure the value of adding capacity late. The selected approach measures sharing a fixed eight-worker pool. A single Maven `-T 2` reactor can also overlap modules, but Maven chooses which two projects advance and owns one session. Two explicit shard selections let the developer start Camel alongside Core and inspect their outcomes independently.

## Verification and decision

Measure a serial control consisting of these same two distributed Maven invocations run back-to-back on the same eight workers. Compare it with the concurrent pair. Use identical checkout contents, selections, JDK, Maven flags, VM limits and prepared artifacts. Reuse comparable warm caches and repeat with alternating order. Measure total elapsed time from the start of the first verification to the exit of the last. Exclude one-time preparation from both verification clocks and report preparation time separately.

- **Correctness.** Require two successful Maven exits, the same normalized test identities and outcomes by module and phase as the serial control, and separate sets of fresh reports. Capture the two session IDs from their own launcher logs. The pilot covers only Core and Camel.
- **Sharing.** Join both sessions' partition assignments by worker ID and timestamp. Show a worker finishing a Core partition and subsequently executing a pending Camel partition if that sequence occurs. Record cross-shard overlap, the number of distinct workers across both sessions, and the last Camel partition's duration. If the transition is absent, inspect submission and assignment order before changing partition size. A completed run without an observed transition does not demonstrate that particular handoff.
- **Benefit.** Compare elapsed time to the last successful exit, with matching case coverage. Attribute differences to the concurrent configuration as a whole. A worker changing sessions demonstrates sharing. The elapsed-time comparison measures its impact on verification.

## Implementation references

[Existing shard selection](../../../.github/scripts/test-shards.py) · [Local Maven launcher](../../../tools/citrus-test-distribution/docker/run-tests.sh) · [Session creation and completion](../../../tools/maven/citrus-test-distribution-maven-extension/src/main/java/org/citrusframework/mvn/distribution/TestDistributionLifecycleParticipant.java) · [Coordinator dispatch](../../../tools/citrus-test-distribution-coordinator/src/main/java/org/citrusframework/distribution/coordinator/SessionCoordinator.java) · [Prior local measurements](../metrics/2026-11-24-full-repo-partition-overhead-reduction-comparison.md)
