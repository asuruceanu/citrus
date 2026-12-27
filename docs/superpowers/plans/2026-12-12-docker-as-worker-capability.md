# Docker as an Operator-Provided Worker Capability Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Take Docker out of the CTD product: hosted workers declare capabilities like every other worker, the locked executor can be attached to whatever the launcher provides, and this repository's GitHub workflow provides the rootless Docker.

**Architecture:** Forward commits on `claude/testcontainer-gha-worker-bfdac4`; no history rewrite. The coordinator, dashboard and protocol lose the test sandbox. The worker gains a generic `ExecutorOptions` (network, environment, shared work folder, limits) read by the supervisor, and hosted capabilities come from detection plus `CITRUS_DIST_WORKER_CAPABILITIES`. A composite action starts the rootless Docker for the worker workflow and for a verification workflow.

**Tech Stack:** Java 21, Vert.x, Flyway (HSQLDB, PostgreSQL), JUnit Jupiter + AssertJ, Jest (dashboard), Bash, GitHub Actions.

**Spec:** `docs/superpowers/specs/2026-12-12-docker-as-worker-capability-design.md`

## Global Constraints

- Every new Java, shell and YAML file carries the Apache 2.0 header used by its neighbours. Unit tests end in `Test.java`, integration tests in `IT.java`.
- Executor safety floor, always present and in this order before any option flag: `--rm --pull=never --name <n> --network=<…> --user=10002:10002 --cap-drop=ALL --security-opt=no-new-privileges --read-only --pids-limit=<…> --memory=<…> --log-driver=none --tmpfs /tmp:rw,exec,nosuid,nodev,size=<…>,mode=1777`, the read-only `/inputs` mount and the `/outputs` mount. No option may add `--privileged`, `--cap-add`, `-p`/`--publish`, a mount of `/var/run/docker.sock` or of any supervisor file.
- With default options the executor command equals the base command of `97cbbb17e8` exactly (`--memory=4g`, `--pids-limit=512`, `size=3g`, `--network=none`, `--workdir=/tmp`).
- Setting names (environment / system property): `CITRUS_DIST_EXECUTOR_NETWORK` / `citrus.test.distribution.worker.executor.network`, `CITRUS_DIST_EXECUTOR_ENV` / `…executor.env`, `CITRUS_DIST_EXECUTOR_WORK_DIR` / `…executor.workDir`, `CITRUS_DIST_EXECUTOR_MEMORY_MB` / `…executor.memoryMb` (default 4096, 512–65536), `CITRUS_DIST_EXECUTOR_PIDS_LIMIT` / `…executor.pidsLimit` (default 512, 64–32768), `CITRUS_DIST_EXECUTOR_TMP_MB` / `…executor.tmpMb` (default 3072, 256–65536).
- Approved engine flags for the rootless Docker, exactly: `--security-opt=seccomp=unconfined`, `--security-opt=apparmor=unconfined`, `--security-opt=systempaths=unconfined`, `--device=/dev/fuse`, `--device=/dev/net/tun`. Anything else goes back to the author.
- Rootless Docker image: `docker:29.9.2-dind-rootless@sha256:ae083cc7de51e7a8e5a597f8fb774ca7914c408a95fc0f1477826a913479518a`. Health-check image: `busybox:1.37.0@sha256:a7dbc319b1438115a207e11930dc4bb3e643dcb3ec0bdd694bb36cd8fad289ec`.
- GitHub environment variables per pool: `CTD_WORKER_CAPABILITIES`, `CTD_TEST_DOCKER` (`true` turns Docker on).
- Commit with `git commit -m … -- <paths>` so another agent's staged files never ride along. Never push.

## Review Focus

1. A provisioning request or stored revision that still contains `testSandbox` (an open dashboard tab, an API script) is accepted and the field ignored: never a 400 or 500. Pinned in Task 1.
2. A hosted worker whose declared capabilities collide with detected ones (`memoryMb=99999`, `jdk=17`, `os=windows`) keeps the detected values and logs the ignored keys; `docker` and labels pass through. Pinned in Task 4.
3. `CITRUS_DIST_EXECUTOR_ENV` entries whose value contains `=` (`OPTS=-Da=b`) keep everything after the first `=`; blank entries and a trailing comma are ignored. Pinned in Task 3.
4. A partition folder that the supervisor cannot fully delete (files left by containers of the attached Docker under other users) still returns the partition's real result and logs one warning. Pinned in Task 4.
5. Two slots sharing one work folder never get the same partition folder. Pinned in Task 4.

---

### Task 1: Coordinator without the test sandbox

**Files:**
- Modify: `tools/citrus-test-distribution-coordinator/src/main/java/org/citrusframework/distribution/coordinator/SessionCoordinator.java` (`exchangeWorkerIdentity`)
- Modify: `…/coordinator/WorkerProvisioningRoutes.java` (`Binding`, `slotLimit`, `validatePoolCapabilities`, `configuration`)
- Modify: `…/coordinator/DistributionCoordinatorConfig.java` (remove `testDockerRegistrationWindowMs`)
- Modify: `…/store/JdbcWorkerReservationStore.java` (`Configuration` loses `testSandbox`)
- Modify: `tools/citrus-test-distribution-protocol/src/main/java/org/citrusframework/distribution/config/DistributionSettings.java` (remove the three `COORDINATOR_TEST_DOCKER_REGISTRATION_WINDOW_MS*` constants)
- Test: `SessionCoordinatorTest`, `WorkerProvisioningRoutesIT`, `ProvisionedWorkerRegistrationIT`, `WorkerProvisioningServiceTest`, `JdbcDistributionStoreTest`, `RequestJsonTest`, `DistributionSettingsAndPathRewriterTest` (drop sandbox and window cases)

**Interfaces:**
- Produces: `Map<String, String> SessionCoordinator.exchangeWorkerIdentity(WorkerBinding, String reservationId, String assertion)` returning exactly `sessionId`, `registrationCredential`, `maxSlotsPerWorker`; the credential lives `min(now + 60_000, tokenExpiry)` as on the base.
- Produces: `static void WorkerProvisioningRoutes.validatePoolCapabilities(Map<String, String> declared)` — rejects `jdk` and `citrus.workspace.*` keys (message unchanged), then `CapabilityMatcher.validateCapabilities`. No `docker` or `memoryMb` rules.
- `TestSandbox` itself stays in the protocol module until Task 4.

- [ ] **Step 1: Write the failing tests**

```java
// SessionCoordinatorTest
@Test void identityReceiptCarriesOnlySessionCredentialAndSlots() {
    // pool revision with capabilities {docker=true, team=payments}
    var receipt = coordinator.exchangeWorkerIdentity(binding, reservationId, assertion);
    assertThat(receipt).containsOnlyKeys("sessionId", "registrationCredential", "maxSlotsPerWorker");
}
// WorkerProvisioningRoutesIT
@Test void acceptsDockerCapabilityWithTwoSlots()          // capabilities {docker:"true"}, maxSlotsPerWorker 2 -> 200, revision stores both
@Test void ignoresLegacyTestSandboxInProvisioning()       // body configuration.testSandbox {docker:"isolated"} -> 200, not echoed back
@Test void rejectsWorkerReportedKeysInPoolCapabilities()  // {jdk:"21"} -> 400 "jdk and citrus.workspace.* are reported by the worker image; remove jdk"
```

- [ ] **Step 2: Run them to verify they fail**

Run: `./mvnw install -q -DskipTests -pl tools/citrus-test-distribution-protocol && ./mvnw verify -pl tools/citrus-test-distribution-coordinator -Dtest=SessionCoordinatorTest -Dit.test=WorkerProvisioningRoutesIT`
Expected: FAIL (`testSandbox`/`labels` keys present; two slots with `docker` rejected).

- [ ] **Step 3: Remove the sandbox from the coordinator** — delete every `TestSandbox` use, the `labels` and `testSandbox` receipt entries, the Docker slot rule and the registration-window setting; keep pool capabilities, observed built-ins, `RequestJson` and the V20/V21 migrations untouched.

- [ ] **Step 4: Run the coordinator suite**

Run: `./mvnw install -q -DskipTests -pl tools/citrus-test-distribution-protocol && ./mvnw verify -pl tools/citrus-test-distribution-coordinator`
Expected: BUILD SUCCESS (PostgreSQL ITs need Docker running).

- [ ] **Step 5: Commit**

```bash
git commit -m "refactor(ctd): drop the test sandbox and pool labels from the coordinator" -- tools/citrus-test-distribution-coordinator tools/citrus-test-distribution-protocol
```

### Task 2: Dashboard without the test sandbox

**Files:**
- Modify: `tools/citrus-test-distribution-ui/src/main/resources/META-INF/resources/dist-ui/provisioning/settings.js` (remove `sandboxLimits`, `draftSandbox`, the *Test sandbox* fieldset, `dockerChanged`, `sandboxNumber`, sandbox and Docker entries in `capabilityRejections`/field-error mapping; `draftBinding` no longer returns `testSandbox`; the save payload is `{configuration:{capabilities}}`)
- Modify: `…/dist-ui/app.js` only where it references the sandbox or the one-slot rule
- Test: `tools/citrus-test-distribution-ui/tests/unit/provisioning-settings.test.js`, `tools/citrus-test-distribution-ui/tests/**/worker-provisioning.screenplay.spec.ts`

**Interfaces:**
- Consumes: Task 1's API (no `testSandbox`, two slots allowed with `docker`).
- The capabilities help text reads: `The worker image reports jdk and citrus.workspace.* itself. Declare docker when the workers' launcher provides Docker.`

- [ ] **Step 1: Write the failing tests**

```js
test('provisioning has capabilities and no test sandbox', () => {
  const binding = draftBinding(provider, {configuration:{capabilities:{docker:'true'}, testSandbox:{docker:'isolated'}}});
  expect(binding).not.toHaveProperty('testSandbox');
  // render: no fieldset with legend "Test sandbox", no select[name^="testSandbox."]
});
test('two slots stay selectable with the docker capability', () => { /* maxSlotsPerWorker 2 + docker -> no field error */ });
```

- [ ] **Step 2: Run them to verify they fail**

Run: `cd tools/citrus-test-distribution-ui && npm test -- provisioning-settings`
Expected: FAIL (`testSandbox` present).

- [ ] **Step 3: Remove the sandbox UI and the one-slot rule; delete the obsolete sandbox tests.**

- [ ] **Step 4: Run the dashboard tests**

Run: `cd tools/citrus-test-distribution-ui && npm test && cd - && ./mvnw verify -pl tools/citrus-test-distribution-ui`
Expected: all pass.

- [ ] **Step 5: Commit**

```bash
git commit -m "refactor(ctd-ui): remove the test sandbox from the provisioning editor" -- tools/citrus-test-distribution-ui
```

### Task 3: Executor options

**Files:**
- Create: `tools/citrus-test-distribution-worker/src/main/java/org/citrusframework/distribution/worker/ExecutorOptions.java`
- Modify: `tools/citrus-test-distribution-protocol/src/main/java/org/citrusframework/distribution/config/DistributionSettings.java` (the six `EXECUTOR_*_PROPERTY` / `EXECUTOR_*_ENV` constants, names from Global Constraints)
- Test: `tools/citrus-test-distribution-worker/src/test/java/org/citrusframework/distribution/worker/ExecutorOptionsTest.java`

**Interfaces:**
- Produces:

```java
record ExecutorOptions(String network, Map<String, String> environment, Path workDir,
                       int memoryMb, int pidsLimit, int tmpMb) {
    static final ExecutorOptions DEFAULT = new ExecutorOptions(null, Map.of(), null, 4096, 512, 3072);
    /** Longest work folder: {@code <workDir>/<16 hex>/tmp/cdtmp-<13 hex>} must stay within 64 characters. */
    static final int MAX_WORK_DIR_LENGTH = 23;
    static ExecutorOptions resolve(Properties properties, Map<String, String> environment); // environment first, then property, like other worker settings (DistributionSettings.resolveSetting)
}
```

- Rules (each violation is an `IllegalArgumentException` whose message names the environment variable):
  - `network`: blank or `none` → `null`; otherwise matches `[a-zA-Z0-9][a-zA-Z0-9_.-]*` and is not `host`.
  - `environment`: comma-separated `NAME=value`; split on the first `=`; blank entries ignored; names match `[A-Za-z_][A-Za-z0-9_]*`; refused names `HOME`, `TMPDIR`, `PATH`, `CLASSPATH`, `JAVA_HOME`, `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS`, `_JAVA_OPTIONS` and any name starting with `CITRUS_DIST_`; values must not contain a line break. Insertion order kept.
  - `workDir`: absolute, already normalised, no `,`, at most `MAX_WORK_DIR_LENGTH` characters, an existing directory.
  - The three limits: whole numbers within their ranges.

- [ ] **Step 1: Write the failing tests**

```java
@Test void defaultsWhenNothingIsSet()                 // resolve(empty, Map.of()) == DEFAULT
@Test void readsEverySettingFromTheEnvironment()      // network ctd-1, env "DOCKER_HOST=tcp://test-docker:2375", workDir <tmp short dir>, 8192/1024/4096
@Test void environmentOverridesProperty()
@Test void keepsEverythingAfterTheFirstEquals()       // "OPTS=-Da=b, ,X=1," -> {OPTS=-Da=b, X=1}
@Test void treatsNoneAsNoNetwork()
@ParameterizedTest @ValueSource(strings = {"host", "container:abc", "-x", "a b"}) void rejectsNetwork(String n)
@ParameterizedTest @ValueSource(strings = {"HOME=x", "JAVA_TOOL_OPTIONS=x", "CITRUS_DIST_WORKER_REGISTRATION_KEY=x", "1A=x", "=x", "NOVALUE"})
void rejectsEnvironmentEntry(String e)
@Test void rejectsRelativeLongMissingOrCommaWorkDir()
@Test void rejectsLimitsOutsideTheirRanges()          // 511, 65537, 63, 32769, 255, "abc"
```

- [ ] **Step 2: Run them to verify they fail**

Run: `./mvnw install -q -DskipTests -pl tools/citrus-test-distribution-protocol && ./mvnw test -pl tools/citrus-test-distribution-worker -Dtest=ExecutorOptionsTest`
Expected: FAIL (class missing).

- [ ] **Step 3: Implement `ExecutorOptions` and the constants.**

- [ ] **Step 4: Run the tests** — same command. Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git commit -m "feat(ctd): add executor options a worker's launcher can set" -- tools/citrus-test-distribution-worker/src/main/java/org/citrusframework/distribution/worker/ExecutorOptions.java tools/citrus-test-distribution-worker/src/test/java/org/citrusframework/distribution/worker/ExecutorOptionsTest.java tools/citrus-test-distribution-protocol
```

### Task 4: Hosted worker without built-in Docker

**Files:**
- Modify: `…/worker/DistributionWorkerConfig.java` (`Hosted` loses `testSandbox` and `labels`; new `ExecutorOptions executorOptions()` read only when hosted; `hostedCapabilities`)
- Modify: `…/worker/HostedPartitionRunner.java` (`command`, constructor, work folders; no `HostedSandbox`, no free-disk pruning)
- Modify: `…/worker/DistributionWorkerClient.java`, `…/worker/DistributionWorkerMain.java` (no sandbox start, post-attempt check, `onSandboxLost` or exit status 3)
- Delete: `…/worker/HostedSandbox.java`, `src/test/…/HostedSandboxTest.java`, `src/test/…/HostedSandboxIT.java`
- Delete: `tools/citrus-test-distribution-protocol/src/main/java/org/citrusframework/distribution/model/TestSandbox.java` and its test; remove `CapabilityMatcher.MEASURED_KEYS` and `CapabilityMatcher.labels` with their tests
- Keep: the fork temp-folder support (`DistributionWorkerConfig.forkTempDir`, `WorkerFileCache`, `WorkerWorkspaceRegistry`, `ForkedPartitionRunner`), which the shared work folder needs
- Test: `HostedPartitionRunnerTest`, `DistributionWorkerConfigTest`, `DistributionWorkerClientTest`, `DistributionWorkerMainTest`

**Interfaces:**
- Consumes: `ExecutorOptions` (Task 3).
- Produces: `static List<String> HostedPartitionRunner.command(String name, String image, Path input, Path output, ExecutorOptions options, Path partitionWork)` — `partitionWork` is non-null exactly when `options.workDir()` is set. Flags after the safety floor, in order: `--workdir=<partitionWork or /tmp>`, `--env HOME=/tmp`; with a work folder `--env TMPDIR=<partitionWork>/tmp` and `--env JAVA_TOOL_OPTIONS=-Djava.io.tmpdir=<partitionWork>/tmp`; then `--env NAME=value` per option entry; then the input and output mounts; with a work folder `--mount type=bind,src=<partitionWork>,dst=<partitionWork>`; then the base entrypoint, image and class path.
- Produces: `HostedPartitionRunner(Path exchange, String image, WorkerFileCache cache, PartitionBlobs blobs, ExecutorOptions options)`.
- Produces: `static Map<String, String> DistributionWorkerConfig.hostedCapabilities(Map<String, String> detectedAndDeclared, int executorMemoryMb)` — `os`, `arch`, `cpuCores`, `jdk` from detection, `memoryMb` = executor memory, the four workspace keys `true`, then every declared key except `os`, `arch`, `cpuCores`, `memoryMb` and `CapabilityMatcher.isWorkerReported` keys, which are logged once at WARN as ignored.
- Partition folder: `<workDir>/<16 lowercase hex from SecureRandom>`, created with `Files.createDirectory` (retry on `FileAlreadyExistsException`), mode `rwxrwxrwx`, plus `tmp` inside it with the same mode. Afterwards it is deleted bottom-up without following links; anything left is logged once at WARNING and never changes the partition result.

- [ ] **Step 1: Write the failing tests**

```java
// HostedPartitionRunnerTest
@Test void defaultCommandIsTheBaseLockedExecutor()     // assertThat(command(n, img, in, out, ExecutorOptions.DEFAULT, null)).containsExactly(<base list from 97cbbb17e8>)
@Test void attachesNetworkEnvironmentAndWorkFolder()   // exact list for network ctd-1, env {DOCKER_HOST=tcp://test-docker:2375}, workDir /ctd-work, 8192/1024/4096 -> --memory=8g --pids-limit=1024 size=4g
@ParameterizedTest @MethodSource("everyOptionCombination")
void keepsTheSafetyFloor(ExecutorOptions o)            // floor flags present, no --privileged/--cap-add/-p/--publish/docker.sock in any element
@Test void partitionFoldersAreDistinct()               // two creations under one workDir -> different paths, both 0777
@Test void leftoverPartitionFolderDoesNotFailThePartition() // a 0555 subfolder with a file inside -> result is the executor's result, folder logged
// DistributionWorkerConfigTest
@Test void hostedWorkerDeclaresConfiguredCapabilities()  // CITRUS_DIST_WORKER_CAPABILITIES "docker,team=payments,memoryMb=99999,jdk=17,os=windows"
    // -> docker=true, team=payments, memoryMb=4096, jdk=<runtime>, os=<detected>
@Test void hostedBootstrapWithoutSandboxOrLabelsIsRead()
// DistributionWorkerMainTest
@Test void workerExitsWithOneWhenExecutorOptionsAreInvalid() // CITRUS_DIST_EXECUTOR_NETWORK=host, hosted -> message names CITRUS_DIST_EXECUTOR_NETWORK, no registration attempted
```

- [ ] **Step 2: Run them to verify they fail**

Run: `./mvnw install -q -DskipTests -pl tools/citrus-test-distribution-protocol && ./mvnw test -pl tools/citrus-test-distribution-worker -Dtest='HostedPartitionRunnerTest,DistributionWorkerConfigTest,DistributionWorkerMainTest'`
Expected: FAIL (old signatures).

- [ ] **Step 3: Rework the hosted path to `ExecutorOptions`, delete `HostedSandbox` and its tests, delete `TestSandbox`, `MEASURED_KEYS` and `labels`.** Use the base `97cbbb17e8` versions of `DistributionWorkerClient` and `DistributionWorkerMain` as the reference for what stays; the only hosted addition there is passing `config.executorOptions()` to the runner.

- [ ] **Step 4: Run the worker and protocol suites**

Run: `./mvnw install -pl tools/citrus-test-distribution-protocol,tools/citrus-test-distribution-worker && grep -rn 'TestSandbox\|HostedSandbox\|testSandbox' tools --include=*.java | grep -v /target/`
Expected: BUILD SUCCESS; grep prints nothing.

- [ ] **Step 5: Commit**

```bash
git commit -m "refactor(ctd): hosted workers declare capabilities and attach the executor to launcher options" -- tools/citrus-test-distribution-worker tools/citrus-test-distribution-protocol
```

### Task 5: Worker image without a Docker engine, and the executor IT

**Files:**
- Modify: `tools/citrus-test-distribution/docker/Dockerfile`, `worker-entrypoint.sh`, `tests/worker-slots.sh`, `tests/worker-image.sh` — back to their `97cbbb17e8` content (`git show 97cbbb17e8:<path>`), then re-apply nothing: none of their branch changes survive
- Delete: `tools/citrus-test-distribution/docker/ctd-test-docker.sh`
- Modify: `tools/citrus-test-distribution/docker/README.md` — remove the test Docker text; one paragraph: the image ships no Docker engine; a launcher that wants Docker for tests provides it and sets the `CITRUS_DIST_EXECUTOR_*` options (see the manual)
- Create: `tools/citrus-test-distribution-worker/src/test/java/org/citrusframework/distribution/worker/HostedExecutorIT.java`

**Interfaces:**
- Consumes: `HostedPartitionRunner.command` and `ExecutorOptions` (Tasks 3–4).
- `HostedExecutorIT` is `@EnabledIfEnvironmentVariable(named = "CTD_EXECUTOR_IT_IMAGE", matches = ".+")`; the image needs `sh` and a JDK (the worker image qualifies). It runs the product command with the trailing `--entrypoint=java … HostedPartitionRunner` replaced by a probe entrypoint, against a network and a service it creates (`<image>` running `jwebserver -b 0.0.0.0 -p 8000` with alias `svc`), and removes both afterwards.

- [ ] **Step 1: Write the IT**

```java
@Test void attachedExecutorReachesTheServiceByAlias()     // HTTP 200 from http://svc:8000/
@Test void attachedExecutorSeesTheLauncherEnvironment()   // env {PROBE_VALUE=ok} -> printenv PROBE_VALUE == ok
@Test void workFolderHasTheSameAbsolutePathInside()       // pwd == host partition folder; file written inside appears on the host
@Test void executorKeepsTheSafetyFloor()                  // id -u == 10002; touch /etc/probe fails; CapEff 0000000000000000; no /var/run/docker.sock
@Test void defaultExecutorHasOnlyLoopback()               // ls /sys/class/net == lo
```

- [ ] **Step 2: Build the image and run the image checks and the IT**

Run: `docker build -f tools/citrus-test-distribution/docker/Dockerfile --target worker -t ctd-worker:local . && bash tools/citrus-test-distribution/docker/tests/worker-image.sh ctd-worker:local && bash tools/citrus-test-distribution/docker/tests/worker-slots.sh ctd-worker:local && CTD_EXECUTOR_IT_IMAGE=ctd-worker:local ./mvnw verify -pl tools/citrus-test-distribution-worker -Dit.test=HostedExecutorIT`
Expected: image checks pass; 5 IT tests pass on Docker Desktop. (Check each script's usage line for its argument form.)

- [ ] **Step 3: Commit**

```bash
git commit -m "refactor(ctd): ship the worker image without a Docker engine and verify executor attachments" -- tools/citrus-test-distribution/docker tools/citrus-test-distribution-worker/src/test/java/org/citrusframework/distribution/worker/HostedExecutorIT.java
```

### Task 6: The GitHub workflow provides Docker

> **Changed by the author on 2026-12-12, after execution:** the Docker steps were moved inline into `ctd-worker.yml`; `.github/actions/ctd-test-docker`, `.github/workflows/ctd-worker-docker.yml` and `AttachedDockerIT` were removed. See the spec, section 5 and Verification 4.

**Files:**
- Create: `.github/actions/ctd-test-docker/action.yml` (composite; inputs `command` = `start`|`stop`, `network`, `work-dir`)
- Modify: `.github/workflows/ctd-worker.yml`

**Interfaces:**
- `start`: `docker network create <network>`; `docker run -d --name ctd-test-docker --network <network> --network-alias test-docker` + the five approved engine flags + `--env DOCKER_TLS_CERTDIR=` + `--mount type=bind,src=<work-dir>,dst=<work-dir>` + a named volume for its data, from the pinned rootless image; then poll up to 120 s until `docker exec ctd-test-docker docker info` succeeds and `docker exec ctd-test-docker docker run --rm <busybox pin> true` succeeds; on timeout print the container log and fail. Output `socket`: the daemon's Unix socket path inside the container (read from the running container, not assumed).
- `stop`: remove the container, its volume and the network; never fails the job.
- `ctd-worker.yml`:
  - the `worker` job gains `contents: read` and a first step `actions/checkout@v6` with `sparse-checkout: .github/actions/ctd-test-docker` and `persist-credentials: false`;
  - when `vars.CTD_TEST_DOCKER == 'true'`: `sudo install -d -m 0755 -o 10001 -g 10001 /ctd-work`, then the action with `start`, network `ctd-${{ inputs.reservation }}`, work dir `/ctd-work` — both **before** the identity exchange step;
  - the supervisor `docker run` adds `-e CITRUS_DIST_WORKER_CAPABILITIES` = `vars.CTD_WORKER_CAPABILITIES`, plus `docker` when Docker is on; and when Docker is on `-v /ctd-work:/ctd-work -e CITRUS_DIST_EXECUTOR_NETWORK=ctd-<reservation> -e CITRUS_DIST_EXECUTOR_WORK_DIR=/ctd-work -e CITRUS_DIST_EXECUTOR_ENV=DOCKER_HOST=tcp://test-docker:2375,TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=<socket>,TESTCONTAINERS_RYUK_CONTAINER_PRIVILEGED=false` (Ruling 7);
  - an `if: always()` step runs the action with `stop` and `sudo rm -rf -- /ctd-work` when Docker was on.
- Pools without `CTD_TEST_DOCKER` run the same steps as today apart from the capabilities variable.

- [ ] **Step 1: Write both files.**

- [ ] **Step 2: Lint**

Run: `actionlint .github/workflows/ctd-worker.yml && actionlint .github/actions/ctd-test-docker/action.yml 2>/dev/null; python3 -c "import yaml,sys; yaml.safe_load(open('.github/actions/ctd-test-docker/action.yml'))"`
Expected: no findings.

- [ ] **Step 3: Commit**

```bash
git commit -m "feat(ctd): provide Docker for tests from the GitHub worker workflow" -- .github/actions/ctd-test-docker .github/workflows/ctd-worker.yml
```

### Task 7: Hosted verification of the workflow's Docker

> **Changed by the author on 2026-12-12, after execution:** the Docker steps were moved inline into `ctd-worker.yml`; `.github/actions/ctd-test-docker`, `.github/workflows/ctd-worker-docker.yml` and `AttachedDockerIT` were removed. See the spec, section 5 and Verification 4.

**Files:**
- Delete: `.github/workflows/ctd-hosted-sandbox.yml`
- Create: `.github/workflows/ctd-worker-docker.yml` (same triggers, paths and permissions as the deleted file, with `.github/actions/ctd-test-docker/**` and its own path in place of the old workflow path)
- Create: `tools/citrus-test-distribution-worker/src/test/java/org/citrusframework/distribution/worker/AttachedDockerIT.java`

**Interfaces:**
- The workflow builds the worker image locally (as the old one did), runs `worker-image.sh`, `worker-slots.sh` and `HostedExecutorIT`, then starts Docker with the Task 6 action (network `ctd-verify`, work dir `/ctd-work`) and runs `AttachedDockerIT` with `CTD_EXECUTOR_IT_IMAGE`, `CTD_ATTACHED_NETWORK=ctd-verify`, `CTD_ATTACHED_WORK_DIR=/ctd-work`, `CTD_ATTACHED_SOCKET=<socket output>`. It writes every `CTD-VERIFY` line to the run summary and stops the action `if: always()`.
- `AttachedDockerIT` is enabled by `CTD_ATTACHED_NETWORK`; it builds the executor with `HostedPartitionRunner.command` and options from those variables (`DOCKER_HOST=tcp://test-docker:2375`, the socket override, `TESTCONTAINERS_RYUK_CONTAINER_PRIVILEGED=false`), and prints `CTD-VERIFY <name>=<value>` per check.

- [ ] **Step 1: Write the IT**

```java
@Test void engineFlagsAreExactlyTheApprovedSet()   // docker inspect ctd-test-docker: Privileged false, CapAdd empty, no PortBindings, SecurityOpt + Devices == approved set, no docker.sock mount
@Test void testcontainersTestsPassInTheExecutor()  // ./mvnw -o test -pl connectors/citrus-testcontainers -Dtest='StartPostgreSQLTest,ComposeTest' inside the executor, checkout mirrored into the partition folder
@Test void testCodeCannotReachTheSupervisorSecrets() // probe asks the attached Docker for a privileged, host-PID container mounting / ; it cannot read a canary bootstrap.json, a runner process environ or /var/run/docker.sock,
                                                     // and the same probe proves it ran by reading its own environment and the daemon's processes
```

- [ ] **Step 2: Compile and lint locally**

Run: `./mvnw test-compile -pl tools/citrus-test-distribution-worker && actionlint .github/workflows/ctd-worker-docker.yml`
Expected: success. The IT itself runs only on a GitHub-hosted runner (Docker Desktop cannot start the rootless engine).

- [ ] **Step 3: Commit**

```bash
git commit -m "test(ctd): verify the workflow's Docker for tests on a hosted runner" -- .github/workflows/ctd-hosted-sandbox.yml .github/workflows/ctd-worker-docker.yml tools/citrus-test-distribution-worker/src/test/java/org/citrusframework/distribution/worker/AttachedDockerIT.java
```

### Task 8: Manual and design records

**Files:**
- Modify: `tools/citrus-test-distribution-manual/src/main/asciidoc/index.adoc`, `web-ui.adoc`
- Modify: `docs/superpowers/specs/2026-12-11-hosted-worker-test-docker-design.md`, `docs/superpowers/plans/2026-12-11-hosted-worker-test-docker.md` (status line only: `Superseded on 2026-12-12 by <new spec link>.`)
- Modify: `docs/superpowers/specs/2026-12-12-docker-as-worker-capability-design.md` (status: `Approved by the author on 2026-12-12.`)

**Interfaces:**
- Manual content: remove the test sandbox sections; keep pool capabilities, `citrus.test.distribution.requires` and the `UNSATISFIABLE_POOL_CAPABILITIES` behaviour; add (a) hosted workers declare capabilities with `CITRUS_DIST_WORKER_CAPABILITIES` and detected keys win, (b) the executor options table with defaults, ranges and the safety floor, (c) providing Docker for tests: what the launcher must do (network, `DOCKER_HOST`, shared work folder at the same path, declare `docker`), with this repository's workflow, `CTD_WORKER_CAPABILITIES` and `CTD_TEST_DOCKER` as the example, a note that Docker start-up counts against the reservation's registration timeout, and a note that this workflow's Docker refuses privileged containers (so tests must not need them; the workflow sets `TESTCONTAINERS_RYUK_CONTAINER_PRIVILEGED=false`).

- [ ] **Step 1: Edit the manual and records.**

- [ ] **Step 2: Build the manual and check wording**

Run: `./mvnw install -pl tools/citrus-test-distribution-manual && grep -rniE 'testSandbox|HostedSandbox' tools/citrus-test-distribution-manual/src`
Expected: BUILD SUCCESS; grep prints nothing.

- [ ] **Step 3: Final full build**

Run: `./mvnw clean install -pl tools/citrus-test-distribution-protocol,tools/citrus-test-distribution-provisioning-spi,tools/citrus-test-distribution-provisioner-github-actions,tools/citrus-test-distribution-coordinator,tools/citrus-test-distribution-worker,tools/citrus-test-distribution,tools/citrus-test-distribution-ui,tools/citrus-test-distribution-manual -am`
Expected: BUILD SUCCESS.

- [ ] **Step 4: Commit**

```bash
git commit -m "docs(ctd): document declared capabilities, executor options and launcher-provided Docker" -- tools/citrus-test-distribution-manual docs/superpowers
```
