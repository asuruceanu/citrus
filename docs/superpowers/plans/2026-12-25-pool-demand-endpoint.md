# Pool Demand Endpoint Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let an autoscaler read how many workers an independently managed pool needs, with a key that can do nothing else.

**Architecture:** Pools get an optional minimum and maximum. A pure calculator turns the coordinator's live state into a wanted worker count. A new route serves it to signed-in users and to a new kind of key, which has its own tables and is accepted only on that route.

**Tech Stack:** Java 21, Vert.x Web, JDBC (HSQLDB and PostgreSQL), Flyway, JUnit Jupiter with AssertJ, plain JavaScript UI with Jest and Playwright, AsciiDoc.

**Spec:** `docs/superpowers/specs/2026-12-25-pool-demand-endpoint-design.md`

## Global Constraints

- Independent pools only. On-demand pools keep `maxConcurrentWorkers` and refuse the new limits.
- Limits: both or neither; `0 <= minWorkers <= maxWorkers`; `1 <= maxWorkers <= 1000`. They never stop a worker from joining.
- An error response never carries a worker count. Demand responses carry `Cache-Control: no-store`.
- Keys look like `ctas_<8>_<32>`, are stored only as a SHA-256 hash, are shown once and are sent as `Authorization: Bearer`.
- The protocol number (`ProtocolVersion.CURRENT`) and the usage chart's results do not change.
- No new dependencies. New files carry the Apache 2.0 header. Project documents do not name competing products.
- SQL must run on HSQLDB and PostgreSQL.

Paths below use these short forms:

| Short | Path |
|---|---|
| `COORD` | `tools/citrus-test-distribution-coordinator/src/main/java/org/citrusframework/distribution` |
| `CTEST` | `tools/citrus-test-distribution-coordinator/src/test/java/org/citrusframework/distribution` |
| `MODEL` | `tools/citrus-test-distribution-protocol/src/main/java/org/citrusframework/distribution/model` |
| `UI` | `tools/citrus-test-distribution-ui/src/main/resources/META-INF/resources/dist-ui` |
| `UITEST` | `tools/citrus-test-distribution-ui/tests` |
| `MANUAL` | `tools/citrus-test-distribution-manual/src/main/asciidoc` |

Commands, with `X` as the test class (or `Class#method`; separate several with commas, never `+`). A build
with no `Tests run` line ran nothing and proves nothing. PostgreSQL tests need Docker:

```bash
# UNIT X
./mvnw -B -ntp -pl tools/citrus-test-distribution-coordinator -am test -Dtest=X -DforkCount=3 -Dsurefire.failIfNoSpecifiedTests=false
# IT X
./mvnw -B -ntp -pl tools/citrus-test-distribution-coordinator -am verify -Dtest=NoUnitTests -Dit.test=X -DforkCount=3 -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false
```

## Review Focus

1. **A worker reconnects while its old socket is still open.** It counts as one worker with no extra free slot. (Task 2)
2. **A build is aborted with partitions still waiting.** Its waiting work drops to zero at once, so no workers start for it. (Task 2)
3. **An administrator lowers the maximum below the number of busy workers.** The count is the new maximum. (Task 2)
4. **The database has no free connection.** The caller gets `503` without a count, never a zero. (Task 4)
5. **A key is tried on lookalike paths** (`/demand/`, `/demand/x`, `/%2e%2e/keys`). It gets `403` and no data. (Task 4)

---

### Task 1: Worker limits on a pool

**Files:**
- Create: `tools/citrus-test-distribution-coordinator/src/main/resources/org/citrusframework/distribution/migration/V24__pool_demand.sql`
- Create: `COORD/coordinator/WorkerLimits.java`
- Modify: `MODEL/AgentPoolRecord.java`, `MODEL/AgentPoolSummary.java`
- Modify: `COORD/store/JdbcDistributionStore.java` (`POOL_COLUMNS`, `upsertAgentPoolSql`, `upsertAgentPool`, `insertPool`, `writePool`, `mapPool`)
- Modify: `COORD/coordinator/AgentPoolRegistry.java`, `COORD/coordinator/SessionCoordinator.java` (pool create, update, both `AgentPoolSummary` constructions), `COORD/coordinator/DistributionCoordinatorVerticle.java` (`PoolRequest`, POST and PUT)
- Test: `CTEST/store/JdbcDistributionStoreTest.java`, `CTEST/coordinator/DistributionCoordinatorServerTest.java`

**Interfaces:**
- Produces: `Integer minWorkers()` and `Integer maxWorkers()` as the last two components of `AgentPoolRecord` and `AgentPoolSummary`. Keep today's full constructors as overloads that pass `null, null`.
- Produces: `record WorkerLimits(Integer minWorkers, Integer maxWorkers)` with `static final WorkerLimits NONE`. Its constructor enforces the limits rule with `IllegalArgumentException`.
- Produces: the tables Task 3 uses.

- [ ] **Step 1: Write the failing tests**

`JdbcDistributionStoreTest.persistsWorkerLimitsOfAPool`, modelled on `persistsSplitAheadWorkersOfAPool`: insert a pool with limits 1 and 20, read 1 and 20; upsert with 0 and 5, read 0 and 5; upsert with nulls, read nulls.

`JdbcDistributionStoreTest.poolDemandMigrationKeepsExistingPoolsWithoutLimitsOnHsql`: `migrateTo(store, url, "23")`, insert a pool by SQL, `store.initialize()`, then both limits are null.

`DistributionCoordinatorServerTest.workerLimitsCanBeSetPreservedAndCleared`, modelled on `independentPoolSlotsCanBeSetPreservedAndCleared`:

```java
var created = api("POST", pools, Map.of("displayName", "Local", "minWorkers", 1, "maxWorkers", 20));
assertThat(created.statusCode()).isEqualTo(201);                              // summary shows 1 and 20
// PUT {"displayName":"Renamed"}               -> 200, still 1 and 20
// PUT {"displayName":"Local","maxWorkers":5}  -> 200, now 1 and 5
// PUT {"displayName":"Local","minWorkers":null} -> 400, still 1 and 5 (only one limit would remain)
// PUT {"displayName":"Local","minWorkers":null,"maxWorkers":null} -> 200, both null
for (var invalid : List.of(Map.of("minWorkers", -1, "maxWorkers", 5), Map.of("minWorkers", 6, "maxWorkers", 5),
        Map.of("minWorkers", 0, "maxWorkers", 0), Map.of("minWorkers", 0, "maxWorkers", 1001),
        Map.of("minWorkers", 1), Map.of("minWorkers", "1", "maxWorkers", 5), Map.of("minWorkers", 1.5, "maxWorkers", 5))) {
    // POST with displayName "Local" plus these -> 400
}
```

In `WorkerProvisioningRoutesIT`, add `onDemandPoolRefusesWorkerLimits`: PUT with limits 1 and 5 on an on-demand pool gives 400, and so does creating one with them. A PUT that only renames it still gives 200.

In `ApiCredentialsIT.provisionerCreatesItsReservedPoolAndRevocationPreservesTheWorkerKey`, create the reserved pool with limits 0 and 3 and assert the returned pool has them.

- [ ] **Step 2: Run them and see them fail**

UNIT `JdbcDistributionStoreTest,DistributionCoordinatorServerTest`. Expected: compilation fails because `minWorkers()` is missing.

- [ ] **Step 3: Write the migration**

```sql
ALTER TABLE dist_agent_pools ADD COLUMN min_workers INT;
ALTER TABLE dist_agent_pools ADD COLUMN max_workers INT;

CREATE TABLE dist_autoscaler_keys (
    key_id VARCHAR(64) PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    key_prefix VARCHAR(32) NOT NULL,
    key_hash VARCHAR(64) NOT NULL UNIQUE,
    issued_by VARCHAR(64) NOT NULL REFERENCES dist_accounts(account_id),
    issued_at BIGINT NOT NULL,
    revoked_at BIGINT
);
CREATE TABLE dist_autoscaler_key_pools (
    key_id VARCHAR(64) NOT NULL REFERENCES dist_autoscaler_keys(key_id) ON DELETE CASCADE,
    pool_id VARCHAR(64) NOT NULL REFERENCES dist_agent_pools(pool_id) ON DELETE CASCADE,
    PRIMARY KEY (key_id, pool_id)
);
```

- [ ] **Step 4: Implement the limits**

- `PoolRequest` takes `Object minWorkers, Object maxWorkers` and accepts only JSON integers, as `slotLimit()` does.
- `updateAgentPool` gains a last parameter `UnaryOperator<WorkerLimits> limits`, applied to the previous limits under the coordinator lock. The PUT route replaces only the fields present in the body. Existing overloads pass `UnaryOperator.identity()`.
- `AgentPoolRegistry.newPool` and the independent and delegated create methods take a `WorkerLimits`. Existing overloads pass `NONE`.
- For an on-demand pool, limits other than `NONE` throw `IllegalArgumentException("Worker limits apply to independently managed pools; set maxConcurrentWorkers in the provisioning settings")`.

- [ ] **Step 5: Run the tests again**

UNIT `JdbcDistributionStoreTest,DistributionCoordinatorServerTest,SessionCoordinatorTest`, then IT `WorkerProvisioningRoutesIT,ApiCredentialsIT`. Expected: all pass.

- [ ] **Step 6: Commit** `feat(ctd): let independent pools declare a minimum and maximum worker count`

---

### Task 2: Work out the wanted worker count

**Files:**
- Create: `MODEL/PoolDemand.java`, `COORD/coordinator/PoolDemandCalculator.java`
- Modify: `COORD/coordinator/SessionCoordinator.java`
- Test: create `CTEST/coordinator/PoolDemandCalculatorTest.java`; modify `CTEST/coordinator/SessionCoordinatorTest.java`

**Interfaces:**
- Consumes: `AgentPoolRecord.minWorkers()/maxWorkers()` from Task 1.
- Produces, in this JSON order:
  `public record PoolDemand(String poolId, int waitingPartitions, int runningPartitions, int connectedWorkers, int busyWorkers, int slotsPerWorker, int wantedWorkers, int minWorkers, int maxWorkers)`
- Produces: `synchronized Optional<PoolDemand> SessionCoordinator.poolDemand(String poolId)`. Empty for an unknown pool. Throws `JdbcAccountStore.Conflict` with `"On-demand pools start their own workers and have no demand to read"` or `"Set minimum and maximum workers on this pool first"`.

Calculator shape:

```java
final class PoolDemandCalculator {
    /** @param reported built-ins of the pool's newest worker, or null if it never had one */
    record Pool(AgentPoolRecord pool, Map<String, String> reported, int runningPartitions, List<Worker> workers) {}
    /** A connected worker that is not draining. {@code accepts} is the check that assigns work. */
    record Worker(boolean busy, boolean runsIsolated, int freeSlots, Predicate<Map<String, String>> accepts) {}
    record Waiting(Map<String, String> requirements, boolean isolated) {}

    /** Pools in priority order. The result holds every pool that has limits, by pool ID. */
    static Map<String, PoolDemand> calculate(List<Pool> pools, List<Waiting> waiting)
}
```

- [ ] **Step 1: Write the failing calculator tests**

A parameterized `wantedWorkers` test, with limits 1 to 20 unless stated:

| Slots | Busy workers (free slots each) | Waiting | Limits | Wanted |
|---|---|---|---|---|
| 1 | 0 | 0 | 1–20 | 1 |
| 1 | 4 (0) | 12 | 1–20 | 16 |
| 1 | 4 (0) | 30 | 1–20 | 20 |
| 2 | 4 (1) | 0 | 1–20 | 4 |
| 2 | 4 (1) | 6 | 1–20 | 5 |
| 2 | 0 | 3 isolated | 1–20 | 3 |
| 1 | 4 (0) | 0 | 0–2 | 2 |
| not set | 0 | 5 | 0–20 | 5 |
| 1 | 0 | 0 | 0–20 | 0 |

Tests for several pools, where A comes before B:

- `fillsFreeSlotsBeforeGrowing`: B has one idle worker that accepts, A has room; 1 waiting. B has 1 waiting, A has 0.
- `skipsFreeSlotsOfWorkersThatCannotTakeTheWork`: as above, but B's worker does not accept. A has 1 waiting.
- `spillsIntoTheNextPoolAtTheMaximum`: A max 2, B max 5, 4 waiting. Waiting is A 2, B 2.
- `countsIsolatedWorkInWorkersWhenSpilling`: both two slots, A max 2, B max 5, 4 isolated. Waiting is A 2, B 2.
- `countsTheRestForTheFirstPoolWithLimits`: A max 1, B max 1, 5 waiting. Waiting is A 4, B 1; wanted 1 and 1.
- `prefersPoolsWithLimitsForGrowth`: A without limits and with no workers, B max 5; 2 waiting. B has 2.
- `ignoresPoolsWhoseNewestWorkerRunsAnotherJava`: A reported `jdk=17`, B reported `jdk=21`; work needs `jdk=21`. B has it all.
- `assumesAPoolWithoutWorkerHistoryMatches`: A `reported` is null; `jdk=21` work counts for A.
- `countsWorkNoPoolCanRunForNone`: only A, reported `jdk=17`; `jdk=21` work. A has 0 waiting.
- `resultDoesNotDependOnInputOrder`: shuffled waiting work gives equal results, and waiting totals equal the number of partitions placed.

- [ ] **Step 2: Run them and see them fail**

UNIT `PoolDemandCalculatorTest`. Expected: compilation fails because the class is missing.

- [ ] **Step 3: Implement the calculator**

```text
slots(pool)  = pool.maxSlotsPerWorker, or 1 when null
shared(pool) = waiting work that step 1 placed on a busy worker
need(pool)   = busyWorkers + max(isolatedWaiting, ceil((waiting - shared) / slots))
wanted(pool) = clamp(need(pool), min, max)

candidates(work) = pools where CapabilityMatcher.matchesPool(requirements, pool.capabilities)
growable(work)   = candidates where reported is null
                   or CapabilityMatcher.matches(builtIns(requirements), reported)

sort work by candidates.size(), then work held back from some workers first,
     then sorted requirements, then isolated first
for each piece of work, take the first that applies:
  1. a candidate with a worker that accepts it, is not one it is held back from,
     and has a free slot; busy workers first within a pool
     (isolated work also needs a worker without isolated work); use up that slot
  2. a growable pool with limits where need(pool) with this work added <= max
  3. the first growable pool with limits
  4. the first growable pool
  otherwise count it for no pool
```

Split-ahead batches are held back from some workers by the lending rule in `canPlace`. Use that same rule here.

- [ ] **Step 4: Run them and see them pass.** UNIT `PoolDemandCalculatorTest`.

- [ ] **Step 5: Write the failing coordinator tests in `SessionCoordinatorTest`**

Create pools with one slot and limits unless stated. Use `join`, `submit`, `newSession` and `useControlledClock`.

- `reportsDemandOfAnIndependentPool`: one worker, three single-unit submissions. Waiting 2, running 1, connected 1, busy 1, wanted 3.
- `drainingWorkerIsNotCountedAsBusy`: after `drainWorker`, with nothing waiting and minimum 0: busy 0, connected 0, running 1, wanted 0.
- `reconnectedWorkerCountsOnce`: register the same worker ID on a second connection while the first is busy. Connected 1, busy 1, and one waiting partition gives wanted 2.
- `abortedBuildLeavesNoWaitingWork`: abort with work waiting. Waiting 0, wanted equals the minimum.
- `lostWorkerAndRestartTurnRunningWorkIntoWaitingWork`: with one retry, disconnect the busy worker: waiting 1, running 0. In a second case, build a new coordinator on the same store and call `restorePendingWork()`: the same result.
- `remembersTheJavaVersionAfterThePoolScalesToZero`: pools A and B without capabilities; a JDK 17 worker joins A and leaves; `jdk=21` work counts for B, also after a restart with `restorePendingWork()`.
- `leavesOutBuildsThatSelectedAnOnDemandPool`: set up with `configureShardPools(1)`, add an independent pool with limits and submit through `shard(...)`. The independent pool has 0 waiting.
- `refusesDemandWithoutLimitsOrForOnDemandPools`: both `Conflict` messages above; an unknown ID gives an empty result.

- [ ] **Step 6: Implement `poolDemand`**

- Group by worker with `connectionsByWorker`, as `summarize` does. A worker with any `DRAINING` connection is draining. Busy means any connection has `slotOccupied`.
- Count free slots by distinct `overflowSlot` value, not by connection. A slot is free only if no connection of that slot is occupied. When no slot is busy, a worker has free slots for each connected slot; when the pool's setting is 1, only the primary counts.
- `accepts` is true when any connection of the worker passes `eligible(conn, requirements, now)`.
- `runningPartitions` counts occupied slots with an `activePartitionId`, including those on draining workers.
- Waiting work is every `PENDING` partition whose session has no `selectedPoolId`.
- Keep `Map<String, Map<String, String>> reportedByPool`. Set it from `CapabilityMatcher.builtIns(...)` when a worker of an independent pool has registered successfully. Fill it at the start of `restorePendingWork()` from `store.listWorkers()`, which is ordered by registration time. Remove the entry when the pool is deleted.

- [ ] **Step 7: Run the tests**

UNIT `PoolDemandCalculatorTest,SessionCoordinatorTest,HistoricalUsageAggregatorTest`. Expected: all pass, with no change to the usage chart tests.

- [ ] **Step 8: Commit** `feat(ctd): work out how many workers an independent pool needs`

---

### Task 3: Issue, list and revoke autoscaler keys

**Files:**
- Create: `COORD/store/JdbcAutoscalerKeyStore.java`
- Modify: `COORD/coordinator/RegistrationKeyCrypto.java`, `COORD/coordinator/AccountRoutes.java`, `COORD/coordinator/DistributionCoordinatorServer.java`
- Modify: `CTEST/coordinator/AccountRoutesIT.java` (constructor calls)
- Test: `CTEST/store/AccountStoreContract.java` (runs on both databases); create `CTEST/coordinator/AutoscalerKeysIT.java`

**Interfaces:**
- Consumes: the tables from Task 1.
- Produces:

```java
public final class JdbcAutoscalerKeyStore {
    public record Metadata(String id, String name, String keyPrefix, String issuer, Instant issuedAt,
                           Instant revokedAt, String status, Set<String> poolIds) {}
    public record Identity(String id, Set<String> poolIds) {}
    public JdbcAutoscalerKeyStore(JdbcDistributionStore database, LongSupplier clock)
    public String issue(String actor, String name, Set<String> poolIds, String keyPrefix, String sha256Hex)  // key ID
    public List<Metadata> list(String actor)
    public void revoke(String actor, String id)
    public Identity resolve(String sha256Hex)   // throws JdbcBrowserSessionStore.Unauthorized
}
```

- Produces: `RegistrationKeyCrypto.generateSecret(String kind)`, where `generateSecret()` calls it with `"ctrk_"`, and `static String sha256Hex(String secret)`.
- Produces: `POST /api/admin/autoscaler-keys` returns `{"id", "keyPrefix", "key"}`.

- [ ] **Step 1: Write the failing store tests in `AccountStoreContract`**

- `autoscalerKeyResolvesToItsPoolsUntilRevoked`: issue for two pools and resolve both IDs. Revoke, and `resolve` throws `Unauthorized`. A second revoke changes nothing. `list` shows status `Active`, then `Revoked`. The audit table has one `AUTOSCALER_KEY_ISSUED` and one `AUTOSCALER_KEY_REVOKED`.
- `autoscalerKeySurvivesItsIssuer`: deactivate the issuing administrator (with a second one present); `resolve` still works.
- `deletingAPoolRemovesItFromAutoscalerKeys`: the key then resolves to the remaining pool only.
- `autoscalerKeyNeedsAnAdministratorAndIndependentPools`: a member is refused as `JdbcProvisionerStore.issue` refuses one. No pools, or an on-demand pool, throws `InvalidAccountField` for `poolIds`. A blank name or one over 255 characters throws it for `name`. An unknown pool throws `NoSuchElementException`.

- [ ] **Step 2: Write the failing route tests in `AutoscalerKeysIT`** (extends `AccountHttpFixture`)

- `administratorIssuesListsAndRevokesAKey`: `key` matches `ctas_[a-z0-9]{8}_[a-z0-9]{32}`. The list response contains neither the key nor its hash. `DELETE` returns 204, and the row then says `Revoked`.
- `onlyAdministratorsWithACsrfTokenManageKeys`: a signed-in member gets 403, no cookie gets 401, and a missing CSRF token gets 403, for `GET`, `POST` and `DELETE` as each applies.

- [ ] **Step 3: Run them and see them fail**

UNIT `JdbcAccountStoreTest`, then IT `AutoscalerKeysIT`. Expected: compilation fails because the store is missing.

- [ ] **Step 4: Implement the store and routes**

Follow `JdbcProvisionerStore` for `lockAndCheckAdmin` and auditing, and `AccountRoutes.mountProvisioners` for the routes. `resolve` reads by `key_hash` and does not join the accounts table. Build one store in `DistributionCoordinatorServer` with `sessionClock` and pass it as the last-but-one constructor argument of `AccountRoutes`.

- [ ] **Step 5: Run the tests**

UNIT `JdbcAccountStoreTest`, then IT `JdbcAccountStorePostgresIT,AutoscalerKeysIT,AccountRoutesIT,ApiCredentialsIT`. Expected: all pass.

- [ ] **Step 6: Commit** `feat(ctd): add read-only autoscaler keys`

---

### Task 4: Serve the demand endpoint

**Files:**
- Modify: `COORD/coordinator/DistributionAccess.java`, `COORD/coordinator/DistributionCoordinatorVerticle.java` (`registerAgentPoolRoutes`), `COORD/coordinator/DistributionCoordinatorServer.java`
- Test: `CTEST/coordinator/AutoscalerKeysIT.java`, `CTEST/coordinator/CoordinatorPoolExhaustionTest.java`

**Interfaces:**
- Consumes: `SessionCoordinator.poolDemand` (Task 2), `JdbcAutoscalerKeyStore.resolve` and `RegistrationKeyCrypto.sha256Hex` (Task 3).
- Produces: `GET /api/v1/agent-pools/:poolId/demand`. `DistributionAccess` takes a `JdbcAutoscalerKeyStore` as its last constructor argument and returns a `Caller` of kind `AUTOSCALER` with no grants.

- [ ] **Step 1: Write the failing tests in `AutoscalerKeysIT`**

`keyReadsDemandOfItsPoolAndNothingElse`, with a key for pool A (limits 1 to 20) and another pool B:

```java
var demand = browser("GET", "/api/v1/agent-pools/" + a + "/demand", "", "", "Authorization", "Bearer " + key);
assertThat(demand.statusCode()).isEqualTo(200);
assertThat(demand.headers().firstValue("Cache-Control")).hasValue("no-store");
assertThat(DistributionJson.mapper().readTree(demand.body()).propertyNames()).containsExactly("poolId",
        "waitingPartitions", "runningPartitions", "connectedWorkers", "busyWorkers", "slotsPerWorker",
        "wantedWorkers", "minWorkers", "maxWorkers");
assertThat(DistributionJson.mapper().readTree(demand.body()).get("wantedWorkers").asInt()).isEqualTo(1);
```

With the same key, expect these answers, each with a body that does not contain `wantedWorkers`:

| Call | Answer |
|---|---|
| `GET` demand of B, or of an unknown pool | 403 |
| `POST`, `PUT`, `DELETE` on A's demand path | 403 |
| `GET` `/api/v1/agent-pools`, `/api/v1/agent-pools/{A}`, `/api/v1/agent-pools/{A}/keys` | 403 |
| `GET` `/api/v1/sessions`, `/api/v1/workers`, `/api/v1/usage`, `/api/v1/events/stream` | 403 |
| `GET` A's path ending `/demand/`, `/demand/x` or `/%2e%2e/keys` | 403 |
| `GET` `/api/account`, `/api/admin/autoscaler-keys` without a cookie | 401 |
| `POST /token` with the key ID and the key | 401 |

More tests:

- `revokedKeyIsRefusedOnTheNextCall`: 401.
- `keyWorksAfterItsIssuerIsDeactivated`: 200.
- `deletedPoolIsForbiddenForItsKey`: 403.
- `demandExplainsWhyThereIsNoCount`: a pool without limits gives 409 with `Set minimum and maximum workers on this pool first`; an on-demand pool gives 409 for a signed-in user. Neither body contains `wantedWorkers`.
- `signedInUsersReadDemandButBuildAndPoolCredentialsDoNot`: a member with a cookie gets 200, and 404 for an unknown pool. An account credential's token and a provisioner's token for A get 403.

In `CoordinatorPoolExhaustionTest`, add `demandAnswers503WithoutACountWhenNoConnectionIsFree`, using that class's way of holding every connection: status 503, `Retry-After` present, no `wantedWorkers` in the body.

- [ ] **Step 2: Run them and see them fail**

IT `AutoscalerKeysIT`. Expected: the first call returns 401 instead of 200.

- [ ] **Step 3: Implement the access rule and the route**

In `DistributionAccess.check`, handle tokens starting with `ctas_` before `credentials.resolve`. Resolve the key first, so an unknown key gets `Unauthorized`. Then allow only `GET` where `ctx.normalizedPath()` equals `/api/v1/agent-pools/` + one of its pool IDs + `/demand`. Throw `Forbidden` for everything else. The route sets `Cache-Control: no-store` and responds with `coordinator.poolDemand(id).orElse(null)`, which the existing `respond` turns into 404.

- [ ] **Step 4: Run the tests**

IT `AutoscalerKeysIT,ApiCredentialsIT,WorkerProvisioningRoutesIT`, then UNIT `CoordinatorPoolExhaustionTest,DistributionCoordinatorServerTest`. Expected: all pass.

- [ ] **Step 5: Commit** `feat(ctd): serve pool demand to autoscalers`

---

### Task 5: Limits and current demand in the dashboard

**Files:**
- Modify: `UI/app.js` (`newPoolDraft`, `loadPools`, pool save, `renderAgentPoolForm`, `renderAgentPools`, the `bindPoolFields` rules)
- Test: `UITEST/screenplay/field-validation.screenplay.spec.ts`; create `UITEST/screenplay/pool-demand.screenplay.spec.ts`

**Interfaces:**
- Consumes: `minWorkers` and `maxWorkers` on the pool (Task 1), the demand endpoint (Task 4).

- [ ] **Step 1: Write the failing browser tests**

- In `field-validation`: only one limit filled in, a minimum above the maximum, and a maximum of 1001 each block saving and describe the field.
- `pool-demand`, `an administrator sets limits and sees the current demand`: create an independent pool with 1 and 20. Its page shows `Demand now: 1 worker wanted (0 waiting, 0 running) · Limits 1 to 20`. Clear both fields and save, and the line disappears.
- `an on-demand pool offers no limits`: the fields are absent after choosing *On demand*.

- [ ] **Step 2: Run them and see them fail**

```bash
./mvnw -B -ntp -pl tools/citrus-test-distribution-coordinator -am package -DskipTests
cd tools/citrus-test-distribution-ui && npm ci && npx playwright test pool-demand field-validation
```

- [ ] **Step 3: Implement the form fields**

Add number inputs `minWorkers` (0 to 1000) and `maxWorkers` (1 to 1000) to *Scheduling options*, for independent pools only. Empty fields are sent as `null`. Exact copy:

- Group label: `Autoscaling limits`. Fields: `Minimum workers`, `Maximum workers`.
- Help: `Leave both empty if no autoscaler reads this pool. Set split-ahead headroom and execution slots too, so new workers find work.`
- Errors: `Enter both limits or leave both empty.`, `Enter a whole number from 0 to 1000.`, `Enter a whole number from 1 to 1000.`, `The minimum cannot be above the maximum.`

- [ ] **Step 4: Implement the demand line**

When a loaded independent pool has limits, `loadPools` also reads its demand into `state.poolDemand`. Clear it when the pool changes. If that read fails, show `Demand is unavailable right now.` in its place and leave the rest of the page as it is. Use `worker` for one and `workers` otherwise.

- [ ] **Step 5: Run the tests.** Repeat Step 2's commands, then `npm test`. Expected: all pass.

- [ ] **Step 6: Commit** `feat(ctd): show worker limits and current demand on a pool`

---

### Task 6: Autoscaler keys in the dashboard

**Files:**
- Modify: `UI/admin/provisioner-credentials.js`, `UI/auth/views.js` (`provisioners`), `UI/account-pages.css`
- Test: `UITEST/unit/provisioner-credentials.test.js`, `UITEST/unit/field-validation.test.js`, `UITEST/screenplay/provisioner-credentials.screenplay.spec.ts`

**Interfaces:**
- Consumes: the administration routes from Task 3.

- [ ] **Step 1: Write the failing tests**

Unit tests. The screen now makes three calls when it opens, so existing tests need one more mocked answer:

- `issues an autoscaler key for independent pools only`: choosing *Autoscaler key* hides on-demand pools and the reserved-names field. Submitting posts `{name, poolIds}` to `/api/admin/autoscaler-keys`. The dialog shows the key once and clears it on *Done*.
- `requires a pool for an autoscaler key`: shows `Choose at least one pool.` and sends nothing.
- `lists both kinds with their type and revokes through the matching route`: rows show `Provisioner` or `Autoscaler key`, and revoking a key calls `DELETE /api/admin/autoscaler-keys/{id}`.

Browser test `an administrator issues and revokes an autoscaler key`: the key from the dialog reads its pool's demand (200) and gets 403 for `/api/v1/agent-pools`. After revoking it in the dashboard, it gets 401.

- [ ] **Step 2: Run them and see them fail**

`npm test -- provisioner-credentials` in `tools/citrus-test-distribution-ui`. Expected: the new tests fail.

- [ ] **Step 3: Implement the screen**

Keep one list and one *Issue credential* button. The form starts with two radio buttons, *Provisioner* selected. Exact copy:

- `Provisioner`: `Creates and edits its pools and issues worker keys.`
- `Autoscaler key`: `Reads demand for its pools. Cannot change anything.`
- Dialog for a key: labels `Key ID` and `Key`, text `Save this key for your autoscaler. It is shown once.`
- Revoke text for a key: `The autoscaler loses access immediately. Running workers are not affected.`

Search matches the client ID or the key ID.

- [ ] **Step 4: Run the tests**

`npm test`, package the coordinator as in Task 5, then `npx playwright test provisioner-credentials`. Expected: all pass.

- [ ] **Step 5: Commit** `feat(ctd): manage autoscaler keys in the dashboard`

---

### Task 7: Manual

**Files:**
- Modify: `MANUAL/index.adoc` (new section `[[tools-test-distribution-autoscaling]]` under Workers; endpoint table; the *Calling the REST API* text), `MANUAL/web-ui.adoc` (pool form, pool page, *Pool credentials*)

- [ ] **Step 1: Write the section**

Cover every point of the spec's "What the manual must explain", in that order. Include:

- A complete example: `Secret`, `TriggerAuthentication` (`parameter: token`), `Deployment` with `terminationGracePeriodSeconds`, and `ScaledObject` with the spec's trigger.
- The answer table (`200`, `401`, `403`, `404`, `409`, `503`) and the rule "change nothing when the call fails".
- Long tests: set the drain timeout and the grace period above the longest partition. An interruption uses one of `maxRetries` (1 by default). After that the tests run on the build host, or fail if local fallback is off or they are remote-only.
- Give each Java version its own pool.
- The endpoint and the three administration routes in the endpoint table, and `minWorkers`/`maxWorkers` in the pool rows.

- [ ] **Step 2: Build it**

Run: `./mvnw -B -ntp -pl tools/citrus-test-distribution-manual -am package -DskipTests`
Expected: `BUILD SUCCESS` with no AsciiDoc warnings about missing references.

- [ ] **Step 3: Check the help page in the dashboard**

Run: `npx playwright test dashboard-help` in `tools/citrus-test-distribution-ui`, after packaging the coordinator. Expected: pass.

- [ ] **Step 4: Commit** `docs(ctd): explain how to autoscale an independent pool`

---

### Task 8: Try it with real KEDA before merging

**Files:**
- Create: `docs/superpowers/research/2026-12-25-pool-demand-keda-check.md`
- Modify: `MANUAL/index.adoc` if the example needs a fix

This needs a local Kubernetes cluster and downloads KEDA images. Ask the user before installing or downloading anything.

- [ ] **Step 1: Set up.** Start a local cluster and KEDA. Run the coordinator and worker images from `tools/citrus-test-distribution/docker` with TLS. Apply the manual's example unchanged, except for addresses, pool ID and key.

- [ ] **Step 2: Check each case and record the result**

| Case | Expected |
|---|---|
| Limits 0 to 5, nothing running | 0 workers |
| Submit a build with split-ahead headroom 4 and recorded durations | Workers start, never more than 5, and the build passes |
| Work ends while a longer test still runs | Workers stop, no test result is missing, no partition is `LOST` |
| Coordinator stopped for 2 minutes with workers running | The number of workers does not change |
| Limits cleared, so the endpoint answers `409` | The number of workers does not change |
| Key revoked, so the endpoint answers `401` | The number of workers does not change |

- [ ] **Step 3: Record** the KEDA, Kubernetes and image versions, the commands and the observed worker counts. If a case fails, stop and report it; do not adjust the expectation.

- [ ] **Step 4: Run the full checks**

```bash
./mvnw -B -ntp -pl tools/citrus-test-distribution-coordinator,tools/citrus-test-distribution-manual -am verify
```

Then `npm test` and `npm run test:e2e` in `tools/citrus-test-distribution-ui`. Expected: all pass.

- [ ] **Step 5: Commit** `docs(ctd): record the KEDA check for pool demand`
