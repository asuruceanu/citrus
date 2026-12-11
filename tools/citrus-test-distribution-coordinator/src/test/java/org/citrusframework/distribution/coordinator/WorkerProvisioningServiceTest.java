/*
 * Copyright the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.citrusframework.distribution.coordinator;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.citrusframework.distribution.auth.SessionService;
import org.citrusframework.distribution.model.AgentPoolRecord;
import org.citrusframework.distribution.model.BuildSessionRecord;
import org.citrusframework.distribution.model.CoordinatorEvent;
import org.citrusframework.distribution.model.PartitionRecord;
import org.citrusframework.distribution.model.PartitionState;
import org.citrusframework.distribution.model.SessionStatus;
import org.citrusframework.distribution.model.SessionSummary;
import org.citrusframework.distribution.model.SubmitWorkRequest;
import org.citrusframework.distribution.model.SubmitWorkResponse;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerDemandRequest;
import org.citrusframework.distribution.model.WorkerRegisterPayload;
import org.citrusframework.distribution.model.WorkerStartupState;
import org.citrusframework.distribution.provisioning.WorkerReservation;
import org.citrusframework.distribution.store.DistributionStore;
import org.citrusframework.distribution.store.JdbcDistributionStore;
import org.citrusframework.distribution.store.JdbcWorkerReservationStore;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkerProvisioningServiceTest {
    private final FakeWorkerProvisioner provider = new FakeWorkerProvisioner();

    @Test
    void reclaimsPrewarmForAcceptedWorkOnlyAfterConfirmedTermination() {
        try (var database = database()) {
            var service = service(database);
            provider.loseNextReply = true;
            service.prewarm("a");
            service.reconcile();
            assertThat(provider.dispatches).isEqualTo(1);
            var prewarm = database.workerReservations().outstanding().getFirst();
            assertThat(prewarm.handle()).isNull();
            // Restart with no in-memory request or handle.
            service = service(database);
            provider.now += 5_000;
            service.reconcile();
            assertThat(database.workerReservations().outstanding().getFirst().handle()).isNotNull();
            assertThat(provider.dispatches).isEqualTo(1);

            service.notice("b", "tests", demand());
            service.reconcile();
            assertThat(database.workerReservations().outstanding().getFirst().releaseRequested()).isFalse();
            submit(database, "b", "tests", demand());
            service.reconcile();
            assertThat(database.workerReservations().outstanding().getFirst().releaseRequested()).isTrue();
            assertThat(provider.dispatches).isEqualTo(1);
            provider.jobs.put(prewarm.reservation().reservationId(), WorkerReservation.State.TERMINAL);
            provider.now++;
            service.reconcile();
            service.reconcile();
            assertThat(provider.dispatches).isEqualTo(2);
            var replacement = database.workerReservations().outstanding().getFirst();
            assertThat(replacement.reservation().sessionId()).isEqualTo("b");
            assertThat(database.provisioningAudit().events(replacement.operationId(), 0, 100))
                    .extracting(e -> e.step().name()).containsSubsequence("CAPACITY_WAIT", "RESERVED");
            assertThat(database.provisioningAudit().events(prewarm.operationId(), 0, 100))
                    .extracting(e -> e.step().name()).containsSubsequence("SPECULATIVE_RECLAIM", "RELEASE_REQUESTED");
        }
    }

    @Test
    void expiresOnceAtDeadlineAndRejectsAnIncompatibleModuleBeforeAcceptance() {
        try (var database = database()) {
            var service = service(database);
            var incompatible = new WorkerDemandRequest(List.of(new WorkerDemandRequest.Group(Map.of("os", "windows"), 1)));
            assertThatThrownBy(() -> submit(database, "a", "invalid", incompatible))
                    .hasMessage("UNSATISFIABLE_POOL_CAPABILITIES: pool revision 1 cannot satisfy "
                            + "os=windows (advertises linux)");
            var gpu = new WorkerDemandRequest(List.of(new WorkerDemandRequest.Group(
                    Map.of("os", "linux", "gpu", "required"), 1)));
            assertThatThrownBy(() -> submit(database, "a", "gpu", gpu))
                    .hasMessage("UNSATISFIABLE_POOL_CAPABILITIES: pool revision 1 cannot satisfy gpu=required (missing)");
            assertThat(service.receipt("a").startupState()).isEqualTo(WorkerStartupState.NOT_STARTED);
            provider.now = 100;
            submit(database, "a", "first", demand());
            provider.now = 599_999;
            submit(database, "a", "second", demand());
            assertThat(service.receipt("a").registrationDeadline()).isEqualTo(600_100L);
            service.reconcile();
            provider.now = 600_100;
            service.reconcile();
            assertThat(service.receipt("a").startupState()).isEqualTo(WorkerStartupState.FAILED);
            assertThat(service.receipt("a").failureReason()).isEqualTo("WORKER_START_TIMEOUT");
            assertThat(database.workerReservations().outstanding()).allMatch(JdbcWorkerReservationStore.Slot::releaseRequested);
        }
    }


    @Test
    void skipsBuiltInRequirementsUntilAWorkerRegistered() {
        try (var db = database()) {
            var ledger = db.workerReservations();
            long revision = ledger.configure("pool", 1, new JdbcWorkerReservationStore.Configuration("fake",
                    Map.of("docker", "true"), Map.of(), 1, 600_000, null));
            db.saveSession(new BuildSessionRecord("c", "c", "main", "abc", SessionStatus.RUNNING,
                    1, 0, 0, 0, 0, 0, 0, 0, 0, 0));
            ledger.bindSession("c", "pool", revision, "launcher", "verifier", 1_000_000, 1);
            var placement = ledger.placement("c");
            assertThat(placement.observedCapabilities()).isEmpty();
            var groups = List.<Map<String, String>>of(Map.of("docker", "true", "jdk", "21"));
            placement.requireCapabilities(groups);
            assertThat(placement.satisfies(groups.getFirst())).isTrue();
            assertThat(placement.satisfies(Map.of("docker", "true", "gpu", "required"))).isFalse();

            var service = service(db);
            submit(db, "c", "tests", new WorkerDemandRequest(List.of(new WorkerDemandRequest.Group(groups.getFirst(), 1))));
            service.reconcile();
            var slot = ledger.outstanding().getFirst();
            String id = slot.reservation().reservationId();
            assertThat(ledger.authorizeRegistration(id, "pool", slot.handle(), "1", SessionService.digest("secret"),
                    provider.now + 1000, provider.now)).isTrue();
            var worker = new WorkerRegisterPayload("w", "host", "v", "pool", null,
                    Map.of("docker", "true", "jdk", "21", "os", "linux"), null, false, null, id, "c", "secret", "a".repeat(64));
            assertThat(ledger.register("pool", worker, provider.now)).isNotNull();

            var observed = ledger.placement("c");
            assertThat(observed.observedCapabilities()).isEqualTo(Map.of("jdk", "21"));
            observed.requireCapabilities(groups);
            assertThatThrownBy(() -> observed.requireCapabilities(List.of(Map.of("jdk", "25"))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith("UNSATISFIABLE_POOL_CAPABILITIES: pool revision")
                    .hasMessage("UNSATISFIABLE_POOL_CAPABILITIES: pool revision 2 cannot satisfy jdk=25 (advertises 21)");
        }
    }

    @Test
    void comparesBuiltInsDeclaredByRevisionsSavedBeforeTheUpgrade() {
        try (var db = database()) {
            var ledger = db.workerReservations();
            long revision = ledger.configure("pool", 1, new JdbcWorkerReservationStore.Configuration("fake",
                    Map.of("os", "linux", "jdk", "21", "citrus.workspace.v1", "true"), Map.of(), 1, 600_000, null));
            db.saveSession(new BuildSessionRecord("c", "c", "main", "abc", SessionStatus.RUNNING,
                    1, 0, 0, 0, 0, 0, 0, 0, 0, 0));
            ledger.bindSession("c", "pool", revision, "launcher", "verifier", 1_000_000, 1);
            var placement = ledger.placement("c");
            assertThat(placement.observedCapabilities()).isEmpty();
            placement.requireCapabilities(List.of(Map.of("jdk", "21")));
            assertThat(placement.satisfies(Map.of("jdk", "21", "citrus.workspace.v1", "true"))).isTrue();
            assertThatThrownBy(() -> placement.requireCapabilities(List.of(Map.of("jdk", "25"))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith("UNSATISFIABLE_POOL_CAPABILITIES: pool revision")
                    .hasMessage("UNSATISFIABLE_POOL_CAPABILITIES: pool revision 2 cannot satisfy jdk=25 (advertises 21)");
            assertThatThrownBy(() -> placement.requireCapabilities(List.of(Map.of("citrus.workspace.quarkus.v1", "true"))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("UNSATISFIABLE_POOL_CAPABILITIES: pool revision 2 cannot satisfy "
                            + "citrus.workspace.quarkus.v1=true (missing)");
            assertThat(placement.satisfies(Map.of("citrus.workspace.quarkus.v1", "true"))).isFalse();
        }
    }

    @Test
    void withdrawalTombstonePreventsLateAcceptanceAndReleasesTheSlot() {
        try (var database = database()) {
            var service = service(database);
            service.notice("a", "upload", demand());
            service.reconcile();
            database.workerReservations().withdraw("a", "upload", ++provider.now);
            service.notice("a", "upload", demand());
            service.reconcile();
            assertThat(database.workerReservations().outstanding().getFirst().releaseRequested()).isTrue();
            assertThatThrownBy(() -> submit(database, "a", "upload", demand())).hasMessageContaining("withdrawn");
            assertThat(service.receipt("a").startupState()).isEqualTo(WorkerStartupState.NOT_STARTED);
        }
    }

    @Test
    void retriesTheSameReservationAfterTransientCredentialFailure() {
        try (var database = database()) {
            var service = service(database);
            service.prewarm("a");
            provider.retryCredentials = true;
            service.reconcile();
            var original = database.workerReservations().outstanding().getFirst();
            assertThat(original.dispatchClaimed()).isFalse();
            service.reconcile();
            assertThat(provider.dispatches).isZero();
            provider.now += 5_000;
            service.reconcile();
            var retried = database.workerReservations().outstanding().getFirst();
            assertThat(retried.reservation()).isEqualTo(original.reservation());
            assertThat(retried.handle()).isNotNull();
            assertThat(provider.dispatches).isOne();
        }
    }

    @Test
    void transfersExpiredOwnershipAndFencesThePreviousLauncher() {
        try (var database = database()) {
            var ledger = database.workerReservations();
            assertThatThrownBy(() -> ledger.resume("a", "launcher", "second", "pool", "a", "abc", 999_999, 10, 100))
                    .hasMessageContaining("live owner");
            assertThat(ledger.resume("a", "launcher", "second", null, "a", "abc", 1_000_000, 10, 100)
                    .receipt().ownershipGeneration()).isEqualTo(2);
            assertThat(ledger.resume("a", "launcher", "second", null, "a", "abc", 1_000_001, 10, 100)
                    .receipt().ownershipGeneration()).isEqualTo(2);
            assertThatThrownBy(() -> ledger.verifyOwner("a", "launcher", "verifier", 1, 1_000_002))
                    .isInstanceOf(org.citrusframework.distribution.store.JdbcBrowserSessionStore.Forbidden.class);
        }
    }

    @Test
    void drainingRunnerFinishesAssignedWorkAndOnlyProviderHeadroomCanServePendingWork() {
        for (int limit : List.of(1, 2)) {
            provider.dispatches = 0;
            try (var db = database("fake", Map.of("maxSlotsPerWorker", "2"), limit)) {
                var ledger = db.workerReservations();
                var drainOnProviderLookup = new java.util.concurrent.atomic.AtomicReference<String>();
                var service = new WorkerProvisioningService(ledger, ignored -> {
                    String draining = drainOnProviderLookup.getAndSet(null);
                    if (draining != null) ledger.drainWorkerReservation(draining);
                    return provider;
                },
                        new PoolUsePolicy(Map.of("pool", Set.of("launcher"))), () -> provider.now, 60_000,
                        ignored -> { throw new IllegalStateException("worker socket unavailable"); });
                var caps = Map.of("os", "linux");
                saveSubmission(db, "a", "orders", List.of(new PartitionRecord("p", "a", null, PartitionState.PENDING,
                        0, 100, 0, 0, caps, List.of())));
                service.reconcile();
                var original = ledger.outstanding().getFirst();
                String id = original.reservation().reservationId();
                assertThat(ledger.authorizeRegistration(id, "pool", original.handle(), "1", SessionService.digest("secret"),
                        provider.now + 1000, provider.now)).isTrue();
                assertThat(ledger.register("pool", registration(id, false, "runner", "a".repeat(64)), provider.now)).isNotNull();
                db.savePartition(new PartitionRecord("p", "a", "runner", PartitionState.RUNNING, 1, 100, 1, 0, caps, List.of()));
                // An operator starts draining while the reconciler is polling the provider.
                drainOnProviderLookup.set(id);
                provider.now += 5_000;
                service.reconcile();
                assertThat(provider.dispatches).isOne();
                submit(db, "a", "payments", demand());
                service.reconcile();
                assertThat(provider.dispatches).isEqualTo(limit);
                assertThat(ledger.mayReport(id, "a", "runner", 1, false)).isTrue();
                assertThat(provider.releases).isZero();
                provider.jobs.put(id, WorkerReservation.State.TERMINAL);
                provider.now += 5_000;
                service.reconcile();
                assertThat(provider.dispatches).isEqualTo(2);
            }
        }
    }

    @Test
    void sizesReservationsAcrossModuleSubmissions() {
        for (int slots : List.of(1, 2)) {
            provider.dispatches = 0;
            try (var db = database("fake", Map.of("maxSlotsPerWorker", Integer.toString(slots)), 3)) {
                var service = service(db);
                submit(db, "a", "module-a", demand());
                submit(db, "a", "module-b", demand());
                service.reconcile();
                assertThat(provider.dispatches).isEqualTo(slots == 2 ? 1 : 2);
                submit(db, "a", "module-c", demand());
                service.reconcile();
                assertThat(provider.dispatches).isEqualTo(slots == 2 ? 2 : 3);
            }
        }
    }

    @Test
    void provisionsForLenderDemandUsingOnlySlotsAvailableDuringSiblingAssignments() {
        verifyBorrowedCapacity(1, List.of(false), false, 2);
        verifyBorrowedCapacity(2, List.of(true), true, 2);
        verifyBorrowedCapacity(2, List.of(false, false), false, 2);
        verifyBorrowedCapacity(2, List.of(false), true, 1);
        verifyBorrowedCapacity(2, List.of(true), false, 1);
    }

    @Test
    void fencesSiblingClaimsWhileReadingDemandAndAdmittingCapacity() throws Exception {
        try (var db = database("fake", Map.of(), 2)) {
            createSiblings(db);
            // Install the production publisher, whose commit-order lock is distinct from the ledger monitor.
            new CoordinatorEventStreamHub(db);
            var service = service(db);
            var ledger = db.workerReservations();
            service.prewarm("endpoints");
            service.reconcile();
            var slot = ledger.outstanding().getFirst();
            String id = slot.reservation().reservationId();
            assertThat(ledger.authorizeRegistration(id, "pool", slot.handle(), "1", SessionService.digest("secret"),
                    provider.now + 1000, provider.now)).isTrue();
            var caps = Map.of("os", "linux");
            var worker = new WorkerRegisterPayload("runner", "host", "v", "pool", null, caps, null, false,
                    null, id, "endpoints", "secret", "a".repeat(64));
            assertThat(ledger.register("pool", worker, provider.now)).isNotNull();
            saveSubmission(db, "camel", "module", List.of(new PartitionRecord("pending", "camel", null,
                    PartitionState.PENDING, 0, 10, 0, 0, caps, List.of())));
            var assigned = new PartitionRecord("pending", "camel", "runner", PartitionState.ASSIGNED, 1,
                    10, 0, 0, caps, List.of());
            var claim = new FutureTask<>(() -> ledger.assignBorrowed("endpoints", id, 1, false,
                    assigned, Map.of(), provider.now));
            synchronized (ledger) {
                assertThat(ledger.demand(ledger.placement("camel"), provider.now)).hasSize(1);
                var claimant = Thread.ofPlatform().start(claim);
                var threads = ManagementFactory.getThreadMXBean();
                long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                while (!claim.isDone() && System.nanoTime() < deadline) {
                    var info = threads.getThreadInfo(claimant.threadId());
                    if (info != null && info.getThreadState() == Thread.State.BLOCKED
                            && info.getLockOwnerId() == Thread.currentThread().threadId()) break;
                    Thread.sleep(1);
                }
                assertThat(claimant.getState()).isEqualTo(Thread.State.BLOCKED);
                assertThat(ledger.borrowedSlots()).isEmpty();
            }
            assertThat(claim.get(5, TimeUnit.SECONDS)).isTrue();
            // Admission after the claim sees zero camel demand and leaves the second slot for another build.
            submit(db, "a", "unrelated", demand());
            service.reconcile();
            assertThat(ledger.outstanding()).extracting(r -> r.reservation().sessionId())
                    .containsExactlyInAnyOrder("endpoints", "a");
        }
    }

    private static void createSiblings(JdbcDistributionStore db) {
        for (String session : List.of("endpoints", "camel")) {
            var record = new BuildSessionRecord(session, session, "main", "abc", SessionStatus.RUNNING,
                    1, 0, 0, 0, 0, 0, 0, 0, 0, 0, null, List.of(), "group");
            db.createManagedSession(record, 1, "history", 0, "launcher",
                    new DistributionStore.SessionBinding("pool", 1, "owner", 1_000_000, false, "build"));
        }
    }

    private void verifyBorrowedCapacity(int slots, List<Boolean> borrowedIsolation, boolean localIsolated, int expectedRunners) {
        try (var db = database("fake", Map.of("maxSlotsPerWorker", Integer.toString(slots)), 3)) {
            createSiblings(db);
            var service = service(db);
            service.prewarm("endpoints");
            service.reconcile();
            var ledger = db.workerReservations();
            var slot = ledger.outstanding().getFirst();
            String id = slot.reservation().reservationId();
            assertThat(ledger.authorizeRegistration(id, "pool", slot.handle(), "1", SessionService.digest("secret"),
                    provider.now + 1000, provider.now)).isTrue();
            var caps = Map.of("os", "linux");
            for (int index = 0; index < borrowedIsolation.size(); index++) {
                boolean overflow = index > 0;
                var worker = new WorkerRegisterPayload("runner", "host", "v", "pool", null, caps, null, overflow,
                        null, id, "endpoints", "secret", "a".repeat(64));
                assertThat(ledger.register("pool", worker, provider.now)).isNotNull();
                String partition = "borrowed-" + index;
                var unit = new WorkUnitSpec(partition, "Example", null, null, caps, 10, List.of(), borrowedIsolation.get(index));
                saveSubmission(db, "camel", partition, List.of(new PartitionRecord(partition, "camel", null,
                        PartitionState.PENDING, 0, 10, 0, 0, caps, List.of(unit))));
                var assignment = new PartitionRecord(partition, "camel", "runner", PartitionState.ASSIGNED, 1,
                        10, 0, 0, caps, List.of(unit));
                assertThat(ledger.assignBorrowed("endpoints", id, 1, overflow, assignment, Map.of(), provider.now)).isTrue();
                if (!overflow) {
                    db.savePartition(new PartitionRecord(partition, "camel", "runner", PartitionState.RUNNING, 1,
                            10, 1, 0, caps, List.of(unit)));
                }
            }

            var local = new WorkUnitSpec("local", "Example", null, null, caps, 10, List.of(), localIsolated);
            saveSubmission(db, "endpoints", "endpoint-work", List.of(new PartitionRecord("local", "endpoints", null,
                    PartitionState.PENDING, 0, 10, 0, 0, caps, List.of(local))));
            service.reconcile();
            assertThat(ledger.outstanding()).hasSize(expectedRunners)
                    .allMatch(r -> r.reservation().sessionId().equals("endpoints") && r.offersCapacity());
        }
    }

    @Test
    void recordsBorrowedCapacityOnceAndAuditsOperatorReconciliation() {
        try (var db = database()) {
            var service = service(db);
            service.prewarm("a");
            service.reconcile();
            var slot = db.workerReservations().outstanding().getFirst();
            submit(db, "a", "module", demand());
            service.reconcile();
            service.reconcile();
            service.reconcileReservation(slot.reservation().reservationId(), "operator");
            var audit = db.provisioningAudit();
            assertThat(audit.events(slot.operationId(), 0, 100))
                    .filteredOn(e -> e.step().name().equals("REUSED")).hasSize(1);
            var module = audit.operations("pool", "a", null, 0, 100).stream()
                    .filter(o -> o.kind().equals("DEMAND")).findFirst().orElseThrow();
            assertThat(module.requested()).isZero();
            assertThat(module.operationOutcome()).isEqualTo("WAITING");
            var ledger = db.workerReservations();
            String id = slot.reservation().reservationId();
            String verifier = org.citrusframework.distribution.auth.SessionService.digest("secret");
            assertThat(ledger.authorizeRegistration(id, "pool", slot.handle(), "1", verifier, provider.now + 1000, provider.now)).isTrue();
            var payload = new org.citrusframework.distribution.model.WorkerRegisterPayload("w", "host", "v", "pool",
                    null, Map.of("os", "linux"), null, false, null, id, "a", "secret", "a".repeat(64));
            assertThat(ledger.register("pool", registration(id, true, "w", "a".repeat(64)), provider.now)).isNull();
            assertThat(ledger.register("pool", payload, provider.now)).isNotNull();
            assertThat(audit.operations(null, null, null, module.id(), 0, 1))
                    .singleElement().extracting(o -> o.operationOutcome()).isEqualTo("PASSED");
            assertThat(audit.operations(null, null, null, slot.operationId(), 0, 1))
                    .singleElement().extracting(o -> o.operationOutcome()).isEqualTo("WAITING");
            assertThat(audit.events(module.id(), 0, 100)).anyMatch(e -> e.step().name().equals("REUSED"));
            assertThat(audit.operations("pool", "a", null, 0, 100)).anyMatch(o -> o.initiator().equals("operator"));
            assertThat(provider.dispatches).isEqualTo(1);
        }
    }

    @Test
    void countsIsolatedPartitionsInAcceptedDemand() {
        try (var db = database("fake", Map.of("maxSlotsPerWorker", "2"), 4)) {
            Map<String, String> linux = Map.of("os", "linux");
            var isolated = new WorkUnitSpec("first", "Example", null, null, linux, 10, List.of(), true);
            var ordinary = new WorkUnitSpec("second", "Example", null, null, linux, 10);
            var partitions = List.of(
                    new PartitionRecord("p1", "a", null, PartitionState.PENDING, 0, 20, 0, 0, linux, List.of(isolated, ordinary)),
                    new PartitionRecord("p2", "a", null, PartitionState.PENDING, 0, 10, 0, 0, linux, List.of(ordinary)));
            saveSubmission(db, "a", "module", partitions);
            var ledger = db.workerReservations();
            assertThat(ledger.demand(ledger.placement("a"), provider.now)).singleElement().satisfies(group -> {
                assertThat(group.count()).isEqualTo(2);
                assertThat(group.isolatedCount()).isEqualTo(1);
            });
            saveSubmission(db, "a", "other-module", List.of(
                    new PartitionRecord("p3", "a", null, PartitionState.PENDING, 0, 10, 0, 0, linux, List.of(ordinary)),
                    new PartitionRecord("p4", "a", null, PartitionState.PENDING, 0, 10, 0, 0, linux, List.of(isolated))));
            service(db).reconcile();
            assertThat(provider.dispatches).isEqualTo(2);
        }
    }

    @Test
    void authenticatesBothSlotsOnceAndFencesOnlyTheReconnectedSlot() {
        for (boolean overflowFirst : List.of(true, false)) {
            try (var db = database("fake", Map.of("maxSlotsPerWorker", "2"))) {
                var service = service(db);
                submit(db, "a", "tests", demand());
                service.reconcile();
                var ledger = db.workerReservations();
                var slot = ledger.outstanding().getFirst();
                String id = slot.reservation().reservationId();
                String verifier = "a".repeat(64);
                String credential = org.citrusframework.distribution.auth.SessionService.digest("secret");
                assertThat(ledger.authorizeRegistration(id, "pool", slot.handle(), "1", credential,
                        provider.now + 1000, provider.now)).isTrue();
                var first = registration(id, overflowFirst, "w", verifier);
                var second = registration(id, !overflowFirst, "w", verifier);
                assertThat(ledger.register("pool", first, provider.now)).isNotNull();
                assertThat(ledger.register("pool", first, provider.now)).isNull();
                assertThat(ledger.reconnect("pool", second, verifier, provider.now)).isNull();
                assertThat(ledger.register("pool", registration(id, !overflowFirst, "other", verifier), provider.now)).isNull();
                assertThat(ledger.register("pool", registration(id, !overflowFirst, "w", "b".repeat(64)), provider.now)).isNull();
                assertThat(ledger.register("pool", second, provider.now)).isNotNull();
                assertThat(ledger.register("pool", second, provider.now)).isNull();
                assertThat(ledger.reconnect("pool", first, verifier, provider.now).generation()).isEqualTo(2);
                assertThat(ledger.assignable(id, "a", "w", 1, overflowFirst)).isFalse();
                assertThat(ledger.assignable(id, "a", "w", 2, overflowFirst)).isTrue();
                assertThat(ledger.assignable(id, "a", "w", 1, !overflowFirst)).isTrue();
                ledger.requestRelease(id, provider.now);
                assertThat(ledger.assignable(id, "a", "w", 1, !overflowFirst)).isFalse();
                assertThat(ledger.reconnect("pool", second, verifier, provider.now)).isNull();
            }
        }
    }

    private static WorkerRegisterPayload registration(
            String id, boolean overflow, String worker, String verifier) {
        return new WorkerRegisterPayload(worker, "host", "v", "pool",
                null, Map.of("os", "linux"), null, overflow, null, id, "a", "secret", verifier);
    }

    @Test
    void admitsAtNineMinutesFiftyNineSecondsAndRejectsAtTheStartupDeadline() {
        for (long elapsed : List.of(599_000L, 600_000L)) {
            try (var db = database()) {
                var service = service(db);
                provider.now = 100;
                submit(db, "a", "tests", demand());
                service.reconcile();
                var ledger = db.workerReservations();
                var slot = ledger.outstanding().getFirst();
                String id = slot.reservation().reservationId();
                String verifier = org.citrusframework.distribution.auth.SessionService.digest("secret");
                assertThat(ledger.authorizeRegistration(id, "pool", slot.handle(), "1", verifier, 1_000_000, 100)).isTrue();
                var payload = new org.citrusframework.distribution.model.WorkerRegisterPayload("w", "host", "v", "pool",
                        null, Map.of("os", "linux"), null, false, null, id, "a", "secret", "a".repeat(64));
                provider.now += elapsed;
                var admission = ledger.register("pool", payload, provider.now);
                service.reconcile();
                if (elapsed < 600_000) {
                    assertThat(admission).isNotNull();
                    assertThat(service.receipt("a").startupState()).isEqualTo(WorkerStartupState.READY);
                    assertThat(service.receipt("a").startupChangedAt()).isEqualTo(599_100L);
                } else {
                    assertThat(admission).isNull();
                    assertThat(service.receipt("a").failureReason()).isEqualTo("WORKER_START_TIMEOUT");
                    assertThat(ledger.renew("a", "launcher", "verifier", 1, provider.now, 1_000_000)).isTrue();
                }
            }
        }
    }

    @Test
    void finishedHostedWorkerGetsTimeToExitBeforeCancellation() {
        for (boolean responsive : List.of(true, false)) {
            try (var db = database("fake")) {
                var drains = new java.util.ArrayList<String>();
                var ledger = db.workerReservations();
                var service = new WorkerProvisioningService(ledger, id -> provider,
                        new PoolUsePolicy(Map.of("pool", Set.of("launcher"))), () -> provider.now, 60_000, drains::add);
                service.prewarm("a");
                service.reconcile();
                var slot = ledger.outstanding().getFirst();
                String id = slot.reservation().reservationId();
                String verifier = org.citrusframework.distribution.auth.SessionService.digest("secret");
                assertThat(ledger.authorizeRegistration(id, "pool", slot.handle(), "1", verifier,
                        provider.now + 1000, provider.now)).isTrue();
                var payload = new org.citrusframework.distribution.model.WorkerRegisterPayload("w", "host", "v", "pool",
                        null, Map.of("os", "linux"), null, false, null, id, "a", "secret", "a".repeat(64));
                assertThat(ledger.register("pool", payload, provider.now)).isNotNull();
                var finished = new CoordinatorEvent(0, "session.completed", "a", null, null, provider.now, Map.of());
                db.finishSession(finished, SessionStatus.PASSED, new SessionSummary(1, 1, 0, 0, 0, 0, 1, 1), null);
                service.reconcile();
                assertThat(drains).containsExactly(id);
                assertThat(provider.releases).isZero();
                if (responsive) provider.jobs.put(id, WorkerReservation.State.TERMINAL);
                provider.now += 5_000;
                service.reconcile();
                assertThat(provider.releases).isZero();
                provider.now += 60_000;
                service.reconcile();
                assertThat(provider.releases).isEqualTo(responsive ? 0 : 1);
                provider.releases = 0;
            }
        }
    }

    private void submit(JdbcDistributionStore db, String session, String submission, WorkerDemandRequest demand) {
        var partitions = new java.util.ArrayList<PartitionRecord>();
        for (var group : demand.groups()) {
            for (int i = 0; i < group.parallelBatches(); i++) {
                partitions.add(new PartitionRecord(UUID.randomUUID().toString(), session, null, PartitionState.PENDING,
                        0, 100, 0, 0, group.requirements(), List.of()));
            }
        }
        saveSubmission(db, session, submission, partitions);
    }

    private void saveSubmission(JdbcDistributionStore db, String session, String submission, List<PartitionRecord> partitions) {
        var req = new SubmitWorkRequest(submission, "module", List.of(), Map.of(), List.of(), 0, 0);
        var receipt = new SubmitWorkResponse(submission, partitions.size(), partitions.stream().map(PartitionRecord::partitionId).toList(), 0, 0);
        var event = new CoordinatorEvent(0, "work.submitted", session, null, null, provider.now, Map.of());
        db.saveWorkSubmission(new DistributionStore.RecoverableWork(session, req, receipt, 0), partitions, event);
    }

    private WorkerProvisioningService service(JdbcDistributionStore database) {
        return new WorkerProvisioningService(database.workerReservations(), id -> provider,
                new PoolUsePolicy(Map.of("pool", Set.of("launcher"))), () -> provider.now, 60_000, ignored -> {});
    }

    private static WorkerDemandRequest demand() {
        return new WorkerDemandRequest(List.of(new WorkerDemandRequest.Group(Map.of("os", "linux"), 1)));
    }

    private static JdbcDistributionStore database() {
        return database("fake");
    }

    private static JdbcDistributionStore database(String providerId) {
        return database(providerId, Map.of());
    }

    private static JdbcDistributionStore database(String providerId, Map<String, String> settings) {
        return database(providerId, settings, 1);
    }

    private static JdbcDistributionStore database(String providerId, Map<String, String> settings, int runnerLimit) {
        var database = new JdbcDistributionStore("jdbc:hsqldb:mem:" + UUID.randomUUID(), "SA", "");
        database.initialize();
        database.upsertAgentPool(new AgentPoolRecord("pool", "Workers", Map.of(), 1, 1, 1));
        var ledger = database.workerReservations();
        ledger.configure("pool", 0, new JdbcWorkerReservationStore.Configuration(providerId,
                Map.of("os", "linux"), settings, runnerLimit, 600_000, null));
        for (String session : List.of("a", "b")) {
            database.saveSession(new BuildSessionRecord(session, session, "main", "abc", SessionStatus.RUNNING,
                    1, 0, 0, 0, 0, 0, 0, 0, 0, 0));
            ledger.bindSession(session, "pool", 1, "launcher", "verifier", 1_000_000, 1);
        }
        return database;
    }
}
