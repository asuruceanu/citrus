# CTD: the build sends the test-running code

## Why

The code that discovers and runs tests is built into each worker. When it changes, builds, coordinator and
workers must all be upgraded together. The build should bring that code, so that workers rarely need an upgrade.

## Goals

- The worker is a small, stable program: register, download and cache files, prepare the workspace, start and stop
  the test process, report back, drain.
- The build sends the test runner. The worker checks it by content hash, caches it and reuses it.
- One worker serves builds that bring different runners, as long as it supports their contract.
- A mismatch is refused with a message that says what to upgrade.

Not goals: letting a build and a coordinator with different protocol numbers work together; signing the code; keeping
old and new workers on one coordinator while a worker number changes.

## Approaches

| Approach | Trade-off |
|---|---|
| Every partition runs in its own process with the build's runner; `forkMode=AUTO` is removed (**chosen by the user**) | Smallest worker and one way to run tests. Each partition pays for a process start. |
| Keep `AUTO` and load the build's runner into the worker's process | Faster start. Keeps the most complex code, and tests can still disturb the worker. |
| Keep `AUTO` with a built-in runner | Fewest changes. Those workers still need upgrades together with builds. |

## What moves and what stays

A new module `citrus-test-distribution-runner` holds the runner. It depends on the protocol module and the JUnit
Platform launcher.

| Moves to the runner | Stays on the worker |
|---|---|
| Main class of the test process (`ForkedPartitionMain`) | Download, cache, workspace, inputs and outputs |
| `PartitionJUnitLauncher`: discovery, execution, test events | JVM options, JaCoCo agent argument, Quarkus model paths |
| Output capture and log writing while tests run | Upload of the log, coverage data and outputs |
| Reading the request, writing events | Process start, cancellation, kill, clean-up |

The worker no longer contains JUnit or the runner. `IsolatedPartitionRunner`, its class loader and its thread-scoped
properties are deleted. The worker module uses the runner only in its tests.

A separate module is needed because the worker's tests run the real runner, while the launcher's tests run the real
worker. With the runner inside the launcher module, the two modules would depend on each other.

## What the build sends

`SubmitWorkRequest` and `PartitionAssignPayload` get a `runner` field:

- `contract`: the number of the contract below.
- `artifacts`: the runner and protocol jars. They come first on the classpath, so a module's own copy cannot win.
- `libraries`: jars the runner needs and the module's test classpath lacks. They come last, so a module keeps its own
  versions. The launcher takes them from the build's own test process. In practice this is mostly the JUnit launcher,
  which Surefire keeps off the test classpath. This replaces the special case for modules older than JUnit Platform 6.

The Jackson, protocol and launcher jars already travel with every build. New to download are the runner jar and,
for most modules, the JUnit launcher.

The Maven extension adds the runner jar to the test process, next to the jars it adds today. Without the extension it
arrives as a dependency of `citrus-test-distribution`. The check that a module has JUnit Platform 1.10 or newer
moves from the worker to the build. A submission without a runner is refused with HTTP 400.

## The contract between worker and runner

Contract 1, described in one class of the protocol module:

1. **Start.** `java <options> -cp <artifacts, test classpath, libraries> <fixed main class> <request file> <port>`,
   in the partition's working directory.
2. **Request file.** JSON with the partition, session, attempt, token, system properties, work units and log file path.
   The worker copies the work units through unchanged, including fields it does not know. The runner reads the file
   with a streaming parser, because loading full JSON mapping would slow every start.
3. **Messages.** Over the loopback socket: `HELLO <token>`, one byte back, `EVENT <json>` lines, one `RESULT <json>`.
   A closed socket means stop.
4. **Events pass through.** The worker reads only the fields it needs to check and batch an event. It forwards the
   rest unchanged, so a new event field does not need a new worker.
5. **Shared files.** The lock for `@Isolated` tests and the workspace lease folder are used by several versions on one
   machine. Their format belongs to the contract.

Fields may be added without a new number; both sides ignore what they do not know. Anything else needs a new number.
A worker may support several numbers during a transition.

## Three version numbers

| Between | Number | Value in this release |
|---|---|---|
| Build and coordinator | `ProtocolVersion.CURRENT` (header `X-CTD-Protocol`) | 3 |
| Worker and coordinator | new `ProtocolVersion.WORKER` | 3 |
| Worker and runner | new contract number | 1 |

The first two must match exactly, as today. The worker number starts at 3, because older workers send 2 in the same field and
must be refused.

**Keeping the numbers honest.** The recorded snapshot of the protocol classes is split into a build part and a worker
part. Work units and test events belong to the build part, because the worker passes them through. A second test
compares the request file and the messages with recorded examples of contract 1.

**Contract mismatch.** The worker reports `citrus.workspace.runner.v1=true`, and the build requires it for every work
unit. Mixed workers therefore get only work they can run, and autoscaling counts correctly.

- *On-demand pools* learn the contracts of an image when its worker registers. A worker without the build's contract is
  then refused, and that build fails at once with the reason.
- *Self-managed pools* would only wait. The coordinator now refuses the submission when workers that could otherwise run
  it are connected and none supports the contract. The message names the build's contract, the workers' contracts and
  what to upgrade. When no such worker is connected, the build waits as today.
- The worker checks the number again before it downloads anything, and fails the partition with the same message.
  Hosted workers do too. Today they report only the kind of error, so the text of this error and of a missing runner
  file must be passed on.

**Remembered capabilities.** The coordinator remembers what a pool's last worker reported, also when no worker is
connected. After an upgrade that memory comes from an old worker without the contract. It must not block the first new
worker: on-demand pools would refuse every build, and autoscaled pools at zero workers would never grow. So a remembered
value never rules out a runner contract. Only a connected worker, or one that registers for the build, can. An
outdated image then costs one worker start before the build fails.

## Special cases

- **`forkMode=AUTO`.** Removed, with the `cwdCheck` setting that only it used. A worker still configured with `AUTO` or
  `cwdCheck` starts, logs one warning and runs every partition in its own process. `ALWAYS` is accepted silently.
- **`citrus.test.distribution.fork`.** Still accepted, because modules set it. It no longer changes how a worker runs
  tests. Its effect on where tests are placed stays as it is.
- **Hosted workers.** The supervisor copies the runner's files into the executor's read-only input folder with the other
  files. The locked container starts the runner exactly as a normal worker does and gets no new rights. The supervisor
  reports the capability for the executor; both come from one image, as the manual already requires.
- **Java version.** The runner is built for Java 21, the worker's own minimum. The build already derives the required
  Java version from the class files it sends. The runner's jars are included, so a later runner built for a newer
  Java asks for matching workers by itself.
- **Coverage, output capture, reruns, test factory shares, Quarkus, TestNG.** Behaviour does not change. The code moves,
  and its tests move with it.
- **Old results** recorded with "not captured in worker" stay readable.

## Security

- The runner has the same rights as the tests: same process, same user, same container. Whoever may submit tests
  can already run code on a worker, so nobody gains access.
- The coordinator treats runner files like other inputs. The caller must have staged them for this session, and a worker can
  download only the files of the partition it holds.
- The worker verifies the SHA-256 after download and before every use. After a second bad download the partition
  fails. A missing file fails the partition with its hash in the message.
- The 256 MiB limit per file applies. The runner's files are pinned like the test classpath, so cache clean-up cannot
  remove them during a run.

## Upgrade path

| Combination | Result |
|---|---|
| Old worker, new coordinator | Refused, "upgrade the worker" |
| New worker, old coordinator | Worker stops, "upgrade the coordinator" |
| Old build, new coordinator | Refused. Builds from before protocol numbers warn and run locally, as today |
| New build, old coordinator | Build fails, "upgrade the coordinator" |

**Unfinished work.** The manual already says to let builds finish first. If the coordinator still finds unfinished work
without a runner when it starts, it ends that session with a reason that says to run the build again with the new version.

This release needs one last upgrade of everything together. Later, workers need an upgrade only when the worker number
rises or a build uses a contract they do not support. The on-demand workflow's pinned image must be updated too.

## Cost

Each partition already records downloaded bytes, number of downloads, cache hits and preparation time. Runner files count
there, so no new measurement is needed. Before `AUTO` is removed, its time for a small partition is measured and compared with the
separate process. The final report gives that number and the first and second download.

## Testing

- **End to end:** one worker process, started once from the packaged worker jar, runs two builds with different runners.
  The second runner is visibly different: other content hash, and an extra event field the worker does not know. Both
  builds report correct results, the message arriving at the coordinator has the extra field, and each build's own runner
  ran. The coordinator itself ignores fields it does not know.
- A corrupted download is retried, then fails. A missing file fails. A second partition downloads nothing.
- A contract mismatch is refused by the coordinator and by the worker, with the message.
- An on-demand pool and an autoscaled pool that remember an old worker still get their first new worker.
- A coordinator that restarts with unfinished work from an old build ends it with the reason.
- The packaged worker contains no JUnit and no runner classes.
- The hosted executor runs a supplied runner in the locked container.
- Existing tests for coverage, output, reruns, shares, Quarkus and TestNG pass against the moved code.

## Manual

Update: key concepts, architecture, worker settings, capabilities, output capture, module settings, coverage, upgrade
rules, caveats, limits, troubleshooting, and the module list. Remove `AUTO` and `cwdCheck`.

## Constraints

CTD does not depend on Citrus. Only test-distribution modules change, plus their entry in `tools/pom.xml`. The manual,
comments and commits describe the design on its own terms.

## Left to the builder

Class and package names, message wording, JSON field names in the request file, and how the second runner is
built for the end-to-end test.
