# Test Distribution without jbang — design

Date: 2026-11-30
Branch: `claude/jovial-feistel-fc82e6` → PR against `incubator/test-distribution` on `asuruceanu/citrus`

## Why

Citrus Test Distribution (TD) is started today through jbang (`citrus dist coordinator start`,
`citrus dist worker start`). jbang is nothing more than a launcher for TD: about 790 lines of Aesh commands in
`tools/jbang/src/main/java/org/citrusframework/jbang/cli/commands/Dist*.java`, and `tools/jbang/pom.xml` depends on
the TD protocol, coordinator and worker modules. That couples a general-purpose CLI to TD and puts the worker's
stop/drain lifecycle (shutdown hook, drain wait, exit codes) in the jbang module instead of the worker module.

The goal is **decoupling and one lifecycle**: TD's coordinator and worker start on their own, the worker lifecycle lives
in exactly one place (the worker module), and jbang no longer knows about TD. Image size is not a goal — the Citrus jars
are about 45 MB of the 756 MB coordinator and 2.54 GB worker images.

TD has never been released upstream, so breaking the `citrus dist …` commands is acceptable.

## Goals

- The coordinator module has its own runnable entry point with the same options and environment variables that
  `DistCoordinatorStart` supports today.
- The worker module has its own runnable entry point with the same options as `DistWorkerStart`, and owns the worker
  stop/drain lifecycle: a shutdown hook that waits up to the drain timeout, `client.drain(effectiveDrainWait)`, exit `0`
  when the coordinator requests a drain, nonzero when registration (or renewal) is rejected.
- The Docker images (`coordinator`, `worker` targets) and `worker-entrypoint.sh` run those entry points; the Dockerfile
  builds only the TD modules it needs.
- jbang loses the `dist` command group and its TD dependencies. Nothing else in jbang changes.
- Docs describe the new launch commands.
- The intent of today's `DistCommandTest` cases is kept by porting them to the new modules.

## Non-goals

- No change to coordinator or worker behaviour, protocol, REST API, UI, scheduling, store or Maven extension.
- No Quarkus migration (rejected earlier; maybe later for the coordinator only).
- No smaller images.
- No change to the JBang *tool* installed in the worker image (`/opt/jbang`, `PATH`): it serves tests that use JBang
  and has nothing to do with launching the worker.
- No rewrite of older `docs/superpowers/specs|plans` documents; they are historical records.

## Anti-goals

- Two launchers for the worker (duplicated lifecycle). After this change there is exactly one.
- The new entry points leaking onto other classpaths: the TD worker and coordinator jars are dependencies of the Maven
  extension / `citrus-test-distribution` launcher and of tests; a logging backend or logging config file must not
  arrive there transitively.
- Silently changing an option name, short alias, default, environment variable or exit code that works today.

## Decisions (taken with the user, 2026-11-30)

1. **Packaging: jar + `lib/` + manifest `Class-Path`.** Each module's `package` produces a runnable jar with
   `Main-Class` and a `Class-Path` pointing to `lib/`, plus `target/lib/` with its runtime dependencies.
   Run with `java -jar <module>/target/<artifactId>.jar …`.
   - *Changed during implementation (2026-11-30): thin launcher jar.* `target/<artifactId>.jar` holds only the
     manifest (`Main-Class`, `Class-Path: lib/<artifactId>.jar lib/…`); the module classes jar sits in `target/lib/`
     without a `Class-Path` attribute and is also the installed Maven artifact, unchanged in content. Reason: the
     worker puts the code source of `ForkedPartitionMain` on each forked test JVM's classpath, and the JDK class loader
     follows a jar's `Class-Path`, so a runnable classes jar pulled every worker library (Citrus, JUnit, Jackson, the
     log4j SLF4J binding) into the fork ahead of the module under test's own jars. The launcher jar is written by
     `maven-antrun-plugin` (`manifestclasspath` + `jar`) because `maven-jar-plugin` cannot build a second
     classifier-less jar.
   - Rejected: a shaded single jar (merging `META-INF/services` for Vert.x, JUnit Platform and Citrus is risky; big
     worker jar); `mvn exec:java` only (images cannot use it).
2. **Option parser: a small hand-written parser in the protocol module**, shared by both entry points. The worker keeps
   using `WorkerCacheCliOptions` for its cache options.
   - Rejected: picocli (new dependency in both images, overlaps with `WorkerCacheCliOptions`); keeping Aesh (an
     interactive-shell library, the weight we want to drop).
3. **`citrus dist status` and `citrus dist sessions` are dropped.** The manual points to the web UI and shows the
   equivalent `curl` calls (`/health`, `/api/v1/workers`, `/api/v1/sessions?limit=…`, with
   `-H "Authorization: Bearer …"` when a token is configured).
   - Rejected: subcommands of the coordinator jar (server and client in one jar, pulls `ascii-table` in); keeping them
     in jbang (keeps a TD dependency in jbang).
4. **Local start: plain `java -jar` from the build output.** Build once with
   `./mvnw package -pl tools/citrus-test-distribution-coordinator,tools/citrus-test-distribution-worker -am -DskipTests`,
   then `java -jar tools/citrus-test-distribution-coordinator/target/citrus-test-distribution-coordinator.jar --port=18080`
   and the same for the worker. The jar file name in `target/` has no version, so the command is stable; installed
   Maven artifacts keep their normal versioned names. Compose stays the way to run the full stack.
   - Rejected: wrapper scripts (two more scripts to maintain across macOS/Linux); Compose only (running a worker on
     the host would be undocumented).

5. **Worker JVM options in Docker: new `CITRUS_DIST_WORKER_JAVA_OPTS`**, read by `worker-entrypoint.sh` and placed
   before `-jar` (modelled on Develocity's `TEST_DISTRIBUTION_AGENT_OPTS`). Raised by the builder check: the worker
   copies its environment into every forked test JVM, so `JAVA_TOOL_OPTIONS` would also change the tests' JVMs.
   The coordinator forks nothing, so `JAVA_TOOL_OPTIONS` is fine there.
   - Rejected: documenting `JAVA_TOOL_OPTIONS` with a warning (worker options silently change test JVMs); not
     documenting worker JVM options at all (gap next to the Develocity-style installation section).

## Design

### Entry points

| Module | Class | Replaces |
|---|---|---|
| `tools/citrus-test-distribution-coordinator` | `org.citrusframework.distribution.coordinator.DistributionCoordinatorMain` | `DistCoordinatorStart` |
| `tools/citrus-test-distribution-worker` | `org.citrusframework.distribution.worker.DistributionWorkerMain` | `DistWorkerStart` |

Each class has:

- `public static void main(String[] args)` → `System.exit(run(args, System.out))`.
- A testable `static int run(String[] args, PrintStream out)` (or an instance equivalent) that returns the exit code and
  never calls `System.exit`.
- A package-private config builder (`buildCoordinatorConfig(options)` / `buildWorkerConfig(options)`) with exactly
  today's precedence rules, so the existing config tests port one-to-one.

Exit codes: `0` success (bounded duration elapsed, Ctrl+C/SIGTERM, coordinator drain request, `--help`), `1` for any
failure (invalid options, startup failure, registration/renewal rejection) — the same values Aesh's
`CommandResult.SUCCESS`/`FAILURE` produce today. Messages keep today's wording, printed to `out` (stdout), e.g.
`Citrus Test Distribution Coordinator listening on <url> (UI: <url>/ui/)`,
`Citrus Test Distribution Worker <id> connected to <url>`, `Invalid Citrus Test Distribution Worker options: …`,
`Worker registration rejected (<code>): <message>` with the registration key replaced by `[redacted]`,
`Failed to start Citrus Test Distribution Coordinator: …`, `Failed to run Citrus Test Distribution Worker: …`.

**Coordinator options** (unchanged from `DistCoordinatorStart`):

| Option | Default | Notes |
|---|---|---|
| `--host` | `0.0.0.0` | |
| `-p`, `--port` | `8765` | |
| `--jdbc-url` | embedded HSQLDB | |
| `--cache-dir` | builder default | |
| `--auth-token` | `DistributionSettings.getAuthToken()` | CLI wins over property/env |
| `--max-partition-size` | `10` | |
| `--max-retries` | `1` | |
| `--duration-seconds` | `0` (run until stopped) | |
| `-h`, `--help` | | prints usage, exit 0 |

JDBC user/password keep coming from `DistributionSettings.getJdbcUser()` / `getJdbcPassword()`
(`CITRUS_DIST_JDBC_USER` / `CITRUS_DIST_JDBC_PASSWORD` and their system properties).

Coordinator lifecycle (unchanged): shutdown hook counts down a stop latch; `server.start()`; wait on the latch (bounded
by `--duration-seconds` when > 0); close the server.

**Stop signals** (both launchers): after registering the shutdown hook, `run` installs `TERM` and `INT` handlers through
`LauncherSignals.onTermination(stopLatch::countDown)` (protocol module, `org.citrusframework.distribution.config`). The
first signal only releases the stop latch and does not start JVM shutdown, so the launcher finishes (the worker drains)
and `main` exits with the code `run` returned — `0` after `SIGTERM` or Ctrl+C. The shutdown hook stays as the fallback
for other shutdown paths. A second signal calls `System.exit(128 + signal number)`, which runs the shutdown hooks. A
second `SIGTERM` or Ctrl+C stops the worker without waiting: forked test JVMs are ended at once and their batch is
retried on another worker; the exit code is 128 + signal number. (The fork clean-up hook kills the forks; only a batch
running in the worker's own JVM is still waited for, up to the worker hook's drain timeout.)
*Changed during implementation (2026-11-30):* without the handlers the JVM starts shutdown on `SIGTERM`, and the exit
status is then `143` whatever `main` passes to `System.exit`, so a one-slot Compose worker exited `143` instead of `0`.
*Changed during implementation (2026-11-30):* on the first `SIGTERM`, forked batches are no longer killed at once.
Before, JVM shutdown started immediately and the fork clean-up hook (`ForkedPartitionRunner.cleanUpOnJvmShutdown`)
ended them; now they finish within the drain timeout, like in-process batches.

**Worker options** (unchanged from `DistWorkerStart`):

| Option | Notes |
|---|---|
| `-h`, `--help` | prints usage, exit 0; cache options are still validated first (as today) |
| `-u`, `--coordinator-url` | default `DistributionSettings.resolveCoordinatorUrl("http://localhost:8765")` |
| `-w`, `--worker-id` | |
| `--auth-token` | |
| `-p`, `--pool` | |
| `-k`, `--registration-key` | |
| `-C`, `--capabilities` | comma-separated `key=value` |
| `--cache-dir`, `--[no-]cache-cleanup[=true\|false]`, `--cache-free-space-buffer-size` | parsed by `WorkerCacheCliOptions` (unchanged rules and messages) |
| `--duration-seconds` | `0` = run until stopped |

Unset options keep falling back to `DistributionWorkerConfig`'s own property/environment resolution, exactly as today
(e.g. `CITRUS_DIST_WORKER_POOL`, `CITRUS_DIST_WORKER_REGISTRATION_KEY`, `CITRUS_DIST_WORKER_ID`,
`CITRUS_DIST_WORKER_CAPABILITIES`, `CITRUS_DIST_WORKER_CACHE_DIR`, `CITRUS_DIST_WORKER_DRAIN_TIMEOUT`).

Worker lifecycle (moved unchanged from `DistWorkerStart.execute`, now its only home):

1. Build config; on `IllegalArgumentException` print `Invalid Citrus Test Distribution Worker options: …` followed by
   the usage text (as the coordinator does), exit 1.
2. Register `shutdownHook(stopLatch, closedLatch, config.drainTimeout().toMillis())`: it counts down `stopLatch` and
   holds JVM exit until `closedLatch` is released or the drain timeout elapses.
3. `try (client = new DistributionWorkerClient(config))`: `onRejection(stopLatch::countDown)`,
   `onDrainRequested(stopLatch::countDown)`, `start()`, print the connected line, await the latch (bounded by
   `--duration-seconds`).
4. If `client.rejectionReason()` is present → print the redacted rejection message, exit 1.
5. Otherwise `client.drain(config.effectiveDrainWait())` → exit 0.
6. `finally`: release `closedLatch` (the client and its cache lock are closed by now), remove the hook if the JVM is not
   already shutting down.

### Shared option parser

New class in `tools/citrus-test-distribution-protocol`, package `org.citrusframework.distribution.config`
(name left to the builder, e.g. `CommandLineOptions`). It is deliberately small:

- Declares options with a long name, an optional one-letter alias, whether it takes a value, and a help description.
- Accepts `--name=value`, `--name value`, `-x value`, `-x=value` and value-less flags (`--help`, `-h`).
- Fails with `IllegalArgumentException` naming the option on: unknown option, missing value (end of args, or the next
  token starts with `-`), a positional argument. Last occurrence of an option wins.
- Renders a usage text listing each option with its description (and default where there is one).
- No dependency outside the JDK.

The worker runs `WorkerCacheCliOptions.parse(args, valueOptions)` first (as `normalizeWorkerStartArgs` does today) and
feeds `Result.remainingArgs()` to the shared parser; cache values come directly from the `Result` instead of the
canonical re-emitted `--name=value` round-trip. The `dist worker start` command-word scanning
(`workerStartOptionsIndex`, `COMMAND_WORDS`) goes away — there are no command words any more.

### Packaging

In both module POMs:

- `maven-jar-plugin` manifest: `Main-Class`, `addClasspath=true`, `classpathPrefix=lib/`, and
  `useUniqueVersions=false` so `Class-Path` entries match the file names written by `copy-dependencies` for SNAPSHOT
  dependencies.
- `maven-dependency-plugin:copy-dependencies` bound to `package`, `includeScope=runtime`,
  `outputDirectory=${project.build.directory}/lib`.
- `<finalName>${project.artifactId}</finalName>` so the runnable jar is `target/<artifactId>.jar`.

Logging backend: the new mains need an SLF4J binding at runtime (jbang supplied log4j2 before). Add
`log4j-core` + `log4j-slf4j2-impl` as **runtime, optional** dependencies of both modules — `copy-dependencies` copies a
module's own optional dependencies, but they never reach consumers transitively. Ship the config as a non-default
resource name (e.g. `citrus-test-distribution-log4j2.properties`). `main` initializes only the entry point's own
LoggerContext with it (`Configurator.initialize(name, DistributionWorkerMain.class.getClassLoader(), configLocation)`
or equivalent), before any logger is created and only when the user has not set `log4j2.configurationFile` — *my call
after the builder check*: setting the global `log4j2.configurationFile` property would also override the logging
config of in-process partitions (`IsolatedPartitionRunner` gives each partition its own LoggerContext, which today
finds the partition's own `log4j2-test.*`), a behaviour change the non-goals rule out. A test pins that the property
stays unset. A file named `log4j2.properties` in these jars would override logging configuration for every consumer,
which the anti-goals forbid. Forked test JVMs are not
affected: `ForkedPartitionRunner` adds only selected worker-runtime classes' code sources to the child classpath.

### Docker

`tools/citrus-test-distribution/docker/Dockerfile`:

- Build stage: `./mvnw -B -ntp -pl tools/citrus-test-distribution-coordinator,tools/citrus-test-distribution-worker -am
  install -DskipTests -Dmaven.test.skip=true -Dmaven.source.skip=true -Dmaven.javadoc.skip=true` (no jbang, no
  separate `copy-dependencies` invocation — the modules do it in `package`). `install`, not `package`, *my call after
  the builder check*: the `playwright-cli` stage resolves `connectors/citrus-playwright` without `-am`, so the Citrus
  SNAPSHOTs must be in the `/root/.m2` cache mount; stage
  `/opt/citrus/coordinator/{citrus-test-distribution-coordinator.jar,lib/}` and
  `/opt/citrus/worker/{citrus-test-distribution-worker.jar,lib/}`.
- `coordinator` target copies only the coordinator directory; `ENTRYPOINT ["java", "-jar",
  "/opt/citrus/coordinator/citrus-test-distribution-coordinator.jar"]`. Compose `command:` args stay as they are.
- `worker` target copies only the worker directory. The Playwright browser install step today uses
  `/tmp/playwright-cli/*:/opt/citrus/lib/*`; the builder must make sure Playwright's own runtime dependencies (e.g.
  `gson`) are still on that classpath — simplest is to drop `-DincludeGroupIds` from the `playwright-cli` stage so it
  copies Playwright's full runtime closure, and stop relying on the Citrus `lib/`.
- `worker-entrypoint.sh`: `worker_command=(${CITRUS_DIST_WORKER_JAVA_OPTS:-} "-Dcitrus.test.distribution.worker.handshakeTimeoutMs=…" -jar
  /opt/citrus/worker/citrus-test-distribution-worker.jar)`; the two-slot logic, `-D…overflowSlot=true` and
  `--cache-dir` for the overflow slot are unchanged (JVM options stay before `-jar`).
  `CITRUS_DIST_WORKER_JAVA_OPTS` is split on whitespace (no quoting support, like Develocity's
  `TEST_DISTRIBUTION_AGENT_OPTS`) and applies to both slot JVMs. `compose.yaml` passes it through
  (`CITRUS_DIST_WORKER_JAVA_OPTS: ${CITRUS_DIST_WORKER_JAVA_OPTS:-}`). It is not copied into forked test JVMs' JVM
  arguments — those keep using `CITRUS_DIST_WORKER_FORK_JVM_ARGS`.

### jbang

- Delete `Dist.java`, `DistCoordinator.java`, `DistCoordinatorStart.java`, `DistWorker.java`, `DistWorkerStart.java`,
  `DistStatus.java`, `DistSessions.java`, and `DistCommandTest.java`.
- `CitrusJBangMain`: remove `Dist` from `groupCommands` and `getCommands()`, and remove the
  `normalizeWorkerStartArgs` call (pass `args` straight through).
- `tools/jbang/pom.xml`: remove the `citrus-test-distribution-coordinator` and `citrus-test-distribution-worker`
  dependencies, and keep `citrus-test-distribution-protocol` at `test` scope only; add an enforcer `bannedDependencies`
  rule for `org.citrusframework:citrus-test-distribution*` in the `compile`, `runtime` and `provided` scopes, like
  `tools/agent/pom.xml`. Keep `ascii-table` (used by `ListTests`) and the `citrus.test.distribution.fork` property (it
  is about running jbang's own tests on TD).
  *Changed during implementation (2026-11-30):* jbang's own tests (e.g. `RunTest`) need the placement annotations such
  as `@RemoteOnly` from the protocol module, as `connectors/citrus-jbang-connector` does; jbang still ships no TD
  dependency.

### Tests (port of `DistCommandTest`)

| Today | After |
|---|---|
| `shouldPrintDistHelpTree` | dropped (no `dist` tree); usage output covered by the mains' help tests |
| `shouldQueryLiveCoordinatorSessionsAndStatus` | dropped with the commands |
| `shouldStartCoordinatorAndWorkerWithBoundedDuration` | coordinator main test (bounded run, listening line) + worker main test against it |
| `shouldUseConfiguredJdbcCredentialsAndAllowAuthTokenOverride` | coordinator main config test |
| `shouldListWorkerCacheOptionsInHelp` | worker main `--help` lists cache options |
| `shouldNormalizeValidWorkerCacheArgs`, `shouldRejectInvalidWorkerCacheArgs`, `shouldFailWorkerStartOnInvalidCacheArgs` | worker main binds valid cache args / exits 1 with the same messages on invalid ones (parser rules themselves stay in `WorkerCacheCliOptionsTest`) |
| `shouldLeaveOtherCommandsUntouched`, `shouldNormalizeWorkerStartArgsAfterLeadingOptions` | dropped (no command words to locate) |
| `shouldResolveWorkerCoordinatorUrlFromPropertyWhenCliUrlAbsent`, `shouldInheritWorkerSettingsWhenPoolOptionsAreAbsent`, `shouldBindPoolCredentialsAndPreserveCacheFlags`, `shouldBuildWorkerConfigFromCacheOptions`, `shouldBindNormalizedCacheOptionsThroughTheCommandParser`, `shouldPreserveWhitespaceInBoundCacheDirectory`, `shouldInheritSystemPropertyForUnsetCacheOptions` | worker main config tests |
| `shouldExitIndefiniteWorkerCommandOnRegistrationRejection`, `shouldExitIndefiniteWorkerCommandOnRenewalRejection` | worker main returns 1, output redacts the key |
| `shouldStartWorkerWithCacheOptionsAndBoundedDuration`, `shouldReleaseWorkerCacheLockBeforeWorkerStartReturns`, `shouldHoldShutdownHookUntilWorkerClientIsClosed` | worker main tests |

Plus new unit tests for the shared parser, and a test that the worker main returns 0 on a coordinator drain request
(today covered only indirectly). The worker module already has the coordinator as a test dependency, so live
coordinator tests can stay in the worker module.

### Docs

**New "Installation" section for the worker and the coordinator** in `src/manual/tools-test-distribution.adoc`,
modelled on the structure of Develocity's Test Distribution agent page
(https://docs.develocity.ai/test-distribution/3.8/test-distribution-agent/#jar), requested by the user on 2026-11-30.
Develocity's page is structured as: Installation → JAR / Docker / Kubernetes; Configuration → option groups where
each entry gives the short and long flag, the environment variable and the default, and says that CLI options take
precedence over environment variables; graceful stop (TERM, grace period, then KILL). The Citrus version, for each of
the worker and the coordinator:

- **JAR**: requirements (Java 21+, Linux/macOS; the worker also needs whatever the tests need, e.g. Docker); how to
  get the jar and its `lib/` (build command from Decision 4 — TD is not published yet, so no download link); the run
  command with the registration options (`--coordinator-url`, `--pool`, `--registration-key`; the key comes from the
  pool page in the UI); sample console output (the connected/listening line); exit codes (`0` stopped or drained,
  `1` rejected or failed) and the advice to run it under a service manager (systemd, launchd) so a nonzero exit
  restarts it.
- **Docker**: `docker run` of the `worker` / `coordinator` image targets with CLI flags, and the alternative with
  environment variables (`CITRUS_DIST_COORDINATOR_URL`, `CITRUS_DIST_WORKER_POOL`,
  `CITRUS_DIST_WORKER_REGISTRATION_KEY`, …; `CITRUS_DIST_JDBC_*`, `CITRUS_DIST_AUTH_TOKEN` for the coordinator); JVM
  options: `CITRUS_DIST_WORKER_JAVA_OPTS` for the worker (see Docker below), the standard `JAVA_TOOL_OPTIONS`
  for the coordinator, and a warning that `JAVA_TOOL_OPTIONS` on a worker also reaches every forked test JVM; pointer to the Compose stack and its README.
- **Configuration**: one entry per option — flag(s), environment variable / system property, default, description —
  grouped as Registration (coordinator URL, worker ID, pool, registration key, auth token), Capabilities, Local file
  cache, Lifecycle (drain timeout, duration). States that CLI options win over environment variables and system
  properties. This replaces today's option tables for `citrus dist worker start` / `citrus dist coordinator start`.
- **Stopping gracefully**: SIGTERM → the worker finishes its running batch within `CITRUS_DIST_WORKER_DRAIN_TIMEOUT`
  (default `10m`) and exits 0; set the service manager's / orchestrator's stop timeout (Compose
  `stop_grace_period`, systemd `TimeoutStopSec`) to at least that value; the UI Drain button /
  `POST /api/v1/workers/{id}/drain` does the same from the coordinator side.

The section only documents behaviour that exists after this change. The one new variable is
`CITRUS_DIST_WORKER_JAVA_OPTS` (Decision 5).

Other doc changes:

- `src/manual/tools-test-distribution.adoc`: replace every `citrus dist coordinator start` / `citrus dist worker start`
  with the `java -jar …` commands (local build command once, near the first example); rename the option tables'
  titles; replace the `dist status` / `dist sessions` examples with UI links and `curl` calls; module list line for
  `citrus-test-distribution-worker` mentions the runnable jar.
- `tools/citrus-test-distribution/docker/README.md`: what each image target runs.
- `tools/agent/README.adoc` and the enforcer message in `tools/agent/pom.xml`: point to the worker jar instead of
  `citrus dist worker start`.
- Javadoc of `WorkerCacheCliOptions` (it names `citrus dist worker start` as its host).

## Constraints

- Build with `./mvnw`. Verify every touched module with `./mvnw verify -pl …` (unit + integration tests): protocol,
  coordinator, worker, jbang, agent (enforcer message only), and the Docker images.
- `~/.m2` is shared with other worktrees: install with
  `-Dmaven.repo.local=<scratchpad>/m2 -Dmaven.repo.local.tail=$HOME/.m2/repository`.
- Live check with Compose under an isolated project name
  (`COMPOSE_PROJECT_NAME=citrus-dist-no-jbang CITRUS_DIST_HOST_PORT=8767`): coordinator and workers start without
  jbang, a distributed run passes, `docker compose stop worker` drains and exits 0; tear down afterwards. The user's
  `citrus-test-distribution` volumes must never be touched.
- Commit only own files with explicit paths.

## Left to the builder

- Exact parser class name and API shape, usage text layout.
- Whether `run` is static or on an instance, and how tests inject the printer/output.
- Exact log4j2 config content (console appender, `INFO` root, quiet Vert.x/Netty/HikariCP-style noise like jbang's
  `log4j2.properties`).
- How the worker test for drain-request exit is driven (fake WebSocket server as in the renewal-rejection test, or a
  real coordinator's `POST /api/v1/workers/{id}/drain`).
