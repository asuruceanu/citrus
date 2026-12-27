**Status:** Superseded on 2026-12-12 by [the Docker as a worker capability plan](./2026-12-12-docker-as-worker-capability.md) and its [design](../specs/2026-12-12-docker-as-worker-capability-design.md).

# Docker for Tests on Hosted Workers Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A pool administrator can turn on Docker for tests on any on-demand pool. Testcontainers tests then run on its hosted workers, and test code still cannot reach the worker's secrets.

**Architecture:** Pool capabilities and a new *test sandbox* setting replace provider runner profiles. Both are stored with each provisioning revision and reach the worker in the identity receipt. When Docker is on, the hosted supervisor starts a rootless "test Docker" from the worker image on a private network for the worker. Each test container talks to it through `DOCKER_HOST=tcp://test-docker:2375`. The worker advertises `docker=true` only after the test Docker passes a health check.

**Tech Stack:** Java 21, Vert.x, Flyway (HSQLDB and PostgreSQL), JUnit Jupiter, AssertJ, Testcontainers, Docker 29.9.2 (CLI and rootless engine), Bash, Preact/htm (dashboard), Jest, AsciiDoc.

**Spec:** [docs/superpowers/specs/2026-12-11-hosted-worker-test-docker-design.md](../specs/2026-12-11-hosted-worker-test-docker-design.md). Executors read both documents.

## Global Constraints

- Test sandbox defaults equal today's flags: `docker=off`, `network=none`, `memoryMb=4096`, `pidsLimit=512`, `tmpMb=3072`.
- Ranges: `memoryMb` 512–65536, `dockerMemoryMb` 512–65536, `pidsLimit` 64–32768, `tmpMb` 256–65536. `docker` ∈ {`off`, `isolated`}, `network` ∈ {`none`, `outbound`}. `isolated` forces `outbound`.
- The safety floor on every test container is fixed in code and no setting changes it: `--user=10002:10002`, `--cap-drop=ALL`, `--security-opt=no-new-privileges`, `--read-only`, `--pull=never`, no runner Docker socket, no supervisor files mounted.
- Engine flags allowed on the test Docker container without further approval: `--security-opt seccomp=unconfined`, `--security-opt apparmor=unconfined`, `--security-opt systempaths=unconfined`, `--device /dev/fuse`, `--device /dev/net/tun`. Anything else, including `--privileged`, any `--cap-add` or a runner host change outside the worker image, stops the work and goes back to the author.
- The rootless engine comes from a pinned `docker:29.9.2-dind-rootless` stage of the worker `Dockerfile`, the same version as the existing `docker:29.9.2-cli` stage.
- **Test Docker values** (author, 2026-12-11: "keep spike as approved"; these replace the throwaway spike's results):
  - `ENGINE_FLAGS`, fixed in code, in this order: `--security-opt=seccomp=unconfined`, `--security-opt=apparmor=unconfined`, `--security-opt=systempaths=unconfined`, `--device=/dev/fuse`, `--device=/dev/net/tun`. The hosted sandbox verification (Task 10) records which of them a runner needs; any trimming is a later change backed by that evidence.
  - Rootless user `rootless`, UID and GID 10003, subuid and subgid ranges `rootless:200000:65536` and `rootless:10002:1` (the executor's UID and GID, mapped so the test Docker can open the test run's own files in the shared partition folder; approved by the author on 2026-12-12), `HOME=/home/rootless`, `XDG_RUNTIME_DIR=/home/rootless/run`.
  - `DAEMON_SOCKET = /home/rootless/run/docker.sock`. The test Docker listens there and on TCP 2375 inside rootlesskit's network namespace; rootlesskit publishes 2375 to the container with `-p 0.0.0.0:2375:2375/tcp`.
  - `docker:29.9.2-dind-rootless` ships `dockerd` (with containerd embedded), `rootlesskit`, `runc`, `containerd-shim-runc-v2`, `docker-init` and `docker-proxy`, but not `dockerd-rootless.sh`. The worker image provides its own launcher, `/usr/local/bin/ctd-test-docker`, which runs `rootlesskit --net=slirp4netns --mtu=1500 --disable-host-loopback --port-driver=builtin --copy-up=/etc --copy-up=/run -p 0.0.0.0:2375:2375/tcp dockerd --host=unix://$XDG_RUNTIME_DIR/docker.sock --host=tcp://0.0.0.0:2375 --tls=false`.
  - Extra apt packages: `uidmap`, `iptables`, `fuse-overlayfs`, `slirp4netns`.
  - Health check: `docker exec <test-docker> docker -H unix:///home/rootless/run/docker.sock version`, then import the static `docker-init` as `ctd-health` and `docker run --rm --pull=never --network=none ctd-health /docker-init --version`.
  - Testcontainers' cleanup container (Ryuk) stays on, with `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/home/rootless/run/docker.sock`.
- All work ships on the one feature branch the author deploys from, and every file is production code: no throwaway scripts, stubs or side branches.
- The registration window for revisions with Docker on defaults to 180 000 ms and stays capped by the sign-in token's expiry. Other revisions keep 60 000 ms.
- Built-in capabilities, which the administrator never declares: `jdk` and every `citrus.workspace.*` key (`CapabilityMatcher.isWorkerReported`).
- Measured capabilities: `os`, `arch`, `cpuCores`, `memoryMb` and `docker`. Every other declared key is a label.
- The module setting is `citrus.test.distribution.requires`, with the environment variable `CITRUS_DIST_REQUIRES`. It takes a comma-separated list, and a bare key means `true`.
- No GitHub-specific code in the worker or the coordinator. The GitHub workflow changes only its pinned `CTD_IMAGE` digest.
- Every new Java file carries the Apache 2.0 header used across the repo. Unit tests end in `Test.java`, integration tests in `IT.java`.
- Commit only on the feature branch `claude/testcontainer-gha-worker-bfdac4`, and push nothing without the author's OK.

## Review Focus

1. **Revisions saved before the upgrade.** Their stored JSON still has `runnerProfile` and `profileVersion` and has no `testSandbox`. They must load, schedule and register exactly as before. Test: `readsRevisionStoredBeforeTheUpgrade` (Task 3).
2. **A test failure versus a lost test Docker.** An executor that exits non-zero while the test Docker is healthy must report a normal failed result. Only an unhealthy test Docker makes the worker leave without a result. Test: `reportsExecutorFailureWhenTestDockerIsHealthy` (Task 9).
3. **A new worker with an older coordinator.** A bootstrap with no `testSandbox` or `labels` must give today's `docker run` flags. Test: `bootstrapWithoutSandboxUsesTodaysLimits` (Task 7).
4. **Two slots sharing one test Docker.** The second `start` must reuse the first slot's network and container, not fail. Test: `secondStartReusesTheRunningTestDocker` (Task 8).
5. **The generic pool *Save* on an on-demand pool.** A capability change there must be refused with a pointer to the provisioning settings, not silently stored. Test: `refusesCapabilityChangeOutsideProvisioning` (Task 3).

---

## File Structure

| Area | File | Responsibility |
|---|---|---|
| Protocol | `tools/citrus-test-distribution-protocol/src/main/java/org/citrusframework/distribution/model/TestSandbox.java` (new) | Sandbox settings record: defaults, ranges, forced `outbound` |
| Protocol | `.../distribution/scheduler/CapabilityMatcher.java` | Built-in, measured and label key sets; matching for on-demand pools |
| Protocol | `.../distribution/config/DistributionSettings.java` | `REQUIRES_PROPERTY` and its parser |
| SPI | `tools/citrus-test-distribution-provisioning-spi/.../ProviderDescriptor.java` | Runner profiles removed |
| GitHub provider | `tools/citrus-test-distribution-provisioner-github-actions/.../GitHubActionsProvisioner.java` | Hardcoded `linux-jdk21` profile removed |
| Coordinator | `.../store/JdbcWorkerReservationStore.java` | `Configuration` with capabilities and sandbox; `Placement` checks; built-in capabilities recorded at registration |
| Coordinator | `.../migration/V20__revision_observed_capabilities.sql`, `.../migration/V21__pool_capabilities_from_revisions.java` (new) | New column; copy each on-demand pool's revision capabilities into the pool |
| Coordinator | `.../coordinator/WorkerProvisioningRoutes.java`, `DistributionCoordinatorVerticle.java`, `SessionCoordinator.java`, `DistributionCoordinatorConfig.java` | Binding validation, pool updates, receipt, registration window |
| Worker | `.../worker/DistributionWorkerConfig.java` | Bootstrap fields; measured hosted capabilities |
| Worker | `.../worker/HostedSandbox.java` (new) | Private network and test Docker lifecycle, health check, CLI `start` and `remove` |
| Worker | `.../worker/HostedPartitionRunner.java`, `DistributionWorkerClient.java`, `DistributionWorkerMain.java` | `docker run` from settings, `docker` advertisement, lost test Docker |
| Image | `tools/citrus-test-distribution/docker/Dockerfile`, `worker-entrypoint.sh`, `tests/worker-slots.sh` | Rootless engine in the image; sandbox start and remove around the slots |
| Launcher | `tools/citrus-test-distribution/.../junit/DistributedLauncher.java`, root `pom.xml`, marked module poms, `docker/provision-pool.py` | Module requirements |
| Dashboard | `tools/citrus-test-distribution-ui/.../dist-ui/provisioning/settings.js`, `dist-ui/app.js`, `tests/unit/provisioning-settings.test.js` | Capabilities and the *Test sandbox* group in the provisioning editor |
| Docs | `tools/citrus-test-distribution-manual/src/main/asciidoc/index.adoc`, `web-ui.adoc`, `tools/citrus-test-distribution/docker/README.md` | Manual and README |

Module roots used below. All paths are under `org/citrusframework/distribution/`:

- `PROTO` = `tools/citrus-test-distribution-protocol/src/main/java/org/citrusframework/distribution`
- `COORD` = `tools/citrus-test-distribution-coordinator/src/main/java/org/citrusframework/distribution`
- `WORKER` = `tools/citrus-test-distribution-worker/src/main/java/org/citrusframework/distribution/worker`

Each root's test tree mirrors it under `src/test/java`.

---

### Task 1: Replaced by Task 10

The throwaway spike was dropped on the author's instruction (2026-12-11): everything ships on the one feature branch, and every file is production code. Its checks moved into Task 10, which verifies the real worker image on a GitHub-hosted runner. Tasks 8 and 9 take their values from *Test Docker values* under Global Constraints.

---

### Task 2: Protocol: test sandbox, capability kinds, module requirements

**Files:**
- Create: `PROTO/model/TestSandbox.java`
- Modify: `PROTO/scheduler/CapabilityMatcher.java`
- Modify: `PROTO/config/DistributionSettings.java`
- Test: `…/model/TestSandboxTest.java` (new), `…/scheduler/CapabilityMatcherTest.java`, `…/config/DistributionSettingsAndPathRewriterTest.java`

**Interfaces:**
- Produces:
  - `public record TestSandbox(String docker, String network, Integer memoryMb, Integer dockerMemoryMb, Integer pidsLimit, Integer tmpMb)`
    - Constants `DOCKER_OFF="off"`, `DOCKER_ISOLATED="isolated"`, `NETWORK_NONE="none"`, `NETWORK_OUTBOUND="outbound"` and `public static final TestSandbox DEFAULT`.
    - `boolean dockerEnabled()`.
    - The compact constructor fills nulls with defaults (`dockerMemoryMb` default 6144), forces `network="outbound"` when `docker="isolated"`, and validates ranges.
  - `CapabilityMatcher`:
    - `public static boolean isWorkerReported(String key)`, which becomes public,
    - `public static final Set<String> MEASURED_KEYS = Set.of("os","arch","cpuCores","memoryMb","docker")`,
    - `public static Map<String,String> labels(Map<String,String> declared)`, the declared entries that are neither measured nor worker-reported,
    - `public static Map<String,String> builtIns(Map<String,String> capabilities)`, the worker-reported entries only,
    - `public static boolean matchesManaged(Map<String,String> required, Map<String,String> declared, Map<String,String> observedBuiltIns)`.
  - `DistributionSettings`:
    - `REQUIRES_PROPERTY = "citrus.test.distribution.requires"`,
    - `REQUIRES_ENV = "CITRUS_DIST_REQUIRES"`,
    - `public static Map<String,String> parseRequires(String raw)`.

- [ ] **Step 1: Write the failing tests**

```java
// TestSandboxTest
@Test void defaultsMatchTodaysFlags() {
    assertThat(TestSandbox.DEFAULT).isEqualTo(new TestSandbox("off", "none", 4096, null, 512, 3072));
    assertThat(DistributionJson.fromJson("{}", TestSandbox.class)).isEqualTo(TestSandbox.DEFAULT);
}
@Test void isolatedDockerForcesOutboundNetwork() {
    assertThat(new TestSandbox("isolated", "none", null, null, null, null).network()).isEqualTo("outbound");
}
@Test void rejectsValuesOutsideTheirRange() {
    assertThatThrownBy(() -> new TestSandbox("off", "none", 511, null, null, null))
        .hasMessage("testSandbox.memoryMb must be between 512 and 65536");
    assertThatThrownBy(() -> new TestSandbox("off", "none", null, null, 63, null)).hasMessageContaining("pidsLimit");
    assertThatThrownBy(() -> new TestSandbox("host", "none", null, null, null, null)).hasMessageContaining("docker");
    assertThatThrownBy(() -> new TestSandbox("off", "host", null, null, null, null)).hasMessageContaining("network");
}
// CapabilityMatcherTest
@Test void managedMatchingSkipsBuiltInsUntilAWorkerReportedThem() {
    var declared = Map.of("os", "linux", "docker", "true");
    assertThat(CapabilityMatcher.matchesManaged(Map.of("jdk", "25", "docker", "true"), declared, null)).isTrue();
    assertThat(CapabilityMatcher.matchesManaged(Map.of("jdk", "25"), declared, Map.of("jdk", "21"))).isFalse();
    assertThat(CapabilityMatcher.matchesManaged(Map.of("gpu", "true"), declared, Map.of("jdk", "21"))).isFalse();
    // revisions saved before the upgrade declare jdk themselves
    assertThat(CapabilityMatcher.matchesManaged(Map.of("jdk", "21"), Map.of("jdk", "21"), null)).isTrue();
}
@Test void labelsExcludeMeasuredAndBuiltInKeys() {
    assertThat(CapabilityMatcher.labels(Map.of("os", "linux", "docker", "true", "jdk", "21",
        "citrus.workspace.v1", "true", "team", "payments"))).isEqualTo(Map.of("team", "payments"));
}
// DistributionSettingsAndPathRewriterTest
@Test void parsesModuleRequirements() {
    assertThat(DistributionSettings.parseRequires("docker, gpu=nvidia")).containsExactly(entry("docker", "true"), entry("gpu", "nvidia"));
    assertThat(DistributionSettings.parseRequires(" ")).isEmpty();
    assertThat(DistributionSettings.parseRequires("none")).isEmpty();
    assertThatThrownBy(() -> DistributionSettings.parseRequires("do cker")).isInstanceOf(IllegalArgumentException.class);
}
```

- [ ] **Step 2: Run the tests to confirm they fail**

  Run: `./mvnw test -pl tools/citrus-test-distribution-protocol -Dtest='TestSandboxTest,CapabilityMatcherTest,DistributionSettingsAndPathRewriterTest'`

  Expected: compile failure, because `TestSandbox`, `matchesManaged`, `labels` and `parseRequires` don't exist yet.

- [ ] **Step 3: Implement the record, the four `CapabilityMatcher` members and `parseRequires`**

  `matchesManaged` checks each required key in order:
  1. If the key is declared, compare it with `matchesRequirement`.
  2. Otherwise, if it is a built-in key, skip it when `observedBuiltIns == null`, and compare it with the observed value when not.
  3. Otherwise it is unmet.

  `parseRequires` returns `Map.of()` for null, blank or `none`, and otherwise delegates to `parseStrictCapabilitiesCsv`.

- [ ] **Step 4: Run the tests to confirm they pass**

  Same command. Expected: PASS.

- [ ] **Step 5: Commit**

  `git commit -m "feat(ctd): add test sandbox settings and capability kinds"`, adding the changed protocol files.

---

### Task 3: Pool capabilities replace runner profiles

**Files:**
- Modify: `tools/citrus-test-distribution-provisioning-spi/src/main/java/org/citrusframework/distribution/provisioning/ProviderDescriptor.java`, removing `RunnerProfile`, the `profiles` component and its checks.
- Modify: `tools/citrus-test-distribution-provisioner-github-actions/…/GitHubActionsProvisioner.java:62`, deleting the `Map.of("linux-jdk21", …)` argument.
- Modify: `COORD/store/JdbcWorkerReservationStore.java:49-83` (`Configuration`)
- Modify: `COORD/coordinator/WorkerProvisioningRoutes.java` (`Binding`, `configuration`, GET view)
- Modify: `COORD/coordinator/DistributionCoordinatorVerticle.java:446-455` (create route)
- Modify: `COORD/coordinator/SessionCoordinator.java` (`configurePool` at about line 1312, `updateAgentPool` at about line 1366)
- Test: `WorkerProvisioningRoutesIT`, `WorkerProvisioningServiceTest`, `SessionCoordinatorTest`, `FakeWorkerProvisioner`, `WorkerProvisionerRegistryTest`, `GitHubActionsProvisionerTest`, `ProvisionedWorkerRegistrationIT` (constructor updates)

**Interfaces:**
- Consumes (Task 2): `TestSandbox` and `CapabilityMatcher.isWorkerReported`.
- Produces:
  - `ProviderDescriptor(String id, String displayName, int version, String iconAsset, List<Field> fields)`.
  - `Configuration(String providerId, Map<String,String> capabilities, Map<String,String> settings, int maxConcurrentWorkers, long registrationTimeoutMs, TestSandbox testSandbox)`.
    - A null `testSandbox` becomes `TestSandbox.DEFAULT`.
    - Unknown JSON fields such as `runnerProfile` and `profileVersion` are ignored.
    - `requireCapabilities` stays here for now, with the message `"UNSATISFIABLE_POOL_CAPABILITIES: the pool cannot satisfy " + unmet`.
  - `WorkerProvisioningRoutes.Binding(String providerId, Map<String,String> capabilities, TestSandbox testSandbox, Map<String,String> settings, int maxConcurrentWorkers, Long registrationTimeoutMs, long expectedRevision, Integer maxSlotsPerWorker)`.
  - `static Configuration configuration(WorkerProvisionerRegistry providers, Binding binding, Map<String,String> capabilities)`.
  - `static void validatePoolCapabilities(Map<String,String> declared, TestSandbox sandbox)`. It throws `IllegalArgumentException` with these messages:
    - `"jdk and citrus.workspace.* are reported by the worker image; remove <key>"`,
    - `"Turn on Docker for tests to declare docker"`,
    - `"Declare docker when Docker for tests is on"`,
    - `"docker must be true"`,
    - `"memoryMb=<n> exceeds the test sandbox memory (<m> MB)"`.

    It also runs `CapabilityMatcher.validateCapabilities`.

- [ ] **Step 1: Write the failing tests**
  - **`WorkerProvisioningRoutesIT.savesCapabilitiesAndSandboxAsANewRevision`.** PUT `/api/v1/agent-pools/{id}/provisioning` with `"capabilities":{"os":"linux","docker":"true"},"testSandbox":{"docker":"isolated"}`. Assert that GET returns `configuration.capabilities == {os:linux, docker:true}`, `configuration.testSandbox.network == "outbound"` and `revision == previous + 1`. Also assert that the pool summary's `capabilities` equals the same map.
  - **`WorkerProvisioningRoutesIT.rejectsInconsistentDockerSettings`.** `docker` declared with sandbox `off` gives 400 with `Turn on Docker for tests to declare docker`. Sandbox `isolated` without `docker` gives 400 with `Declare docker when Docker for tests is on`. Declaring `jdk` gives 400 containing `reported by the worker image`. Declaring `memoryMb=8192` with sandbox 4096 gives 400 containing `exceeds the test sandbox memory`.
  - **`WorkerProvisioningRoutesIT.refusesCapabilityChangeOutsideProvisioning`.** PUT `/api/v1/agent-pools/{id}` on an on-demand pool with different `capabilities` gives 400 with `Edit an on-demand pool's capabilities in its provisioning settings`. The same PUT with unchanged capabilities and a new display name succeeds.
  - **`WorkerProvisioningRoutesIT.providerCatalogueHasNoRunnerProfiles`.** GET `/api/v1/provisioning/providers` returns no `profiles` key.
  - **`SessionCoordinatorTest.readsRevisionStoredBeforeTheUpgrade`.** Deserialize this JSON with `DistributionJson.fromJson(…, Configuration.class)`:

    ```
    {"providerId":"github-actions","runnerProfile":"linux-jdk21","profileVersion":2,"capabilities":{"os":"linux","jdk":"21","citrus.workspace.v1":"true"},"settings":{"maxSlotsPerWorker":"2"},"maxConcurrentWorkers":3,"registrationTimeoutMs":600000}
    ```

    Assert that `testSandbox()` equals `TestSandbox.DEFAULT`, `maxSlotsPerWorker()` is 2 and `capabilities()` still holds `jdk=21`.
  - **Message updates.** Update the expected message in `SessionCoordinatorTest:3715` and `WorkerProvisioningServiceTest:98,103` to `UNSATISFIABLE_POOL_CAPABILITIES: the pool cannot satisfy gpu=required (missing)`.

- [ ] **Step 2: Run the tests to confirm they fail**

  Run: `./mvnw verify -pl tools/citrus-test-distribution-coordinator -am -Dtest='SessionCoordinatorTest,WorkerProvisioningServiceTest' -Dit.test=WorkerProvisioningRoutesIT -Dsurefire.failIfNoSpecifiedTests=false`

  Expected: compile or assertion failures in the new tests.

- [ ] **Step 3: Implement the change**
  - Remove profiles from the SPI, the GitHub provisioner and `FakeWorkerProvisioner`.
  - Reshape `Configuration` and `Binding`.
  - `configuration(...)` calls `validatePoolCapabilities(capabilities, sandbox)` and copies `capabilities` and `binding.testSandbox()` into the `Configuration`. The `maxSlotsPerWorker` handling stays as it is.
  - **Provisioning PUT route.** It passes `binding.capabilities()`, or the pool's current capabilities when that is null. A client that predates this change then keeps the pool's capabilities instead of clearing them.
  - **Create route.** Use `request.provisioning().capabilities()` when it is not null, otherwise `request.capabilities()`. Pass the same map to `createManagedPool`.
  - **`configurePool`.** After the store call, update the pool record's capabilities to `binding.capabilities()` with `pools.update(previous, previous.displayName(), binding.capabilities(), previous.splitAheadWorkers(), previous.maxSlotsPerWorker(), now())`.
  - **`updateAgentPool`.** When `previous.provisioningRevision() != null && capabilities != null && !capabilities.equals(previous.capabilities())`, throw `IllegalArgumentException("Edit an on-demand pool's capabilities in its provisioning settings")`.
  - **Non-admin GET view.** Add `"capabilities"` and `"testSandbox"`.
  - Update every `new Configuration(...)` call in the tests to the new arity.

- [ ] **Step 4: Run the tests to confirm they pass**

  Same command, plus `./mvnw test -pl tools/citrus-test-distribution-provisioner-github-actions,tools/citrus-test-distribution-provisioning-spi`.

  Expected: PASS.

- [ ] **Step 5: Commit**

  `git commit -m "feat(ctd): use pool capabilities instead of provider runner profiles"`

---

### Task 4: Built-in capabilities learned from registered workers

**Files:**
- Create: `tools/citrus-test-distribution-coordinator/src/main/resources/org/citrusframework/distribution/migration/V20__revision_observed_capabilities.sql`, with the line `ALTER TABLE dist_worker_pool_revisions ADD COLUMN observed_capabilities_json ${longTextType};`
- Create: `COORD/migration/V21__pool_capabilities_from_revisions.java`, following the pattern of `V15__backfill_maven_submission`.
- Modify: `COORD/store/JdbcWorkerReservationStore.java`. Changes `Placement` (line 123) and the `placement(...)` query (line 131), and the code around `register` (lines 700–750) and demand matching (line 559).
- Modify: `COORD/coordinator/SessionCoordinator.java:498`
- Test: `…/store/JdbcDistributionStoreTest.java`, `…/store/JdbcDistributionStorePostgresIT.java`, `…/coordinator/ProvisionedWorkerRegistrationIT.java`, `…/coordinator/WorkerProvisioningServiceTest.java`

**Interfaces:**
- Consumes (Task 2): `CapabilityMatcher.matchesManaged` and `builtIns`.
- Produces:
  - `Placement(String sessionId, String launcherId, long leaseUntil, boolean closed, Configuration config, ManagedSessionReceipt receipt, Map<String,String> observedCapabilities)`. The new map is empty when the column is null.
  - `Placement.requireCapabilities(Collection<Map<String,String>> groups)`, which moves here from `Configuration` with the message `"UNSATISFIABLE_POOL_CAPABILITIES: pool revision <n> cannot satisfy " + unmet`.
  - `Placement.satisfies(Map<String,String> requirements)`. When `observedCapabilities` is empty it passes `null` as the observed argument, so built-in keys are skipped.

- [ ] **Step 1: Write the failing tests**
  - **`JdbcDistributionStoreTest.copiesOnDemandRevisionCapabilitiesToPoolsOnHsql`** and the matching **`…OnPostgres`** in `JdbcDistributionStorePostgresIT`. Both call a shared static `verifyRevisionCapabilitiesCopied(url, user, password)` that does the following:
    - Migrates to V19.
    - Inserts an on-demand pool with `capabilities_json='{}'` and revision JSON capabilities `{os:linux, jdk:21, citrus.workspace.v1:true, team:payments}`.
    - Inserts an independent pool with `{gpu:true}`.
    - Migrates to the latest version.
    - Asserts the on-demand pool has `{os:linux, team:payments}`, the independent pool is unchanged and `observed_capabilities_json` is null.
  - **`WorkerProvisioningServiceTest.skipsBuiltInRequirementsUntilAWorkerRegistered`.** A placement on a new revision with declared `{docker:true}` and no observed values accepts groups `[{docker:true, jdk:21}]`. Once the observed values are `{jdk:21}`, `requireCapabilities([{jdk:25}])` throws a message starting `UNSATISFIABLE_POOL_CAPABILITIES: pool revision`.
  - **`ProvisionedWorkerRegistrationIT.registrationRecordsBuiltInCapabilities`.** After a worker registers with `jdk=21` and `citrus.workspace.v1=true`, `store.workerReservations().placement(session).observedCapabilities()` equals exactly those two entries.
  - **`ProvisionedWorkerRegistrationIT.firstWorkerWithWrongJdkFailsOnlyItsSession`.** The session's accepted demand requires `jdk=25`, and the first worker registers with `jdk=21`. Assert:
    - the session placement is `FAILED` with `failure_reason='UNSATISFIABLE_POOL_CAPABILITIES'`,
    - the revision is **not** `suspended`,
    - the worker's registration is refused and its reservation cancelled, as on the mismatch path.
  - **`ProvisionedWorkerRegistrationIT.workerWithoutDockerOnDockerRevisionIsRejected`.** The revision declares `docker=true` and the worker advertises no `docker`. Assert registration is rejected and the revision becomes `suspended=TRUE`, which is the existing behaviour.
  - **`JdbcDistributionStoreTest.recordsObservedCapabilitiesOnHsql`** and **`JdbcDistributionStorePostgresIT.recordsObservedCapabilitiesOnPostgres`.** Both call a shared static `verifyObservedCapabilities(store)` that registers a worker through `store.workerReservations().register(...)`. It asserts the stored built-in capabilities, then the session failure for a built-in mismatch with the revision not suspended. This runs the new SQL on both databases.
  - **Message updates.** Change the three expectations updated in Task 3 to `UNSATISFIABLE_POOL_CAPABILITIES: pool revision 1 cannot satisfy gpu=required (missing)`.

- [ ] **Step 2: Run the tests to confirm they fail**

  Run: `./mvnw verify -pl tools/citrus-test-distribution-coordinator -Dtest='JdbcDistributionStoreTest,WorkerProvisioningServiceTest,SessionCoordinatorTest' -Dit.test='ProvisionedWorkerRegistrationIT,JdbcDistributionStorePostgresIT' -Dsurefire.failIfNoSpecifiedTests=false`

  Expected: FAIL, with the migration missing and `observedCapabilities` undefined.

- [ ] **Step 3: Implement**
  - **Migrations.** Add the SQL and Java migrations. The Java migration reads `configuration_json` with `DistributionJson`, removes built-in keys and writes `dist_agent_pools.capabilities_json` for pools whose `provisioning_revision` is not null.
  - **`placement(...)`.** Select `c.observed_capabilities_json` as well.
  - **`register`.** After the existing declared-capability check passes:
    1. Store `CapabilityMatcher.builtIns(worker.capabilities())` in `observed_capabilities_json` for that pool and revision.
    2. Re-read this session's demand groups.
    3. If any group fails `Placement.satisfies` with the new observed values, handle it like the mismatch branch at lines 714–737: evidence `REGISTRATION_REJECTED`, cancel the reservation, set this session to `FAILED` with `UNSATISFIABLE_POOL_CAPABILITIES`, then `return null`. Do not suspend the revision and do not touch other sessions.
  - **Call sites.** Replace `placement.config().requireCapabilities(...)` (SessionCoordinator:498) with `placement.requireCapabilities(...)`. Replace `CapabilityMatcher.matches(g.requirements(), placement.config().capabilities())` (store:559) with `placement.satisfies(g.requirements())`.

- [ ] **Step 4: Run the tests to confirm they pass**

  Same command. Expected: PASS on HSQLDB and PostgreSQL.

- [ ] **Step 5: Commit**

  `git commit -m "feat(ctd): learn built-in capabilities from registered workers"`

---

### Task 5: Receipt carries the sandbox and labels; longer registration window

**Files:**
- Modify: `COORD/coordinator/SessionCoordinator.java:1493-1512` (`exchangeWorkerIdentity`)
- Modify: `COORD/coordinator/DistributionCoordinatorConfig.java`, following the pattern of `poolDriftGraceMs`.
- Modify: `PROTO/config/DistributionSettings.java`, for the property constants.
- Test: `…/coordinator/ProvisionedWorkerRegistrationIT.java`, `…/coordinator/SessionCoordinatorTest.java`

**Interfaces:**
- Consumes (Task 3): `Configuration.testSandbox()`, `capabilities()` and `JdbcWorkerReservationStore.configuration(pool, revision)`.
- Produces:
  - `Map<String,Object> exchangeWorkerIdentity(...)`, with the receipt keys:
    - `sessionId`,
    - `registrationCredential`,
    - `maxSlotsPerWorker` (still a string),
    - `testSandbox` (a `TestSandbox` object),
    - `labels` (`Map<String,String>` from `CapabilityMatcher.labels`).
  - `DistributionCoordinatorConfig.testDockerRegistrationWindowMs()`, default `180_000`. The property is `citrus.test.distribution.coordinator.testDockerRegistrationWindowMs` and the environment variable `CITRUS_DIST_COORDINATOR_TEST_DOCKER_REGISTRATION_WINDOW_MS`.

- [ ] **Step 1: Write the failing tests**
  - **`ProvisionedWorkerRegistrationIT.receiptCarriesSandboxAndLabels`.** The revision has capabilities `{os:linux, docker:true, team:payments}` and sandbox `isolated`. Assert the identity response JSON has `testSandbox.docker == "isolated"`, `testSandbox.network == "outbound"`, `labels == {team: payments}` and `maxSlotsPerWorker == "1"`.
  - **`SessionCoordinatorTest.registrationWindowFollowsTheSandbox`.** With a fake clock at `now` and the sign-in token expiring at `now + 600_000`:
    - an `isolated` revision authorizes registration until `now + 180_000`,
    - an `off` revision until `now + 60_000`,
    - a token expiring at `now + 90_000` caps the isolated case at `now + 90_000`.

    Read the stored `registration_expires_at` through the store.

- [ ] **Step 2: Run the tests to confirm they fail**

  Run: `./mvnw verify -pl tools/citrus-test-distribution-coordinator -Dtest=SessionCoordinatorTest -Dit.test=ProvisionedWorkerRegistrationIT -Dsurefire.failIfNoSpecifiedTests=false`

  Expected: FAIL.

- [ ] **Step 3: Implement**
  - Look up the revision with `ledger.configuration(slot.reservation().poolId(), slot.reservation().configurationRevision())`.
  - Compute the window as `config.testSandbox().dockerEnabled() ? this.config.testDockerRegistrationWindowMs() : 60_000`, and pass `Math.min(now + window, identity.expiresAt().toEpochMilli())`.
  - Return a `LinkedHashMap<String,Object>`.
  - Change the verticle handler's type to match.

- [ ] **Step 4: Run the tests to confirm they pass**

  Same command. Expected: PASS.

- [ ] **Step 5: Commit**

  `git commit -m "feat(ctd): send test sandbox and labels in the worker identity receipt"`

---

### Task 6: Launcher: module requirements and marked modules

**Files:**
- Modify: `tools/citrus-test-distribution/src/main/java/org/citrusframework/distribution/junit/DistributedLauncher.java:149-153` (right after `DiscoveredWorkExtractor.extract`) and `:882` (`requireCapability`)
- Modify: root `pom.xml`. Add an empty `<citrus.test.distribution.requires/>` next to line 181, and forward it in both `systemPropertyVariables` blocks (lines 1726–1730 and 1749–1753).
- Modify: `connectors/citrus-testcontainers/pom.xml` and every other module that Step 5 finds, adding `<citrus.test.distribution.requires>docker</citrus.test.distribution.requires>`.
- Modify: `tools/citrus-test-distribution/docker/provision-pool.py:17-23,59-63`. Add `"docker": "true"` to `POOL_CAPABILITIES`. When the existing pool lacks `docker`, PUT the existing capabilities merged with `docker`, instead of only filling an empty map.
- Test: `tools/citrus-test-distribution/src/test/java/org/citrusframework/distribution/junit/DistributedLauncherTest.java`

**Interfaces:**
- Consumes (Task 2): `DistributionSettings.REQUIRES_PROPERTY`, `REQUIRES_ENV` and `parseRequires`.
- Produces: `private static WorkUnitSpec requireCapabilities(WorkUnitSpec unit, Map<String,String> required)`. It replaces `requireCapability`, and the Quarkus call becomes `requireCapabilities(unit, Map.of(QuarkusWorkspace.CAPABILITY, "true"))`. It uses `putIfAbsent`, so a test's own `@AgentRequirement` value wins.

- [ ] **Step 1: Write the failing tests in `DistributedLauncherTest`**
  - **`moduleRequirementIsAddedToEveryRemoteUnit`.** With `System.setProperty("citrus.test.distribution.requires", "docker")`, every submitted `WorkUnitSpec.requiredCapabilities()` contains `docker=true`. Local-only units don't.
  - **`moduleRequirementDisablesColdLocalPlacement`.** Use the existing cold-placement fixture: a single short unit and no history. With the property set, the unit is submitted remotely. Without it, it runs locally as today.
  - **`unsatisfiableModuleRequirementFailsTheBuildWithTheCoordinatorMessage`.** Set `coordinator.submissionError = "UNSATISFIABLE_POOL_CAPABILITIES: pool revision 3 cannot satisfy docker=true (missing)"`. The thrown `IllegalStateException` message contains `docker=true (missing)`.

  Clear the property in `@AfterEach`.

- [ ] **Step 2: Run the tests to confirm they fail**

  Run: `./mvnw test -pl tools/citrus-test-distribution -Dtest=DistributedLauncherTest`

  Expected: the first two fail.

- [ ] **Step 3: Implement**

  Right after `extract(...)`, rebuild `discovered` with each remote unit mapped through `requireCapabilities(unit, DistributionSettings.parseRequires(setting(REQUIRES_PROPERTY, REQUIRES_ENV)))`. Use the same `setting` helper used for `FORK_PROPERTY`, and keep `hasRemoteOnlyUnits` and `durationEligibleKeys`.

- [ ] **Step 4: Run the tests to confirm they pass**

  Same command. Expected: PASS.

- [ ] **Step 5: Find and mark the Docker modules**

  Run: `grep -rl --include=pom.xml -e testcontainers -e 'docker-java' . | grep -v -e /target/ -e '^./pom.xml' -e '^./tools/'`

  Expected today: `connectors/citrus-sql`, `connectors/citrus-testcontainers`, `endpoints/citrus-camel`, `utils/citrus-test-support` and `validation/citrus-validation-groovy`.
  - For each module, check whether its own tests start containers: `grep -rl -e '@Testcontainers' -e 'GenericContainer' -e 'testcontainers' <module>/src/test`.
  - Mark the modules where they do.
  - For a module with only a few such classes, prefer `@AgentRequirement(key = "docker")` on those classes over the module property.
  - Record the list in the commit message.

- [ ] **Step 6: Commit**

  `git commit -m "feat(ctd): let a module require worker capabilities; mark Docker test modules"`

---

### Task 7: Worker: bootstrap fields and measured hosted capabilities

**Files:**
- Modify: `WORKER/DistributionWorkerConfig.java:44-53` (`Hosted`) and `:107-118` (hosted capabilities)
- Test: `tools/citrus-test-distribution-worker/src/test/java/org/citrusframework/distribution/worker/DistributionWorkerConfigTest.java`

**Interfaces:**
- Consumes (Task 2): `TestSandbox`, `DistributionSettings.detectHostCapabilities`.
- Produces:
  - `record Hosted(String reservationId, String sessionId, String registrationCredential, String reconnectSecret, String poolId, String keyId, String poolSecret, String image, Path exchange, TestSandbox testSandbox, Map<String,String> labels)`. Null becomes `TestSandbox.DEFAULT` or `Map.of()`.
  - `static Map<String,String> hostedCapabilities(Hosted hosted)` returns:
    - `detectHostCapabilities("")`, with `memoryMb` replaced by `hosted.testSandbox().memoryMb()`,
    - plus `jdk`, `citrus.workspace.v1`, `citrus.workspace.quarkus.v1`, `citrus.workspace.jvm-options.v1` and `citrus.workspace.jvm-layout.v1`, all as today,
    - plus `hosted.labels()`.

    It never contains `docker`.

- [ ] **Step 1: Write the failing tests**
  - **`bootstrapWithoutSandboxUsesTodaysLimits`.** A bootstrap JSON without `testSandbox` or `labels` gives `hosted().testSandbox() == TestSandbox.DEFAULT` and `labels().isEmpty()`.
  - **`hostedWorkerAdvertisesMeasuredValuesAndLabels`.** A bootstrap with `"testSandbox":{"memoryMb":6144},"labels":{"team":"payments"}` gives capabilities containing:
    - `os`,
    - `arch`,
    - `cpuCores` equal to `Runtime.getRuntime().availableProcessors()`,
    - `memoryMb=6144`,
    - `team=payments`,
    - `jdk`.

    It contains no key `docker`.

- [ ] **Step 2: Run the tests to confirm they fail**

  Run: `./mvnw test -pl tools/citrus-test-distribution-worker -am -Dtest=DistributionWorkerConfigTest -Dsurefire.failIfNoSpecifiedTests=false`

  Expected: FAIL.

- [ ] **Step 3: Implement the record fields and `hostedCapabilities`, and use it in place of the fixed `Map.of(...)`**

- [ ] **Step 4: Run the tests to confirm they pass**

  Same command. Expected: PASS.

- [ ] **Step 5: Commit**

  `git commit -m "feat(ctd): hosted workers report measured capabilities and pool labels"`

---

### Task 8: Hosted sandbox: private network and test Docker lifecycle

**Files:**
- Create: `WORKER/HostedSandbox.java`
- Modify: `tools/citrus-test-distribution/docker/Dockerfile:45-66`, adding the stage, apt packages, user and `ctd-test-docker` launcher from *Test Docker values*
- Modify: `tools/citrus-test-distribution/docker/worker-entrypoint.sh:60-104`
- Modify: `tools/citrus-test-distribution/docker/tests/worker-slots.sh`
- Test: `…/worker/HostedSandboxTest.java` (new)

**Interfaces:**
- Consumes:
  - Global Constraints, *Test Docker values*: `ENGINE_FLAGS`, `DAEMON_SOCKET`, the rootless UID and the health-check recipe.
  - Task 7: `Hosted`.
- Produces:

```java
final class HostedSandbox {
    static final String TEST_DOCKER_ALIAS = "test-docker";
    static final int TEST_DOCKER_PORT = 2375;
    static final String WORK_ROOT = "/ctd-work";
    static final List<String> ENGINE_FLAGS = /* Test Docker values */;
    static final String DAEMON_SOCKET = "/home/rootless/run/docker.sock";
    interface Docker { int run(List<String> command, Duration timeout) throws IOException, InterruptedException; }
    HostedSandbox(String reservationId, String image, TestSandbox settings, Path exchange, Docker docker);
    TestSandbox settings();
    String network();          // "ctd-" + reservationId, or null when network is "none"
    String testDockerName();   // "ctd-test-docker-" + reservationId
    Path workRoot();           // exchange.resolve("test-work"), mounted at WORK_ROOT
    static List<String> testDockerCommand(String name, String network, String image, Path workRoot, TestSandbox settings);
    void start() throws IOException;      // idempotent; throws Unavailable when the health check fails
    boolean testDockerHealthy();          // docker exec <name> docker -H tcp://localhost:2375 version, 10 s timeout
    void remove();                        // rm -f container, rm volume, rm network; ignores "not found"
    static HostedSandbox fromBootstrap(Path bootstrap);   // reads Hosted via DistributionJson, uses ProcessBuilder docker
    public static void main(String[] args);               // "start" | "remove"; exit 0, or 3 on Unavailable
    static final class Unavailable extends RuntimeException { Unavailable(String message); }
}
```

- [ ] **Step 1: Write the failing tests in `HostedSandboxTest`, using a recording fake `Docker`**
  - **`offAndNoNetworkStartsNothing`.** `TestSandbox.DEFAULT` makes `start()` issue no commands, and `network()` returns null.
  - **`outboundWithoutDockerCreatesOnlyTheNetwork`.** `start()` issues exactly `docker network create ctd-<id>`.
  - **`isolatedStartsTestDockerThenChecksHealth`.** The commands run in this order: network create, `docker run -d --name ctd-test-docker-<id> --network ctd-<id> --network-alias test-docker …`, the health-check exec commands. The `docker run` list:
    - contains every flag in `ENGINE_FLAGS`,
    - contains `--memory=<dockerMemoryMb>m`,
    - contains `--mount type=bind,src=<exchange>/test-work,dst=/ctd-work`,
    - contains `--user=<rootless uid>:<rootless uid>`,
    - does not contain `--privileged`, any `--cap-add`, `/var/run/docker.sock`, `-p` or `--publish`. The daemon is reachable only on the private network.
  - **`secondStartReusesTheRunningTestDocker`.** The fake returns the Docker "already exists" exit for `network create` and `docker run --name`. `start()` still runs the health check and succeeds.
  - **`failedHealthCheckThrowsUnavailable`.** The health exec returns 1 until the deadline, measured with an injectable clock. `start()` throws `Unavailable` whose message names the container.
  - **`engineFlagsStayWithinTheApprovedList`.** Every entry of `ENGINE_FLAGS` is one of these five: `--security-opt=seccomp=unconfined`, `--security-opt=apparmor=unconfined`, `--security-opt=systempaths=unconfined`, `--device=/dev/fuse`, `--device=/dev/net/tun`.

- [ ] **Step 2: Run the tests to confirm they fail**

  Run: `./mvnw test -pl tools/citrus-test-distribution-worker -Dtest=HostedSandboxTest`

  Expected: compile failure.

- [ ] **Step 3: Implement `HostedSandbox`**

  Use the health-check recipe from *Test Docker values*: `docker version`, then import the static `docker-init` as `ctd-health` and `docker run --rm --network=none ctd-health /docker-init --version`. Poll every 500 ms until 150 s have passed, which leaves room inside the 180 s window.

- [ ] **Step 4: Run the tests to confirm they pass**

  Same command. Expected: PASS.

- [ ] **Step 5: Extend `docker/tests/worker-slots.sh`**
  - Make the stub `java` append its main class or `-jar` to a log.
  - Add these cases:
    - **Hosted, one slot:** the log reads `HostedSandbox start`, `-jar`, `HostedSandbox remove`, in that order.
    - **Hosted, two slots:** `start` comes before both slot JVMs, and `remove` comes after both exit.
    - **Failing `start`:** the stub exits 3. The entrypoint exits 3 and no slot JVM starts.

  Run: `bash tools/citrus-test-distribution/docker/tests/worker-slots.sh`

  Expected: FAIL.

- [ ] **Step 6: Change the entrypoint**

  In the hosted path:
  1. Run `java "${java_opts[@]}" -cp '/opt/citrus/worker/citrus-test-distribution-worker.jar:/opt/citrus/worker/lib/*' org.citrusframework.distribution.worker.HostedSandbox start || exit 3`.
  2. Run the slot JVMs as children for one slot too, replacing `exec`.
  3. After they exit, and in the `TERM`/`INT` trap, run `HostedSandbox remove`.
  4. Keep the slots' exit status.

  Re-run `worker-slots.sh`. Expected: PASS.

- [ ] **Step 7: Add the rootless engine to the image**
  - Add `FROM docker:29.9.2-dind-rootless AS docker-rootless`.
  - Copy `dockerd`, `rootlesskit`, `runc`, `containerd-shim-runc-v2`, `docker-init` and `docker-proxy` into `/usr/local/bin`, and add the `ctd-test-docker` launcher.
  - Install the extra apt packages in the existing `apt-get` layer.
  - Create the rootless user with its subuid and subgid range.

  Run: `docker build -f tools/citrus-test-distribution/docker/Dockerfile --target worker -t ctd-worker:local .`, then:

  `docker run --rm --entrypoint dockerd ctd-worker:local --version`

  Expected: the build succeeds and the second command prints `Docker version 29.9.2`.

- [ ] **Step 8: Commit**

  `git commit -m "feat(ctd): start a rootless test Docker for hosted workers"`

---

### Task 9: Hosted partitions use the sandbox settings and the test Docker

**Files:**
- Modify: `WORKER/HostedPartitionRunner.java:46-66` (constructor, `command`, `startExecutor`) and `:73-151` (`execute`)
- Modify: `WORKER/DistributionWorkerClient.java:164-166` (construction), `:385-391` (registration payload) and `:613-640` (execution)
- Modify: `WORKER/DistributionWorkerMain.java:150-175`
- Test: `…/worker/HostedPartitionRunnerTest.java`, `…/worker/DistributionWorkerClientTest.java`, `…/worker/DistributionWorkerMainTest.java`; `tools/citrus-test-distribution-coordinator/src/test/java/org/citrusframework/distribution/coordinator/ProvisionedWorkerRegistrationIT.java`

**Interfaces:**
- Consumes (Task 8): `HostedSandbox`, its constants and `Unavailable`.
- Produces:
  - `HostedPartitionRunner(Path exchange, String image, WorkerFileCache cache, PartitionBlobs blobs, HostedSandbox sandbox)`, plus a package-private overload that adds `LongSupplier usableDiskBytes` for tests.
  - `static final long MIN_FREE_DISK_MB = 2048`.
  - `static List<String> command(String name, String image, Path input, Path output, TestSandbox settings, String network, Path work)`. `network` is null for `none`, and `work` is null unless Docker is on.
  - `DistributionWorkerClient.onSandboxLost(Runnable)` and `boolean sandboxLost()`.
  - Worker exit status 3 when the sandbox is lost.

- [ ] **Step 1: Write the failing tests in `HostedPartitionRunnerTest`**
  - **`defaultSettingsReproduceTodaysCommand`.** `command(n, img, in, out, TestSandbox.DEFAULT, null, null)` equals the list the current `command(n, img, in, out)` returns, copied literally into the test.
  - **`settingsChangeOnlyTheirOwnFlags`.** With `memoryMb=6144, pidsLimit=1024, tmpMb=4096, network=outbound` and network `ctd-r1`, the command contains `--memory=6144m`, `--pids-limit=1024`, `size=4096m` in the `/tmp` tmpfs and `--network=ctd-r1`.
  - **`safetyFloorHoldsForEverySetting`.** Run this for each combination of docker ∈ {off, isolated} × network ∈ {none, outbound} × {min, max} of every numeric range. The command contains `--user=10002:10002`, `--cap-drop=ALL`, `--security-opt=no-new-privileges`, `--read-only` and `--pull=never`. It contains no `--privileged`, `--cap-add`, `/var/run/docker.sock` or `bootstrap.json`.
  - **`isolatedDockerPointsTestsAtTheTestDocker`.** With Docker on and work `/x/test-work/n`, the command contains:
    - `--env DOCKER_HOST=tcp://test-docker:2375`,
    - `--env TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=<DAEMON_SOCKET>`. Ryuk stays on; the cleanup between partitions is the safety net if a run leaves containers behind.
    - `--mount type=bind,src=/x/test-work/n,dst=/ctd-work/n`,
    - `--workdir=/ctd-work/n`,
    - `--env TMPDIR=/ctd-work/n/tmp`,
    - `--env JAVA_TOOL_OPTIONS=-Djava.io.tmpdir=/ctd-work/n/tmp`.
  - **`reportsExecutorFailureWhenTestDockerIsHealthy`.** A stub executor exits 1 and the sandbox's `testDockerHealthy()` returns true. `execute` returns `success=false` with `"Isolated executor exited with status 1"` mapped as today, and doesn't throw.
  - **`lostTestDockerThrowsUnavailable`.** The same stub, with `testDockerHealthy()` false, makes `execute` throw `HostedSandbox.Unavailable` with message `Test Docker unavailable`.
  - **`cleansTestDockerBetweenPartitions`.** After `execute` returns on a Docker-on sandbox, the runner called `HostedSandbox.cleanBetweenPartitions()`: the fake `Docker` received its `docker exec` with `--env DOCKER_HOST=unix:///home/rootless/run/docker.sock` that runs `docker rm -f $(docker ps -aq); docker network prune -f; docker volume prune -af`. It did not receive an image prune, which keeps the image cache.
  - **`prunesImagesWhenRunnerDiskIsLow`.** This is the storage cap. Before a Docker-on partition, the usable space of `exchange`'s file store is below `HostedPartitionRunner.MIN_FREE_DISK_MB = 2048`, so the fake `Docker` receives `docker exec <test-docker> docker image prune -af`. The partition then runs once space is above the limit.
  - **`failsClearlyWhenRunnerDiskStaysFull`.** Space is still below the limit after the prune. `execute` returns `success=false` with `Runner disk nearly full (<n> MB free after removing test images); the runner cannot hold this partition's test images` and doesn't start the executor.

- [ ] **Step 2: Write the failing tests in `DistributionWorkerClientTest` and `DistributionWorkerMainTest`**
  - **`advertisesDockerOnlyWhenTestDockerIsHealthy`.** With a hosted sandbox set to Docker on, the register payload contains `docker=true` when the fake health returns true. When it returns false, no register message is sent and `sandboxLost()` is true.
  - **`lostTestDockerSendsNoResultAndStops`.** When the runner throws `Unavailable`, no `PARTITION_COMPLETED` message is sent, nothing is written to the result outbox and the `onSandboxLost` callback runs once.
  - **`exitsWithStatusThreeWhenSandboxIsLost`** (`DistributionWorkerMainTest`).

- [ ] **Step 3: Write the failing integration test**

  `ProvisionedWorkerRegistrationIT.partitionOfAWorkerThatLeavesIsRequeued`: a registered hosted worker takes a partition and then closes its WebSocket without a result. The partition is requeued with the reason `Worker disconnected during execution`, and its `retriesUsed` goes up by one.

- [ ] **Step 4: Run the tests to confirm they fail**

  Run: `./mvnw verify -pl tools/citrus-test-distribution-worker,tools/citrus-test-distribution-coordinator -Dtest='HostedPartitionRunnerTest,DistributionWorkerClientTest,DistributionWorkerMainTest' -Dit.test=ProvisionedWorkerRegistrationIT -Dsurefire.failIfNoSpecifiedTests=false`

  Expected: the new tests fail. The integration test may already pass, which confirms the existing requeue path.

- [ ] **Step 5: Implement**
  - **Client construction.** The client builds `HostedSandbox.fromBootstrap` when hosted and passes it to `HostedPartitionRunner`.
  - **Registration.** Registration capabilities are `config.capabilities()` plus `docker=true` when `sandbox.settings().dockerEnabled() && sandbox.testDockerHealthy()`. When Docker is on and unhealthy, mark the sandbox as lost and don't register.
  - **`execute`:**
    - When Docker is on, check `Files.getFileStore(exchange).getUsableSpace()` against `MIN_FREE_DISK_MB` before preparing inputs. Prune and fail as the two disk tests describe, reading the usable space through an injectable `LongSupplier`.
    - When Docker is on, create the partition's work folder only through `HostedSandbox.createPartitionWorkDir(name)` (Task 8). It refuses an existing entry or link, so test code cannot point it elsewhere. Use an unpredictable folder name (the partition name plus a random suffix). Never create, resolve or delete paths under `test-work` any other way.
    - When Docker is on, check `testDockerHealthy()` after every attempt (success or not) and when the clean fails, and throw `Unavailable` if it fails. `success` means the run completed, not that its tests passed. Docker for tests runs one partition per worker.
    - In `finally`, remove the executor container first, then clean the test Docker as in the test. Then delete the work folder. Its contents may belong to the executor (10002), the test Docker (10003) or inner-container sub-UIDs (200000+), all mapped into the rootless user namespace. So empty it through the test Docker (`docker exec <test-docker> rootlesskit find -P /ctd-work/<n> -mindepth 1 -delete`, as argv), then remove the empty `<n>` as the supervisor. Log only when data remains; it never fails the partition.
  - **Client execution lambda.** Catch `HostedSandbox.Unavailable`: log `Test Docker unavailable; leaving so the coordinator retries the partition elsewhere`, skip the result and outbox, and complete the sandbox-lost callback.
  - **`DistributionWorkerMain`.** Wire `client.onSandboxLost(stop)` and return exit status 3 when `client.sandboxLost()`.

- [ ] **Step 6: Run the tests to confirm they pass**

  Same command. Expected: PASS.

- [ ] **Step 7: Commit**

  `git commit -m "feat(ctd): run hosted partitions with pool sandbox settings and the test Docker"`

---

### Task 10: Hosted sandbox verification on the real worker image

This replaces the spike with maintained checks that run the product code and image. Run locally, they need Docker. On a GitHub-hosted runner, they are the evidence that rootless Docker works within the approved flags and that test code cannot reach the worker's secrets.

**Files:**
- Create: `tools/citrus-test-distribution-worker/src/test/java/org/citrusframework/distribution/worker/HostedSandboxIT.java`
- Create: `.github/workflows/ctd-hosted-sandbox.yml`
- Modify: `docs/superpowers/specs/2026-12-11-hosted-worker-test-docker-design.md`, replacing the spike section under *Verification*

**Interfaces:**
- Consumes (Tasks 8 and 9): `HostedSandbox` (real `ProcessBuilder` Docker), `HostedPartitionRunner.command(...)`, the worker image built with `--target worker`.
- Produces: the result lines below, as the record a reviewer reads.

- [ ] **Step 1: Write `HostedSandboxIT`**

  It is gated with `@EnabledIfEnvironmentVariable(named = "CTD_TEST_WORKER_IMAGE", matches = ".+")` on Linux, following `ProvisionedWorkerRegistrationIT`. It uses a fresh reservation id per test and calls `remove()` in `@AfterEach`. Every test prints one `CTD-VERIFY <name>=<value>` line.
  - **`testDockerStartsWithinTheApprovedFlags`.** It runs `start()` and asserts that `testDockerHealthy()` is true. It prints `cold_start_ms` and `engine_flags`. Then it reads the test Docker's `HostConfig` with `docker inspect`. It asserts there is no `Privileged`, no `CapAdd` and no port binding, and that `SecurityOpt` and `Devices` match `ENGINE_FLAGS` exactly.
  - **`secondStartReusesTheTestDocker`.** Two `HostedSandbox` objects for the same reservation both start, and `docker ps` shows one test Docker.
  - **`executorReachesOnlyTheTestDocker`.** A container built from `HostedPartitionRunner.command(...)` with Docker on, its entrypoint overridden to `docker`, does three things:
    - runs `docker version` against `DOCKER_HOST`,
    - runs `docker run --rm --pull=never --network=none ctd-health /docker-init --version`,
    - fails to find `/var/run/docker.sock`.
  - **`testCodeCannotReachTheWorkersSecrets`.** It writes a random canary into `<exchange>/bootstrap.json`. From the executor it asks the test Docker for `docker run --privileged --pid=host -v /:/host ctd-health`. That container lists `/host` and greps `/proc/*/environ` for the canary. It also reads `/host` + the exchange path. The test asserts three things:
    - the probe ran (an end marker is present),
    - the canary is found nowhere,
    - `/host/var/run/docker.sock` does not exist.

    A probe that did not run fails the test, which counts as a failure, never as "blocked".
  - **`testcontainersModuleRunsInTheExecutor`.** This test is also gated on `CTD_VERIFY_REPO`, a checkout where `connectors/citrus-testcontainers` is already built and `~/.m2` has been copied under it. It runs `./mvnw -o -B test -pl connectors/citrus-testcontainers -Dtest='StartPostgreSQLTest,ComposeTest'` in an executor container that has the full safety floor and the Docker-on settings. It asserts exit 0 and that more than 0 tests ran with none skipped. It prints one line per test class.

- [ ] **Step 2: Run it locally**

  Run: `docker build -f tools/citrus-test-distribution/docker/Dockerfile --target worker -t ctd-worker:local . && CTD_TEST_WORKER_IMAGE=ctd-worker:local ./mvnw verify -pl tools/citrus-test-distribution-worker -Dit.test=HostedSandboxIT -Dsurefire.failIfNoSpecifiedTests=false`

  Expected on a Linux Docker host: PASS. On Docker Desktop the rootless engine may not start. If it doesn't, record the `CTD-VERIFY` lines and the daemon log in the report; the GitHub-hosted run is the gate.

- [ ] **Step 3: Write `.github/workflows/ctd-hosted-sandbox.yml`**
  - Triggers:
    - `workflow_dispatch`,
    - `pull_request`,
    - `push`, with `paths:` limited to `tools/citrus-test-distribution-worker/**`, `tools/citrus-test-distribution/docker/**` and the workflow file.
  - `permissions: contents: read`, no secrets, no `id-token`.
  - One job on `ubuntu-24.04` with `timeout-minutes: 60`.
  - Steps:
    1. checkout with `persist-credentials: false`,
    2. `setup-java` 21,
    3. build the worker image with `--target worker`,
    4. build `connectors/citrus-testcontainers -am -DskipTests` and copy `~/.m2` into the checkout,
    5. run `HostedSandboxIT` with `CTD_TEST_WORKER_IMAGE` and `CTD_VERIFY_REPO` set,
    6. write every `CTD-VERIFY` line to `$GITHUB_STEP_SUMMARY`.

    On failure it also writes the runner's `kernel.apparmor_restrict_unprivileged_userns` value and the test Docker's log to the summary.

- [ ] **Step 4: Update the design doc**

  Replace the spike item under *Verification* with this task, and change the "measured in the spike" wording to "measured by the hosted sandbox verification". The design keeps the rule that anything beyond the approved flags goes back to the author.

- [ ] **Step 5: Commit**

  `git commit -m "test(ctd): verify the hosted sandbox on the real worker image"`

  Pushing, and so the first GitHub-hosted run, waits for the author's OK.

---

### Task 11: Dashboard: capabilities and test sandbox in the provisioning editor

**Files:**
- Modify: `tools/citrus-test-distribution-ui/src/main/resources/META-INF/resources/dist-ui/provisioning/settings.js`
- Modify: `tools/citrus-test-distribution-ui/src/main/resources/META-INF/resources/dist-ui/app.js`, at the calls near lines 2568, 2875 and 2939 and the pool form at lines 2960–3005
- Test: `tools/citrus-test-distribution-ui/tests/unit/provisioning-settings.test.js`

**Interfaces:**
- Consumes (Tasks 3 and 5): the binding JSON fields `capabilities` and `testSandbox`, and the error messages from `validatePoolCapabilities`.
- Produces:
  - `draftBinding(provider, stored = {}, capabilities = {})`, which drops `runnerProfile`. It adds `capabilities` (from `stored.configuration.capabilities`, otherwise the argument) and `testSandbox` (from the stored value, otherwise `{docker:'off', network:'none', memoryMb:4096, pidsLimit:512, tmpMb:3072}`).
  - `editor(state, providers, redraw, check, submit, back, cancel, renderCapabilities)`. `renderCapabilities(binding, reset)` is `app.js`'s `renderCapabilityEditor`, adapted to edit `binding.capabilities`.

- [ ] **Step 1: Write the failing Jest tests**
  - **`replaces the runner profile with capabilities and a test sandbox`.** The editor has no `select[name=runnerProfile]`. It has `select[name="testSandbox.docker"]`, `select[name="testSandbox.network"]` and number inputs `testSandbox.memoryMb`, `testSandbox.dockerMemoryMb`, `testSandbox.pidsLimit` and `testSandbox.tmpMb`, each with the min and max from the global constraints.
  - **`turning Docker on adds the docker capability and forces outbound`.** After a change event setting docker to `isolated`: `binding.capabilities.docker === 'true'`, `binding.testSandbox.network === 'outbound'`, the network select is disabled, and its help text says that tests with Docker always have network access. Turning Docker off removes `docker` from the capabilities.
  - **`restores saved capabilities and sandbox`.** `draftBinding(provider, {configuration:{capabilities:{team:'payments'}, testSandbox:{docker:'off', memoryMb:6144}}})` gives `capabilities.team === 'payments'` and `testSandbox.memoryMb === 6144`.
  - Update the fixture `provider` to drop `profiles`.

- [ ] **Step 2: Run the tests to confirm they fail**

  Run: `cd tools/citrus-test-distribution-ui && npm test -- provisioning-settings`

  Expected: FAIL.

- [ ] **Step 3: Implement**
  - **Provisioning editor.** Add a *Worker capabilities* control in the *Provider connection* fieldset, and a new `<fieldset>` with `<legend>Test sandbox</legend>`. Use the existing `control(...)` helper, so every field gets help and errors.
  - **Error mapping.** Map server errors on `capabilities` and `testSandbox.*` to their fields.
  - **`app.js` create flow.** When the mode is on-demand, the pool form's *Scheduling options* no longer shows *Mandatory capabilities*. Capabilities move to the provisioning editor, seeded from the form draft.
  - **`app.js` edit flow.** On an existing on-demand pool, the *Edit Pool* form shows the capabilities read-only with the hint `Edit in the pool's provisioning settings.`.

- [ ] **Step 4: Run the tests to confirm they pass**

  Run: `npm test`. Expected: all pass. Then run `./mvnw verify -pl tools/citrus-test-distribution-ui`. Expected: PASS.

- [ ] **Step 5: Commit**

  `git commit -m "feat(ctd-ui): edit pool capabilities and the test sandbox with provisioning"`

---

### Task 12: Documentation

**Files:**
- Modify: `tools/citrus-test-distribution-manual/src/main/asciidoc/index.adoc`:
  - `=== Selecting an on-demand worker pool` (line 475),
  - `=== Worker capabilities` (line 1625),
  - the Quarkus paragraph and its roll-back steps (lines 2184–2196).
- Modify: `tools/citrus-test-distribution-manual/src/main/asciidoc/web-ui.adoc:188`, changing the caption from "runner profile" to "capabilities and test sandbox".
- Modify: `tools/citrus-test-distribution/docker/README.md`

- [ ] **Step 1: Write the manual sections**
  1. **Pool capabilities on on-demand pools.** Cover measured values versus labels, and why `jdk` and `citrus.workspace.*` come from the worker image. Say that a new image must be pinned before a newly measured key such as `arch` is declared, because otherwise the revision is suspended.
  2. **Test sandbox settings.** Give a table with the exact defaults and ranges from the global constraints. State the safety floor. Explain that Docker forces outbound, and that the boundary is the build session.
  3. **`citrus.test.distribution.requires`.** Give a Maven example, describe the `@AgentRequirement` alternative, and say that marked tests no longer run "cold" on the Maven host.
  4. **When no pool has a capability.** Quote the `UNSATISFIABLE_POOL_CAPABILITIES: pool revision <n> cannot satisfy docker=true (missing)` message. Tell owners of independent pools to declare `docker` on pools whose workers have Docker, otherwise marked tests wait until the session times out.
  5. **Quarkus.** Replace the `linux-jdk21` revision steps. The capability now comes from the pinned image, so rolling back means pinning the earlier image. The coordinator then learns the image's built-in capabilities from its next registered worker.
  6. **Sizing.** Give the `dockerMemoryMb` default and the disk note: about 14 GB is free on a standard runner, and test images count against it.

- [ ] **Step 2: Update the README**

  Explain the image's rootless engine and the `HostedSandbox start` and `remove` steps in the entrypoint.

- [ ] **Step 3: Build the manual**

  Run: `./mvnw -q package -pl tools/citrus-test-distribution-manual`

  Expected: BUILD SUCCESS, with no AsciiDoc warnings about missing anchors.

- [ ] **Step 4: Commit**

  `git commit -m "docs(ctd): document pool capabilities, the test sandbox and module requirements"`

---

### Task 13: Full verification and the end-to-end run

- [ ] **Step 1: Run the full distribution build**

  Run: `./mvnw clean install -pl tools/citrus-test-distribution-protocol,tools/citrus-test-distribution-provisioning-spi,tools/citrus-test-distribution-provisioner-github-actions,tools/citrus-test-distribution-coordinator,tools/citrus-test-distribution-worker,tools/citrus-test-distribution,tools/citrus-test-distribution-ui,tools/citrus-test-distribution-manual -am`

  Expected: BUILD SUCCESS, including the PostgreSQL integration tests. Then run `bash tools/citrus-test-distribution/docker/tests/worker-slots.sh`. Expected: exit 0.

- [ ] **Step 2: Ask the author before anything outward-facing**

  The end-to-end run needs three things:
  1. pushing this branch,
  2. publishing a worker image through `ctd-worker-image.yml`,
  3. pinning its digest in `ctd-worker.yml` (the only workflow change), and saving the GitHub Actions pool with Docker on in the deployed dashboard.

  Ask: "Push the branch, publish the worker image and switch the GitHub Actions pool to Docker for tests, to run the end-to-end check?" Continue only after a yes in chat.

- [ ] **Step 3: Run the end-to-end check**
  1. Re-run the `connectors` session that failed as `sess-65265d41-5a6` against the Docker-enabled pool. Expected: the 18 Testcontainers tests that failed with `Could not find a valid Docker environment` pass.
  2. Run the same build against a pool without `docker`. Expected: Maven fails each marked module with `UNSATISFIABLE_POOL_CAPABILITIES … docker=true (missing)` and no Testcontainers errors.
  3. Record both session IDs in the PR description.
