# Citrus Test Distribution for local Docker development

The [Compose stack](compose.yaml) starts PostgreSQL 16, a Citrus coordinator with its dashboard, and eight
workers on your development machine. The [Dockerfile](Dockerfile) builds separate coordinator and worker
images from the same checkout. Both use Java 21 and run as a non-root user.

## Start the stack

Install Docker and Docker Compose with BuildKit enabled. Use Java 21 or later on the host to run Maven.
Run the commands from the Citrus repository root. Supply a PEM server certificate and private key to the coordinator
using `CITRUS_DIST_SERVER_CERT_FILE` and `CITRUS_DIST_SERVER_KEY_FILE`. The certificate must cover the DNS name
`coordinator` and the dashboard hostname or IP. Export `CITRUS_DIST_CA_FILE` pointing to the issuing CA certificate.
The coordinator process (UID 10001) needs read access to its private key. Trust the CA on the host running the dashboard and Maven.

1. For the local desktop launcher, install its browser once with `(cd tools/citrus-test-distribution-ui && npm ci && npx playwright install chromium)`. Run `./tools/citrus-test-distribution/docker/start.sh`.
2. On a fresh database, the `local-admin` Compose service creates **admin@citrus.org** with a randomly generated password through the coordinator’s first-admin setup endpoint. On a desktop, the launcher opens Overview in a separate Chromium window, signed in as that administrator. The usual 30-minute idle timeout still applies.
3. In **Worker pools → Pool provisioner credentials**, issue a credential reserving **Local Docker**. Export its client ID and secret as `CITRUS_DIST_PROVISIONER_CLIENT_ID` and `CITRUS_DIST_PROVISIONER_CLIENT_SECRET`, then run `start.sh` again to start workers.
4. For Maven submissions, issue a separate personal credential with run submission and read permission. Export `CITRUS_DIST_CI_CLIENT_ID` and `CITRUS_DIST_CI_CLIENT_SECRET` on the Maven host.

To choose the local administrator before first startup, set `CITRUS_DIST_LOCAL_ADMIN_EMAIL` and `CITRUS_DIST_LOCAL_ADMIN_PASSWORD` in the local Compose environment. Choose a password of at least 15 characters, including uppercase and lowercase letters, a number and a symbol. On a database where you previously completed setup yourself, the launcher opens your usual browser and uses its existing CTD session. Supply that account’s existing email and password to enable automatic sign-in in the dedicated window.

For a headless host or a direct Compose deployment, run the following from this directory to finish onboarding before opening the dashboard:

```sh
docker compose up -d --wait coordinator
docker compose up -d local-admin
docker compose wait local-admin
```

The launcher prints the published dashboard URL. The default is [https://127.0.0.1:8765/ui/](https://127.0.0.1:8765/ui/). To sign in from a different browser, retrieve the generated login from the stopped `local-admin` container with `docker compose cp local-admin:/state/login.json ./tls/login.json`. When automatic setup receives the coordinator’s response, it saves the initial, one-time API credential at `/state/initial-api-credential.json` in the same container. Keep exported files in the private, Git-ignored `tls` directory. The `local-admin-data` volume retains these files across deployments.

If setup was interrupted after the coordinator created the administrator, the next launch can verify your login even if the initial API credential file is missing. The coordinator stores only a hash of the secret. Sign in, open **Account → API credentials**, revoke the **Default API Credential** whose secret was lost, and create a replacement if you need API access. Copy its secret when it is shown.

## Rancher Desktop with GitHub Actions workers

Use Compose 2.24.4 or later. Configure DNS and forward ports 80 and 443 for `ctd.citrus.org` to Caddy on the Mac. Set `CTD_PUBLIC_HOST` to use another hostname. Supply the private coordinator certificate for the DNS name `coordinator`, its key and CA using the TLS settings below.

Mount the GitHub App credentials by setting `CTD_GITHUB_CREDENTIAL_DIR` to an operator-owned directory readable by the coordinator. Its `catalogue.json` maps a dashboard alias to an App installation and a signing key in the same directory. For example:

```json
{"ci-workers":{"appId":12345,"installationId":67890,"signingKey":"ci-workers.pem"}}
```

Grant the installation Actions write access in the repository containing the protected worker workflow. Start the coordinator from this directory:

```sh
./start.sh --rancher
```

The script merges `compose.yaml` and `compose.rancher.yaml`. The override resets the coordinator's published ports. Caddy is the sole public service and trusts the private coordinator CA. The script initializes the first administrator over private TLS and verifies database-backed readiness before starting Caddy. Public onboarding is blocked, including while the proxy is already running and the database is uninitialized. The default dashboard is https://ctd.citrus.org/ui/index.html#overview. This profile uses on-demand workers. The independent worker and pool initializer belong to a separate Compose profile.

Keep the same Compose project and retain the `postgres-data`, `coordinator-data`, `local-admin-data`, `caddy-data` and `caddy-config` volumes when recreating containers. To inspect the merged configuration, run `docker compose -f compose.yaml -f compose.rancher.yaml config`. To repeat the private bootstrap and persistence checks with isolated local containers, set `CTD_TEST_COORDINATOR_IMAGE` to the locally built coordinator image and run `python3 tests/rancher-bootstrap.py`.

Create an on-demand pool in the dashboard using the credential alias and a protected workflow ref. Configure `CITRUS_DIST_POOL_USE_GRANTS` as a JSON map from pool ID to allowed launcher client IDs, for example `{"abcd1234":["build-client-id"]}`, and recreate the coordinator with the same Compose files. In the worker repository, protect the environment `ctd-<poolId>` and restrict it to the trusted ref. Set its `CTD_COORDINATOR_ORIGIN` variable to the public HTTPS origin.

All pools running the same workflow revision use the image pinned in `CTD_IMAGE` in `.github/workflows/ctd-worker.yml`. To upgrade them, publish the worker with the **Publish reviewed CTD worker** workflow and copy the full `ghcr.io/…/ctd-worker@sha256:…` reference from its run summary into a pull request updating that pin.

To run two partitions at once on each runner, choose **Execution slots per worker → 2** in the pool’s provisioning settings. New sessions use the saved limit for every runner. The default is one. The coordinator returns this value when the workflow exchanges its identity. Both slots share one reservation and each runs its partition in a separate child container.

To roll back to an earlier release, follow "Upgrading the coordinator" in the [manual](../../citrus-test-distribution-manual/src/main/asciidoc/index.adoc). Coordinator, workers and builds go back together, with the database backup taken before the upgrade.

From a private operator client issue a registration key for this pool. Install its three fields in the protected environment secret `CTD_POOL_KEY` as a single JSON object with keys `poolId`, `keyId` and `secret`. Save only the expected key ID in the pool configuration. For rotation, stage the new key, update the environment secret and binding, then retire the prior key after its jobs drain. Keep old App aliases available until every reservation using their revisions is terminal. If a job's state cannot be verified, restore the original alias's access to the repository and workflow. The reservation occupies capacity until the coordinator can verify the outcome.

## Docker for tests on hosted workers

The worker image ships no Docker engine. A launcher that wants Docker for tests provides it and sets the `CITRUS_DIST_EXECUTOR_*` options for the executor (see the [manual](../../citrus-test-distribution-manual/src/main/asciidoc/index.adoc)).

## Coordinator

The coordinator receives test submissions from host Maven builds, schedules partitions on the workers,
and serves the dashboard. It connects to PostgreSQL at `jdbc:postgresql://postgres:5432/citrus_dist` as
`citrus`. PostgreSQL stores session history and results in the `postgres-data` named volume.
The `coordinator-data` named volume holds the artifact cache at `/var/lib/citrus/blobs`.

The coordinator publishes port `8765` on `127.0.0.1` by default. If you change the host port, use the
URL printed by the start script in your browser and Maven commands. The `/health` endpoint returns
the coordinator's status. The `/api/v1/workers` endpoint lists registered workers.

## Workers

Compose registers the six replicas in the **Local Docker** worker pool. A one-time service
runs before the workers start and reuses the pool and its active registration key on later
starts. The key is stored in the project’s `pool-registration` volume, mounted read-only by
the workers. The Overview summarizes pool capacity, and Workers lists each replica and its slots.

Each worker connects to `https://coordinator:8765` on the Compose network with two execution slots by default.
In **Worker pools → Manage**, choose **Execution slots per worker → 1** or **2** to set the count for workers in that pool. Drain and restart existing workers to apply it. Choose **Use worker setting** (the default) to use the environment instead, which `start.sh` sets to two slots. For one slot, run `CITRUS_DIST_WORKER_MAX_SLOTS=1 ./start.sh`.
The coordinator assigns queued partitions to eligible idle workers first. Once those workers are busy,
a worker with a standby slot can run a second partition in an independent JVM. Both slots use the same worker ID.
The standby JVM uses its own cache and working directory under `/var/lib/citrus/overflow-slot`.
Admission uses queue demand without CPU or memory thresholds. Workers and PostgreSQL use the Compose network. The coordinator is the only
service that publishes a host port.

Each worker stores downloaded test artifacts in its own writable container storage at
`/var/lib/citrus/cache`. Stopping and resuming the same container preserves its identity and cache.
Set `CITRUS_DIST_SHARED_INPUTS_MODULE` to the artifact ID of one Maven module to let both slots share the preparation of
its compiled class and resource directories. It is off by default.
The worker verifies and unpacks one snapshot for a session and input set. Every partition gets private writable
copies and starts its own test JVM. A different input set, such as the Failsafe classpath, needs fresh preparation.
JARs still use the slot's cache. The waterfall shows one **Inputs** lane per worker and measures each partition's
wait for shared inputs. **Other startup** estimates the remaining time before its first test.

Compose uses the replica number as the registered ID (`worker-1` through `worker-6` by default). A replacement worker registers under the same ID and starts with a fresh cache. Use `CITRUS_DIST_WORKERS` to resize the pool and
`CITRUS_DIST_WORKER_EXTRA_CAPABILITIES` to advertise more tags required by your tests. Every worker always keeps `docker=true`, even if an extra tag sets `docker` to another value. A new `Local Docker` pool declares only `docker=true`; a pool that already has capabilities keeps them.

### Add a worker during a run

A submission is split into batches for the workers that are online when it arrives. To let a worker that you add
later share the work, set the pool's **split-ahead headroom** first (Worker Pools, edit the pool, or
`splitAheadWorkers` on `PUT /api/v1/agent-pools/:poolId`). The submission then also plans that many extra batches. The
setting applies to submissions made after you change it, and a module's first run stays one batch. Headroom applies
only with the default LPT partition policy, when the module has a measured run time and the duration target
(`minPartitionDurationMs`) is above 0. It is ignored for the `AVAILABLE_WORKERS` policy and for an explicit batch size.
A submission without capability requirements matches every pool, so every pool's headroom is summed. After a
coordinator restart, extra batches restored from the database cannot be taken by a worker that connected after the
restart until the initial batches of the submission have finished. Then add one worker by hand:

```sh
docker compose -f tools/citrus-test-distribution/docker/compose.yaml up -d --no-recreate --scale worker=5 worker
```

`--no-recreate` keeps the running replicas untouched, and the new replica takes the next free number.

### Stop workers safely

`docker compose stop` (or [stop.sh](stop.sh)) sends `SIGTERM`. Each worker stops taking new work, lets its running
batch finish, and exits. To retire a single worker, use the **Drain** button in the Workers view or
`POST /api/v1/workers/:workerId/drain`. The worker finishes its batch and exits with code 0, and Compose does not
restart it (`restart: on-failure`). A drain cannot be undone. A worker with two slots
registers both slots under one worker ID, so the drain reaches both and the
container exits with code 0 once both slots have finished.

Because of `restart: on-failure`, a drained worker stays stopped, and after a Docker daemon or VM restart the workers are
not started automatically either. To restore capacity, start the containers again with `docker compose up -d` or
`docker compose up -d --scale worker=N`.

`CITRUS_DIST_WORKER_DRAIN_TIMEOUT` (default `10m`) sets how long a worker waits for its batch. It uses the same
duration format as `stop_grace_period`: numbers, optionally with a fraction, followed by `h`, `m`, `s`, `ms`, `us` or `ns`,
such as `90s`, `10m`, `1.5m` or `1h30m`, or `0`. A number without a unit is rejected, and the worker then refuses to start, which with `restart: on-failure` becomes a restart loop. Closing the worker takes
up to about 18 seconds after the wait, so use at least 2 minutes. Compose also uses this value as the container's `stop_grace_period`. Once the
timeout minus a short margin has passed, the worker cancels the batch and exits. The coordinator retries it on another
worker. A plain `docker stop` outside Compose waits only 10 seconds unless you pass `-t <seconds>`.

To stop at once, run `docker compose kill` (or `docker kill <container>`). The running batch is retried on another worker.
A second `SIGTERM` or Ctrl+C stops the worker without waiting: forked test JVMs are ended at once and their batch is
retried on another worker; the exit code is 128 + signal number.

The worker image includes Git, JBang, and the Docker CLI with its Compose and Buildx plugins. On Rancher Desktop, workers use the
engine VM's Docker socket to start sibling containers for Testcontainers. The start script
detects the socket group and adds it to each worker. Tests connect to published ports via
the engine's host gateway. Run trusted tests on this local stack because the socket gives
worker code control over the developer's Docker engine.

## Profile Java processes

Use [capture-jfr.sh](capture-jfr.sh) to collect a bounded Java Flight Recorder profile from a running Docker
container. It attaches to one JVM without restarting the container. Use it during a diagnostic run so that
sampling overhead stays out of your wall-time benchmark.

```sh
docker exec citrus-test-distribution-coordinator-1 jcmd -l
mkdir -p target
./tools/citrus-test-distribution/docker/capture-jfr.sh citrus-test-distribution-coordinator-1 7 60 target/coordinator.jfr
"$JAVA_HOME/bin/jfr" summary target/coordinator.jfr
```

Use the PID reported by `jcmd -l` and choose a new output file. Profile the coordinator for scheduling, HTTP,
and database activity. Profile a worker slot for artifact preparation and result reporting. For tests in a
forked JVM, list the processes in the assigned worker container while the partition runs and select
`TestRunnerMain`. That JVM includes any coordinator instantiated inside the test.

## Run tests from the checkout

With the stack running, use [run-tests.sh](run-tests.sh) to run Maven `verify` for a module by its
artifact ID or reactor path.

```sh
./tools/citrus-test-distribution/docker/run-tests.sh -module citrus-api
```

Use `-all` to run `verify` across the reactor.

```sh
./tools/citrus-test-distribution/docker/run-tests.sh -all
```

Use `-shards` to test all modules in groups that run at the same time, one Maven build per group. The tests go to
the workers that are connected to the coordinator.

```sh
./tools/citrus-test-distribution/docker/run-tests.sh -shards
```

The script first installs every module once without tests. The groups then reuse those files and
the downloads in your `~/.m2/repository`. Test classes that usually take less than 2 seconds run on your machine, and the
workers run the longer ones. A class without earlier runs goes to a worker. To send everything to the workers, add
`-- -Dcitrus.test.distribution.minRemoteDurationMs=0`. The groups are the CI shards, such as core, endpoints and tools. Each group is one session in the dashboard, and all
of them appear under one run group. The Maven builds run on your machine, so this needs more memory and processors there
than `-all`. To run the groups on the workers of an on-demand pool instead, add the pool ID: `-shards <pool-id>`.
`-shards` does not accept `-name`, because each session is named after its group.

All three modes run background tests: Maven builds the next modules while the tests of finished modules still run. Each
Maven build may run the tests of up to 4 modules at the same time, so your machine needs more memory and processors. To
change the number, add `-- -Dcitrus.test.distribution.backgroundTests.max=<number>`. To switch them off:

```sh
./tools/citrus-test-distribution/docker/run-tests.sh -shards -- -Dcitrus.test.distribution.backgroundTests=false
```

Read the limits in the
[manual](../../citrus-test-distribution-manual/src/main/asciidoc/index.adoc#tools-test-distribution-background-tests).
The launcher `run-citrus-full-shards-lpt.zsh` also runs background tests. There, `CTD_BACKGROUND_TESTS_MAX` sets the
number, and `0` switches them off.

To pass Maven options through to the distributed invocation, place them after `--`. For example:

```bash
tools/citrus-test-distribution/docker/run-tests.sh -all -- -pl core/citrus-api,core/citrus-base -am -Dcitrus.test.distribution.partitionPolicy=LPT
```

Use `-name` with either mode to set the display name shown in the Sessions UI. Quote names
that contain spaces. The script passes the name to Maven as `citrus.test.distribution.projectName`.

```sh
./tools/citrus-test-distribution/docker/run-tests.sh -all -name "Full reactor baseline"
./tools/citrus-test-distribution/docker/run-tests.sh -module citrus-api -name "Workers UI responsiveness after"
```

By default Maven builds one module at a time on the host, while tests of earlier modules run in the background. To let
Maven build two independent modules at the same time instead, run the following. This switches background tests off:

```sh
MAVEN_CONFIG='-T 2' ./tools/citrus-test-distribution/docker/run-tests.sh -all
```

Verification attempts downstream modules after a test failure, and a failing unit test no longer skips its module's integration tests (`-Dmaven.test.failure.ignore=true`). The script exits with a failure, listing the test reports, if any test report written during the run shows a failure or error, or if Maven reports a failed build. If a module cannot be built, for example because it does not compile, the modules that depend on it are skipped. Individual tests retain their configured skip conditions.

Maven still builds a module only after the modules it depends on. All six local worker containers share the CPU and
memory assigned to Rancher Desktop.

The script builds the Maven distribution extension and prerequisites with tests skipped and uses a
checkout-local Maven repository under `target/citrus-distribution/maven-repository`. It loads the
extension from a temporary Maven configuration for the test run. Tests execute in the selected modules.
The script discovers the coordinator port for the selected Compose project. Set
`CITRUS_DIST_COORDINATOR_URL` to supply an address explicitly.

The runner disables local fallback when the coordinator is unreachable or a partition is lost.
It sets the local duration and cold-start thresholds to zero so eligible tests can be sent to workers.
The worker image includes Chromium and its Linux libraries for Playwright tests. The image build
uses the Playwright Java version that the root `pom.xml` sets. Both worker slots use the installed browser.
Placement rules such as `@LocalOnly` and `@AgentRequirement` still apply. Tests that need external
services or tools require them in the environment where they execute.

## Run another Maven project

Register the distribution Maven extension in that project's `.mvn/extensions.xml` as shown in the
[Maven quickstart](../../citrus-test-distribution-manual/src/main/asciidoc/index.adoc#tools-test-distribution-maven).
Then run its Maven wrapper with distribution enabled and the coordinator's host URL.

```sh
./mvnw verify \
  -Dcitrus.test.distribution.enabled=true \
  -Dcitrus.test.distribution.coordinatorUrl=https://127.0.0.1:8765
```

## Local configuration

Export overrides before running the scripts. Use the same `COMPOSE_PROJECT_NAME` for startup, test runs,
stop, and cleanup when you select a project name.

| Environment variable | Default | Effect |
| --- | --- | --- |
| `COMPOSE_PROJECT_NAME` | `citrus-test-distribution` | Selects the stack and its named resources. |
| `CITRUS_DIST_HOST_PORT` | `8765` | Changes the port on the host loopback address. Workers still use the coordinator's internal port. |
| `CITRUS_DIST_WORKER_HANDSHAKE_TIMEOUT_MS` | `90000` | Time allowed for a forked test JVM to connect to its worker during startup. |
| `CITRUS_DIST_WORKER_JAVA_OPTS` | Empty | JVM options for the worker JVM, for example `-Xmx2g`. Split on whitespace; quoting is not supported. Applies to both slot JVMs. Only the primary receives command-line JDWP options. Forked test JVMs have separate options. |
| `CITRUS_DIST_WORKER_MAX_SLOTS` | `2` | Fallback for independently managed pools using **Use worker setting**. Set to `1` to run one partition at a time on each worker. |
| `CITRUS_DIST_WORKERS` | `6` | Sets the number of worker replicas. |
| `CITRUS_DIST_WORKER_DRAIN_TIMEOUT` | `10m` | How long a worker waits for its running batch after `SIGTERM` or a drain. Same duration format as `stop_grace_period` (`90s`, `1.5m`, `1h30m`). Use at least 2 minutes. Also the container stop grace period. |
| `CITRUS_DIST_JDBC_PASSWORD` | `citrus` | Sets the initial PostgreSQL password and the coordinator's JDBC password. Configure it before creating the database volume. To change it later, update the PostgreSQL role as well. |
| `CITRUS_DIST_AUDIT_RETENTION_DAYS` | 90 | Days to retain authentication and administration audit events. |
| `CITRUS_DIST_ENCRYPTION_KEY` | Empty | Coordinator-only AES-256-GCM key for the saved GitHub client secret. |
| `CITRUS_DIST_DOCKER_GID` | Detected by `start.sh` | Group that can access the Docker engine socket. |
| `CITRUS_DIST_DOCKER_SOCKET` | `/var/run/docker.sock` | Absolute socket path on the engine host. For Rancher Desktop, use the path inside its Linux VM. |
| `CITRUS_DIST_WORKER_EXTRA_CAPABILITIES` | Empty | Comma-separated capability tags added to each worker next to the built-in `docker=true`, for example `suite=local`. |
| `CITRUS_DIST_COORDINATOR_URL` | Published Compose address | Overrides the coordinator URL used by `run-tests.sh`. |

For GitHub, generate 32 random bytes with `openssl rand -base64 32`, prefix the value with `base64:`,
and store it securely as `CITRUS_DIST_ENCRYPTION_KEY`. The JVM property `citrus.test.distribution.encryptionKey`
overrides the environment. Set `CITRUS_DIST_PUBLIC_ORIGIN` to the public HTTPS origin and restart the coordinator.
In **Administration → Authentication Providers** enter the GitHub OAuth app settings and register the displayed callback URL.
To replace the encryption key, disable GitHub first, retain the old key for rollback, change the coordinator key and restart.
Re-enter the GitHub client secret with the new key and enable the provider. Local password sign-in remains available.

## Inspect, stop, and clean up

Use the Compose status and logs to diagnose startup and worker registration. Export your project name
first if you customized it.

```sh
docker compose -f tools/citrus-test-distribution/docker/compose.yaml ps
docker compose -f tools/citrus-test-distribution/docker/compose.yaml logs postgres coordinator worker
```

Use [stop.sh](stop.sh) to pause services and keep containers, images, and data.

```sh
./tools/citrus-test-distribution/docker/stop.sh
```

The worker lets its running batch finish for up to `CITRUS_DIST_WORKER_DRAIN_TIMEOUT` (10 minutes by default), and
Compose waits the same time before stopping the container. Use `docker compose kill` to stop at once. Run `start.sh` with
the same source and settings to resume the stack. Named PostgreSQL and coordinator volumes also
preserve their data when those containers are recreated.

Use [clean.sh](clean.sh) to reset the selected stack. This removes its containers, network, source-built
Citrus images, and named volumes. The volumes contain local test history and cached artifacts.

```sh
./tools/citrus-test-distribution/docker/clean.sh --yes
```

## Build the coordinator and worker images directly

Compose builds these targets as part of startup. To build either image separately, use the corresponding
target from the repository root.

```sh
docker build -f tools/citrus-test-distribution/docker/Dockerfile --target coordinator -t citrus-dist-coordinator .
docker build -f tools/citrus-test-distribution/docker/Dockerfile --target worker -t citrus-dist-worker .
```

The coordinator target runs `java -jar /opt/citrus/coordinator/citrus-test-distribution-coordinator.jar`. The worker
target runs `java -jar /opt/citrus/worker/citrus-test-distribution-worker.jar` through its entrypoint script.
The [Docker deployment guide](../../citrus-test-distribution-manual/src/main/asciidoc/index.adoc#tools-test-distribution-docker-images)
describes using the images with deployment tooling and connecting a worker to an existing coordinator.

## Maven property reference

| Property | Effect |
| --- | --- |
| `-Dcitrus.test.distribution.enabled=true` | Enables distribution for the Maven build. The runner sets it to `false` during its prerequisite build. |
| `-Dcitrus.test.distribution.coordinatorUrl=https://127.0.0.1:8765` | Targets the coordinator. Use the published port from `start.sh` if you changed it. |
| `-Dcitrus.test.distribution.fallbackLocal=false` | Disables local fallback. `run-tests.sh` sets this automatically. |
| `-Dcitrus.test.distribution.minRemoteDurationMs=0` | Disables duration-based local execution. `run-tests.sh` sets this for `-all` and `-module`. With `-shards` it sets `2000`: a test class that usually took less than 2 seconds in earlier runs stays on your machine. |
| `-Dcitrus.test.distribution.connectTimeoutMs=15000` | Waits up to 15 seconds for an answer from a busy coordinator. The default is 3 seconds. `run-tests.sh -shards` sets this automatically. |
| `-Dcitrus.test.distribution.minRemoteColdUnits=0` | Disables the local shortcut based on the number of work units when duration history is missing. `run-tests.sh` sets this automatically. |
| `-Dcitrus.test.distribution.partitionPolicy=LPT` | Selects the adaptive default, which uses one or several duration-balanced partitions. LPT keeps phases with declared workspace outputs in one partition. |
| `-Dcitrus.test.distribution.maxPartitionSize=1` | With LPT, places at most one work unit in a partition. Leave the size unset for adaptive sizing under LPT. |
| `-Djunit.platform.launcher.interceptors.enabled=true` | Enables interceptor discovery when using the Citrus distribution library directly. The Maven extension sets it automatically. |

The Dockerfile uses these flags while building the images.

| Property | Effect |
| --- | --- |
| `-DskipTests` | Skips test execution during packaging. The test runner also uses this for prerequisites. |
| `-Dmaven.source.skip=true` | Skips source JAR generation. The test runner also skips it during test runs. |
| `-Dmaven.javadoc.skip=true` | Skips Javadoc JAR generation. The test runner also skips it during test runs. |
| `-DincludeScope=runtime` | In the `playwright-cli` stage, copies Playwright and its runtime dependencies. |
| `-DoutputDirectory=/opt/playwright-cli` | Places them where the worker stage runs the Playwright CLI to install Chromium. They are not copied into the image. |

The runner uses `-Dmaven.repo.local=<directory>` for its checkout-local repository. With `-all` and `-module`, its test run does not
fall back to the host Maven cache, because the build loads the Mockito agent from that repository, so the
first run downloads the test dependencies into it. Installing the extension's prerequisites still uses
`-Dmaven.repo.local.tail=<directory>` to reuse dependencies from the host Maven cache. With `-shards` the test run
uses it too, after the script has copied the Mockito agent into the checkout-local repository, and
`-Dmaven.compiler.useIncrementalCompilation=false` keeps the groups from compiling the installed modules again. The runner uses
`-Dexpression=project.version`, `-DforceStdout`, and `-Dstyle.color=never` when reading the checkout's
Maven version for the temporary extension descriptor.

To verify changes to the coordinator or worker launchers, `-Dtest=DistributionCoordinatorMainTest,DistributionWorkerMainTest`
selects their tests and `-Dsurefire.failIfNoSpecifiedTests=false` lets prerequisite modules without those classes pass. See the
[Maven settings guide](../../citrus-test-distribution-manual/src/main/asciidoc/index.adoc#tools-test-distribution-maven)
for the rest of the distribution settings.

### Group parallel Maven shards in the dashboard

Generate a fresh run ID once in the shell that launches the shards, for example
`run_group="local-$(uuidgen)"`. Pass the same
`-Dcitrus.test.distribution.runGroup="$run_group"` to every distributed Maven
command in that run. Give each command its own display name, for example
`-Dcitrus.test.distribution.projectName=Core` or
`-Dcitrus.test.distribution.projectName=Camel`.

Overview and Sessions show one expandable group. Its counts cover the shards
that have registered so far. Expand it to open a shard's waterfall or inspect
its failure. Each Maven process still closes its own session and reports its own
exit status. Reusing a group ID combines the runs in the dashboard.
