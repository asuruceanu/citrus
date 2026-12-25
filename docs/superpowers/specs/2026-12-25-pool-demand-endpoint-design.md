# Pool demand endpoint for autoscalers

**Author** Andrei Suruceanu\
**Date** 2026-12-25\
**Status** Approved on 2026-12-25\
**Baseline** `incubator/test-distribution` at `6c0dfee6d9`

## Why

Someone who runs workers on Kubernetes or in a cloud group has to guess how many to keep running. CTD
knows how much work is waiting, but no outside tool can read it safely. Let an autoscaler ask CTD how many
workers a pool needs, using a key that can do nothing else.

## Goals

- One HTTP call returns the waiting work and the wanted worker count for one independently managed pool.
- The count always stays between a minimum and a maximum set on the pool.
- A read-only key, limited to chosen pools, is enough to make the call.
- KEDA can use it with configuration only. Other autoscalers can use it with a small script.

Not goals:

- On-demand pools. CTD already starts their workers, so an autoscaler would start a second set.
- A Kubernetes worker provider, or any code in CTD that calls Kubernetes or a cloud.
- Pushing metrics to CloudWatch or similar services.
- Choosing which worker stops, or smoothing the count over time. The autoscaler does both.
- Refusing workers above the maximum. The maximum limits what CTD asks for, not who may join.

It would be a failure if an autoscaler key could change anything or read test data, or if one ordinary
scale-down lost test results. Repeated interruptions of the same partition are covered under Risks.

## Approaches

| Approach | Trade-off |
|---|---|
| A JSON endpoint per pool with its own key type (**chosen**) | Small, works with any tool that can make an HTTP call. Clouds that cannot call HTTP need a short script. |
| A Prometheus metrics page for all pools | Familiar to operators. Needs a Prometheus server between CTD and the autoscaler, and limiting a key to some pools is awkward. |
| KEDA's own push protocol (external scaler) | Reacts fastest. Adds a gRPC server to CTD and helps only KEDA users. |

The user chose the endpoint for independent pools, without a Kubernetes provider.

## The endpoint

`GET /api/v1/agent-pools/:poolId/demand`

```json
{
  "poolId": "k3x9a2bq",
  "waitingPartitions": 12,
  "runningPartitions": 4,
  "connectedWorkers": 4,
  "busyWorkers": 4,
  "slotsPerWorker": 1,
  "wantedWorkers": 16,
  "minWorkers": 1,
  "maxWorkers": 20
}
```

| Answer | When |
|---|---|
| `200` | The pool is independently managed and has limits. |
| `401` | The key is missing, unknown or revoked. |
| `403` | The key is not for this pool, or the pool no longer exists. |
| `404` | A signed-in user asks for a pool that does not exist. |
| `409` | The pool is on-demand, or has no limits. The message says which. |
| `503` | The database is busy; no count. Any other failure, such as a stopped database, gives `500`, also without a count. |

An error never carries a count, so a caller cannot mistake it for "zero workers". Responses are sent with
`Cache-Control: no-store`.

Signed-in dashboard users with `runs.read` can call it too. Provisioner and build credentials cannot.

## How the count is worked out

The answer comes from the coordinator's live state, under its existing lock. It does not use the usage
chart's samples, which are taken at intervals and keep the highest value of each period.

**Running work** belongs to the pool of the worker running it. **Waiting work** is every `PENDING`
partition of a build that did not select an on-demand pool. Each waiting partition counts for one pool:

1. Find the independent pools whose declared capabilities match, in priority order.
2. Use up free slots on workers already connected to those pools. A slot counts only if that worker could
   really take the partition, by the same check that assigns work.
3. Then use the room left to grow in pools that have limits. A pool has room while the formula below,
   before the limits are applied, does not exceed its maximum. That covers slots and isolated work together.
4. If all of them are full, count the rest for the first matching pool with limits. If none has limits,
   count it for the first matching pool.

**Java version.** Pools do not have to declare the Java version (`jdk`) or the `citrus.workspace.*`
versions; workers report them. A pool whose workers run the wrong Java version must not be asked to grow. So in
steps 3 and 4, also compare the work with what the pool's most recently registered worker reported. The
coordinator already stores this, including for workers that have left, so the answer stays the same when the
pool scales to zero. When that worker drains or leaves while others stay, the newest of those counts instead:
an old worker may have reconnected last during an upgrade. A pool with no known worker is assumed to match. If no pool passes this check, the
work counts for no pool, because no new worker could run it.

Place the partitions with the fewest matching pools first, then those CTD holds back from some workers, then sort by requirements, so the result does
not depend on map order. Step 3 differs from the usage chart, which ignores pool limits. Without it, work
above the first pool's maximum would never start workers in the second pool. The usage chart stays as it is.

**The count for a pool:**

```text
shared = waiting partitions that step 2 placed on a free second slot of a busy worker
extra  = max(waiting isolated partitions, ceil((waiting - shared) / slotsPerWorker))
wanted = clamp(busyWorkers + extra, minWorkers, maxWorkers)
```

- `shared` follows the check in step 2, not the plain number of free slots. CTD holds split-ahead batches back
  from second slots, so that new workers can take them. Counting those slots as spare would stop the pool from
  growing for exactly the work that split-ahead created. Within a pool, step 2 fills busy workers first.
- `busyWorkers` counts each worker once, even with two busy slots. It leaves out workers that are draining:
  they are already leaving, and their work needs no replacement.
- Starting from `busyWorkers` matters with two slots. Four workers running one partition each must not
  become "two workers wanted".
- `slotsPerWorker` is the pool's setting, or 1 when the pool uses the worker's own setting. In that case
  CTD may ask for more workers than needed, so the form recommends an explicit value.
- `connectedWorkers` counts workers that are not draining. It is for people to read and is not in the formula.

| Situation (one slot unless stated, limits 1 to 20) | Wanted |
|---|---|
| Nothing to do | 1 |
| 4 busy, 12 waiting | 16 |
| 4 busy, 30 waiting | 20 |
| Two slots; 4 workers with one busy slot each, nothing waiting | 4 |
| Two slots; 4 workers with one busy slot each, 6 waiting | 5 |
| Two slots; no workers, 3 isolated partitions waiting | 3 |

If a worker disappears, CTD already puts its partition back to `PENDING` while the partition has retries
left. A coordinator restart does the same with everything that was running. Both then count as waiting
work. A partition without retries left is `LOST` and no longer counts.

## Limits on the pool

Add two optional pool settings, `minWorkers` and `maxWorkers`.

- Set both or neither. `0 <= minWorkers <= maxWorkers`, and `1 <= maxWorkers <= 1000`.
- Independent pools only. An on-demand pool keeps `maxConcurrentWorkers` and refuses these.
- They follow the rules `maxSlotsPerWorker` has today: on `PUT`, leaving a field out keeps its value and
  sending `null` clears it. The both-or-neither check applies to the result.
- Everyone who can edit the pool can set them, including the pool's provisioner credential.

Migration `V24` adds two nullable columns to `dist_agent_pools`. Existing pools have no limits and behave
as before. `AgentPoolRecord` and `AgentPoolSummary` carry the values. Workers and builds do not read them,
so the protocol number stays the same.

## The autoscaler key

Today's machine credentials do not fit. Provisioner credentials can edit pools and create worker keys. Both
kinds need a token that expires within four hours, and KEDA's HTTP scaler does not list that token exchange.

Add an **autoscaler key**: one long random value sent on every call as `Authorization: Bearer ctas_…`.

- **Made like a worker registration key.** Same generator and SHA-256 hash, with the prefix `ctas_`. The
  value is shown once. A slow password hash is not needed for a long random value and would cost time on
  every poll.
- **Stored on its own.** `V24` adds `dist_autoscaler_keys` (ID, label, visible prefix, hash, issuer, issue
  and revoke times) and `dist_autoscaler_key_pools` (key ID, pool ID, deleted with the pool). A separate
  table means `POST /token` can never exchange it, and the existing credential type check stays untouched.
- **Allowed one thing.** `DistributionAccess` accepts it only for `GET` on the demand path of its own pools.
  Every other route behind that check gets `403`. Account and administration routes accept only a browser
  session, so they answer `401`. Public routes stay public.
- **Issued by administrators,** for one or more existing independent pools. The pools cannot be changed
  later. To replace a key, issue a new one, switch the autoscaler, then revoke the old one.
- **Revoked at once.** The next call gets `401`.
- **Not tied to the issuer's account.** Like worker registration keys, it keeps working if that person
  leaves. Otherwise scaling would stop without warning.
- **Audited.** Issuing and revoking are written to the existing audit table. Single reads are not.

Administration routes, for signed-in administrators only:

| Route | Method | Purpose |
|---|---|---|
| `/api/admin/autoscaler-keys` | `GET` | List keys without their value |
| `/api/admin/autoscaler-keys` | `POST` | Issue with `{"name", "poolIds"}`; returns the value once |
| `/api/admin/autoscaler-keys/:id` | `DELETE` | Revoke |

## Dashboard

The pool form gets two fields under *Scheduling options*, for independent pools:

```text
Autoscaling limits
  Minimum workers [ 1  ]   Maximum workers [ 20 ]
  Leave both empty if no autoscaler reads this pool.
  Tip: set split-ahead headroom and execution slots too, so new workers find work.
```

A pool with limits shows its current demand on its page:

```text
Demand now:  16 workers wanted   (12 waiting, 4 running)   Limits 1 to 20
```

*Administration → Pool credentials* lists both kinds of credential with a type label. *Issue credential*
first asks for the type:

```text
( ) Provisioner       Creates and edits its pools and issues worker keys
( ) Autoscaler key    Reads demand for its pools. Cannot change anything.
```

For an autoscaler key, the form lists independent pools only and hides reserved names.

## What the manual must explain

Add a section on scaling an independent pool, with a complete KEDA example. The trigger is:

```yaml
triggers:
  - type: metrics-api
    metricType: AverageValue
    metadata:
      url: "https://ctd.example.com/api/v1/agent-pools/k3x9a2bq/demand"
      valueLocation: "wantedWorkers"
      targetValue: "1"
      authMode: "bearer"
    authenticationRef:
      name: ctd-autoscaler-key
```

- **Limits in both places.** KEDA has its own minimum and maximum. Set them to the same values as the pool.
- **Stopping workers.** Kubernetes may pick a busy worker. Workers finish their partition on `SIGTERM`, so
  set `terminationGracePeriodSeconds` to at least the drain timeout (10 minutes by default). A stopping
  worker waits for its partition for the drain timeout minus up to 20 seconds, so 9 minutes 40 seconds by
  default. Set both at least 20 seconds longer than the longest partition. Work that takes longer is
  interrupted, which uses one of the partition's retries (`maxRetries`, 1 by default).
- **Starting from zero or few workers.** CTD splits a module by the workers it can see. With none, it may
  create a single partition and so ask for one worker. Set split-ahead headroom to the number of workers
  the autoscaler may add, up to its limit of 100, or keep a minimum above zero. Headroom has no effect on a
  module's first run, on builds with a fixed partition size, or with the `AVAILABLE_WORKERS` policy. It adds
  up across matching pools and across the shards of a run group.
- **Stopping a pod that has just started.** Set `shareProcessNamespace: true`, or the worker can miss the signal.
- **Startup time.** The build's session timeout (10 minutes by default) covers waiting and running
  together. New workers must join, and the work must finish, within it.
- **Gaps between modules.** The count can drop briefly. Keep the autoscaler's scale-down delay at a few minutes.
- **Large pools.** Kubernetes ignores changes within its tolerance, 10% by default. Going from 15 to 16
  workers may not happen until more work waits.
- **Other clouds.** Describe the loop: read `wantedWorkers`, set the group's size, and change nothing when
  the call fails. Do not claim that a cloud group can call the endpoint itself.

## Testing

- **Count:** every row of the table above, draining workers, isolated work, both limits, and a pool using
  the worker's slot setting.
- **Sharing work between pools:** priority order, first pool full, a pool without limits, no pool with
  limits, isolated work spilling into the next pool, on-demand builds left out, and no partition counted twice.
- **Java version:** work for another Java version goes to the pool that can run it, also after the first
  pool has scaled to zero; a pool that never had one, or was saved since, is assumed to match.
- **Recovery:** a lost worker's partition and a restarted coordinator's partitions count as waiting.
- **Key:** works for its pool; gets `403` for other pools, other coordinator routes and other methods on
  the demand path; gets `401` on account and administration routes; fails at `/token`; gets `401` straight after revocation; survives the issuer's deactivation.
- **Pool settings:** limits kept, cleared and refused as described, through the API and the form.
- **Storage:** the migration and key store on HSQLDB and PostgreSQL, like the other stores.
- **Dashboard:** unit and browser tests for the limits, the demand line, and issuing and revoking a key.
- **Real KEDA:** before merging, run the manual's example on a local Kubernetes cluster. Check scaling up
  from zero, scaling down while a test runs with no lost results, and no change in worker count while CTD
  is unreachable or answers `409`. Record the versions used. This is a release check, not a CI job.

## Risks

- **Two scale-downs can hit the same long partition.** Each one that outlasts the drain timeout uses a retry.
  With the default of one retry, the second interruption loses the partition; its tests then run on the
  build host, or fail if local fallback is off or they are remote-only. The chosen answer is guidance in the
  manual, because a drain timeout at least 20 seconds above the longest partition avoids it. The
  alternative is a change to CTD so that a scale-down does not use up a retry.
- **After a coordinator restart,** split-ahead partitions wait until the submission's first partitions
  finish, even if new workers have joined. They count as waiting, so CTD may ask for workers too early.
- **Mixed Java versions in one pool** are judged by the newest worker only. Give each version its own pool.
  After a restart with no worker connected, CTD goes by the worker that registered last, even if a newer version
  stayed longer. Saving the pool corrects this too.
- **Idle workers that cannot take work** (for example with a revoked key) still fill a place in the
  autoscaler's count. The dashboard already shows their warnings.
- **Isolated work with free second slots** can ask for slightly too many workers. They go idle and are
  scaled down.
- **A pool at zero remembers its last worker.** After its Java version or worker image changes, CTD may keep
  asking for zero workers. Saving the pool makes CTD forget workers that have left, and connected ones that no
  longer meet its capabilities, also after a restart. The manual tells the operator to do so. After a restart, changing the pool order counts as a save too. At
  worst, a pool then starts a worker that cannot run the waiting work, and CTD learns from it.
- **KEDA was tried with one small pool.** `docs/superpowers/research/2026-12-25-pool-demand-keda-check.md` lists
  the results and what was not tried.

## Left to the builder

Class names, exact error wording, and how the counting code is shared with the usage chart.
