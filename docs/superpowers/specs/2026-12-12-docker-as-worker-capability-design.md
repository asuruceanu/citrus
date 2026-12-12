# Docker for tests as an operator-provided worker capability

**Author** Andrei Suruceanu\
**Date** 2026-12-12\
**Status** Approved by the author on 2026-12-12.\
**Baseline** `incubator/test-distribution` at `97cbbb17e8`\
**Supersedes** [Docker for tests on hosted workers, configured per pool](./2026-12-11-hosted-worker-test-docker-design.md)

## Why this rework

The first design made Docker part of the product. The worker image shipped a rootless Docker engine. The coordinator, dashboard and database stored a per-pool `TestSandbox`. The worker started, health-checked and pruned its own test Docker. The author stopped that work on 2026-12-12 because it was not generic or provider-agnostic.

This design keeps Docker out of the product:

- The worker image ships no Docker engine.
- Whoever launches workers provides Docker: on the host for workers that run there, or reachable from the worker container for containerised workers (Testcontainers' Docker-in-Docker patterns).
- The launcher declares `docker` as a worker capability. Pools list mandatory capabilities and reject workers that lack one. Builds declare requirements, and only matching pools receive those tests.

## Goals

- **Docker is infrastructure, not product.** No Docker engine in the worker image, and no Docker settings in the coordinator, dashboard or database.
- **One way to declare capabilities.** Hosted and independent workers declare capabilities the same way: detected values plus what the operator sets in `CITRUS_DIST_WORKER_CAPABILITIES`.
- **Generic executor attachments.** Whoever launches a hosted worker can attach the locked test container (the executor) to a network and pass it environment variables, without the product knowing what is on the other end.
- **Secrets stay out of reach of test code**, including fork pull requests. The executor's safety floor is unchanged and no option can weaken it.
- **Docker tests go only to Docker pools**, through the capability and requirement checks the branch already has.

## Non-goals

- Shipping or managing any Docker engine in the product.
- Per-pool executor settings stored in the coordinator.
- Changing independently managed workers. They already run tests on their host and declare `docker` themselves.

## Anti-goals

- Test code can read the pool key, `bootstrap.json` or any runner token.
- An executor option can drop the non-root user, `--cap-drop=ALL`, `no-new-privileges`, the read-only root filesystem or `--pull=never`, or share the supervisor's or host's namespaces.
- A provider-specific switch in the worker or the coordinator.

## Approaches considered

| Approach | Why it was or wasn't chosen |
|---|---|
| **A. The launcher provides Docker; the product only attaches the executor to it (chosen)** | The product stays Docker-agnostic. The GitHub workflow starts a rootless Docker service container with the approved engine flags, so test code still cannot reach the secrets. Any other launcher can attach a sidecar, a remote daemon or a Kubernetes service the same way. |
| B. Tests use the runner's Docker without the locked executor | The simplest option. Rejected because test code from a fork pull request would get root on the runner and could read the pool key. |
| C. Privileged `docker:dind` sidecar | Same exposure as B, and needs `--privileged`, which the author has not approved. |
| D. Rootless Docker inside the worker image (the superseded design) | Works, but bakes one way of providing Docker into the product. |

## Design

### 1. What stays from the branch

These parts already treat Docker as a capability and stay as they are:

- Pool capabilities replace provider runner profiles, including the `V21__pool_capabilities_from_revisions.sql` migration.
- Revisions learn built-in capabilities (`jdk`, `citrus.workspace.*`) from registered workers (`V20__revision_observed_capabilities.sql`).
- `citrus.test.distribution.requires` and `@AgentRequirement` mark tests that need `docker`, and the Docker test modules are marked.
- A submission a pool cannot satisfy fails with `UNSATISFIABLE_POOL_CAPABILITIES`.
- The bundled Local Docker pool declares `docker`.
- Request-body validation errors are unwrapped by the coordinator's `RequestJson`.

### 2. What is removed

- The rootless Docker stage, the `/etc/subuid` and `/etc/subgid` lines and `ctd-test-docker.sh` in the worker image.
- `HostedSandbox`, its unit test, `HostedSandboxIT` and `.github/workflows/ctd-hosted-sandbox.yml`.
- `TestSandbox` in the protocol module, the receipt's `testSandbox` and `labels` fields, the sandbox validation and storage in the coordinator, and the *Test sandbox* group in the dashboard.
- The rule that Docker pools run one slot per worker, in the coordinator, dashboard and entrypoint.
- The longer registration window for Docker revisions (`testDockerRegistrationWindowMs`).
- The check that rejects `docker` on a pool without a Docker sandbox.
- The "test Docker lost" handling: exit status 3, the post-attempt Docker health check and the work-folder cleanup through `rootlesskit`.

### 3. Hosted workers declare capabilities like every other worker

- A hosted worker advertises its detected capabilities (`os`, `arch`, `cpuCores`, `memoryMb`, `jdk`) and the workspace capabilities, plus everything in `CITRUS_DIST_WORKER_CAPABILITIES`. This is the same setting independent workers already use.
- `memoryMb` reports the executor's memory limit (section 4), because that is what a test can use.
- A declared value never overrides a detected or workspace capability. The worker logs and ignores such a key, as the branch already does for pool labels.
- The supervisor is the process that registers, so it reads `CITRUS_DIST_WORKER_CAPABILITIES` and the executor options of section 4. Executors read none of them.
- The coordinator's registration check is unchanged. A worker missing one of the pool's capabilities is rejected and the existing mismatch handling suspends the revision. So a pool that lists `docker` or `team=payments` needs its launcher to declare them.

### 4. Executor options for the launcher

The supervisor reads these worker settings, each as a system property or environment variable, like other worker settings. Defaults keep today's behaviour exactly.

| Setting (environment variable) | Default | Meaning |
|---|---|---|
| `CITRUS_DIST_EXECUTOR_NETWORK` | none (`--network=none`) | Name of an existing Docker network the executor joins. |
| `CITRUS_DIST_EXECUTOR_ENV` | empty | Comma-separated `NAME=value` pairs set in the executor, for example `DOCKER_HOST=tcp://test-docker:2375`. |
| `CITRUS_DIST_EXECUTOR_WORK_DIR` | none (work folder on the executor's `/tmp`) | A host folder for partition work folders, mounted into the executor at the identical absolute path. The launcher can share it with its Docker so bind mounts and Compose files resolve on both sides (Testcontainers' path-parity pattern). |
| `CITRUS_DIST_EXECUTOR_MEMORY_MB` | 4096 (512–65536) | `--memory` of the executor. |
| `CITRUS_DIST_EXECUTOR_PIDS_LIMIT` | 512 (64–32768) | `--pids-limit` of the executor. |
| `CITRUS_DIST_EXECUTOR_TMP_MB` | 3072 (256–65536) | Size of the executor's `/tmp`. |

The ranges are the ones the superseded `TestSandbox` used. *(Design call.)*

Rules:

- **Validation at startup.** An invalid value stops the supervisor with a clear message before it registers. The network must be a plain Docker network name (`[a-zA-Z0-9][a-zA-Z0-9_.-]*`). `host` and any mode with a `:`, such as `container:<id>`, are rejected because they would share the host's or another container's namespaces. Environment names must be valid shell names, and the names the executor sets itself (`HOME` and the Java launch settings) are refused.
- **Safety floor stays in code.** The non-root user, `--cap-drop=ALL`, `no-new-privileges`, `--read-only`, `--pull=never`, `--log-driver=none` and the input and output mounts are always present, for every combination of options. No option adds a mount of the supervisor's files or the Docker socket.
- **No Docker knowledge.** The worker never starts, checks or cleans up a Docker daemon. Whatever the launcher attaches is the launcher's responsibility.
- **Work folders.** `CITRUS_DIST_EXECUTOR_WORK_DIR` is a separate mount from the existing input and output exchange mounts. When it is set, the supervisor creates one folder per partition inside it, mounts only that folder into the executor at the identical path and makes it the executor's working folder; the executor's `/tmp` stays a tmpfs. The supervisor removes the partition folder afterwards without following links. Two slots share the root and never a partition folder. The folder mode is chosen from the verification evidence (section Verification, item 4) so containers of the attached Docker can write where the Compose test needs it. *(Design call.)*
- **If the attached Docker fails.** Tests that need it fail as ordinary test failures. The worker keeps serving, and the pool and revision are not suspended. *(Design call.)*
- **Slots.** Both slots of a two-slot worker use the same options. Sharing an attached Docker between slots is the launcher's choice.

### 5. The GitHub Actions launcher provides Docker

`.github/workflows/ctd-worker.yml` is this repository's deployment of the GitHub Actions provider, not product code. Each pool already has its own GitHub environment (`ctd-<pool>`), and two environment variables there configure the launcher:

- `CTD_WORKER_CAPABILITIES`: capabilities the workflow declares for every worker of the pool, for example `team=payments`. They are passed to `CITRUS_DIST_WORKER_CAPABILITIES`. This replaces the receipt's `labels`, so a pool's label capabilities are declared by its launcher. *(Design call.)*
- `CTD_TEST_DOCKER=true`: the workflow provides Docker and adds `docker` to the declared capabilities.

For pools with `CTD_TEST_DOCKER=true`, it:

1. creates a private network for the worker,
2. starts the rootless Docker service container on it with alias `test-docker`, from `docker:29.9.2-dind-rootless` pinned by digest, with only the engine flags the author approved on 2026-12-11 (`--security-opt seccomp=unconfined`, `--security-opt apparmor=unconfined`, `--security-opt systempaths=unconfined`, `--device /dev/fuse`, `--device /dev/net/tun`) and the work folder shared at the identical path,
3. waits until that Docker answers and can run a container, and fails the job otherwise,
4. only then exchanges the workflow identity for the receipt, so the 60-second registration credential is not spent on Docker start-up (today the exchange already runs after the image pull; it moves after the Docker steps too). Docker start-up still counts against the reservation's registration timeout, so the manual tells owners of Docker pools to check that timeout,
5. starts the supervisor with `CITRUS_DIST_EXECUTOR_NETWORK`, `CITRUS_DIST_EXECUTOR_ENV` (`DOCKER_HOST`, the Testcontainers socket override and `TESTCONTAINERS_RYUK_CONTAINER_PRIVILEGED=false`, because the rootless Docker refuses privileged containers and Testcontainers starts its clean-up container privileged by default), `CITRUS_DIST_EXECUTOR_WORK_DIR` and `CITRUS_DIST_WORKER_CAPABILITIES=docker`,
6. removes the service container, its storage and the network when the job ends.

The Docker service container never mounts `bootstrap.json`, the runner's Docker socket or any other supervisor file. Test code controls only a non-root daemon in its own user namespace, as in the superseded design. Pools without `CTD_TEST_DOCKER` run exactly as today.

The steps are defined once and used both by the worker workflow and by the verification workflow (section Verification), as a reusable workflow, composite action or script. The builder chooses the form.

### 6. Documentation

- **Manual:** remove the test sandbox; document declared capabilities for hosted workers, the executor options and their safety floor, how a launcher provides Docker (with the GitHub workflow as the example), and `CTD_TEST_DOCKER`.
- **Docker README:** the worker image ships no Docker engine; the GitHub workflow provides Docker.
- The superseded design and plan stay in `docs/superpowers` marked as superseded.

## Verification

1. **Unit tests** for the executor command: every safety-floor flag is present for every combination of options; the network, environment and work-folder options produce exactly the expected flags; invalid values are rejected. Unit tests for hosted capability declaration, including ignored collisions.
2. **Executor integration test**, runnable on Docker Desktop: with the product's `HostedPartitionRunner.command`, an executor attached to a test network reaches a service on that network by alias, sees the passed environment, sees the shared work folder at the identical path, has no `/var/run/docker.sock` and cannot reach the host network.
3. **Coordinator tests** on HSQLDB and PostgreSQL: the receipt no longer carries `testSandbox` or `labels`; registration rejects a hosted worker missing a pool capability; provisioning accepts two slots for any pool.
4. **Hosted verification workflow** on a GitHub-hosted `ubuntu-24.04` runner, using the same Docker steps as the worker workflow and the real worker image: the Docker service starts with exactly the approved flags; an executor built by the product code runs `StartPostgreSQLTest` and `ComposeTest` of `connectors/citrus-testcontainers`; a probe in the executor that asks the attached Docker for a privileged, host-PID container with `/` mounted cannot read `bootstrap.json`, a runner process's environment or the runner's Docker socket, and the probe proves it ran. The rootless Docker may refuse the privileged container outright; a refusal counts only with exit status 125 and the engine's permission error, and is recorded; a second probe with all capabilities, host PID and `/` mounted then proves the attached Docker ran it and still cannot reach those secrets.
5. **End to end:** re-run the `connectors` session (`sess-65265d41-5a6`) against a pool with `CTD_TEST_DOCKER=true` and `docker` in its capabilities; then against a pool without `docker` and confirm the `UNSATISFIABLE_POOL_CAPABILITIES` rejection.

## Risks

- **Rootless Docker on hosted runners** depends on the runner kernel and AppArmor settings. The verification workflow proves it within the approved flags; anything beyond them goes back to the author.
- **Write access through bind mounts.** Containers of the rootless Docker run as mapped users, so they may be unable to write into folders the executor created. The verification runs the Compose test to prove the shared folder works for the marked tests; the fix, if needed, stays in the workflow or in the folder permissions the executor creates.
- **Docker Hub pulls** of the Docker service image and of test images go through the runner's shared IP. The service image is pinned by digest.

## Compatibility

Nothing on this branch has been pushed or deployed. `V20` and `V21` stay as they are. The test sandbox was stored only in the revision's existing configuration JSON, so no column needs dropping. Revisions and pools from `97cbbb17e8` carry only the runner profile's capabilities (`os`, `jdk` and the workspace keys), which hosted workers detect themselves.

## Left to the builder

- The form of the shared Docker steps (reusable workflow, composite action or script).
- Exact parsing of `CITRUS_DIST_EXECUTOR_ENV` values that contain commas, if any are needed.
- How the existing branch commits are reverted or reworked, as long as the branch ends in one deployable state with a reviewed history.
