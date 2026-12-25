# Pool demand with real KEDA

**Date** 2026-12-25\
**Checked** the KEDA example in the manual (`tools-test-distribution-autoscaling`) with the code at `2fa423459f`\
**Result** All six planned cases pass. One problem was found beside them: a worker pod that is told to stop in the
first moments of its life ignores it. The manual's example now sets `shareProcessNamespace: true`, which prevents it.

## Setup

| Part | Version |
|---|---|
| Kubernetes | 1.37.0, one node, minikube 1.39.0 with the Docker driver, 3 CPUs, 5 GB |
| KEDA | 2.21.2, from the release manifest |
| Coordinator and worker | 5.3.0-SNAPSHOT: current JARs and worker start script on top of older local images |
| Database | `postgres:16-alpine` |
| Build host | Maven 3.9.8, Java 21, reaching the coordinator through a port-forward |

The coordinator ran in the cluster with TLS and a certificate from a private CA. The pool had limits 0 to 5, one
slot per worker, split-ahead headroom 4 and no capabilities. The test project had 25 tests: 12 classes with two
10-second tests, and one class with a single long test. Its length was 30 seconds, or 240 seconds in the scale-down
case, so that it ran much longer than its recorded history. A first build recorded the durations. All builds ran
with `sessionTimeoutMs` raised to 25 minutes.

Every 4 to 5 seconds a script recorded the demand answer, the Deployment, the pods, the HPA and the `ScaledObject`.

## Changes to the example

| Change | Could a reader foresee it? |
|---|---|
| Host, pool ID, image, keys | Yes, the manual says so |
| `minReplicaCount` 0 and `maxReplicaCount` 5, the same as the pool | Yes |
| `CITRUS_DIST_CA_FILE` and a volume with the CA certificate for the workers | Yes, the manual names the setting; the volume is left to the reader |
| CA certificate mounted at `/custom/ca` in the KEDA operator | Yes, the manual refers to the KEDA documentation, which describes this default directory |
| Scale-down and failure cases only: `pollingInterval` 10, `cooldownPeriod` 30, `stabilizationWindowSeconds` 30 | Only to save time |

Certificate checks stayed on everywhere. Scaling to zero and scaling up ran with the values from the manual.

## Cases

Times are local, on 2026-12-25.

| Case | Expected | Observed | Result |
|---|---|---|---|
| Limits 0 to 5, nothing running | 0 workers | Demand 0. KEDA scaled the new Deployment from 1 to 0 at once. After the first build it went from 1 to 0 at 20:27:03, 300 s after the work ended. | Pass |
| Build with headroom 4 and recorded durations | Workers start, never more than 5, build passes | Two builds started together at 20:27:29, 4 partitions each. Demand 5 with 7 partitions waiting. 5 pods ready by 20:27:35, never more. Both builds passed with 25 of 25 tests, no `LOST` partition. | Pass |
| Work ends while a longer test runs | Workers stop, no result missing, nothing `LOST` | 5 pods, then 4, 2 and 0. The pod running the long test was among the first told to stop, at about 20:31:24. It finished the test at 20:34:44. 25 of 25 tests, 5 partitions completed on the first attempt, no `LOST` partition. | Pass |
| Coordinator stopped for 2 minutes | Number of workers does not change | Stopped from 20:41:45 to 20:44:16. 3 pods throughout; they reconnected afterwards. | Pass |
| Limits cleared, `409` | Number of workers does not change | `409` from 20:35:39 to 20:38:10. 3 pods throughout. | Pass |
| Key revoked, `401` | Number of workers does not change | `401` from 20:38:35 to 20:41:05. 3 pods throughout. A new key in the Secret was picked up without a restart. | Pass |

In the scale-down case, the pod with the long test was marked with
`controller.kubernetes.io/pod-deletion-cost: -1000`, so that Kubernetes would choose it. Without the mark, the choice
is up to Kubernetes.

For the failure cases the pool minimum was 3 and KEDA's minimum stayed 0, so nothing but KEDA's handling of the error
kept the pods. Each failure lasted about 150 seconds, five times KEDA's cooldown. During each one the HPA reported
`ScalingActive=False` (`FailedGetExternalMetric`), and the `ScaledObject` reported `Ready=False` and `Active=False`.
Both recovered by themselves.

## Problem found: an early stop signal is ignored

When the example was first applied, KEDA scaled the Deployment from 1 to 0 within a second. The worker pod had just
started, and it ignored `SIGTERM`:

- It connected to the coordinator, stayed `IDLE` and counted in `connectedWorkers`, although Kubernetes was already
  stopping it.
- Six minutes later the first build started, and the coordinator gave this pod the build's only partition.
- Kubernetes killed the pod when the grace period of 600 seconds ended, at 20:17:33, in the middle of the partition.
  The attempt became `LOST` and used the partition's one retry. The second attempt passed on another pod, so the build
  still reported 25 of 25 tests. It took 8 min 35 s for about 4.5 minutes of work.

**Likely cause.** `worker-entrypoint.sh` is process 1 in the container until it is replaced by Java. Linux drops
`SIGTERM` for process 1 when the process has no handler for it, and the script has none on this path. Docker's
`--init` and `init: true` in the Compose file avoid this, but Kubernetes has no such option and the example has nothing
in its place.

**Evidence.** The window is short, under a second here. To hit it reliably, the start was slowed down with a CPU limit
of 200m, and the grace period set to 15 seconds:

| Pod told to stop 0.5 or 1.5 s after its start | Tries | Time until it was gone |
|---|---|---|
| As in the example | 6 | 15 to 16 s each, so killed at the end of the grace period |
| With `shareProcessNamespace: true`, so the script is not process 1 | 6 | 0 to 2 s each |

Without the CPU limit, 1 of 2 pods stopped straight after their start hung (46 s with a 45 s grace period). In a later
series of 12, none did. All pods stopped 5 seconds after the start stopped at once.

**Not observed.** In the later scale-ups and scale-downs of the trial no pod hung. A failed build because of this was
not seen either: it would need a partition without retries left.

**Fix.** The manual already tells Docker users to start the worker with `--init`. The example now has the Kubernetes
counterpart, `shareProcessNamespace: true`. It was added after the trial: the six cases ran without it, and only the
stop at start was tried with it.

**When it matters.** A pod must be told to stop within moments of its start: when the example is applied with a minimum
of 0, or when demand drops just as new pods start.

## Limits of this check

- One small cluster on one machine, with images already present. Slow image downloads and new nodes were not tried.
- One pool with one slot per worker. Two slots, several pools, isolated tests and larger pools were not tried.
- In the failure cases the workers were idle. A coordinator outage during a build was not tried.
- The scale-down and failure cases used the shorter KEDA times listed above.
- The images were not built with the project's Dockerfile.
