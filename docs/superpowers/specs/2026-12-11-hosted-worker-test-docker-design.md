# Docker for tests on hosted workers, configured per pool

**Author** Andrei Suruceanu\
**Date** 2026-12-11\
**Status** Superseded on 2026-12-12 by [Docker for tests as an operator-provided worker capability](./2026-12-12-docker-as-worker-capability-design.md).\
**Baseline** `incubator/test-distribution` at `97cbbb17e8`\
**Builds on** [GitHub Actions worker pool design](./2026-12-04-github-actions-worker-pool-design.md)

## The problem

Session `sess-65265d41-5a6` sent the `connectors` modules to a GitHub Actions pool. All 18 failures came from Testcontainers tests on two hosted workers. Each failed with `Could not find a valid Docker environment`, or with `Previous attempts to find a Docker environment failed`, which is Testcontainers caching the first failure.

The runner has Docker, but hosted workers run every test partition in a locked container with no Docker and no network. Three values are hardcoded:

- **Test container flags.** `HostedPartitionRunner.command` hardcodes the `docker run` flags (`--network=none`, `--memory=4g`, `--pids-limit=512` and so on).
- **Runner profile.** `GitHubActionsProvisioner` hardcodes the only runner profile, `Map.of("linux-jdk21", …)`, so a pool cannot declare `docker` or anything else.
- **Hosted worker capabilities.** `DistributionWorkerConfig` hardcodes the capabilities a hosted worker advertises.

So no setting in the pool, the workflow or the image can make a hosted worker run a test that needs Docker.

## Goal

A pool administrator can turn on "Docker for tests" for any on-demand pool, whatever starts its workers. Tests that need Docker then run on those workers. The worker's secrets stay out of reach of the test code, including code from fork pull requests.

```mermaid
flowchart LR
    Admin["Pool administrator<br/>sets capabilities and<br/>test sandbox on the pool"]
    Coord["Coordinator<br/>stores the pool settings"]
    Worker["Hosted worker<br/>GitHub Actions today,<br/>a VM or Kubernetes later"]
    Off["Docker for tests: off<br/>locked test box, as today"]
    On["Docker for tests: on<br/>tests plus their own Docker<br/>in a separate locked room"]
    Pass["Testcontainers tests pass<br/>worker secrets out of reach"]
    Build["Maven build<br/>tests marked as needing docker"]

    Admin --> Coord
    Coord -- "sends settings when<br/>the worker signs in" --> Worker
    Worker --> Off
    Worker --> On
    On --> Pass
    Build -- "only to pools<br/>with docker" --> Coord
```

### Goals

- **Same settings for every provider.** A pool's capabilities and test sandbox are pool settings that every provider uses unchanged. Neither the GitHub Actions provider nor any future provider hardcodes them.
- **Docker for tests as a per-pool choice.** With it on, a test partition gets its own Docker that can start containers, publish ports and pull images.
- **Secrets out of reach, even for fork PRs.** With Docker for tests on, test code cannot reach the worker's secrets: the bootstrap file, the pool key, the reconnect secret, the runner's GitHub tokens or the GitHub sign-in token request.
- **Capabilities are proved, not trusted.** A hosted worker advertises `docker=true` only after its test Docker passed a health check. The coordinator's existing registration check then compares that against the pool's capabilities.
- **No change to existing pools' sandboxes.** Their test sandbox stays exactly as today. Independent pools whose workers have Docker need `docker` declared once tests are marked (section 5).
- **Docker tests go only to Docker pools.** A Maven build can say that a module's tests need `docker`, and those tests are scheduled only on pools that have it.

### Non-goals

- Changing independently managed workers. They already run tests on their host and advertise `docker` through `CITRUS_DIST_WORKER_CAPABILITIES`.
- Giving test code the runner's own Docker socket. It would hand fork-PR code root on the runner.
- Running more than one provider. The design only has to keep the door open.
- Caching test images between workers, or a registry mirror (see Risks).

### Anti-goals

These would make the feature a failure even if Testcontainers tests passed:

- Test code can read the pool key, the bootstrap file or any runner token.
- A setting can quietly weaken the safety floor described below.
- The design adds a GitHub-specific switch to the worker or the coordinator.

## How it works today

1. On an on-demand pool, the administrator picks a **runner profile** from the provider's descriptor. The coordinator stores that profile's capabilities with the provisioning revision (`JdbcWorkerReservationStore.Configuration`). It rejects a submission whose requirements the profile cannot meet with `UNSATISFIABLE_POOL_CAPABILITIES`. Maven then fails the module with that message.
2. The pool's own `capabilities` field is ignored for on-demand pools (`SessionCoordinator` registration and matching both skip it when `provisioningRevision() != null`).
3. When a reservation's workflow starts, it exchanges its GitHub sign-in token for a **receipt** at `POST /api/v1/worker-reservations/{id}/identity`. The receipt contains `sessionId`, `registrationCredential` and `maxSlotsPerWorker`. The workflow writes the receipt into `bootstrap.json`, which the supervisor reads (`DistributionWorkerConfig.Hosted`). JSON parsing ignores unknown fields.
4. The supervisor container has the runner's Docker socket. For every partition it starts a test container from the same pinned image with the hardcoded flags.
5. At registration the coordinator checks the worker's advertised capabilities against the stored profile capabilities (`JdbcWorkerReservationStore` placement checks). A mismatch makes the worker ineligible, and the existing faulty-profile handling applies.

## Approaches considered

| Approach | What it means | Why it was or wasn't chosen |
|---|---|---|
| **A. Separate test Docker in the worker image (chosen)** | The supervisor starts a second Docker daemon in its own container. The daemon runs as a non-root user inside a user namespace (rootless). Test containers talk only to that daemon. | Works the same on any host that has Docker, so it doesn't depend on the provider. Test code only ever controls an unprivileged daemon. Needs proof that rootless Docker starts on a GitHub-hosted runner: the hosted sandbox verification. |
| B. Mount the runner's Docker socket into the test container | Simplest change. | Test code becomes root on the runner. It could read the job's secrets from memory and request GitHub sign-in tokens for any audience. Unacceptable with fork PRs. |
| C. Rootless Docker set up by the GitHub workflow on the runner itself | Strong isolation through a separate Linux user on the host. | Setup lives in the GitHub workflow, so every new provider would need its own version. Kept as a fallback if A fails the hosted sandbox verification. |

## Design

### 1. Pool capabilities replace runner profiles

- **Pool capabilities.** On-demand and independent pools use the same pool capabilities field, for example `docker`, `jdk=21` or `os=linux`. The administrator enters them in *Scheduling options*, the same control used today.
- **Provider descriptors.** They no longer list runner profiles. `ProviderDescriptor.RunnerProfile` and the hardcoded `linux-jdk21` map in `GitHubActionsProvisioner` are removed. A provider only describes its connection fields.
- **Provisioning revisions.** On an on-demand pool, the capabilities and the test sandbox (section 2) are edited in the provisioning editor and saved together with *Save provisioning*, which creates a new revision. The generic pool *Save* refuses a capability change on an on-demand pool and points to the provisioning editor. This avoids capabilities that look saved but are unused, and avoids the drift warnings `updateAgentPool` raises today. `requireCapabilities` and the registration check work unchanged, but read the copied capabilities. *(Design call.)*
- **Registration.** A worker that does not advertise every declared capability still fails registration, and the existing mismatch handling suspends the revision. That is how the pool's claim gets proved. It now signals a genuinely wrong worker image, never a temporary fault (see section 4, *Startup*).
- **Migration.** Existing provisioning revisions keep their stored capabilities. A new revision written after the upgrade copies the pool's capabilities. On upgrade, the migration fills in an existing on-demand pool's capabilities from its current revision, so nothing changes until an administrator edits them.

**Two kinds of capability.** Hosted workers can only prove what they can measure, so on-demand pools treat capabilities in two kinds. *(Design call.)*

- **Measured.** The worker measures these about itself: `os`, `arch`, `cpuCores`, `memoryMb`, `docker`, `jdk` and the `citrus.workspace.*` versions. Hosted workers now report real values for all of them instead of the fixed list. `docker` is reported only when the test Docker is healthy.
- **Labels.** Any other key, such as `team=payments`, is a routing label that no machine can prove. The worker repeats the labels it receives in the receipt.

The API rejects `docker` on a pool whose test sandbox has Docker off, and Docker on without `docker`.

**Built-in capabilities: `jdk` and `citrus.workspace.*`.** The administrator doesn't declare these. They depend on the pinned worker image, and only a running worker knows them.

- **What gets stored.** Each revision stores the built-in capabilities reported by its most recently registered worker.
- **Before any worker has registered**, submission and demand checks skip the built-in keys, as `matchesPool` does for independent pools. A mismatch then shows up only when the worker registers.
- **After a worker has registered**, those checks compare the built-in requirements against the stored values, so a build needing a JDK the image lacks is rejected up front with `UNSATISFIABLE_POOL_CAPABILITIES`.
- **Docs.** The builder updates the Quarkus roll-back steps in the manual's `index.adoc` to match. *(Design call.)*

### 2. Test sandbox settings on the pool

A new pool setting called the **test sandbox** applies to hosted workers. Defaults match today exactly.

| Setting | Values | Default | Notes |
|---|---|---|---|
| `docker` | `off`, `isolated` | `off` | `isolated` starts a separate test Docker for the worker (section 4). |
| `network` | `none`, `outbound` | `none` | `isolated` Docker forces `outbound`, and the editor says so: once tests control a Docker daemon that can pull images, they have network access anyway. |
| `memoryMb` | 512–65536 | 4096 | Memory for the test container. |
| `dockerMemoryMb` | 512–65536 | builder's call, documented | Memory for the test Docker and every container it runs. Only used with `isolated`. |
| `pidsLimit` | 64–32768 | 512 | Process limit for the test container. |
| `tmpMb` | 256–65536 | 3072 | Size of the test container's scratch space. |

- **Stored per revision.** The settings are saved with each provisioning revision, like `maxSlotsPerWorker`. The coordinator validates the ranges, and the dashboard edits them in the pool's provisioning editor under a *Test sandbox* group.
- **Docker implies the capability.** Choosing `docker=isolated` also requires the pool to list `docker` among its capabilities. The editor adds it automatically, and the API rejects the combination without it.
- **Safety floor stays in code.** Some flags are not settings and stay fixed: a non-root user, `--cap-drop=ALL`, `no-new-privileges`, a read-only root filesystem, no Docker socket from the runner, `--pull=never` for the worker image, and no access to the supervisor's files. No pool setting can weaken them.
- **The boundary is the build session.** A hosted worker serves one build session, and all test code on it comes from that build. With Docker for tests on, partitions of the same session can see each other's work folders through the shared test Docker. That is accepted, because it gives test code no more than its own build already has. *(Design call.)*

### 3. Getting the settings to the worker

- **Coordinator.** It adds a `testSandbox` object to the identity receipt, next to `maxSlotsPerWorker`. The receipt comes from the generic identity endpoint, so every provider gets it the same way.
- **Workflow.** The GitHub workflow needs no change. It already writes the whole receipt into `bootstrap.json`.
- **Worker.** `DistributionWorkerConfig.Hosted` gets a nullable `testSandbox` field. When it is missing, the worker uses today's values, so a new worker works with an old coordinator. An old worker ignores the field. If that old worker joins a Docker pool, it doesn't advertise `docker`, fails the existing registration check and is handled as a faulty worker, never quietly misused.
- **Hosted capabilities.** The hardcoded capability list for hosted workers is replaced by measured values plus the labels from the receipt (section 1). `docker=true` is added only when the test Docker is healthy.

### 4. The separate test Docker

```mermaid
flowchart TB
    subgraph Runner["Runner machine (any host with Docker)"]
        Sup["Supervisor container<br/>holds secrets, has the runner's Docker socket"]
        subgraph Net["Private network for this worker"]
            Test["Test container<br/>non-root, no capabilities"]
            TD["Test Docker container<br/>rootless daemon, its own storage"]
            Svc["Postgres, Kafka, …<br/>started by Testcontainers"]
        end
    end
    Sup -- "starts and stops" --> Test
    Sup -- "starts at worker start,<br/>health-checks" --> TD
    Test -- "DOCKER_HOST=tcp://test-docker:2375" --> TD
    TD --> Svc
```

- **Same image.** The test Docker comes from the worker image itself. The Dockerfile copies the rootless Docker engine from a pinned `docker:<version>-dind-rootless` stage, the same way it already copies the Docker CLI from `docker:29.9.2-cli`. One reviewed, pinned image is pulled once: no extra image to pin and no Docker Hub pull at run time.
- **One test Docker per worker.** It serves one partition at a time, so a worker with Docker for tests runs one slot, and it lives as long as the reservation, which keeps an image cache for the session. A hosted worker serves only one build session, so partitions share it only with their own session. Between partitions the supervisor removes leftover containers and networks. *(Design call.)*
- **Startup.** At startup the supervisor:
  1. creates a private network for the worker,
  2. starts the test Docker on it with its own storage volume,
  3. waits for a health check (`docker version` and a `docker run` of the worker image itself, which is already on the runner, so the check doesn't pull from Docker Hub),
  4. only then registers with `docker=true`.
  
  If the check fails, the worker doesn't register at all. It exits with a non-zero status and a clear diagnostic. The coordinator sees a registration timeout for that one reservation and replaces it under the existing rules. A temporary fault on one runner therefore never suspends the pool's revision. *(Design call.)*
- **Registration window.** The registration credential lasts at most 60 seconds today, and the test Docker must start inside that window. For revisions with Docker for tests on, the coordinator uses a longer window: a coordinator setting with a default of 180 seconds, still capped by the GitHub sign-in token's expiry. The hosted sandbox verification measures the real cold start (`cold_start_ms`), and the default is checked against it. *(Design call.)*
- **If the test Docker dies mid-run.** The running partition fails with a "test Docker unavailable" error and is retried elsewhere under the existing retry limit. The worker stops taking work, drains and exits. *(Design call.)*
- **Test container.** It joins the private network and gets these settings:
  - `DOCKER_HOST=tcp://test-docker:2375`
  - the socket override Testcontainers needs for its cleanup container
  - a work folder shared with the test Docker at the identical absolute path, so bind mounts and Compose files resolve on both sides
- **Ports.** The test Docker is reachable only on that private network. Plain TCP without TLS is acceptable there because only this worker's containers are on it. No port is published on the runner.
- **What test code can reach.** Test code controls a daemon that runs as a non-root user in its own user namespace. That daemon has no access to:
  - the runner's Docker socket,
  - the supervisor's files, including `bootstrap.json`,
  - the GitHub runner process.
  
  Getting to the secrets would take a rootless-Docker escape plus a privilege escalation.
- **Within one session.** The test Docker sees the whole work root, not only the running partition's folder. A work folder the supervisor could not fully remove stays there, so test code of a later partition of the same session can read what an earlier one left behind. It still cannot reach `bootstrap.json` or anything else outside the work root. A hosted worker serves one build session, so this stays within one tenant.
- **Engine flags.** Rootless Docker inside a container may need extra flags on the test Docker container. Every process in that container runs as a non-root user. The design records the set (`ENGINE_FLAGS`), the hosted sandbox verification proves that the test Docker starts with exactly that set, and the author approved these limits on 2026-12-11:
  - **Allowed without further approval:** flags that only relax filtering on that container: `--security-opt seccomp=unconfined`, `--security-opt apparmor=unconfined`, `--security-opt systempaths=unconfined`, `--device /dev/fuse` and `--device /dev/net/tun`.
  - **Need the author's approval before any code is written:**
    - `--privileged`,
    - any `--cap-add`,
    - any change to the runner host made outside the worker image, such as setting `kernel.apparmor_restrict_unprivileged_userns` in the workflow,
    - or the hosted sandbox verification failing within these limits. A failed verification does not switch to approach C on its own.

### 5. Telling the build which tests need Docker

- **Annotation.** `@AgentRequirement(key = "docker")` already works on a class or method.
- **Module setting.** A Maven property `citrus.test.distribution.requires` (comma-separated, for example `docker`) adds the requirement to every remote test of a module. Without it, every Docker-dependent test class would need the annotation. The launcher merges it into each work unit's required capabilities, as `requireCapability` already does for the Quarkus workspace.
- **Modules to mark.** The builder finds the modules whose tests start Docker or Testcontainers. `connectors/citrus-testcontainers` is the first, then any module that depends on Testcontainers or a real Docker daemon.
- **No Docker pool.** A build that sends such a module to a pool without `docker` keeps today's behaviour: the coordinator rejects it with `UNSATISFIABLE_POOL_CAPABILITIES` and Maven names the missing capability. That replaces 18 confusing Testcontainers errors with one clear message.
- **Independent pools.** Scheduling requires the pool itself to declare `docker`, not just its workers. The bundled Local Docker pool (`docker/provision-pool.py`) therefore declares `docker`. The manual tells owners of other independent pools to add `docker` to pools whose workers have Docker, otherwise marked tests wait for a worker until the session times out. Tests that need `docker` also no longer take the "cold" placement on the Maven host. That is accepted and documented. *(Design call.)*

### 6. Documentation

- **Manual** (`tools/citrus-test-distribution-manual/src/main/asciidoc`):
  - pool capabilities for on-demand pools,
  - the test sandbox settings and the safety floor,
  - `citrus.test.distribution.requires`,
  - and what to expect when a pool lacks a capability.
- **Docker README.** Update `tools/citrus-test-distribution/docker/README.md` for the image's test Docker.

## Verification

1. **Hosted sandbox verification.** `HostedSandboxIT`, enabled by `CTD_HOSTED_SANDBOX_IMAGE` (the worker image under any tag), runs the product code (`HostedSandbox`, `HostedPartitionRunner.command`) and the real worker image. The workflow `.github/workflows/ctd-hosted-sandbox.yml` runs it on a GitHub-hosted `ubuntu-24.04` runner, after the image checks `worker-image.sh` and `worker-slots.sh`, and writes every `CTD-VERIFY` line to the run summary. On failure it adds the runner's `kernel.apparmor_restrict_unprivileged_userns` value and the test Docker's log. It records and asserts:
   - the test Docker starts with exactly `ENGINE_FLAGS`: no `--privileged`, no `--cap-add`, no published port, no runner Docker socket; and its cold start (`cold_start_ms`),
   - a second start reuses the running test Docker,
   - the executor reaches only the rootless test Docker and finds no `/var/run/docker.sock`,
   - test code that asks the test Docker for a privileged, host-PID container with `/` mounted cannot read `bootstrap.json`, a runner process's environment or the runner's Docker socket; the same probe must find its own environment and the test Docker's processes, and a probe that did not run fails the check,
   - the user namespace mapping: a test container can bind-mount the executor's private folders, inner UID 65537 is the executor on the host, and the work-folder removal leaves nothing,
   - the free disk of the test Docker is measured,
   - `StartPostgreSQLTest` and `ComposeTest` of `connectors/citrus-testcontainers` pass offline inside an executor with the safety floor.

   The run is the evidence for the approved limits in section 4; anything beyond them goes back to the author. Docker Desktop cannot run the rootless engine (`newuidmap` is denied), so local runs fail at the test Docker's start.
2. **Unit tests**, for:
   - pool capability copying,
   - test sandbox validation,
   - receipt contents,
   - the `docker run` command built from settings (every safety-floor flag present for every setting combination),
   - capability advertisement only after a healthy test Docker.
3. **Integration tests**, on HSQLDB and PostgreSQL:
   - provisioning revisions with pool capabilities,
   - registration rejection for a worker missing `docker`,
   - `UNSATISFIABLE_POOL_CAPABILITIES` for a module that needs `docker`.
4. **End-to-end on GitHub Actions.** Re-run the `connectors` session against a Docker-enabled pool and confirm the 18 Testcontainers tests pass. Run the same session against a pool without Docker and confirm the clear rejection.

## Risks

- **Rootless Docker on hosted runners** may need flags that weaken the boundary. The hosted sandbox verification shows whether it works within the approved limits in section 4. Anything beyond them comes back for approval.
- **Docker Hub rate limits.** The images tests pull, such as Postgres, Kafka and LocalStack, come from Docker Hub through the runner's shared IP. A registry mirror setting would be a follow-up.
- **Runner disk.** GitHub's standard runner has about 14 GB of free disk, and test images plus two slots may not fit. The test Docker's storage needs a cap and clear errors.
- **Startup time.** The test Docker adds a few seconds per worker, measured by the hosted sandbox verification.

## Left to the builder

- Field names, JSON shape and database columns for the test sandbox and the copied capabilities.
- The `dockerMemoryMb` default and the test Docker's storage cap, based on runner size, documented in the manual.
- Whether Testcontainers' cleanup container stays on or the supervisor's cleanup between partitions replaces it. Decided: it stays on, with `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE`, and the hosted sandbox verification runs Testcontainers that way.
- The dashboard layout of the *Test sandbox* group, using the existing provisioning editor's controls.
