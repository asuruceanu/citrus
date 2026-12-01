# Test Distribution without jbang Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The TD coordinator and worker start with `java -jar` from their own modules; jbang no longer contains or depends on Test Distribution.

**Architecture:** A small JDK-only option parser and a logging initializer go into the protocol module. Each of the coordinator and worker modules gets a `main` class (the worker's carries the one and only stop/drain lifecycle, moved from jbang's `DistWorkerStart`) and builds a runnable jar with `target/lib/`. Docker, Compose and docs switch to those jars; jbang's `dist` commands are deleted.

**Tech Stack:** Java 21, Maven (`./mvnw`), JUnit Jupiter + AssertJ, Vert.x (tests), log4j2 via SLF4J, Docker/Compose, AsciiDoc.

**Spec:** `docs/superpowers/specs/2026-11-30-test-distribution-without-jbang-design.md` — read it before any task.

## Global Constraints

- Build only with `./mvnw`. Every Maven command in this plan adds
  `-Dmaven.repo.local=$SCRATCH/m2 -Dmaven.repo.local.tail=$HOME/.m2/repository`, where `$SCRATCH` is the session
  scratchpad (`/private/tmp/claude-501/-Users-asuruceanu-development-projects-test-distribution-citrus--claude-worktrees-worker-cache-telemetry-eb76f5/863fcd88-6bf5-404a-bc28-4b6bafd2ac46/scratchpad`). Never install into `~/.m2` directly.
- Option names, short aliases, defaults, environment variables and exit codes stay exactly as in
  `DistCoordinatorStart` / `DistWorkerStart` (tables in the spec). Exit `0` = success/stopped/drained/`--help`, `1` = any failure.
- Console messages keep today's wording (spec, "Entry points").
- No file named `log4j2.properties`/`log4j2.xml` in any TD main jar; never set the global `log4j2.configurationFile` property.
- Logging backend dependencies in TD modules are `<optional>true</optional>`.
- Apache 2.0 license header on every new Java, shell and properties file (copy from a neighbouring file).
- Commit only files you touched, with explicit paths (never `git add -A` / `git add .`). Every commit message ends with
  `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- Do not touch older `docs/superpowers/specs|plans` files, the JBang tool install in the worker image (`/opt/jbang`), or
  the `citrus.test.distribution.fork` property in `tools/jbang/pom.xml`.

## Review Focus

1. A value that starts with `-` given with `=` (e.g. `--auth-token=-abc`) must bind as the value; only the space-separated form rejects a `-` token as missing value. → Task 1 test `shouldAcceptDashValueWithEquals`.
2. `--help` together with an invalid cache option must still fail with the cache error (today's rule), not print help. → Task 3 test `shouldValidateCacheOptionsEvenWithHelp`.
3. SIGTERM / coordinator drain while the worker is idle must exit 0 promptly, and the cache lock must be released before `run` returns so a second worker on the same cache dir starts. → Task 3 tests `shouldExitZeroOnCoordinatorDrainRequest`, `shouldReleaseWorkerCacheLockBeforeRunReturns`.
4. The runnable jar must start from a directory other than `target/` (manifest `Class-Path` relative to the jar, SNAPSHOT file names matching). → Task 2/3 step "run the jar from another cwd".
5. `CITRUS_DIST_WORKER_JAVA_OPTS` unset or empty must not add an empty argument to `java` (it would be read as the main class). → Task 5 live check with the variable unset and set.

---

### Task 1: Shared option parser and logging initializer (protocol module)

**Files:**
- Create: `tools/citrus-test-distribution-protocol/src/main/java/org/citrusframework/distribution/config/CommandLineOptions.java`
- Create: `tools/citrus-test-distribution-protocol/src/main/java/org/citrusframework/distribution/config/LauncherLogging.java`
- Create: `tools/citrus-test-distribution-protocol/src/main/resources/citrus-test-distribution-log4j2.properties`
- Modify: `tools/citrus-test-distribution-protocol/pom.xml` (add `log4j-core`, compile scope, `<optional>true</optional>`; version is managed by the root POM)
- Modify: `tools/citrus-test-distribution-protocol/src/main/java/org/citrusframework/distribution/config/WorkerCacheCliOptions.java` (class Javadoc: host is now `java -jar citrus-test-distribution-worker.jar`; "Both hosts" wording → the worker entry point)
- Test: `tools/citrus-test-distribution-protocol/src/test/java/org/citrusframework/distribution/config/CommandLineOptionsTest.java`
- Test: `tools/citrus-test-distribution-protocol/src/test/java/org/citrusframework/distribution/config/LauncherLoggingTest.java`

**Interfaces:**
- Produces:
  - `CommandLineOptions.builder(String usageLine) -> CommandLineOptions.Builder`
  - `Builder.value(String longName, Character shortName /*nullable*/, String description) -> Builder` (option taking a value)
  - `Builder.flag(String longName, Character shortName /*nullable*/, String description) -> Builder` (no value)
  - `Builder.build() -> CommandLineOptions`
  - `CommandLineOptions.parse(List<String> args) -> CommandLineOptions.Parsed` — throws `IllegalArgumentException`
  - `CommandLineOptions.valueOptionTokens() -> Set<String>` — `--name` and `-x` of every value option (passed to `WorkerCacheCliOptions.parse` as `hostValueOptions`)
  - `CommandLineOptions.usage() -> String` — usage line, then one line per option: `  -x, --name <value>  description` (`    --name` when no short name; no `<value>` for flags)
  - `Parsed.value(String longName) -> String` (null when absent; last occurrence wins), `Parsed.flag(String longName) -> boolean`, `Parsed.intValue(String longName, int defaultValue) -> int` (throws `IllegalArgumentException("Invalid value for --<name> option: <raw>")`)
  - `LauncherLogging.initialize(ClassLoader loader)` — if `log4j2.configurationFile` system property is unset and `org.apache.logging.log4j.core.config.Configurator` is loadable, calls `Configurator.initialize("citrus-test-distribution", loader, "classpath:citrus-test-distribution-log4j2.properties")`; otherwise does nothing. Never sets a system property. Keep the `Configurator` call in a private nested holder class so `LauncherLogging` itself loads without log4j-core (check with `Class.forName(..., false, loader)` first).
  - `LauncherLogging.CONFIG_RESOURCE = "citrus-test-distribution-log4j2.properties"`

- [ ] **Step 1: Write the failing parser tests** in `CommandLineOptionsTest` against an instance built with `value("port", 'p', …)`, `value("auth-token", null, …)`, `flag("help", 'h', …)`:
  - `shouldParseLongAndShortForms`: `--port=1`, `--port 1`, `-p 1`, `-p=1` each → `intValue("port", 0) == 1`.
  - `shouldLetLastOccurrenceWin`: `--port 1 --port 2` → `2`.
  - `shouldAcceptDashValueWithEquals`: `--auth-token=-abc` → `value("auth-token")` is `"-abc"`.
  - `shouldRejectMissingValue`: `--port` (end) and `--port --help` → message `Missing parameter value for --port option`.
  - `shouldRejectUnknownOption`: `--nope` → `Unknown option: --nope`; `-x` → `Unknown option: -x`.
  - `shouldRejectPositionalArgument`: `foo` → `Unexpected argument: foo`.
  - `shouldRejectValueOnFlag`: `--help=true` → `Option --help does not take a value`.
  - `shouldRejectNonNumericInt`: `--port abc` then `intValue` → `Invalid value for --port option: abc`.
  - `shouldReturnDefaultsWhenAbsent`: empty args → `value` null, `flag` false, `intValue("port", 8765) == 8765`.
  - `shouldExposeValueOptionTokens`: `valueOptionTokens()` equals `Set.of("--port", "-p", "--auth-token")`.
  - `shouldRenderUsage`: `usage()` starts with the usage line and contains `-p, --port <value>` and `    --auth-token <value>` and `-h, --help`.
- [ ] **Step 2: Write the failing logging test** `LauncherLoggingTest.shouldConfigureOnlyTheGivenLoaderContext`: with the property unset, `initialize(getClass().getClassLoader())`, then `LoggerContext.getContext(loader, false, null).getConfiguration().getAppender("STDOUT")` is not null and `System.getProperty("log4j2.configurationFile")` is still null. Second test `shouldRespectUserConfigurationFile`: with the property set to some value (restore afterwards; `@ResourceLock(Resources.SYSTEM_PROPERTIES)`), `initialize` leaves the configuration's name ≠ `"citrus-test-distribution"`.
- [ ] **Step 3: Run and confirm failure**
  Run: `./mvnw test -pl tools/citrus-test-distribution-protocol -Dtest='CommandLineOptionsTest,LauncherLoggingTest' <repo flags>`
  Expected: compilation failure (classes missing).
- [ ] **Step 4: Implement** `CommandLineOptions` (JDK only; options kept in insertion order for usage), `LauncherLogging`, the pom dependency, and the properties file: copy `tools/jbang/src/main/resources/log4j2.properties`, set the configuration `name = citrus-test-distribution`, keep the `STDOUT` console appender and `rootLogger = INFO, STDOUT`, drop any jbang/Camel-specific logger lines. Update the `WorkerCacheCliOptions` Javadoc.
- [ ] **Step 5: Run and confirm pass**
  Run: `./mvnw verify -pl tools/citrus-test-distribution-protocol <repo flags>`
  Expected: `BUILD SUCCESS`, including the existing `WorkerCacheCliOptionsTest`.
- [ ] **Step 6: Install for downstream tasks and commit**
  Run: `./mvnw install -pl tools/citrus-test-distribution-protocol -DskipTests <repo flags>`
  Commit the files above: `feat(dist): add launcher option parser and logging initializer`.

### Task 2: Coordinator entry point and runnable jar

**Files:**
- Create: `tools/citrus-test-distribution-coordinator/src/main/java/org/citrusframework/distribution/coordinator/DistributionCoordinatorMain.java`
- Modify: `tools/citrus-test-distribution-coordinator/pom.xml`
- Test: `tools/citrus-test-distribution-coordinator/src/test/java/org/citrusframework/distribution/coordinator/DistributionCoordinatorMainTest.java`

**Interfaces:**
- Consumes: Task 1 `CommandLineOptions`, `LauncherLogging`.
- Produces:
  - `public static void main(String[] args)` → `LauncherLogging.initialize(DistributionCoordinatorMain.class.getClassLoader())`, then `System.exit(run(args, System.out))`. No static logger fields in this class.
  - `static int run(String[] args, PrintStream out)`
  - `record CommandLine(boolean help, int durationSeconds, DistributionCoordinatorConfig config)` (nested, package-private); `static CommandLine parse(String[] args)` throws `IllegalArgumentException`; `config` is null when `help`.
  - `static int runCoordinator(DistributionCoordinatorConfig config, int durationSeconds, PrintStream out)` — the lifecycle copied from `DistCoordinatorStart.execute` (shutdown hook thread name `citrus-dist-coordinator-shutdown`).
  - Usage line: `Usage: java -jar citrus-test-distribution-coordinator.jar [options]`.
  - Invalid options: print `Invalid Citrus Test Distribution Coordinator options: <message>` and the usage, return `1`.

- [ ] **Step 1: Write failing tests** (port from `tools/jbang/src/test/java/org/citrusframework/jbang/cli/commands/DistCommandTest.java`):
  - `shouldUseConfiguredJdbcCredentialsAndAllowAuthTokenOverride` — same assertions as the jbang test, driven by `parse(new String[]{"--jdbc-url", "jdbc:postgresql://postgres:5432/citrus"})` and then with `"--auth-token", "cli-token"` added.
  - `shouldApplyDefaults` — `parse(new String[0]).config()`: host `0.0.0.0`, port `8765`, max partition size `10`, max retries `1`; `durationSeconds()` `0`.
  - `shouldStartWithBoundedDuration` — `run(["--port","0","--jdbc-url","jdbc:hsqldb:file:<tmp>;shutdown=true","--cache-dir",<tmp>,"--duration-seconds","1"], out)` returns `0` and output contains `Citrus Test Distribution Coordinator listening on`.
  - `shouldPrintHelp` — `run(["--help"])` returns `0`; output contains `--jdbc-url` and `--max-partition-size`.
  - `shouldRejectUnknownOption` — `run(["--nope"])` returns `1`; output contains `Invalid Citrus Test Distribution Coordinator options: Unknown option: --nope`.
- [ ] **Step 2: Run and confirm failure**
  Run: `./mvnw test -pl tools/citrus-test-distribution-coordinator -Dtest=DistributionCoordinatorMainTest <repo flags>` → compilation failure.
- [ ] **Step 3: Implement `DistributionCoordinatorMain`** with the options table from the spec; JDBC user/password from `DistributionSettings.getJdbcUser()/getJdbcPassword()`, auth token CLI-else-`DistributionSettings.getAuthToken()`, exactly as `DistCoordinatorStart.buildCoordinatorConfig`.
- [ ] **Step 4: Packaging in `pom.xml`**
  - `log4j-slf4j2-impl` scope `test` → `runtime` + `<optional>true</optional>`; add `log4j-core` `runtime` + optional.
  - `<build><finalName>${project.artifactId}</finalName>`; `maven-jar-plugin` `<archive><manifest>` with `mainClass` `org.citrusframework.distribution.coordinator.DistributionCoordinatorMain`, `addClasspath` true, `classpathPrefix` `lib/`, `useUniqueVersions` false (keep `addMavenDescriptor` from the parent).
  - `maven-dependency-plugin` execution `copy-runtime-dependencies`, phase `package`, goal `copy-dependencies`, `includeScope` runtime, `outputDirectory` `${project.build.directory}/lib`.
- [ ] **Step 5: Run module verify**
  Run: `./mvnw verify -pl tools/citrus-test-distribution-coordinator <repo flags>` → `BUILD SUCCESS`.
- [ ] **Step 6: Run the jar from another cwd**
  Run: `cd $SCRATCH && java -jar <worktree>/tools/citrus-test-distribution-coordinator/target/citrus-test-distribution-coordinator.jar --port=0 --cache-dir=$SCRATCH/c --duration-seconds=2; echo exit=$?`
  Expected: log lines in the console pattern, `Citrus Test Distribution Coordinator listening on http://…`, `exit=0`. Also `unzip -p …coordinator.jar META-INF/MANIFEST.MF` shows `Class-Path: lib/…` entries all present in `target/lib/`.
- [ ] **Step 7: Install and commit**
  Run: `./mvnw install -pl tools/citrus-test-distribution-coordinator -DskipTests <repo flags>`
  Commit: `feat(dist): runnable coordinator jar with its own entry point`.

### Task 3: Worker entry point, lifecycle and runnable jar

**Files:**
- Create: `tools/citrus-test-distribution-worker/src/main/java/org/citrusframework/distribution/worker/DistributionWorkerMain.java`
- Modify: `tools/citrus-test-distribution-worker/pom.xml`
- Test: `tools/citrus-test-distribution-worker/src/test/java/org/citrusframework/distribution/worker/DistributionWorkerMainTest.java`

**Interfaces:**
- Consumes: Task 1 `CommandLineOptions`, `LauncherLogging`; existing `WorkerCacheCliOptions.parse(List<String>, Set<String>)`; Task 2 coordinator (test scope only, already a test dependency).
- Produces:
  - `public static void main(String[] args)` → `LauncherLogging.initialize(DistributionWorkerMain.class.getClassLoader())`, then `System.exit(run(args, System.out))`. No static logger fields.
  - `static final String DEFAULT_COORDINATOR_URL = "http://localhost:8765"`
  - `static int run(String[] args, PrintStream out)`
  - `record CommandLine(boolean help, int durationSeconds, DistributionWorkerConfig config)` (nested); `static CommandLine parse(String[] args)` throws `IllegalArgumentException`: first `WorkerCacheCliOptions.parse(args, options.valueOptionTokens())`, then `options.parse(result.remainingArgs())`; cache values from the `Result`; `config` null when `help`. Usage text also lists `--cache-dir`, `--[no-]cache-cleanup[=true|false]`, `--cache-free-space-buffer-size` (rendered from extra lines, they are not declared in `CommandLineOptions`).
  - `static int runWorker(DistributionWorkerConfig config, int durationSeconds, PrintStream out)` — the lifecycle moved from `DistWorkerStart.execute` (spec, "Worker lifecycle", steps 2–6).
  - `static Thread shutdownHook(CountDownLatch stopLatch, CountDownLatch closedLatch, long timeoutMillis)` — thread name `citrus-dist-worker-shutdown`.
  - Usage line: `Usage: java -jar citrus-test-distribution-worker.jar [options]`. Invalid options: `Invalid Citrus Test Distribution Worker options: <message>`, return `1`.

- [ ] **Step 1: Write failing tests** — port every worker case listed in the spec's test table from `DistCommandTest`, replacing `main.execute("dist","worker","start", …)` with `run(new String[]{…}, out)` (capture `out` with a `ByteArrayOutputStream`), `DistWorkerStart` field assignments with `parse(...)`, and `bindWorkerStart(...)` with `parse(...).config()`. Keep each test's assertions and values (e.g. `67_108_864L`, `"POOL_NOT_FOUND"`, `doesNotContain("test-key")`, `"INVALID_REGISTRATION_KEY"`, `"Key revoked"`, `doesNotContain("test-secret")`, the `@ResourceLock(Resources.SYSTEM_PROPERTIES)`/`@DisabledOnOs(OS.WINDOWS)` annotations). The renewal-rejection test calls `runWorker(config, 0, out)` with its hand-built config and expects `1`. Leading-option cases (`-V`) are dropped. Add:
  - `shouldValidateCacheOptionsEvenWithHelp`: `run(["--help","--cache-cleanup=maybe"])` returns `1` with the `WorkerCacheCliOptions` error; `run(["--help"])` returns `0` and output contains `--cache-free-space-buffer-size` and `--registration-key`.
  - `shouldExitZeroOnCoordinatorDrainRequest`: Vert.x fake server (as in the renewal test) replies `worker.registered` to `worker.register`, then sends a `WorkerWsMessage(WorkerWsMessage.WORKER_DRAIN, Map.of())`; `runWorker(config(drainTimeout 2s), 0, out)` returns `0` within `assertTimeoutPreemptively(Duration.ofSeconds(10))`.
  - `shouldReleaseWorkerCacheLockBeforeRunReturns`: ported from `shouldReleaseWorkerCacheLockBeforeWorkerStartReturns`.
- [ ] **Step 2: Run and confirm failure**
  Run: `./mvnw test -pl tools/citrus-test-distribution-worker -Dtest=DistributionWorkerMainTest <repo flags>` → compilation failure.
- [ ] **Step 3: Implement `DistributionWorkerMain`.** Config precedence exactly as `DistWorkerStart.buildWorkerConfig` (coordinator URL CLI-else-`DistributionSettings.resolveCoordinatorUrl(DEFAULT_COORDINATOR_URL)`; worker ID/auth token/cache dir only when non-blank; cache cleanup and buffer size from the `Result`'s parsed values).
- [ ] **Step 4: Packaging in `pom.xml`** — same changes as Task 2 Step 4 with `mainClass` `org.citrusframework.distribution.worker.DistributionWorkerMain`.
- [ ] **Step 5: Run module verify**
  Run: `./mvnw verify -pl tools/citrus-test-distribution-worker <repo flags>` → `BUILD SUCCESS` (all existing worker tests too).
- [ ] **Step 6: Run both jars from another cwd**
  Start the Task 2 coordinator jar on a free port with `--duration-seconds=20` in the background; then
  `cd $SCRATCH && java -jar <worktree>/tools/citrus-test-distribution-worker/target/citrus-test-distribution-worker.jar -u http://127.0.0.1:<port> -w jar-check --cache-dir=$SCRATCH/w --duration-seconds=3; echo exit=$?`
  Expected: `Citrus Test Distribution Worker jar-check connected to http://127.0.0.1:<port>`, `exit=0`.
- [ ] **Step 7: Install and commit**
  Run: `./mvnw install -pl tools/citrus-test-distribution-worker -DskipTests <repo flags>`
  Commit: `feat(dist): runnable worker jar owning the stop/drain lifecycle`.

### Task 4: Remove Test Distribution from jbang

**Files:**
- Delete: `tools/jbang/src/main/java/org/citrusframework/jbang/cli/commands/{Dist,DistCoordinator,DistCoordinatorStart,DistWorker,DistWorkerStart,DistStatus,DistSessions}.java`
- Delete: `tools/jbang/src/test/java/org/citrusframework/jbang/cli/commands/DistCommandTest.java`
- Modify: `tools/jbang/src/main/java/org/citrusframework/jbang/cli/CitrusJBangMain.java` (imports lines 34–35, `groupCommands` line 42, the `normalizeWorkerStartArgs` block near line 64 → pass `args`, `new Dist(this)` near line 101)
- Modify: `tools/jbang/pom.xml` (remove the three `citrus-test-distribution-*` dependencies; add an enforcer execution `no-test-distribution-jars` copied from `tools/agent/pom.xml` with message `Citrus JBang must not depend on Test Distribution modules. Start the coordinator and workers with their runnable jars.`)
- Modify: `tools/agent/pom.xml` (enforcer message → `… Workers are started with 'java -jar citrus-test-distribution-worker.jar'.`), `tools/agent/README.adoc` line 14 (same pointer, link to the manual's worker installation section)

- [ ] **Step 1: Make the changes above.** Check nothing else in `tools/jbang/src` references the deleted classes or `org.citrusframework.distribution` (`git grep -n "distribution" tools/jbang/src` → only unrelated hits, if any).
- [ ] **Step 2: Verify**
  Run: `./mvnw verify -pl tools/jbang,tools/agent <repo flags>`
  Expected: `BUILD SUCCESS`; enforcer passes. Then `./mvnw -q dependency:tree -pl tools/jbang <repo flags> | grep citrus-test-distribution` prints nothing.
- [ ] **Step 3: Commit** the deleted and modified files: `refactor(jbang): remove Test Distribution dist commands`.

### Task 5: Docker images, entrypoint and Compose

**Files:**
- Modify: `tools/citrus-test-distribution/docker/Dockerfile`
- Modify: `tools/citrus-test-distribution/docker/worker-entrypoint.sh`
- Modify: `tools/citrus-test-distribution/docker/compose.yaml`
- Modify: `tools/citrus-test-distribution/docker/README.md` (line ~231: what each target runs; document `CITRUS_DIST_WORKER_JAVA_OPTS` next to the other worker variables)

**Interfaces:**
- Consumes: Task 2/3 jars at `target/<artifactId>.jar` + `target/lib/`.
- Produces: image layout `/opt/citrus/coordinator/citrus-test-distribution-coordinator.jar` + `lib/`, `/opt/citrus/worker/citrus-test-distribution-worker.jar` + `lib/`.

- [ ] **Step 1: Dockerfile** per spec "Docker": build stage `-pl tools/citrus-test-distribution-coordinator,tools/citrus-test-distribution-worker -am install` with the skip flags, then copy each module's jar + `lib/` to the layout above; `playwright-cli` stage: drop `-DincludeGroupIds=com.microsoft.playwright`; Playwright install classpath becomes `'/tmp/playwright-cli/*'` only; `coordinator` target copies only `/opt/citrus/coordinator/` and its `ENTRYPOINT ["java", "-jar", "/opt/citrus/coordinator/citrus-test-distribution-coordinator.jar"]`; `worker` copies only `/opt/citrus/worker/`. Replace the shared `runtime` stage's single `COPY --from=build /opt/citrus/ /opt/citrus/` accordingly.
- [ ] **Step 2: `worker-entrypoint.sh`**: build `worker_command` as an array: the words of `CITRUS_DIST_WORKER_JAVA_OPTS` (`read -r -a java_opts <<< "${CITRUS_DIST_WORKER_JAVA_OPTS:-}"`, so empty adds nothing), the handshake `-D…`, `-jar /opt/citrus/worker/citrus-test-distribution-worker.jar`. Everything else unchanged.
- [ ] **Step 3: `compose.yaml`**: worker `environment` gains `CITRUS_DIST_WORKER_JAVA_OPTS: ${CITRUS_DIST_WORKER_JAVA_OPTS:-}`.
- [ ] **Step 4: Build images**
  Run: `docker build -f tools/citrus-test-distribution/docker/Dockerfile --target coordinator -t citrus-dist-no-jbang-coordinator .` and the same for `--target worker`.
  Expected: both succeed; `docker run --rm --entrypoint ls citrus-dist-no-jbang-worker /opt/citrus` shows only `worker`; the build log contains no `tools/jbang` module.
- [ ] **Step 5: Live check under an isolated project** (never the default `citrus-test-distribution` project):
  `cd tools/citrus-test-distribution/docker && COMPOSE_PROJECT_NAME=citrus-dist-no-jbang CITRUS_DIST_HOST_PORT=8767 CITRUS_DIST_WORKERS=2 docker compose up -d --build`; wait for `docker compose ps` healthy coordinator and two running workers; `curl -s http://127.0.0.1:8767/api/v1/workers` lists `worker-1`, `worker-2`. Run a distributed build with `COMPOSE_PROJECT_NAME=citrus-dist-no-jbang ./run-tests.sh -module citrus-test-distribution -name no-jbang-check` (it finds the coordinator through `docker compose port coordinator 8765` for the current project; override with `CITRUS_DIST_COORDINATOR_URL=http://127.0.0.1:8767` if needed) and expect a passing session in `/api/v1/sessions`. Then `docker compose stop worker` → `docker compose ps -a` shows both workers `Exited (0)`. Repeat `up -d` with `CITRUS_DIST_WORKER_JAVA_OPTS="-Xmx512m"` and confirm via `docker compose exec worker ps -o args= -C java` that `-Xmx512m` precedes `-jar` and is absent from forked test JVM command lines during a run.
- [ ] **Step 6: Tear down**: `COMPOSE_PROJECT_NAME=citrus-dist-no-jbang docker compose down -v` (only this project's volumes).
- [ ] **Step 7: Commit** the four files: `build(dist): run Test Distribution images from the module jars`.

### Task 6: Manual

**Files:**
- Modify: `src/manual/tools-test-distribution.adoc`

- [ ] **Step 1: Rewrite the launch docs** per spec "Docs":
  - Line 12 module list: worker is a runnable jar (`java -jar citrus-test-distribution-worker.jar`); add the same note for the coordinator line.
  - Quickstart lines ~45–46: the build command from spec Decision 4 once, then the two `java -jar` commands.
  - `=== JBang CLI Commands` (line ~297) → `=== Running the coordinator` with subsections `==== JAR`, `==== Docker`, `==== Configuration` (coordinator options as entries: flag(s), environment variable / system property, default, description; CLI wins), keeping the `[[test-distribution-coordinator-connection-pool]]` subsection after it. Replace `dist status`/`dist sessions` with UI links and `curl -H "Authorization: Bearer $CITRUS_DIST_AUTH_TOKEN" http://localhost:8765/api/v1/workers` and `…/api/v1/sessions?limit=20` plus `curl http://localhost:8765/health`.
  - `== Test Distribution Workers` (line ~664): `=== Installation` with `==== JAR` (requirements, build, run command with `--coordinator-url`/`--pool`/`--registration-key`, sample output line, exit codes `0`/`1`, run under systemd/launchd) and `==== Docker` (`docker run` with flags, or the `CITRUS_DIST_…` variables; `CITRUS_DIST_WORKER_JAVA_OPTS` for worker JVM options with the warning that `JAVA_TOOL_OPTIONS` also reaches forked test JVMs; pointer to the Compose README). Merge `=== Command-line options` and `=== Environment variables and JVM system properties` into `=== Configuration` grouped Registration / Capabilities / Local file cache / Lifecycle, stating CLI options win. `=== Registration and shutdown` gains a "Stopping gracefully" part: SIGTERM, `CITRUS_DIST_WORKER_DRAIN_TIMEOUT` (default `10m`), set Compose `stop_grace_period` / systemd `TimeoutStopSec` ≥ that value, UI Drain button / `POST /api/v1/workers/{id}/drain`.
  - Keep existing anchors (`[[tools-test-distribution-workers]]`, `[[tools-test-distribution-docker-production]]`, …) so links from other pages keep working.
- [ ] **Step 2: Check**: `git grep -n "citrus dist \|CitrusJBangMain\|dist worker start\|dist coordinator start" -- src/manual tools/citrus-test-distribution tools/agent tools/citrus-test-distribution-*/src` prints nothing. If an AsciiDoc build exists for the manual (`./mvnw -pl src/manual …` — check the root POM for the module/profile), run it and expect no warnings for this file; otherwise skip.
- [ ] **Step 3: Commit**: `docs(dist): document jar and Docker launch without jbang`.

### Task 7: Whole-branch verification

- [ ] **Step 1:** `./mvnw verify -pl tools/citrus-test-distribution-protocol,tools/citrus-test-distribution-ui,tools/citrus-test-distribution-coordinator,tools/citrus-test-distribution-worker,tools/citrus-test-distribution,tools/maven/citrus-test-distribution-maven-extension,tools/jbang,tools/agent <repo flags>` → `BUILD SUCCESS`; record the reactor summary.
- [ ] **Step 2:** Confirm the Task 5 live check result is recorded (session passed, workers exited 0) and the `citrus-dist-no-jbang` project is torn down (`docker compose ls -a | grep citrus-dist-no-jbang` prints nothing).
