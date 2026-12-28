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

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.citrusframework.distribution.cache.ClasspathPackager;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.ProtocolVersion;
import org.citrusframework.distribution.config.RunnerContract;
import org.citrusframework.distribution.model.*;
import org.citrusframework.distribution.provisioning.ProviderDescriptor;
import org.citrusframework.distribution.store.JdbcDistributionStore;
import org.citrusframework.distribution.store.JdbcWorkerReservationStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.citrusframework.distribution.coordinator.SubmittedRunner.withRunner;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProvisionedWorkerRegistrationIT {
    @TempDir Path root;

    @Test
    void bindsRunAndPoolThenResumesTheSameWorkerAfterRestart() throws Exception {
        var services = Files.createDirectories(root.resolve("META-INF/services"));
        Files.writeString(services.resolve("org.citrusframework.distribution.provisioning.WorkerProvisioner"), FakeWorkerProvisioner.class.getName());
        var config = AuthenticatedTestCluster.configuration().port(0).clock(() -> 1000L).cacheDir(root.resolve("blobs"))
                .jdbcUrl("jdbc:hsqldb:file:" + root.resolve("database") + ";shutdown=true")
                .poolUseGrants(Map.of("pool", Set.of("launcher"))).build();
        var key = AgentPoolRegistry.issueKey("pool", "", 1);
        var other = AgentPoolRegistry.issueKey("other", "", 1);
        String keyId = key.stored().metadata().keyId();
        try (var db = new JdbcDistributionStore(config.jdbcUrl(), config.jdbcUsername(), config.jdbcPassword())) {
            db.initialize();
            db.insertAgentPool(new AgentPoolRecord("pool", "Managed", Map.of(), 1, 1, 1), key.stored(),
                    new JdbcWorkerReservationStore.Configuration("fake", Map.of("os","linux"),
                            Map.of("registrationKeyId", keyId), 1, 600_000));
            db.insertAgentPool(new AgentPoolRecord("other", "Independent", Map.of(), 2, 1, 1), other.stored());
        }
        ClassLoader parent = Thread.currentThread().getContextClassLoader();
        try (var providers = new URLClassLoader(new java.net.URL[]{root.toUri().toURL()}, parent)) {
            Thread.currentThread().setContextClassLoader(providers);
            var continuity = RegistrationKeyCrypto.generateSecret();
            WorkerRegisterPayload registration;
            try (var server = new DistributionCoordinatorServer(config)) {
                server.start();
                var request = new CreateSessionRequest("project", "main","abc",List.of(),1,1,List.of(),"project",null,"pool",true,"local");
                var coordinator = server.coordinator();
                assertThatThrownBy(() -> coordinator.createSession(request, "other-launcher", "1".repeat(43)))
                        .isInstanceOf(org.citrusframework.distribution.store.JdbcBrowserSessionStore.Forbidden.class);
                String session = coordinator.createSession(request, "launcher", "1".repeat(43)).sessionId();
                coordinator.provisioning.reconcile();
                var slot = server.store().workerReservations().outstanding().getFirst();
                String id = slot.reservation().reservationId();
                String proof = "test-identity-" + slot.handle();
                assertThat(exchange(server, id, other, proof).statusCode()).isEqualTo(403);
                assertThat(exchange(server, id, key, "wrong-run").statusCode()).isEqualTo(403);
                var receipt = exchange(server,id,key,proof);
                assertThat(receipt.statusCode()).isEqualTo(200);
                var body = DistributionJson.mapper().readTree(receipt.body());
                assertThat(body.path("sessionId").asString()).isEqualTo(session);
                registration = new WorkerRegisterPayload("w", "host", "1", "pool", null, Map.of("os","linux"), null, false,
                        "local", id, session, body.path("registrationCredential").asString(), continuity.sha256Hex());
                var ack = frame(server,key,WorkerWsMessage.WORKER_REGISTER,registration);
                assertThat(ack.type()).isEqualTo(WorkerWsMessage.WORKER_REGISTERED);
                assertThat(ack.payload().get("generation")).isEqualTo(1);
                assertThat(frame(server,key,WorkerWsMessage.WORKER_REGISTER,registration).type()).isEqualTo(WorkerWsMessage.WORKER_REJECTED);
                assertThat(exchange(server,id,key,proof).statusCode()).isEqualTo(403);
                assertThat(server.store().provisioningAudit().events(slot.operationId(), 0, 100))
                        .extracting(e -> e.step().name()).containsSubsequence("HANDSHAKE_RECEIVED", "IDENTITY_REJECTED",
                                "IDENTITY_VERIFIED", "REGISTERED", "REGISTRATION_REJECTED");
            }
            try (var server = new DistributionCoordinatorServer(config)) {
                server.start();
                var resume = new WorkerReconnectPayload("w",registration.sessionId(),registration.reservationId(),continuity.secretKey());
                var replay = Map.of("resume",resume,"registration",registration);
                var ack = frame(server,key,WorkerWsMessage.WORKER_RECONNECT,replay);
                assertThat(ack.type()).isEqualTo(WorkerWsMessage.WORKER_REGISTERED);
                assertThat(ack.payload().get("generation")).isEqualTo(2);
                server.store().workerReservations().requestRelease(registration.reservationId(), 1001);
                assertThat(frame(server,key,WorkerWsMessage.WORKER_RECONNECT,replay).type()).isEqualTo(WorkerWsMessage.WORKER_REJECTED);
            }
        } finally {
            Thread.currentThread().setContextClassLoader(parent);
        }
    }

    @Test
    void receiptCarriesOnlyTheSessionCredentialAndSlots() throws Exception {
        registerOnNewRevision(Map.of("os", "linux", "docker", "true", "team", "payments"), null,
                Map.of("os", "linux"), registered -> {
            var receipt = DistributionJson.mapper().readTree(registered.receipt());
            assertThat(receipt.propertyNames()).containsExactlyInAnyOrder("sessionId", "registrationCredential",
                    "maxSlotsPerWorker");
            assertThat(receipt.path("maxSlotsPerWorker").asString()).isEqualTo("1");
        });
    }

    @Test
    void registrationRecordsBuiltInCapabilities() throws Exception {
        registerOnNewRevision(Map.of("os", "linux"), null,
                Map.of("os", "linux", "jdk", "21", "citrus.workspace.v1", "true"), registered -> {
            assertThat(registered.reply().type()).isEqualTo(WorkerWsMessage.WORKER_REGISTERED);
            assertThat(registered.server().store().workerReservations().placement(registered.session()).observedCapabilities())
                    .isEqualTo(Map.of("jdk", "21", "citrus.workspace.v1", "true"));
        });
    }

    @Test
    void firstWorkerWithWrongJdkFailsOnlyItsSession() throws Exception {
        registerOnNewRevision(Map.of("os", "linux"), Map.of("os", "linux", "jdk", "25"),
                Map.of("os", "linux", "jdk", "21"), registered -> {
            assertThat(registered.reply().type()).isEqualTo(WorkerWsMessage.WORKER_REJECTED);
            var ledger = registered.server().store().workerReservations();
            var placement = ledger.placement(registered.session());
            assertThat(placement.closed()).isTrue();
            assertThat(placement.receipt().startupState()).isEqualTo(WorkerStartupState.FAILED);
            assertThat(placement.receipt().failureReason()).isEqualTo("UNSATISFIABLE_POOL_CAPABILITIES");
            assertThat(ledger.placement(registered.bystander()).closed()).isFalse();
            assertThat(registered.suspended()).isFalse();
            assertRegistrationRefused(registered);
        });
    }

    @Test
    void workerWithoutTheRunnerContractFailsItsSessionWithTheReason() throws Exception {
        registerOnNewRevision(Map.of("os", "linux"), Map.of("os", "linux", "jdk", "21", RunnerContract.capability(1), "true"),
                Map.of("os", "linux", "jdk", "21", RunnerContract.capability(2), "true"), registered -> {
            assertThat(registered.reply().type()).isEqualTo(WorkerWsMessage.WORKER_REJECTED);
            var ledger = registered.server().store().workerReservations();
            var placement = ledger.placement(registered.session());
            assertThat(placement.closed()).isTrue();
            assertThat(placement.receipt().startupState()).isEqualTo(WorkerStartupState.FAILED);
            assertThat(placement.receipt().failureReason()).isEqualTo("RUNNER_CONTRACT_MISMATCH: this build's test runner "
                    + "needs contract 1, the workers support contract 2. Upgrade Test Distribution in the build.");
            assertThat(ledger.placement(registered.bystander()).closed()).isFalse();
            assertThat(registered.suspended()).isFalse();
            assertRegistrationRefused(registered);
        });
    }

    @Test
    void workerWithoutDockerOnDockerRevisionIsRejected() throws Exception {
        registerOnNewRevision(Map.of("os", "linux", "docker", "true"), null,
                Map.of("os", "linux", "jdk", "21"), registered -> {
            assertThat(registered.reply().type()).isEqualTo(WorkerWsMessage.WORKER_REJECTED);
            assertThat(registered.suspended()).isTrue();
            assertThat(registered.server().store().workerReservations().placement(registered.session()).observedCapabilities())
                    .isEmpty();
            assertRegistrationRefused(registered);
        });
    }

    @Test
    void workerWithAnotherProtocolFailsItsWaitingSessionAtOnce() throws Exception {
        onNewRevision(Map.of("os", "linux"), Map.of("os", "linux"), provisioned -> {
            var ledger = provisioned.server().store().workerReservations();
            assertThat(ledger.placement(provisioned.session()).receipt().startupState()).isEqualTo(WorkerStartupState.WAITING);

            // Without the credential of this reservation a refused worker must not touch the build.
            var stranger = refusedFrame(provisioned, "wrong-credential");
            assertThat(stranger.payload()).containsEntry("code", ProtocolVersion.MISMATCH_CODE);
            assertThat(ledger.placement(provisioned.session()).closed()).isFalse();

            var reply = refusedFrame(provisioned, provisioned.credential());
            assertThat(reply.type()).isEqualTo(WorkerWsMessage.WORKER_REJECTED);
            assertThat(reply.payload()).containsEntry("code", ProtocolVersion.MISMATCH_CODE);
            var placement = ledger.placement(provisioned.session());
            assertThat(placement.closed()).isTrue();
            assertThat(placement.receipt().startupState()).isEqualTo(WorkerStartupState.FAILED);
            assertThat(placement.receipt().failureReason()).startsWith("Protocol mismatch")
                    .contains("Upgrade the coordinator");
            assertThat(ledger.placement(provisioned.bystander()).closed()).isFalse();
            assertThat(awaitEvent(provisioned.server(), provisioned.session(), CoordinatorEvent.WORKER_STARTUP).data())
                    .containsKey("startupState");
            assertThat(ledger.outstanding())
                    .filteredOn(slot -> slot.reservation().reservationId().equals(provisioned.reservationId()))
                    .singleElement().satisfies(slot -> assertThat(slot.releaseRequested()).isTrue());
            assertThat(provisioned.server().store().provisioningAudit().events(provisioned.operationId(), 0, 100))
                    .extracting(e -> e.step().name()).contains("REGISTRATION_REJECTED").doesNotContain("REGISTERED");
        });
    }

    /** The pinned image of an on-demand pool may be from before an upgrade. */
    @Test
    void workerOfAnOlderReleaseFailsItsWaitingSessionAtOnce() throws Exception {
        onNewRevision(Map.of("os", "linux"), Map.of("os", "linux"), provisioned -> {
            refusedFrame(provisioned, provisioned.credential(), ProtocolVersion.WORKER - 1);

            var placement = provisioned.server().store().workerReservations().placement(provisioned.session());
            assertThat(placement.closed()).isTrue();
            assertThat(placement.receipt().startupState()).isEqualTo(WorkerStartupState.FAILED);
            assertThat(placement.receipt().failureReason()).isEqualTo("Protocol mismatch: the coordinator uses protocol "
                    + ProtocolVersion.WORKER + ", this worker uses protocol " + (ProtocolVersion.WORKER - 1) + ". Upgrade the worker.");
        });
    }

    @Test
    void workerWithAnotherProtocolIsReleasedBeforeWorkIsSubmitted() throws Exception {
        onNewRevision(Map.of("os", "linux"), null, provisioned -> {
            var ledger = provisioned.server().store().workerReservations();

            refusedFrame(provisioned, provisioned.credential());

            // Admission stays open: the submission that follows reports the mismatch through its own worker.
            assertThat(ledger.placement(provisioned.session()).closed()).isFalse();
            assertThat(ledger.outstanding())
                    .filteredOn(slot -> slot.reservation().reservationId().equals(provisioned.reservationId()))
                    .singleElement().satisfies(slot -> assertThat(slot.releaseRequested()).isTrue());
        });
    }

    private WorkerWsMessage refusedFrame(Provisioned provisioned, String credential) throws Exception {
        return refusedFrame(provisioned, credential, ProtocolVersion.WORKER + 1);
    }

    private WorkerWsMessage refusedFrame(Provisioned provisioned, String credential, int protocol) throws Exception {
        var registration = new WorkerRegisterPayload("w", "host", "9.9.9", "pool", null, Map.of("os", "linux"), null, false,
                "local", provisioned.reservationId(), provisioned.session(), credential,
                RegistrationKeyCrypto.generateSecret().sha256Hex(), protocol);
        return frame(provisioned.server(), provisioned.key(), WorkerWsMessage.WORKER_REGISTER, registration);
    }

    private static void assertRegistrationRefused(Registered registered) {
        var store = registered.server().store();
        assertThat(store.workerReservations().outstanding())
                .filteredOn(slot -> slot.reservation().reservationId().equals(registered.reservationId()))
                .singleElement().satisfies(slot -> {
                    assertThat(slot.releaseRequested()).isTrue();
                    assertThat(slot.registeredAt()).isNull();
                });
        assertThat(store.provisioningAudit().events(registered.operationId(), 0, 100)).extracting(e -> e.step().name())
                .contains("REGISTRATION_REJECTED").doesNotContain("REGISTERED");
    }

    private record Registered(DistributionCoordinatorServer server, String session, String bystander,
                              String reservationId, String operationId, WorkerWsMessage reply, String jdbcUrl,
                              String jdbcUser, String jdbcPassword, String receipt) {
        boolean suspended() throws Exception {
            try (var conn = java.sql.DriverManager.getConnection(jdbcUrl, jdbcUser == null ? "SA" : jdbcUser,
                    jdbcPassword == null ? "" : jdbcPassword);
                 var query = conn.prepareStatement("SELECT suspended FROM dist_worker_pool_revisions WHERE pool_id='pool'");
                 var rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getBoolean(1);
            }
        }
    }

    private interface RegisteredCheck {
        void verify(Registered registered) throws Exception;
    }

    /** Registers one worker that advertises the given capabilities on a new on-demand pool revision. */
    private void registerOnNewRevision(Map<String, String> declared, Map<String, String> required,
                                       Map<String, String> advertised, RegisteredCheck check) throws Exception {
        onNewRevision(declared, required, provisioned -> {
            var registration = provisioned.registration(advertised);
            var reply = frame(provisioned.server(), provisioned.key(), WorkerWsMessage.WORKER_REGISTER, registration);
            check.verify(new Registered(provisioned.server(), provisioned.session(), provisioned.bystander(),
                    provisioned.reservationId(), provisioned.operationId(), reply, provisioned.jdbcUrl(),
                    provisioned.jdbcUser(), provisioned.jdbcPassword(), provisioned.receipt()));
        });
    }

    @Test
    void partitionOfAWorkerThatLeavesIsRequeued() throws Exception {
        onNewRevision(Map.of("os", "linux"), null, provisioned -> {
            var server = provisioned.server();
            server.coordinator().submitWork(provisioned.session(), withRunner(new SubmitWorkRequest("tests", "module", List.of(),
                    Map.of(), List.of(new WorkUnitSpec("pkg.Test", "pkg.Test", null, null, Map.of(), 100L)), 0, 0)));
            try (var worker = new WorkerSocket(server, provisioned.key())) {
                worker.send(WorkerWsMessage.WORKER_REGISTER, provisioned.registration(Map.of("os", "linux")));
                assertThat(worker.next(WorkerWsMessage.WORKER_REGISTERED)).isNotNull();
                var assignment = DistributionJson.convert(worker.next(WorkerWsMessage.PARTITION_ASSIGN).payload(),
                        PartitionAssignPayload.class);
                worker.send(WorkerWsMessage.PARTITION_STARTED, Map.of("partitionId", assignment.partitionId(),
                        "sessionId", assignment.sessionId(), "attempt", assignment.attempt()));
                // A worker that loses its test sandbox drains and closes its connection without a result.
                worker.send(WorkerWsMessage.WORKER_DRAINING, Map.of("workerId", "w"));
                worker.leave();

                var requeued = awaitEvent(server, provisioned.session(), "partition.requeued");
                assertThat(requeued.partitionId()).isEqualTo(assignment.partitionId());
                assertThat(requeued.data()).containsEntry("reason", "Worker disconnected during execution")
                        .containsEntry("retriesUsed", 1).containsEntry("attempt", assignment.attempt());
            }
        });
    }

    private static CoordinatorEvent awaitEvent(DistributionCoordinatorServer server, String session, String type)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            var events = new ArrayList<CoordinatorEvent>();
            server.store().replayEvents(session, 0, 0, events::add);
            var match = events.stream().filter(event -> event.type().equals(type)).findFirst();
            if (match.isPresent()) return match.get();
            assertThat(System.nanoTime()).as("waiting for " + type + " in " + events.stream()
                    .map(CoordinatorEvent::type).toList()).isLessThan(deadline);
            Thread.sleep(20);
        }
    }

    /** A worker connection that stays open until the test closes it. */
    private static final class WorkerSocket implements AutoCloseable {
        private final LinkedBlockingQueue<String> received = new LinkedBlockingQueue<>();
        private final WebSocket ws;

        WorkerSocket(DistributionCoordinatorServer server, AgentPoolRegistry.IssuedKey key) throws Exception {
            var meta = key.stored().metadata();
            ws = AuthenticatedTestCluster.http.newWebSocketBuilder().header("X-CTD-Pool-Id", meta.poolId())
                    .header("X-CTD-Registration-Key-Id", meta.keyId())
                    .header("Authorization", "Bearer " + key.generated().secretKey())
                    .buildAsync(URI.create(server.baseUrl().replace("https:", "wss:") + "/ws/v1/worker"),
                            new WebSocket.Listener() {
                                @Override
                                public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
                                    received.add(data.toString());
                                    socket.request(1);
                                    return null;
                                }
                            }).get(5, TimeUnit.SECONDS);
        }

        void send(String type, Object payload) {
            ws.sendText(DistributionJson.toJson(Map.of("type", type, "payload", payload)), true).join();
        }

        /** The next message of {@code type}, skipping others such as acknowledgements. */
        WorkerWsMessage next(String type) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                String json = received.poll(50, TimeUnit.MILLISECONDS);
                if (json != null) {
                    var message = DistributionJson.fromJson(json, WorkerWsMessage.class);
                    if (message.type().equals(type)) return message;
                }
            }
            throw new AssertionError("No " + type + " received");
        }

        void leave() {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "leaving").join();
        }

        @Override
        public void close() {
            ws.abort();
        }
    }

    private record Provisioned(DistributionCoordinatorServer server, AgentPoolRegistry.IssuedKey key, String session,
                               String bystander, String reservationId, String operationId, String credential,
                               String jdbcUrl, String jdbcUser, String jdbcPassword, String receipt) {
        WorkerRegisterPayload registration(Map<String, String> advertised) {
            return new WorkerRegisterPayload("w", "host", "1", "pool", null, advertised, null, false,
                    "local", reservationId, session, credential, RegistrationKeyCrypto.generateSecret().sha256Hex());
        }
    }

    private interface ProvisionedCheck {
        void verify(Provisioned provisioned) throws Exception;
    }

    /** Creates a session on a new on-demand pool revision and exchanges the identity of its first reserved worker. */
    private void onNewRevision(Map<String, String> declared, Map<String, String> required, ProvisionedCheck check) throws Exception {
        var services = Files.createDirectories(root.resolve("META-INF/services"));
        Files.writeString(services.resolve("org.citrusframework.distribution.provisioning.WorkerProvisioner"), FakeWorkerProvisioner.class.getName());
        var config = AuthenticatedTestCluster.configuration().port(0).clock(() -> 1000L).cacheDir(root.resolve("blobs"))
                .jdbcUrl("jdbc:hsqldb:file:" + root.resolve("database") + ";shutdown=true")
                .poolUseGrants(Map.of("pool", Set.of("launcher"))).build();
        var key = AgentPoolRegistry.issueKey("pool", "", 1);
        try (var db = new JdbcDistributionStore(config.jdbcUrl(), config.jdbcUsername(), config.jdbcPassword())) {
            db.initialize();
            db.insertAgentPool(new AgentPoolRecord("pool", "Managed", Map.of(), 1, 1, 1), key.stored(),
                    new JdbcWorkerReservationStore.Configuration("fake", declared,
                            Map.of("registrationKeyId", key.stored().metadata().keyId()), 1, 600_000));
        }
        ClassLoader parent = Thread.currentThread().getContextClassLoader();
        try (var providers = new URLClassLoader(new java.net.URL[]{root.toUri().toURL()}, parent)) {
            Thread.currentThread().setContextClassLoader(providers);
            try (var server = new DistributionCoordinatorServer(config)) {
                server.start();
                var coordinator = server.coordinator();
                var request = new CreateSessionRequest("project", "main", "abc", List.of(), 1, 1, List.of(), "project", null, "pool", true, "local");
                String session = coordinator.createSession(request, "launcher", "1".repeat(43)).sessionId();
                if (required != null) {
                    var partition = new PartitionRecord("needs", session, null, PartitionState.PENDING, 0, 100, 0, 0, required, List.of());
                    server.store().saveWorkSubmission(new org.citrusframework.distribution.store.DistributionStore.RecoverableWork(session,
                                    new SubmitWorkRequest("tests", "module", List.of(), Map.of(), List.of(), 0, 0),
                                    new SubmitWorkResponse("tests", 1, List.of("needs"), 0, 0), 0), List.of(partition),
                            new CoordinatorEvent(0, "work.submitted", session, null, null, 1000, Map.of()));
                }
                coordinator.provisioning.reconcile();
                var slot = server.store().workerReservations().outstanding().getFirst();
                String id = slot.reservation().reservationId();
                var bystanderRequest = new CreateSessionRequest("bystander", "main", "abc", List.of(), 1, 1, List.of(), "bystander", null, "pool", false, "local");
                String bystander = coordinator.createSession(bystanderRequest, "launcher", "2".repeat(43)).sessionId();
                var receipt = exchange(server, id, key, "test-identity-" + slot.handle());
                assertThat(receipt.statusCode()).isEqualTo(200);
                var credential = DistributionJson.mapper().readTree(receipt.body()).path("registrationCredential").asString();
                check.verify(new Provisioned(server, key, session, bystander, id, slot.operationId(), credential,
                        config.jdbcUrl(), config.jdbcUsername(), config.jdbcPassword(), receipt.body()));
            }
        } finally {
            Thread.currentThread().setContextClassLoader(parent);
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "CTD_TEST_WORKER_IMAGE", matches = ".+")
    void packagedSupervisorExitsSuccessfullyWhenItsSessionCompletes() throws Exception {
        var services = Files.createDirectories(root.resolve("META-INF/services"));
        Files.writeString(services.resolve("org.citrusframework.distribution.provisioning.WorkerProvisioner"), FakeGitHubActionsProvisioner.class.getName());
        var config = AuthenticatedTestCluster.configuration().port(0).cacheDir(root.resolve("cache"))
                .jdbcUrl("jdbc:hsqldb:file:" + root.resolve("database") + ";shutdown=true")
                .poolUseGrants(Map.of("pool", Set.of("launcher"))).build();
        var key = AgentPoolRegistry.issueKey("pool", "", System.currentTimeMillis());
        String keyId = key.stored().metadata().keyId();
        ClassLoader parent = Thread.currentThread().getContextClassLoader();
        try (var providers = new URLClassLoader(new URL[]{root.toUri().toURL()}, parent) {
            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                return name.equals("META-INF/services/org.citrusframework.distribution.provisioning.WorkerProvisioner")
                        ? findResources(name) : super.getResources(name);
            }
        }) {
            Thread.currentThread().setContextClassLoader(providers);
            try (var db = new JdbcDistributionStore(config.jdbcUrl(), config.jdbcUsername(), config.jdbcPassword())) {
                db.initialize();
                db.insertAgentPool(new AgentPoolRecord("pool", "Packaged", Map.of(), 1, 1, 1), key.stored(),
                        new JdbcWorkerReservationStore.Configuration("github-actions", Map.of("os", "linux"),
                                Map.of("registrationKeyId", keyId), 1, 600_000));
                try (var server = new DistributionCoordinatorServer(config)) {
                    server.start();
                    var request = new CreateSessionRequest("packaged", "main", "abc", List.of(), 1, 1, List.of(), "packaged", null, "pool", true, "local");
                    String session = server.coordinator().createSession(request, "launcher", "1".repeat(43)).sessionId();
                    server.coordinator().provisioning.reconcile();
                    var slot = db.workerReservations().outstanding().getFirst();
                    String id = slot.reservation().reservationId();
                    var receipt = exchange(server, id, key, "test-identity-" + slot.handle());
                    assertThat(receipt.statusCode()).isEqualTo(200);
                    String image = System.getenv("CTD_TEST_WORKER_IMAGE");
                    Path bootstrap = root.resolve("bootstrap.json");
                    Files.writeString(bootstrap, DistributionJson.toJson(Map.of("sessionId", session, "reservationId", id,
                            "registrationCredential", DistributionJson.mapper().readTree(receipt.body()).path("registrationCredential").asString(),
                            "poolId", "pool", "keyId", keyId, "poolSecret", key.generated().secretKey(),
                            "reconnectSecret", RegistrationKeyCrypto.generateSecret().secretKey(), "exchange", "/tmp/exchange", "image", image)));
                    String name = "ctd-supervisor-test-" + id;
                    var args = new ArrayList<>(List.of("docker", "run", "--rm", "--pull=never", "--name", name));
                    if (System.getProperty("os.name").equals("Linux")) args.addAll(List.of("--add-host", "host.docker.internal:host-gateway"));
                    args.addAll(List.of("-v", config.tlsCertificate() + ":/tmp/ca.pem:ro", "-v", bootstrap + ":/tmp/bootstrap.json:ro",
                            "-e", "CITRUS_DIST_CA_FILE=/tmp/ca.pem", "-e", "CITRUS_DIST_HOSTED_BOOTSTRAP=/tmp/bootstrap.json",
                            "-e", "CITRUS_DIST_COORDINATOR_URL=https://host.docker.internal:" + URI.create(server.baseUrl()).getPort(), image));
                    var process = new ProcessBuilder(args).redirectErrorStream(true).redirectOutput(root.resolve("worker.log").toFile()).start();
                    try {
                        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
                        while (process.isAlive() && System.nanoTime() < end && db.workerReservations().outstanding().getFirst().registeredAt() == null) {
                            Thread.sleep(100);
                        }
                        assertThat(db.workerReservations().outstanding()).singleElement().satisfies(s -> {
                            assertThat(s.registeredAt()).as("packaged worker registration").isNotNull();
                            assertThat(s.reservation().sessionId()).isEqualTo(session);
                        });
                        server.coordinator().completeSession(session, new CompleteSessionRequest(0, 0, 0, 0L));
                        server.coordinator().provisioning.reconcile();
                        assertThat(process.waitFor(30, TimeUnit.SECONDS)).as("worker exited after session completion").isTrue();
                        assertThat(process.exitValue()).as("worker container exit code").isZero();
                    } finally {
                        new ProcessBuilder("docker", "rm", "-f", name).redirectErrorStream(true)
                                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor(15, TimeUnit.SECONDS);
                        process.destroyForcibly();
                    }
                }
            }
        } finally {
            Thread.currentThread().setContextClassLoader(parent);
        }
    }

    public static final class FakeGitHubActionsProvisioner extends FakeWorkerProvisioner {
        @Override
        public ProviderDescriptor descriptor() {
            var fake = super.descriptor();
            return new ProviderDescriptor("github-actions", "Test GitHub Actions", fake.version(), null,
                    List.of());
        }
    }

    private HttpResponse<String> exchange(DistributionCoordinatorServer server, String id, AgentPoolRegistry.IssuedKey key,
                                          String assertion) throws Exception {
        var meta = key.stored().metadata();
        var request = HttpRequest.newBuilder(URI.create(server.baseUrl()+"/api/v1/worker-reservations/"+id+"/identity"))
                .header("X-CTD-Pool-Id",meta.poolId()).header("X-CTD-Registration-Key-Id",meta.keyId())
                .header("Authorization","Bearer "+key.generated().secretKey()).POST(HttpRequest.BodyPublishers.ofString(assertion)).build();
        return AuthenticatedTestCluster.http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private WorkerWsMessage frame(DistributionCoordinatorServer server, AgentPoolRegistry.IssuedKey key, String type, Object payload) throws Exception {
        var received = new LinkedBlockingQueue<String>();
        var meta = key.stored().metadata();
        var ws = AuthenticatedTestCluster.http.newWebSocketBuilder().header("X-CTD-Pool-Id",meta.poolId())
                .header("X-CTD-Registration-Key-Id",meta.keyId()).header("Authorization","Bearer "+key.generated().secretKey())
                .buildAsync(URI.create(server.baseUrl().replace("https:","wss:")+"/ws/v1/worker"), new WebSocket.Listener() {
                    @Override public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
                        received.add(data.toString()); socket.request(1); return null;
                    }
                }).get(5,TimeUnit.SECONDS);
        try {
            ws.sendText(DistributionJson.toJson(Map.of("type",type,"payload",payload)),true).join();
            return DistributionJson.fromJson(received.poll(5,TimeUnit.SECONDS),WorkerWsMessage.class);
        } finally {
            ws.abort();
        }
    }
}
