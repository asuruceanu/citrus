# GitHub Actions worker pool for Citrus Test Distribution

**Author** Andrei Suruceanu\
**Date** 2026-12-04\
**Status** Approved by the author on 2026-12-04, including Detailed Implementation and the Historical Usage correction. Implementation and deployment verification are pending.\
**Baseline** [incubator/test-distribution at 07607b9863](https://github.com/asuruceanu/citrus/tree/07607b9863a1b72f164845ece81eab2f66af0d5f)

## The problem

A Maven build running on a workstation or a GitHub Actions build runner needs temporary capacity for distributed tests. The developer needs to choose where those tests run, keep host-bound tests on the Maven host, and see the combined result in Maven. Starting a worker can delay the first distributed test. At build start, compilation may still fail and Maven may discover that every test is local.

## Overview

A developer can select a GitHub Actions worker pool when submitting a Maven build. Builds without an explicit selection use the existing placement policy. By default, discovery of the first test that needs a worker triggers a worker request. A Maven option lets the developer request one worker at build start so GitHub can queue and start it during compilation. The coordinator counts that request toward the build’s capacity even while it is queued. As discovery reveals work that can run in parallel, CTD can request additional workers within the pool’s limits.

Maven can run on a workstation or a GitHub Actions runner. Tests effectively pinned with `@LocalOnly` run on that Maven host. Distributed partitions run exclusively on workers assigned to the selected pool. The coordinator on the Mac collects results and outputs, Maven reports the combined outcome, and CTD releases this build’s workers after completion or abort.

## Goals

- Configure the maximum concurrent worker count per on-demand pool. All builds share that pool’s limit. Request only the capacity that discovered work can use and count each speculative prewarm toward the same limit.
- Run effectively pinned `@LocalOnly` tests on the submitting Maven host, including in mixed suites. Assign distributed tests and retries exclusively to the selected pool.
- Start the pool’s configurable registration deadline when CTD accepts the first remote submission. The default is ten minutes. A queued prewarm request counts toward capacity, and an already registered, eligible worker satisfies the wait immediately.
- If the deadline expires without an eligible worker, close admission, cancel the build’s outstanding worker jobs and tell Maven that distributed tests could not start. Preserve completed local results.
- Keep the coordinator and stored run results on the personal Mac. Return outcomes to Maven for normal test reporting. Release workers and cancel pending requests when the build finishes or is aborted, including an unused prewarm.
- Dispatch zero workers for an all-local build using the default startup policy.

## Non-goals

Maintaining idle workers between builds, replacing existing worker pools, and guaranteeing a GitHub queue time are outside the scope of this feature.

## Critical user journeys

| Given | When | Expected result |
| --- | --- | --- |
| A developer runs Maven on a workstation or an Actions runner and selects an on-demand pool | Discovery finds a host-pinned test and remote work | The pinned test runs on the Maven host. CTD starts enough workers for the runnable remote partitions within the pool limit. Maven receives both kinds of results. |
| A build opts to prewarm one worker and then discovers only host-pinned tests | The build finishes without a remote submission | Maven runs the pinned tests. CTD releases the prewarm. The first-registration deadline never starts. With default settings the build dispatches zero workers. |
| Maven selected the Actions pool and no eligible worker registers | The pool’s first-registration deadline expires after the first remote submission | CTD closes admission, cancels this build’s queued workers and reports that distributed tests could not start. Maven keeps completed local results. |
| An administrator investigates a slow start | The administrator opens the provisioning audit log and the pool’s Historical Usage chart | The log shows the last observed step for each requested worker. The chart attributes waiting partition demand to the selected pool even while it has zero connections. |

## Technical plan

### Submission and placement

The Maven extension opens a build session from either submission host. Extend `CreateSessionRequest` to carry the selected pool ID and optional prewarm flag. The coordinator authenticates the caller, resolves the pool and acknowledges strict placement before the launcher runs distributed tests. An older coordinator that cannot confirm the selection produces an actionable Maven error. Builds without a selection retain their existing scheduling policy.

In `TestDistributionLifecycleParticipant.afterProjectsRead`, pass the selected pool and prewarm option when opening the session. In `DistributedLauncher`, keep the existing local/remote split, including inherited pins and explicit overrides. Effective local units follow the current local executor and reporting path. Disable short-module bypass and failure fallback for units assigned to the Actions pool. Check pool ID, build ownership and capabilities on every assignment, including retries after worker loss.

### Deployment on the personal Mac

```text
External clients                         Public CTD hostname
  Maven launcher (HTTPS and SSE) ─┐
  Dashboard browser (HTTPS) ──────┼──► Home router ──► Caddy
  Actions workers (WSS and HTTPS) ┘                    │
                                                       ▼
Personal Mac · Rancher Desktop · Moby / Docker Compose
  Private container network
    Caddy ── HTTPS, WebSocket upgrades, SSE ──► CTD coordinator
                                                 ├─ PostgreSQL
                                                 │    └─ postgres-data volume
                                                 ├─ SHA-256 blob cache
                                                 │    └─ coordinator-data volume
                                                 └─ Worker provisioning SPI
                                                      └─ GitHub Actions provider
                                                           └─ outbound GitHub REST API
                                                              dispatch / monitor / cancel
```

Caddy runs in Rancher Desktop, joins the private Compose network and is the sole public application entry point. The home router forwards TCP 443 to Caddy on the Mac. Enable TCP 80 if required for certificate validation or redirects. Caddy terminates public TLS and forwards requests and streams to the coordinator over the private network. Use the branch’s HTTPS upstream at `coordinator:8765` and configure Caddy to trust its issuing CA. In this deployment, publish only Caddy’s ports. The coordinator authenticates callers and authorizes access to runs and artifacts. Workers initiate their own connections through Caddy to receive assignments, stream events and transfer blobs. The provider independently calls GitHub to manage worker jobs.

PostgreSQL stores run history and provisioning records in `postgres-data`, mounted at `/var/lib/postgresql/data`. The coordinator stores artifact bytes by SHA-256 under `/var/lib/citrus/blobs` on the separate `coordinator-data` volume mounted at `/var/lib/citrus`. Both volumes persist on the Mac through container replacement. The deployment assumes an awake Mac, automatic service restart, and a publicly reachable hostname. Validate the hosted-worker route through the router and Caddy with a WebSocket registration, an artifact transfer and an event stream. Recreate the coordinator and PostgreSQL containers with their volumes retained, then retrieve an earlier run and verify its artifact checksum. [Rendered architecture reference, pages 1–2](./github-actions-worker-pool/CTD_Personal_Mac_Rancher_Architecture.pdf) · [Branch Compose configuration](https://github.com/asuruceanu/citrus/blob/07607b9863a1b72f164845ece81eab2f66af0d5f/tools/citrus-test-distribution/docker/compose.yaml)

### Worker requests and the configured pool maximum

At discovery, the launcher sends an authenticated, repeatable notice identifying the session, module submission and available remote work. This lets the coordinator request workers during input upload. The subsequent `SubmitWorkRequest` remains authoritative for execution. Repeated notices and submission retries update the same demand record. With prewarm enabled, session creation may request one worker before discovery. An all-local build uses zero workers by default and releases any explicitly prewarmed job on completion.

Use the partition planner to estimate how many independent batches can run together, respecting capability requirements, indivisible units, explicit batch-size settings and duration estimates where available. For Actions pools, include provisionable capacity when planning from zero online workers. Otherwise the existing cold-start single-batch policy can keep a large suite on one worker. Recalculate on new module submissions and completions. Count busy workers still executing batches and avoid double-counting overlapping discovery notices and accepted submissions.

Initial sizing assumes one active partition per worker job. For a build with four runnable batches and one suitable prewarm already requested, request up to three more. For example, in a pool configured for ten workers with twenty runnable batches, reserve at most ten workers. If other builds hold eight reservations, at most two new jobs fit. The Maven build runner is outside this count. Raising the limit lets queued demand use the additional capacity. Lowering it lets existing jobs finish and pauses new admissions until occupancy falls below the new limit. Persist reservations atomically before dispatch so concurrent builds cannot both claim the last slot. Count jobs from reservation through confirmed termination, including queued, running and cancelling jobs. A prewarm unable to secure capacity must not block Maven compilation. CTD considers the oldest waiting session first and grants one reservation per eligible session per round. Confirmed demand takes precedence over speculative prewarm requests.

### Worker provisioning service provider interface (SPI)

Implement a provider-neutral Java interface on the coordinator side. An administrator configures a provisioned pool with a provider identifier. CTD resolves that identifier to an installed implementation. Existing pools with independently started workers continue to accept registrations without a provider. GitHub Actions is the first production implementation.

The interface covers three operations per worker reservation:

| Operation | Contract |
| --- | --- |
| Request a worker | Accept a stable reservation ID, session and pool IDs, and worker requirements. Return an opaque provider handle when known. Record an uncertain dispatch outcome for reconciliation before issuing another request. |
| Look up a reservation | Accept the reservation ID and any saved handle. Return the provider handle if recovered and report whether capacity is queued, active, terminal, or still unknown. An active provider job becomes eligible for tests only after CTD authenticates its worker registration. |
| Release a worker | Accept the same identifiers for a queued or running worker. Repeated release calls must be safe. The coordinator retains the reservation until it verifies termination or establishes that the request never created capacity. |

CTD owns placement, pool limits, deadlines, worker admission and durable reservation records. The provider owns its credentials, external API calls and translation of provider-specific job states. Store the provider identifier and opaque handle with each reservation so recovery uses the original provider. The Actions implementation maps the handle to its workflow run. Additional providers can implement the same contract without changing Maven submissions or the scheduler.

Exercise the contract with a test provider that simulates delayed registration, a lost dispatch response and repeated release. Run the same lifecycle checks against the Actions implementation and verify that an independently managed pool still accepts workers.

### GitHub worker lifecycle and recovery

Implement the provisioning SPI for GitHub Actions. Configure the trusted worker workflow and repository on the pool. Keep GitHub credentials with the provider. The workflow starts the existing CTD worker and connects outbound to the Mac over authenticated TLS. Bind registration to the session and its live reservation using a short-lived, single-use credential in addition to pool authentication. A registration for the wrong build or an expired reservation cannot receive a partition. The trusted workflow exchanges its GitHub Actions identity token for the registration credential. Dispatch inputs carry a nonsecret reservation identifier. Verify that credentials stay out of inputs and logs.

Store the session, reservation, dispatch correlation value, provider identifier and handle, registration deadline and termination state in the coordinator database. Send the external dispatch after recording the reservation. If GitHub accepts a request but its reply is lost, reconcile that reservation before allocating replacement capacity. The Actions provider uses the saved handle to cancel its workflow run. Treat acceptance of a cancellation request as pending until GitHub confirms termination. Use a finite workflow job lifetime so an unreachable Mac cannot leave a worker waiting indefinitely.

### Deadlines, reporting and shutdown

Start the pool’s configurable ten-minute clock when the coordinator accepts the first remote submission. Discovery, compilation and prewarming consume none of this allowance. An already eligible worker satisfies the condition immediately. Otherwise, make registration and expiry competing updates to the same persisted session state. Expiry closes admission, records a startup failure and initiates cancellation of this build’s workers. Maven can report the failure while cleanup continues. A late worker receives zero tests, and completed local results remain visible.

Once an eligible worker registers, allow the ordinary module execution timeout independently of the startup wait. Keep the existing retry budget for interrupted work and restrict replacements to the selected pool. Keep workers available across gaps between modules. On reactor completion or abort, close admission, persist received outcomes, drain active workers or cancel interrupted work, and cancel queued jobs. Recover outstanding cleanup after coordinator restart. Maven renews the session lease across module gaps. If Maven disappears and its configurable grace interval expires, CTD closes admission and reconciles the remaining workers.

### Dashboard changes for on-demand workers

Provisioning is a property of a worker pool. Use the current Worker Pools table and its existing Manage action. In pool detail, append one **Worker provisioning** card after Registration Keys (or after Edit Pool when keys are hidden). The approved Build Sessions indicator identifies the host that submitted Maven. On Overview, Recent Build Sessions uses the same submission indicator and Worker Health by Pool summarizes registered worker origins. The Workers page identifies each registration. The session waterfall identifies the worker assigned to each partition attempt.

#### Approved Create Pool flow

1. From **Worker Pools → Create Pool**, choose **Independently managed** or **On demand** and enter the pool name. Independently managed is the initial choice. **Scheduling options** contains the existing Mandatory capabilities and Split-ahead headroom fields. Headroom defaults to zero and controls advance partition planning.
2. For an independently managed pool, **Create pool** saves immediately. For an on-demand pool, **Continue to provider** opens the connection settings. The initial release lists **GitHub Actions** with the GitHub mark. The catalogue remains extensible; example providers belong in test fixtures.
3. **Provider connection** groups Repository, Workflow, Allowed ref, Runner profile and Credential reference. **Worker limits** groups the required, configurable positive maximum concurrent workers with the registration timeout (default ten minutes). All eight fields, including Provider, have individually accessible help. Back preserves the draft. Cancel discards it.
4. Validate the name, provider settings and limits. Save the pool and its binding atomically after validation. Return to the existing pool table with its stable ID and zero connected workers. Creation records configuration; a Maven build triggers provisioning. Only administrators can create a provider binding. Preserve existing permissions for creating independently managed pools.

#### Approved Edit Pool flow

**Manage** opens the existing pool detail screen. The provisioning card follows the existing detail sections. For an on-demand pool, show the bound provider, mode, worker maximum and timeout. In **Configure provisioning**, the GitHub mark and **GitHub Actions · On demand** identify the read-only binding. Administrators can edit the repository, workflow, allowed ref, runner profile, credential reference, limit and timeout. **Check configuration** performs read-only validation, **Save provisioning** commits valid settings and **Cancel** restores the saved configuration. Keep the pool ID, mode and provider stable across edits and reject a binding switch at the API. To use a different worker source, create a new pool and select its ID in Maven.

Independently managed pools retain their existing registration flow. The pool view shows configuration; worker reservations remain internal coordinator data. Maven receives run outcomes through the existing reporting path.

#### Approved Build Sessions origin indicator

Show where Maven submitted the build. An invocation on a workstation retains a Local laptop marker even when every distributed partition executes on GitHub Actions. In the Session cell show the GitHub mark and GitHub Actions for a GitHub Actions launcher, a laptop and Local for a known workstation invocation, and Unknown when origin was not recorded. Use a visible label and an accessible description. Preserve the existing group expand/collapse control. Each expanded shard has its own marker. Derive the parent from every shard in the group, including collapsed rows: identical origins share one marker, distinct known origins show Mixed origins, all missing metadata shows Unknown, and a partly recorded group shows Origin incomplete. Include per-origin shard counts in the group description.

The Maven extension records an optional submission-origin value when creating the reactor session. Persist it on the session and return it in the session list projection. Treat absent metadata from older launchers and unsupported/undetermined environments as unknown. Keep this separate from worker registrations, pool selection, branch names and local-test counts. Use the same session-cell renderer in the Build Sessions explorer and the approved Overview presentation. Verify single sessions, groups, historical records, status filtering and a workstation submitting to an Actions pool.

#### Origin icons on Overview · approved

**Recent Build Sessions.** Reuse the approved session icon and text in the existing Session cell. A laptop means Maven submitted from a workstation. The GitHub mark means Maven submitted from GitHub Actions. Apply the same all-shard aggregation to collapsed groups and display each shard’s own origin when expanded. Hover or keyboard focus explains the icon as a Maven submission origin.

**Worker Health by Pool.** Use the existing icon position beside the pool name. Show a laptop when all registered workers are explicitly local and the GitHub mark when all are on GitHub Actions. The tooltip gives counts for every recorded worker origin in the pool, including offline registrations, matching the denominator of “Workers online.” For multiple known origins, use the mixed icon. If any registration lacks an origin, use the question mark and include the unknown count. An empty pool keeps the grid icon with “No registered workers.” Source the icon from worker registration metadata and use the shared provider icon catalogue. The online and slot counts retain their existing meanings.

In the [interactive Overview prototype](./github-actions-worker-pool/prototypes/overview-origin-preview.html), expand the mixed build or focus the icon for **Shared workers** to inspect its recorded and unknown worker counts.

#### Origin beside each worker on Workers · approved

Place the origin icon between the disclosure chevron and the worker ID in each existing Worker cell. The laptop identifies a worker explicitly registered as local. The GitHub mark identifies a GitHub Actions worker. A question mark identifies a worker whose registration has no recorded origin. Read each worker’s own registration even when it belongs to a pool with a recognizable name. Offline workers retain their last recorded origin.

Hover or keyboard focus on the disclosure shows the full worker ID and origin. Its accessible name includes both. Clicking, tapping, or pressing Enter or Space expands the same row, where **Worker origin** appears as text next to the identity details. Use the shared icon catalogue and the worker list projection used by Overview. Verify that icons follow the correct worker through search, state filters, pagination and expansion in both themes and on narrow screens.

The approved [Workers prototype](./github-actions-worker-pool/prototypes/workers-origin-preview.html) is also accessible through **View Workers** on the [Overview prototype](./github-actions-worker-pool/prototypes/overview-origin-preview.html).

#### Worker location in the session waterfall · approved

A developer can start Maven on a laptop and send all distributed work to GitHub Actions. The Build Sessions list shows a laptop for that submission. Opening **Waterfall & Partitions** shows the GitHub mark beside each Actions worker that received a partition.

| Location | Placement and behavior |
| --- | --- |
| Worker Swimlane Gantt Waterfall | Place one icon immediately before each displayed worker name. Slot and Inputs lanes continue to share their worker label. Hover or focus the label to read the worker location and full worker ID. Keep timeline colors available for modules and outlines for partition state. |
| Partition Breakdown | Place the same icon before the worker ID in the existing Worker cell. Each attempt shows its own assigned worker, including lost attempts and retries. Search, sorting and filtering carry the icon with its row. |

Use the GitHub mark for a GitHub Actions worker and a laptop for a worker explicitly identified as local to the workstation. An assigned worker with missing origin gets a neutral question mark labeled **Worker origin unknown**. An unassigned partition retains **Unassigned** in the timeline and **pending** in the table, without an icon. Expose the location as accessible text and on keyboard focus. The existing **Local execution** summary continues to report tests that ran directly on the Maven host, including `@LocalOnly`.

Record origin when the coordinator assigns an attempt. For a provisioned worker, use its verified registration and the provider bound to the reservation. For a workstation worker, require an explicit local registration or trusted local configuration. Persist the worker ID and origin with the attempt so the history remains readable after disconnection, pool edits or worker retirement. The frontend resolves a stable origin key through the shared icon catalogue. A future provider can supply a display label and a supported icon, with a generic worker icon as the fallback. A worker name, selected pool or Maven launcher alone cannot establish worker location. If an identifier is reused across origins, separate those swimlanes by recorded identity and origin.

The [interactive waterfall prototype](./github-actions-worker-pool/prototypes/waterfall-worker-origin-preview.html) has separate sample sessions for GitHub Actions workers, local workers, and older records with missing origin. The examples also show a retry moving to another worker and an unassigned partition.

#### Historical Usage · pool-specific demand

Historical Usage has three chart views. **Active jobs** counts build sessions, **Worker utilization** covers the fleet, and **Worker pool utilization** names each pool above its own chart. A point summarizes a time bucket that may include several workers and sessions. Keep those charts and their existing labels. Workers and the session waterfall identify individual workers. Build Sessions identifies the Maven submission host.

The change belongs in the per-pool **Desired** series. Today the sampler groups active and pending partitions by capability requirements. The aggregator distributes this demand among compatible pools using priority and connected capacity. When Maven selects an on-demand pool, that pool owns the demand throughout the wait for registration and across retries. Otherwise an idle workstation worker with matching capabilities can make local demand appear on the chart for a build that can run only on Actions. [Usage sample builder](https://github.com/asuruceanu/citrus/blob/07607b9863a1b72f164845ece81eab2f66af0d5f/tools/citrus-test-distribution-coordinator/src/main/java/org/citrusframework/distribution/coordinator/UsageSampleBuilder.java) · [Historical usage aggregator](https://github.com/asuruceanu/citrus/blob/07607b9863a1b72f164845ece81eab2f66af0d5f/tools/citrus-test-distribution-coordinator/src/main/java/org/citrusframework/distribution/coordinator/HistoricalUsageAggregator.java)

For example, Maven on a Mac submits two pending partitions to the Actions pool while a compatible local worker is idle. At that sample, Actions reports **Desired 2, Connected 0, Utilized 0**. The local pool gains zero demand from this build. When the first Actions worker registers, it counts as connected. It counts as utilized once it is busy. A queued prewarm has no worker connection or partition demand of its own. A registered idle prewarm counts as connected. On timeout or completion, subsequent samples exclude terminal demand. Each chart point continues to report the existing per-metric peak within its time bucket.

#### Administrator provisioning audit log

Add **Provisioning audit log** to the existing **Administration** section alongside Users, Authentication Providers and Pool credentials. Provisioning spans administrator checks, Maven submissions, worker connections and asynchronous provider cleanup. A chronological log grouped by operation gives administrators one place to diagnose all four. Keep Worker Pools focused on configuration and Build Sessions focused on build outcomes and submission origin.

**Investigation flow.** Search by pool, session or request ID and filter by operation outcome. Open a configuration check or worker request. The header shows actor, pool, session when available, requested and registered counts, first failure and a suggested next check. Each timestamped step expands to show supporting evidence. Filter a multi-worker request by its stable reservation ID; retain request-wide events as context. After admission, show the assigned CTD worker ID alongside the reservation and provider handle. Before registration, only the requested slot and known provider identifiers exist.

**What to capture.** Record each observed lifecycle transition: configuration check initiated, credential reference resolution, repository/workflow access check, prewarm or discovered demand, capacity waiting or granted, dispatch attempt and acknowledgement, observed provider queue/start, worker handshake received, credential and ownership validation, accepted or rejected registration, first assignment, worker loss or retry, deadline or abort, drain, cancellation request, acknowledgement and confirmed release. Include administrator, Maven or coordinator as the initiator and distinguish worker attempts across retries. Use CTD events for local decisions and provider observations for external state. If a worker never reaches CTD, report the last confirmed stage and the missing handshake; avoid diagnosing a specific router, TLS or credential fault without evidence.

**Result semantics.** Each event records a timestamp, observed source, human-readable step, normalized outcome, attempt number and safe diagnostic code. Use Passed and Failed for a completed step, Waiting for an outstanding transition and Skipped for an inapplicable step. Keep the original failure visible when subsequent cleanup succeeds. Report provider cancellation acceptance separately from final termination. A registration timeout is a startup failure; assertion failures belong to existing test reports. Read-only checks produce an audit trail and dispatch zero workers.

**Implementation and access.** Add an append-only provisioning event store alongside operational reservations. Persist local business transitions and their audit events in the same transaction. Give each event a stable ID and sequence; reconcile external observations after ambiguous dispatch or restart and deduplicate repeated notifications. Index by operation, pool, session, reservation, outcome and occurrence time. Expose paginated list/detail reads and authorize them server-side for administrators alone. Preserve stable IDs if configuration changes later. Allowlist safe structured diagnostics, redact sensitive values before storage and omit raw headers, tokens, secrets, unfiltered provider responses and test payloads. Configure retention explicitly before rollout. The dashboard refreshes from persisted events following reconnect and can display an incomplete trail or unknown provider state.

**Acceptance.** Exercise both successful and denied connection checks, a denied registration followed by successful cleanup, two workers under one request, unknown dispatch status after restart, filtered navigation, and direct API denial for non-admin roles. Verify safe diagnostics, stable ordering, deduplication and linkage between the pre-registration slot and registered worker. The [interactive audit preview](./github-actions-worker-pool/prototypes/provisioning-audit-preview.html) uses sample data and simulates no external calls.

#### How a provider integrates

The coordinator publishes a versioned catalogue of installed providers, filtered by permission. Each implementation supplies a stable identifier, display name and a declarative settings description. Each field has a stable key, a plain-language label, a supported control type, required or optional status, and relevant choices, constraints, defaults and help. A provider can supply an optional trusted icon asset alongside its display name. The shared picker renders the icon and name together, using a neutral icon when a provider has no asset. The dashboard owns layout, accessible controls and validation feedback. Its initial controls cover text, number, choice, toggle and server-side credential reference. The provider validates submitted values on the server and returns field-keyed errors. An unsupported required control leaves the configuration read-only with an explanation, protecting saved values during version skew.

For example, the GitHub Actions provider describes Repository, Workflow, Allowed ref, Runner profile and Credential. The common editor renders those fields. A future provider can describe a region and machine profile with the same controls. Adding a provider that fits the contract requires its backend implementation, descriptor and help text. A genuinely new interaction can extend the common contract and its renderer for reuse across providers.

The pool editor reads provider settings, limits and available configuration checks. The coordinator handles worker admission, execution and cleanup internally.

#### Permissions, failures and recovery

Administrators manage trusted execution destinations and credential references. Maintainers use existing authorized build-stop operations. Members can inspect their permitted run details and copy Maven settings. Enforce permissions on every API operation and return only permitted descriptor fields and values. Label provider credentials by purpose and display their reference and status. Keep secret material out of dashboard responses, storage and events.

**Approved credential validation and recovery.** When a credential reference cannot authorize the configured workflow, show the error beside Credential reference, associate it with that input for assistive technology and preserve the other edits. A failed check or save leaves the saved pool configuration intact. The administrator can correct the reference, check again and save. A successful check reports validation only; the worker starts in response to build demand or an explicit Maven prewarm.

**Approved maintainer view.** Display the saved provider, mode, configured worker maximum and registration timeout as a read-only summary. Explain that an administrator can update provisioning settings. Retain the maintainer’s existing permissions for ordinary pool settings. Omit credential material and provisioning mutation controls from the maintainer view; the coordinator also enforces the permission on direct API requests.

Prevent deletion of a provider binding while the coordinator still needs it for cleanup.

After reconnect, reload the saved settings and handle concurrent edits through configuration revisions.

#### UI acceptance checks

Use the same dashboard build to configure and validate two providers with different settings. Verify that independently managed pools still work.

Cover permission checks, revoked credentials, keyboard navigation and inline validation. Verify that the pool editor never reads or renders per-build reservations. Test demand, deadlines and cleanup at the coordinator level.

### Interfaces and verification

The changes reach the Maven lifecycle extension, launcher and coordinator client, the protocol session and pool records, coordinator scheduling and worker registration, JDBC persistence, and a new provider and worker workflow. Expose provider configuration in pool detail. Return test outcomes through existing reporting. Keep test failures distinguishable from startup and execution failures. The coordinator-side changes center on `SessionCoordinator`, `AgentPoolRegistry` and `JdbcDistributionStore`. [Branch source](https://github.com/asuruceanu/citrus/tree/07607b9863a1b72f164845ece81eab2f66af0d5f/tools)

Verify a mixed build from each submission host, an all-local build with and without prewarm, and concurrent builds competing for the last available slot at different configured limits. Exercise a worker registering immediately before and after expiry, a lost dispatch response, an interrupted reactor and coordinator restart during cancellation. On a real hosted runner verify the route to the Mac, input transfer, local and remote test reports, and terminal job cleanup. These acceptance checks run during implementation and deployment verification.

## Alternatives Considered

| Alternative | Decision and reason |
| --- | --- |
| Give the Actions pool highest priority | Maven explicitly selects a binding pool. Priority alone allows an idle worker in another pool to take distributed work when Actions workers are busy or unavailable. |
| Run Maven a second time inside a GitHub checkout | Start the CTD worker in Actions and use the inputs discovered by the original Maven build. A second checkout can miss uncommitted changes or generated inputs and would duplicate test discovery and reporting. |
| Share one timeout between worker startup and test execution | Measure startup from the first remote submission and give execution its own allowance. A worker registering at 9:59 of a ten-minute wait still needs time to run its partition. |
| Prewarm on every build | Start at discovery by default and offer one speculative worker by explicit Maven opt-in. Unconditional prewarming would start jobs for compilation failures and all-local suites. |
| Always dispatch the full configured pool size | Size requests from parallel work and respect the pool’s configured limit. A build with two independent batches can use two workers. Requesting further workers would occupy capacity that another build could use. |
| Call GitHub Actions directly from the scheduler | The requested SPI gives providers responsibility for dispatch, status lookup and cancellation. Embedding workflow IDs, API credentials and cancellation rules in the scheduler would force each future provider to change shared scheduling code. |

## Detailed Implementation

Paths are relative to the repository at the baseline above. Java basenames in each step are under the named module’s existing package root and the indicated package. New modules follow the sibling CTD JAR layout under the `citrus-tools` parent. No file deletions are planned.

1. **Create two Maven modules and package the provider with the coordinator.**

   ```text
   tools/
   ├── citrus-test-distribution-provisioning-spi/               new Java JAR
   ├── citrus-test-distribution-provisioner-github-actions/     new Java JAR
   ├── citrus-test-distribution-coordinator/                    orchestration and storage
   ├── citrus-test-distribution-protocol/                       Maven/worker/coordinator wire types
   ├── citrus-test-distribution-ui/                             shared dashboard assets
   ├── citrus-test-distribution-worker/                         executes assigned partitions
   ├── citrus-test-distribution/                                JUnit launcher
   └── maven/citrus-test-distribution-maven-extension/          reactor lifecycle

   Coordinator ──compile──► SPI ◄──compile── GitHub Actions provider
   Coordinator ──runtime──► GitHub Actions provider
   Maven extension, launcher and worker ──► existing wire protocol
   Dashboard ──HTTP/events──► coordinator
   ```

   Register both children in `tools/pom.xml`. Create a `pom.xml` in each new module. Give the SPI only Java types in its public contract; keep transport, JSON and vendor libraries private to implementations. In `tools/citrus-test-distribution-coordinator/pom.xml` declare the SPI at compile scope and the first provider at runtime scope so the existing manifest launcher and sibling `lib/` distribution include both. Verify both the packaged launcher and Docker image, since a provider visible to Maven tests can still be missing from the runtime classpath. Future providers can be packaged as peer JARs with a service entry and included in the coordinator launch classpath. This layout adds two release artifacts and allows a provider to compile against the SPI alone. Putting the contract inside the coordinator would require provider authors to depend on the server.

2. **Specify the Java extension point and packaged discovery.** In the SPI module under `org.citrusframework.distribution.provisioning`, add `WorkerProvisioner.java` for descriptor, read-only configuration validation, request, lookup and release operations. Add `ProviderDescriptor.java` for versioned fields, capabilities and validation errors, and `WorkerReservation.java` for the request, lookup and result value types. Requests carry immutable pool/session/reservation IDs and a configuration revision. Results carry normalized state, optional opaque handle, safe diagnostic and last observed time. Distinguish definitive absence from an inconclusive lookup. In coordinator package `coordinator`, add `WorkerProvisionerRegistry.java` to load installed providers with Java ServiceLoader; reject duplicate identifiers and incompatible descriptors with an actionable diagnostic. An unavailable provider disables new dispatch for its bindings and leaves recovery records visible. Use `WorkerProvisionerRegistryTest.java` for missing, duplicate and unsupported-version cases.

3. **Persist reservations and configuration before external calls.** Add `V8__worker_provisioning.sql` beside V7 in the coordinator’s migration resources. Create provider configuration revisions, a session placement record, per-submission demand records and a reservation ledger. Index by pool and nonterminal state, session, and provider handle; use unique session/submission keys and reservation IDs. Keep credential references in configuration and credential material in the server’s secret store. Extend `store/DistributionStore.java` and `store/JdbcDistributionStore.java`; put reservation queries and transactions in new `store/JdbcWorkerReservationStore.java`. Store maxConcurrentWorkers on the pool. Read the current limit and serialize admission on the pool row, count occupied reservations and insert requests in one transaction, then commit before dispatch. Mark cancellation requested durably before calling release. A restart scans unfinished work and recovers the saved provider and configuration revision. Existing pools default to independent mode. Keep new wire fields optional for historical records. Extend `JdbcDistributionStoreTest.java` and `JdbcDistributionStorePostgresIT.java` to cover migration, concurrent admission at limits below and above ten, and changes to a running pool’s limit, repeated submissions and recovery.

4. **Carry selection, discovery and startup timing through Maven.** In protocol `config/DistributionSettings.java`, add `citrus.test.distribution.poolId` and `citrus.test.distribution.prewarm` (default false). In `model/CreateSessionRequest.java` and `BuildSessionResponse.java` carry the selection and server acknowledgement. Add `model/WorkerDemandRequest.java` with a submission key and grouped capability/parallel-work estimates; add the key to `SubmitWorkRequest.java`. In extension `TestDistributionLifecycleParticipant.java`, open one reactor session, request at most one prewarm and propagate the selection to both Surefire and Failsafe through `SurefirePluginMutator.java`. In launcher `DistributedLauncher.java` announce discovered remote demand before input upload; match the accepted work to the same key through `CoordinatorHttpClient.java`. Add an authenticated, idempotent `PUT /api/v1/sessions/{id}/worker-demand/{submissionKey}`. Supersede estimates with accepted partitions. Preserve local pins, local reports and explicit distribution opt-outs. Fail closed on unacknowledged strict placement. Keep completed local results when startup fails. Extend `DistributionSettingsAndPathRewriterTest.java` and `DistributedLauncherTest.java`; add `TestDistributionPrewarmIT.java` in the extension for repeated modules, opt-outs, all-local, cancelled and mixed runs.

5. **Enforce demand, admission and cleanup on the coordinator.** In `coordinator/AgentPoolRegistry.java`, resolve the stable pool binding and revision. In `SessionCoordinator.java`, plan parallelizable batches with provisionable capacity available at cold start. Filter all assignments and retries by pinned pool, session and worker capabilities. Add `WorkerProvisioningService.java` to handle reservations, provider calls, transitions and restart reconciliation. Start with the oldest waiting session and grant one reservation per eligible session per round. Carry excess demand into the next round. A speculative request yields to waiting confirmed demand when allocating a free slot. Keep the deadline per session, set once by the first accepted remote submission and satisfy it only with an eligible worker. Serialize expiry and registration on the same admission decision; neither receipt of a provider callback nor a provider “running” state starts execution. Separate module execution time from registration wait. Wire service startup, periodic recovery and shutdown into `DistributionCoordinatorVerticle.java`. Expire abandoned ownership using a renewable Maven session lease and a documented configurable grace interval; module gaps alone never signal completion. Include lease renewal in `CoordinatorHttpClient.java` and Maven lifecycle handling. Verify with `SessionCoordinatorTest.java` and new `WorkerProvisioningServiceTest.java` using a controllable clock and fake provider. Exercise simultaneous builds, late workers, prewarm during a long compile and recovery after every external-call boundary.

6. **Implement the first provider and trusted worker bootstrap.** In the provider module, add `GitHubActionsProvisioner.java` for descriptor and state mapping and `GitHubActionsClient.java` for repository-scoped workflow dispatch, lookup and cancellation. Register the implementation in `src/main/resources/META-INF/services/org.citrusframework.distribution.provisioning.WorkerProvisioner`. Start with one workflow run per reservation so cancellation has the same scope as one worker. Include the nonsecret reservation ID in the trusted workflow’s run name. Persist returned run IDs, reconcile an ambiguous response against the exact workflow/ref and reservation correlation, and hold the slot if identity is still uncertain. Bound polling, respect retry signals and distinguish revocation from transient transport loss. The worker workflow in `.github/workflows/ctd-worker.yml` accepts only a reservation identifier and safe, validated settings. Use an approved worker binary with a pinned digest. End the job when the worker drains and set a finite job timeout.

   The trusted workflow exchanges a short-lived GitHub Actions identity token for a single-use CTD registration credential. Add `GitHubWorkerIdentityVerifier.java` in the provider and a small optional identity-verification capability in `WorkerProvisioner.java`. Check signature, issuer, audience, expiry, repository identity, workflow/ref, run ID and attempt against the reservation. The generic coordinator checks ownership, deadline and one-time redemption. Bind the token to the pool and session and keep the pool’s existing authentication policy. Bind any existing pool secret through the trusted workflow’s secret configuration, never through dispatch inputs. In protocol `model/WorkerRegisterPayload.java` and worker `DistributionWorkerConfig.java` / `DistributionWorkerClient.java`, carry optional reservation credentials on the authenticated registration path. Keep credentials out of test JVM environments and logs. Add `GitHubActionsProvisionerTest.java`, `GitHubWorkerIdentityVerifierTest.java` and coordinator `ProvisionedWorkerRegistrationIT.java` for mismatched runs, expiry, replay, queued cancellation and pre-existing worker compatibility. [GitHub workflow identity claims](https://docs.github.com/en/actions/reference/security/oidc)

7. **Expose pool-scoped provisioning information.** Register new `coordinator/WorkerProvisioningRoutes.java` in `DistributionCoordinatorVerticle.java` for provider catalogue, pool configuration, and configuration validation. Enforce role checks in `DistributionAccess.java`, sanitize diagnostics and links, handle revision conflicts and refresh pool data after reconnect. Use durable reservation timestamps for pending release and deadline accounting. Cover redaction, unauthorized maintainer validation or mutation requests, rejected credential checks with no configuration write or worker dispatch, stale edits and second-provider descriptors in `WorkerProvisioningRoutesIT.java`. Keep provider diagnostics outside the Build Sessions UI contract.

8. **Implement the approved Create Pool and Edit Pool flows.** Wire the two-stage on-demand creation form and the single-stage independently managed path to the existing Create Pool action. Share the descriptor field renderer between creation and editing. Preserve drafts across Back, reject invalid input without a partial pool record, and return to the original table on successful creation. In the existing dashboard `app.js`, mount the card in `renderAgentPools()` after the existing detail sections. Implement the descriptor editor in `provisioning/settings.js`. Reuse existing card, form, table, button and theme styles. Update the Worker Pools help topic in `help/guide.js`. Add descriptor unit coverage in `tests/unit/provisioning-settings.test.js` and browser coverage in `tests/screenplay/worker-provisioning.screenplay.spec.ts`. Verify the same frontend with GitHub Actions and a test-only provider fixture, keyboard navigation, independently managed pools, permissions and configuration validation. Verify the approved Build Sessions origin indicator for both Maven submission hosts. For Overview, reuse the same session-table renderer, expose the recorded origin in the worker list projection, and extend the existing pool health heading. Check groups before and after expansion, mixed and missing worker origins, an empty pool and keyboard-accessible descriptions. On Workers, use the recorded worker origin in `renderWorkerRow()`, expose it through the existing disclosure, and cover search, filters and offline records. For the approved session waterfall, extend the partition-attempt history projection and use the same worker-origin presentation in `renderWaterfallSvg()` and `renderPartitionBreakdown()`. Check a workstation submitting to Actions, explicit local workers, reassignment on retry, retired workers, old records, unassigned rows, collapsed slot labels, keyboard focus and the expanded waterfall.

9. **Attribute Historical Usage demand to the selected pool.** In `SessionCoordinator.sampleUsageNow()`, pass the session’s selected pool ID when sampling each remote partition. Extend `UsageSampleRecord.JobDemandBucket` with an optional selected pool ID. In `UsageSampleBuilder.java`, group by both this ID and required capabilities so concurrent builds with identical requirements and different placement rules remain distinguishable. In `HistoricalUsageAggregator.java`, assign pinned demand to its sampled pool first, even at zero capacity or when demand exceeds the configured worker maximum. Deduct any connected capacity consumed by that demand before distributing unbound demand under the existing capability and priority rules. Respect the existing filter and global totals, including deduplication by session ID. A pool excluded by the filter cannot transfer its pinned demand to another pool. Samples written before the new field retain their original unbound interpretation. Read historical placement from the sample. Direct Maven-host tests do not create distributed demand.

   Extend `HistoricalUsageAggregatorTest.java` and cover the sampler in `UsageSampleBuilderTest.java`. Exercise a cold selected pool alongside a higher-priority compatible local pool, simultaneous pinned and unbound demand, prewarm before submission, terminal cancellation, and deserialization of pre-feature samples. Assert that an accepted partition counts once across a retry and that identical-capability builds pinned to different pools keep separate totals. The existing usage endpoint and chart shapes serve these results.

10. **Implement administrator audit reads and event capture.** Add coordinator migration `V9__provisioning_audit_events.sql`, store `JdbcProvisioningAuditStore.java` and routes `ProvisioningAuditRoutes.java`. Wire configuration validation, orchestration, admission and provider reconciliation into the common audit event writer. Extend UI `auth/navigation.js` with an admin-only route and `admin/provisioning-audit.js` with operation filters and expandable per-worker histories. Add `ProvisioningAuditRoutesIT.java` and `provisioning-audit.screenplay.spec.ts` for role enforcement, failure attribution, cleanup and redaction. Build Sessions uses the separate submission-origin projection.

11. **Package and verify the Mac deployment.** Add opt-in `tools/citrus-test-distribution/docker/compose.rancher.yaml` and `Caddyfile` alongside the existing stack. Override the coordinator’s published ports, retain its private service address, disable local-worker replicas for this profile, and mount persistent Caddy certificate data. Retain the PostgreSQL and coordinator blob volumes. Configure Caddy’s trusted upstream CA, public TLS, worker WebSockets and streaming responses. Document exact Compose merge behavior and verify the merged configuration has only Caddy’s public ports. Update the sibling `README.md`, `src/manual/tools-test-distribution.adoc` and `src/manual/tools-test-distribution-dashboard.adoc`. Add dashboard screenshot `src/manual/images/ctd/provisioned-pool.png` after UI approval. Verify a local packaged launcher with no provider configured, a hosted passing and failing test with a local pin, an interrupted Maven build, contention for the last available slot and credential rotation. Recreate coordinator and database containers with volumes retained and verify prior outcomes and a blob checksum. Run coordinator and provider tests on HSQLDB and applicable PostgreSQL cases with the Maven reactor, the UI browser suite, then the real Actions canary. These checks remain pending implementation.

### UI review record

Open the linked HTML files in a browser from a local checkout to interact with the approved screens. The prototypes use sample data.

The author approved the [Worker Pools table](./github-actions-worker-pool/prototypes/github-actions-only-preview.html#pools), [Create Pool](./github-actions-worker-pool/prototypes/github-actions-only-preview.html#new-pool), [provider step](./github-actions-worker-pool/prototypes/github-actions-only-preview.html#provider-preview) and [Edit Pool](./github-actions-worker-pool/prototypes/github-actions-only-preview.html#edit-provisioning). The author also approved both secondary states in pool detail on 2026-12-04.

- [Credential check and recovery](./github-actions-worker-pool/prototypes/pool-credential-review.html). A field-level error identifies the invalid reference, preserves the other inputs and permits a corrected check and save without requesting a worker.
- [Maintainer view](./github-actions-worker-pool/prototypes/pool-maintainer-review.html). A maintainer can read the provisioning summary while retaining existing ordinary pool-management permissions. Dispatch credentials and administrative provisioning controls stay outside the maintainer view.

On 2026-12-04 the author approved the [Workers page icons](./github-actions-worker-pool/prototypes/workers-origin-preview.html), [Overview icons](./github-actions-worker-pool/prototypes/overview-origin-preview.html) and [session waterfall icons](./github-actions-worker-pool/prototypes/waterfall-worker-origin-preview.html), including Partition Breakdown. On the same date, the author approved Detailed Implementation, including the Historical Usage correction that attributes pinned demand to the selected pool. The existing charts display those values. Worker Pools visual review is complete. The author approved [Build Sessions origins](./github-actions-worker-pool/prototypes/build-session-origin-preview.html) for individual sessions, grouped builds and expanded shards on 2026-12-04. On 2026-12-04 the author accepted the [administrator provisioning audit prototype](./github-actions-worker-pool/prototypes/provisioning-audit-preview.html) as the current baseline, including its Administration placement, per-worker step history, outcome labels and failure diagnostics. Reconnects, stale configuration revisions and missing provider descriptors use the existing form and feedback patterns and are covered by implementation checks. Coordinator-side authorization, real credential validation and live hosted-worker tests require implementation.

## Reconciliation with the concepts brief

The brief’s zero-dispatch check for all-local suites applies to the default startup policy. The author subsequently approved one opt-in prewarm at build start. It counts toward the pool maximum and is released even when Maven submits no remote work. The configurable ten-minute registration clock still starts only with the first remote submission. Ten workers is an example configured maximum.

The approved design adds a discovery demand notice, two Maven modules for the provisioning SPI and Actions provider, a workflow identity exchange, and a renewable Maven session lease. It specifies Caddy as the public entry point to the Mac and the private Rancher Desktop deployment. Provider configuration and audit APIs, recorded submission and worker origins, and selected-pool attribution in Historical Usage complete the dashboard contract. The resulting design has no unresolved conflict with the brief and the author’s subsequent decisions.

*Drafted with EGM.*
