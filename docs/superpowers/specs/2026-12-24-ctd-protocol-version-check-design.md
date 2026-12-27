# CTD protocol version check

## Why

The coordinator, workers and build hosts must be compatible, but nothing checks it. A mixed
installation fails in confusing ways. Refuse it early, with a message that says what to upgrade.

## Goals

- Refuse a worker or build whose protocol number differs from the coordinator's.
- Let releases with the same protocol number work together, including patch releases.
- Catch both directions: an old worker or build, and an old coordinator.

Not goals: rolling upgrades, agreeing on a range of numbers, sending test-running code with the build.

## Approaches

| Approach | Trade-off |
|---|---|
| One shared protocol number, exact match (**chosen**) | Patch releases mix. Someone must raise the number; a test reminds them. |
| Exact Citrus version | Nothing to maintain. Refuses harmless upgrades and misses mixed `-SNAPSHOT` builds. |
| A range of supported numbers | Allows rolling upgrades. Every change needs code for the old form too. |

## Design

**The number.** `ProtocolVersion.CURRENT = 1` in `citrus-test-distribution-protocol`. The same class
reads the release version, used only in messages (moved from `DistributionWorkerConfig`).

**Workers.**

- The registration message carries `protocolVersion`. The coordinator checks it first, for new
  registrations and reconnects, and answers `worker.rejected` with code `PROTOCOL_MISMATCH`.
- The `worker.registered` reply carries the coordinator's number. A worker that gets a different
  number, or none, stops with the same code.
- The worker prints the reason and exits, as it does for other rejections today.

**Builds.**

- The build sends `X-CTD-Protocol` and `X-CTD-Version` when it creates, resumes or submits work to a
  session. The coordinator answers 409 with the reason if the number is missing or different.
- The coordinator puts `X-CTD-Protocol` on its replies. It adds `X-CTD-Version` only to the create, resume
  and submit replies, after authentication. A build that sees a different number, or none,
  stops. If an old coordinator already created a session, the build aborts it first.
- A mismatch fails the build. It never falls back to running tests locally. This covers the Maven
  extension and the JUnit launcher.

**Messages** name both numbers and both release versions, for example:
`Protocol mismatch: the coordinator uses protocol 2 (version 5.4.0), this worker uses protocol 1
(version 5.3.0). Upgrade the worker.` The side with the lower number is the one to upgrade.

**Keeping the number honest.** A test records the fields and enum values of every class in the
protocol model. It fails when they change and tells the author to raise the number or, for a
compatible change, to update the record. It does not notice a change of meaning or of a URL path.

**Docs.** Update the upgrade section and the troubleshooting table of the Test Distribution manual.

## Consequences

- The first upgrade to this check needs everything upgraded together, as the manual already says.
- A build still on the old version cannot be made to fail by new code: it sees the refusal, warns and
  runs its tests locally, unless it requires remote execution.
- A script that creates sessions through the API must send `X-CTD-Protocol`. The Web UI's browser
  tests that do this need updating.

## Left to the builder

Class and method names, the exact wording of messages, and how the field snapshot is stored.
