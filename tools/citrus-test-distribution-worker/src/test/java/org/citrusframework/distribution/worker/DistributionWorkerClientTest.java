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

package org.citrusframework.distribution.worker;

import org.citrusframework.distribution.config.ProtocolVersion;
import org.citrusframework.distribution.coordinator.AuthenticatedTestCluster;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.ServerWebSocket;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.citrusframework.distribution.testsupport.PostgresTestDatabase;
import org.citrusframework.distribution.coordinator.DistributionCoordinatorConfig;
import org.citrusframework.distribution.coordinator.DistributionCoordinatorServer;
import org.citrusframework.distribution.cache.BlobCacheDirectory;
import org.citrusframework.distribution.cache.ClasspathPackager;
import org.citrusframework.distribution.cache.WorkspacePackager;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.model.ArtifactKind;
import org.citrusframework.distribution.model.ArtifactRef;
import org.citrusframework.distribution.model.BuildSessionResponse;
import org.citrusframework.distribution.model.CompleteSessionRequest;
import org.citrusframework.distribution.model.CreateSessionRequest;
import org.citrusframework.distribution.model.PartitionAssignPayload;
import org.citrusframework.distribution.model.PartitionPolicy;
import org.citrusframework.distribution.model.PartitionState;
import org.citrusframework.distribution.model.SessionDetailResponse;
import org.citrusframework.distribution.model.SessionStatus;
import org.citrusframework.distribution.model.RunnerBundle;
import org.citrusframework.distribution.model.SubmitWorkRequest;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerWsMessage;
import org.citrusframework.distribution.model.WorkspaceFileSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeout;

class DistributionWorkerClientTest {
    @org.junit.jupiter.api.BeforeAll
    static void trustLocalCoordinator() throws java.security.NoSuchAlgorithmException {
        AuthenticatedTestCluster.trustTestCoordinator();
    }

    @org.junit.jupiter.api.AfterAll
    static void restoreCoordinatorTrust() {
        AuthenticatedTestCluster.restoreTrust();
    }

    private static DistributionWorkerConfig.Builder testWorkerBuilder() {
        // These clients register with test coordinators, independently of the outer worker's pool identity.
        return new DistributionWorkerConfig.Builder(new Properties(), Map.of()).poolId("pool1").registrationKeyId("key1").registrationKey("test-key");
    }

    private static final Map<String, String> REMOVED_SETTINGS = Map.of(DistributionSettings.WORKER_FORK_MODE_PROPERTY, "AUTO",
            DistributionSettings.WORKER_CWD_CHECK_PROPERTY, "FAIL");

    @TempDir
    Path tempDir;

    private final HttpClient httpClient = HttpClient.newBuilder().sslContext(AuthenticatedTestCluster.tls)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void startupReportsOnlyTheMissingRegistrationSetting() {
        var config = new DistributionWorkerConfig.Builder(new Properties(), Map.of()).coordinatorUrl("https://localhost:8765")
                .poolId("test-pool").registrationKey("hidden-worker-secret").build();
        try (var worker = new DistributionWorkerClient(config)) {
            org.assertj.core.api.Assertions.assertThatThrownBy(worker::start).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Missing CITRUS_DIST_WORKER_REGISTRATION_KEY_ID");
        }
    }

    @Test
    void startupRefusesPlainHttpUnlessAllowed() {
        var config = new DistributionWorkerConfig.Builder(new Properties(), Map.of()).coordinatorUrl("http://127.0.0.1:8765")
                .poolId("test-pool").registrationKeyId("key").registrationKey("hidden-worker-secret").build();
        assertThat(config.allowInsecureHttp()).isFalse();
        try (var worker = new DistributionWorkerClient(config)) {
            assertThatThrownBy(worker::start).isInstanceOf(IllegalStateException.class)
                    .hasMessage("CITRUS_DIST_COORDINATOR_URL must use HTTPS; set CITRUS_DIST_ALLOW_INSECURE_HTTP=true "
                            + "to allow plain HTTP");
        }
        assertThatThrownBy(() -> DistributionWorkerClient.requireSecureScheme(testWorkerBuilder()
                .coordinatorUrl("ftp://127.0.0.1:8765").allowInsecureHttp(true).build()))
                .isInstanceOf(IllegalStateException.class).hasMessage("CITRUS_DIST_COORDINATOR_URL must use HTTPS");
    }

    @Test
    void plainHttpOptInUsesUnencryptedWebSocket() {
        var fromEnvironment = new DistributionWorkerConfig.Builder(new Properties(),
                Map.of("CITRUS_DIST_ALLOW_INSECURE_HTTP", "true")).coordinatorUrl("http://127.0.0.1:8765").build();
        assertThat(fromEnvironment.allowInsecureHttp()).isTrue();
        DistributionWorkerClient.requireSecureScheme(fromEnvironment);
        assertThat(DistributionWorkerClient.buildWsUri(fromEnvironment)).hasToString("ws://127.0.0.1:8765/ws/v1/worker");
        assertThat(DistributionWorkerClient.buildWsUri(testWorkerBuilder().coordinatorUrl("https://ctd.example.org/ctd")
                .build())).hasToString("wss://ctd.example.org/ctd/ws/v1/worker");
        assertThat(DistributionWorkerClient.upgradeRejectedMessage(fromEnvironment))
                .endsWith("the coordinator must also set CITRUS_DIST_ALLOW_INSECURE_HTTP=true");
        assertThat(DistributionWorkerClient.upgradeRejectedMessage(testWorkerBuilder()
                .coordinatorUrl("https://ctd.example.org").build())).isEqualTo("Worker upgrade credentials were rejected");
    }

    @Test
    void plainHttpRefusedByTheCoordinatorIsRetriedNotRejected() throws Exception {
        var attempts = new AtomicInteger();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ws/v1/worker", exchange -> {
            attempts.incrementAndGet();
            exchange.sendResponseHeaders(426, -1);
            exchange.close();
        });
        server.start();
        try (var worker = new DistributionWorkerClient(testWorkerBuilder().workerId("plain-worker").reconnectDelayMs(50)
                .coordinatorUrl("http://127.0.0.1:" + server.getAddress().getPort()).allowInsecureHttp(true)
                .cacheDir(tempDir.resolve("plain-cache")).build())) {
            worker.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (attempts.get() < 2 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertThat(attempts.get()).as("upgrade attempts").isGreaterThanOrEqualTo(2);
            assertThat(worker.rejectionReason()).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    public static class SampleRemoteTest {
        @Test
        void shouldPassOnWorker() {
            assertEquals("worker", System.getProperty("citrus.test.distribution.role"));
            assertEquals("hello-remote", System.getProperty("sample.custom.prop", "hello-remote"));
        }
    }

    public static class AlphaTenantRemoteTest {
        @Test
        void shouldIsolateAlphaTenantProperty() throws InterruptedException {
            assertEquals("worker", System.getProperty("citrus.test.distribution.role"));
            assertEquals("alpha", System.getProperty("custom.tenant.id"));
            AtomicReference<String> inherited = new AtomicReference<>();
            Thread child = new Thread(() -> inherited.set(System.getProperty("custom.tenant.id")));
            child.start();
            child.join(2_000L);
            assertEquals("alpha", inherited.get());
            Thread.sleep(250L);
            assertEquals("alpha", System.getProperty("custom.tenant.id"));
        }
    }

    public static class BetaTenantRemoteTest {
        @Test
        void shouldIsolateBetaTenantProperty() throws InterruptedException {
            assertEquals("worker", System.getProperty("citrus.test.distribution.role"));
            assertEquals("beta", System.getProperty("custom.tenant.id"));
            Thread.sleep(250L);
            assertEquals("beta", System.getProperty("custom.tenant.id"));
        }
    }

    @Test
    void shouldStopPromptlyOnStructuredRejection() throws Exception {
        assertTerminalRejection(true);
    }

    @Test
    void shouldStopPromptlyOnBareRejectionClose() throws Exception {
        assertTerminalRejection(false);
    }

    private void assertTerminalRejection(boolean structured) throws Exception {
        try (var peer = new WorkerPeer(); var worker = new DistributionWorkerClient(peer.config(tempDir))) {
            var callback = new CompletableFuture<Boolean>();
            worker.onRejection(() -> {
                try {
                    boolean registered = worker.awaitRegistration(3, TimeUnit.SECONDS);
                    callback.complete(!registered && !Thread.holdsLock(worker) && worker.rejectionReason().isPresent());
                } catch (InterruptedException e) {
                    callback.completeExceptionally(e);
                    Thread.currentThread().interrupt();
                }
            });
            worker.start();
            var socket = peer.nextSocket();
            peer.nextMessage(WorkerWsMessage.WORKER_REGISTER);
            if (structured) {
                peer.write(socket, WorkerWsMessage.WORKER_REJECTED,
                        Map.of("code", "INVALID_REGISTRATION_KEY", "message", "Invalid key"));
            }
            socket.close((short) 4003, "rejected");
            assertTimeout(Duration.ofSeconds(1),
                    () -> assertThat(worker.awaitRegistration(2, TimeUnit.SECONDS)).isFalse());
            assertThat(callback.get(1, TimeUnit.SECONDS)).isTrue();
            assertThat(worker.rejectionReason()).hasValueSatisfying(reason -> {
                assertThat(reason.code()).isEqualTo(structured ? "INVALID_REGISTRATION_KEY" : "WORKER_REJECTED");
                assertThat(reason.message()).isNotBlank();
            });
            assertThat(peer.sockets.poll(300, TimeUnit.MILLISECONDS)).isNull();
        }
    }

    @Test
    void rejectsPooledRegistrationsWithoutMatchingConfirmationAndClosesTheSocket() throws Exception {
        var responses = List.of(
                new WorkerWsMessage(WorkerWsMessage.WORKER_REGISTERED, Map.of("protocolVersion", ProtocolVersion.WORKER, "workerId", "worker1")),
                new WorkerWsMessage(WorkerWsMessage.WORKER_REGISTERED, Map.of("protocolVersion", ProtocolVersion.WORKER, "poolId", "unexpected-secret")),
                new WorkerWsMessage(WorkerWsMessage.PARTITION_ASSIGN, Map.of()));
        for (WorkerWsMessage response : responses) {
            try (var peer = new WorkerPeer(); var worker = new DistributionWorkerClient(peer.config(tempDir))) {
                worker.start();
                var socket = peer.nextSocket();
                var closed = new CompletableFuture<Void>();
                socket.closeHandler(ignored -> closed.complete(null));
                peer.nextMessage(WorkerWsMessage.WORKER_REGISTER);
                var callbackOutsideLock = new CompletableFuture<Boolean>();
                worker.onRejection(() -> callbackOutsideLock.complete(!Thread.holdsLock(worker)));
                peer.write(socket, response.type(), response.payload());
                assertThat(worker.awaitRegistration(2, TimeUnit.SECONDS)).isFalse();
                assertThat(callbackOutsideLock.get(2, TimeUnit.SECONDS)).isTrue();
                assertThat(worker.rejectionReason()).hasValueSatisfying(reason -> {
                    assertThat(reason.code()).isEqualTo("POOL_NOT_CONFIRMED");
                    assertThat(reason.message()).doesNotContain("test-key", "unexpected-secret");
                });
                closed.get(2, TimeUnit.SECONDS);
                assertThat(peer.sockets.poll(200, TimeUnit.MILLISECONDS)).isNull();
                assertThat(peer.messages).isEmpty();
            }
        }
    }

    @Test
    void stopsWhenTheCoordinatorSpeaksAnotherProtocol() throws Exception {
        var acknowledgements = List.of(
                Map.<String, Object>of("poolId", "pool1", "connectionCredential", "test-connection"),
                Map.<String, Object>of("poolId", "pool1", "connectionCredential", "test-connection", "protocolVersion", ProtocolVersion.WORKER + 1,
                        "version", "9.9.9"));
        for (var acknowledgement : acknowledgements) {
            try (var peer = new WorkerPeer(); var worker = new DistributionWorkerClient(peer.config(tempDir))) {
                worker.start();
                var socket = peer.nextSocket();
                assertThat(peer.nextMessage(WorkerWsMessage.WORKER_REGISTER).payload())
                        .containsEntry("protocolVersion", ProtocolVersion.WORKER);
                peer.write(socket, WorkerWsMessage.WORKER_REGISTERED, acknowledgement);
                assertThat(worker.awaitRegistration(2, TimeUnit.SECONDS)).isFalse();
                assertThat(worker.rejectionReason()).hasValueSatisfying(reason -> {
                    assertThat(reason.code()).isEqualTo(ProtocolVersion.MISMATCH_CODE);
                    assertThat(reason.message()).contains("Upgrade the");
                    if (acknowledgement.containsKey("version")) assertThat(reason.message()).contains("(version 9.9.9)");
                });
                assertThat(peer.sockets.poll(200, TimeUnit.MILLISECONDS)).isNull();
            }
        }
    }

    @Test
    void stopsWhenTheCoordinatorIsFromBeforeTheSeparateWorkerNumber() throws Exception {
        try (var peer = new WorkerPeer(); var worker = new DistributionWorkerClient(peer.config(tempDir))) {
            worker.start();
            var socket = peer.nextSocket();
            peer.nextMessage(WorkerWsMessage.WORKER_REGISTER);
            peer.write(socket, WorkerWsMessage.WORKER_REGISTERED, Map.of("poolId", "pool1",
                    "connectionCredential", "test-connection", "protocolVersion", 2));

            assertThat(worker.awaitRegistration(2, TimeUnit.SECONDS)).isFalse();
            assertThat(worker.rejectionReason()).hasValueSatisfying(reason -> {
                assertThat(reason.code()).isEqualTo(ProtocolVersion.MISMATCH_CODE);
                assertThat(reason.message()).contains("coordinator uses protocol 2", "worker uses protocol 3")
                        .endsWith("Upgrade the coordinator.");
            });
        }
    }

    @Test
    void rejectsWorkersWithoutAnUpgradeIdentityBeforeOpeningTheSocket() throws Exception {
        try (var peer = new WorkerPeer(); var worker = new DistributionWorkerClient(
                new DistributionWorkerConfig.Builder(new Properties(), Map.of()).workerId("worker1")
                        .cacheDir(tempDir).coordinatorUrl("https://127.0.0.1:" + peer.server.actualPort()).build())) {
            org.assertj.core.api.Assertions.assertThatThrownBy(worker::start).isInstanceOf(IllegalStateException.class);
            assertThat(peer.sockets.poll(200,TimeUnit.MILLISECONDS)).isNull();
        }
    }

    @Test
    void shouldRenewOnlyAfterRegistrationOnEachConnectionAndStopOnRejection() throws Exception {
        try (var peer = new WorkerPeer(); var worker = new DistributionWorkerClient(peer.config(tempDir))) {
            worker.start();
            for (int connection = 0; connection < 2; connection++) {
                var socket = peer.nextSocket();
                var register = peer.nextMessage(WorkerWsMessage.WORKER_REGISTER);
                assertThat(register.payload()).containsEntry("poolId", "pool1").doesNotContainValue("test-key")
                        .containsEntry("version", "v1");
                assertThat(peer.messages.poll(300, TimeUnit.MILLISECONDS)).isNull();
                peer.write(socket, WorkerWsMessage.WORKER_REGISTERED, Map.of("protocolVersion", ProtocolVersion.WORKER, "poolId","pool1","connectionCredential","test-connection"));
                assertThat(worker.awaitRegistration(2, TimeUnit.SECONDS)).isTrue();
                for (int renewal = 0; renewal < 2; renewal++) {
                    var renew = peer.nextMessage(WorkerWsMessage.WORKER_RENEW);
                    assertThat(renew.payload()).containsEntry("workerId", "worker1").containsEntry("poolId", "pool1")
                            .doesNotContainValue("test-key");
                }
                if (connection == 0) {
                    socket.close((short) 1012, "restart");
                } else {
                    peer.write(socket, WorkerWsMessage.WORKER_REJECTED,
                            Map.of("code", "INVALID_REGISTRATION_KEY", "message", "Key revoked"));
                }
            }
            assertThat(peer.messages.poll(400, TimeUnit.MILLISECONDS)).isNull();
            assertThat(peer.sockets.poll(150, TimeUnit.MILLISECONDS)).isNull();
            assertThat(worker.rejectionReason()).hasValueSatisfying(reason -> assertThat(reason.message()).isEqualTo("Key revoked"));
        }
    }

    @Test
    void drainMessageNotifiesAndStopsReconnecting() throws Exception {
        try (var peer = new WorkerPeer(); var worker = new DistributionWorkerClient(peer.config(tempDir))) {
            var drainRequested = new CompletableFuture<Boolean>();
            worker.onDrainRequested(() -> drainRequested.complete(!Thread.holdsLock(worker)));
            worker.start();
            var socket = peer.nextSocket();
            peer.nextMessage(WorkerWsMessage.WORKER_REGISTER);
            peer.write(socket, WorkerWsMessage.WORKER_REGISTERED, Map.of("protocolVersion", ProtocolVersion.WORKER, "poolId","pool1","connectionCredential","test-connection"));
            assertThat(worker.awaitRegistration(2, TimeUnit.SECONDS)).isTrue();

            peer.write(socket, WorkerWsMessage.WORKER_DRAIN, Map.of("workerId", "worker1"));
            assertThat(drainRequested.get(2, TimeUnit.SECONDS)).isTrue();

            socket.close((short) 1000, "drained");
            assertThat(peer.sockets.poll(500, TimeUnit.MILLISECONDS)).as("no reconnect after drain").isNull();
            assertThat(peer.messages.stream().map(WorkerWsMessage::type))
                    .as("the coordinator already knows, the worker must not announce draining").doesNotContain(WorkerWsMessage.WORKER_DRAINING);
        }
    }

    @Test
    void drainMessageLetsTheRunningBatchFinish() throws Exception {
        try (DistributionCoordinatorServer coordinator = startCoordinator("worker_drain_msg_");
             var executor = Executors.newVirtualThreadPerTaskExecutor();
             DistributionWorkerClient worker = new DistributionWorkerClient(
                     workerConfig("worker-drain", coordinator, tempDir.resolve("drain-cache")).build())) {
            List<ArtifactRef> classpath = testClasspath(coordinator);
            Path started = tempDir.resolve("drain.started");
            Path release = tempDir.resolve("drain.release");
            var drainRequested = new CompletableFuture<Void>();
            worker.onDrainRequested(() -> drainRequested.complete(null));
            worker.start();
            assertThat(worker.awaitRegistration(5, TimeUnit.SECONDS)).isTrue();

            var partition = executor.submit(() -> runPartition(coordinator, classpath,
                    Map.of("fixture.started", started.toString(), "fixture.release", release.toString()),
                    unit(BlockingPartitionFixture.class, "shouldWaitOnWorker"), List.of(), List.of()));
            try {
                awaitFile(started);
                HttpResponse<String> drain = httpClient.send(
                        AuthenticatedTestCluster.request(URI.create(coordinator.baseUrl() + "/api/v1/workers/worker-drain/drain"))

                                .POST(HttpRequest.BodyPublishers.noBody()).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(drain.statusCode()).isEqualTo(200);
                drainRequested.get(5, TimeUnit.SECONDS);
                assertThat(partition.isDone()).as("the running test is not cancelled").isFalse();
            } finally {
                Files.createFile(release);
            }
            assertCompleted(partition.get(15, TimeUnit.SECONDS));
            worker.drain(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void drainingWorkerThatLosesItsConnectionStopsTheForkedBatch() throws Exception {
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        DistributionCoordinatorServer coordinator = startCoordinator("worker_drain_lost_");
        try (DistributionWorkerClient worker = new DistributionWorkerClient(
                workerConfig("worker-drain-lost", coordinator, tempDir.resolve("drain-lost-cache")).build())) {
            List<ArtifactRef> classpath = testClasspath(coordinator);
            var drainRequested = new CompletableFuture<Void>();
            worker.onDrainRequested(() -> drainRequested.complete(null));
            worker.start();
            assertThat(worker.awaitRegistration(5, TimeUnit.SECONDS)).isTrue();

            executor.submit(() -> runPartition(coordinator, classpath,
                    unit(SleepingForkFixture.class, "shouldSleepForAMinute"), List.of(), List.of()));
            awaitWorkerState(coordinator, "worker-drain-lost", "BUSY");
            // Give the forked JVM time to start its test.
            Thread.sleep(2_000L);
            HttpResponse<String> drain = httpClient.send(
                    AuthenticatedTestCluster.request(URI.create(coordinator.baseUrl() + "/api/v1/workers/worker-drain-lost/drain"))

                            .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(drain.statusCode()).isEqualTo(200);
            drainRequested.get(5, TimeUnit.SECONDS);

            // The coordinator requeues the batch of a lost connection, so the worker must not keep running it.
            coordinator.close();
            long started = System.nanoTime();
            worker.drain(45, TimeUnit.SECONDS);
            assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started))
                    .as("the forked batch is stopped, not left to sleep for its full minute").isLessThan(20L);
            assertThat(worker.isConnected()).isFalse();
        } finally {
            coordinator.close();
            executor.shutdownNow();
        }
    }

    private void awaitWorkerState(DistributionCoordinatorServer coordinator, String workerId, String state) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000L;
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<String> workers = httpClient.send(
                    AuthenticatedTestCluster.request(URI.create(coordinator.baseUrl() + "/api/v1/workers"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (workers.body().contains("\"workerId\":\"" + workerId + "\"") && workers.body().contains("\"state\":\"" + state + "\"")) {
                return;
            }
            Thread.sleep(100L);
        }
        throw new AssertionError("worker " + workerId + " never reached " + state);
    }

    /** Runs in a forked partition JVM; plain JUnit so the child needs no assertion library. */
    public static class SleepingForkFixture {
        @Test
        void shouldSleepForAMinute() throws Exception {
            Thread.sleep(60_000L);
        }
    }

    /** Reports the process it runs in. */
    public static class ProcessIdFixture {
        @Test
        void writeProcessId() throws Exception {
            Files.writeString(Path.of(System.getProperty("fixture.pid")), Long.toString(ProcessHandle.current().pid()));
        }
    }

    public static class WorkingFolderFixture {
        @Test
        void writeIntoWorkingFolder() throws Exception {
            Files.writeString(Path.of("written-by-a-test.txt"), "written by a test");
        }
    }

    @Test
    void workerConfiguredWithAutoRunsEveryPartitionInItsOwnProcess() throws Exception {
        Path pid = tempDir.resolve("test.pid");
        try (DistributionCoordinatorServer coordinator = startCoordinator("worker_auto_");
             DistributionWorkerClient worker = new DistributionWorkerClient(connectedTo(coordinator, "worker-auto",
                     tempDir.resolve("auto-cache"), builderWith(Map.of(DistributionSettings.WORKER_FORK_MODE_PROPERTY, "AUTO")))
                     .build())) {
            worker.start();
            assertThat(worker.awaitRegistration(5, TimeUnit.SECONDS)).isTrue();

            assertCompleted(runPartition(coordinator, testClasspath(coordinator), Map.of("fixture.pid", pid.toString()),
                    unit(ProcessIdFixture.class, "writeProcessId"), List.of(), List.of()));
        }
        assertThat(Long.parseLong(Files.readString(pid))).isNotEqualTo(ProcessHandle.current().pid());
    }

    @Test
    void writingIntoTheWorkingFolderPasses() throws Exception {
        try (DistributionCoordinatorServer coordinator = startCoordinator("worker_cwd_");
             DistributionWorkerClient worker = new DistributionWorkerClient(connectedTo(coordinator, "worker-cwd",
                     tempDir.resolve("cwd-cache"), builderWith(REMOVED_SETTINGS)).build())) {
            worker.start();
            assertThat(worker.awaitRegistration(5, TimeUnit.SECONDS)).isTrue();

            assertCompleted(runPartition(coordinator, testClasspath(coordinator), Map.of(),
                    unit(WorkingFolderFixture.class, "writeIntoWorkingFolder"), List.of(), List.of()));
        }
        assertThat(Path.of("written-by-a-test.txt")).as("the worker's own folder stays clean").doesNotExist();
    }

    @Test
    void workerWarnsOnceAboutRemovedSettings() {
        assertThat(warningsOfAWorkerWith(REMOVED_SETTINGS)).singleElement(InstanceOfAssertFactories.STRING)
                .contains(DistributionSettings.WORKER_FORK_MODE_PROPERTY, "AUTO", DistributionSettings.WORKER_CWD_CHECK_PROPERTY);
        assertThat(warningsOfAWorkerWith(Map.of(DistributionSettings.WORKER_FORK_MODE_PROPERTY, "ALWAYS"))).isEmpty();
    }

    @Test
    void unknownForkModeIsRefused() {
        assertThatThrownBy(() -> builderWith(Map.of(DistributionSettings.WORKER_FORK_MODE_PROPERTY, "SOMETIMES")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(DistributionSettings.WORKER_FORK_MODE_PROPERTY).hasMessageContaining("SOMETIMES");
    }

    /** Warnings about worker settings while a worker with {@code settings} is configured and started. */
    private List<String> warningsOfAWorkerWith(Map<String, String> settings) {
        List<String> warnings = new java.util.concurrent.CopyOnWriteArrayList<>();
        var appender = new AbstractAppender("removed-settings", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                String message = event.getMessage().getFormattedMessage();
                if (event.getLevel() == Level.WARN && message.contains("citrus.test.distribution.worker.")) {
                    warnings.add(message);
                }
            }
        };
        appender.start();
        LoggerContext context = (LoggerContext) LogManager.getContext(DistributionWorkerClient.class.getClassLoader(), false);
        String name = DistributionWorkerClient.class.getPackageName();
        LoggerConfig logger = new LoggerConfig(name, Level.WARN, false);
        logger.addAppender(appender, Level.WARN, null);
        context.getConfiguration().addLogger(name, logger);
        context.updateLoggers();
        try (var worker = new DistributionWorkerClient(builderWith(settings).poolId("pool1").registrationKeyId("key1")
                .registrationKey("test-key").coordinatorUrl("https://127.0.0.1:9").cacheDir(tempDir.resolve("warn-cache")).build())) {
            worker.start();
        } finally {
            context.getConfiguration().removeLogger(name);
            context.updateLoggers();
            appender.stop();
        }
        return warnings;
    }

    /** A builder that reads {@code settings} as the worker's system properties. */
    private static DistributionWorkerConfig.Builder builderWith(Map<String, String> settings) {
        Map<String, String> previous = new java.util.HashMap<>();
        settings.keySet().forEach(name -> previous.put(name, System.getProperty(name)));
        settings.forEach(System::setProperty);
        try {
            return new DistributionWorkerConfig.Builder(System.getProperties(), Map.of());
        } finally {
            previous.forEach((name, value) -> {
                if (value == null) {
                    System.clearProperty(name);
                } else {
                    System.setProperty(name, value);
                }
            });
        }
    }

    @Test
    void sendsNoOutputToACoordinatorThatDoesNotAdvertiseIt() throws Exception {
        try (var peer = new WorkerPeer()) {
            DistributionWorkerConfig config = testWorkerBuilder().workerId("worker1").reconnectDelayMs(50)
                    .cacheDir(tempDir).coordinatorUrl("https://127.0.0.1:" + peer.server.actualPort()).build();
            // An event with output waits in the durable outbox, as after a disconnect.
            String scope = java.util.UUID.nameUUIDFromBytes((config.coordinatorUrl() + "\n" + config.workerId())
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
            var outbox = new org.citrusframework.distribution.model.ResultJournal(
                    tempDir.resolve("result-outbox").resolve(scope));
            var output = new org.citrusframework.distribution.model.FailureOutput(
                    org.citrusframework.distribution.model.TestOutputState.CAPTURED,
                    List.of(org.citrusframework.distribution.model.OutputChunk.out("x".repeat(70_000))), 70_000, 70_000, false);
            var failed = new org.citrusframework.distribution.model.WorkerTestEventPayload("p", "s", 1, "C#t", "C", "t",
                    TestOutcomeStatus.FAILED, 5, "boom", "trace", List.of(), "[test:t]", null, output);
            @SuppressWarnings("unchecked")
            Map<String, Object> event = DistributionJson.convert(failed, Map.class);
            outbox.persist(WorkerWsMessage.TEST_EVENT, event);

            try (var worker = new DistributionWorkerClient(config)) {
                worker.start();
                var socket = peer.nextSocket();
                peer.nextMessage(WorkerWsMessage.WORKER_REGISTER);
                // An older coordinator: batches, but no test output.
                peer.write(socket, WorkerWsMessage.WORKER_REGISTERED, Map.of("protocolVersion", ProtocolVersion.WORKER, "workerId", "worker1","poolId","pool1","connectionCredential","test-connection",
                        WorkerWsMessage.TEST_EVENTS, true));
                assertThat(worker.awaitRegistration(2, TimeUnit.SECONDS)).isTrue();
                var replayed = peer.nextMessage(WorkerWsMessage.TEST_EVENT);
                assertThat(replayed.payload()).doesNotContainKey("output").containsEntry("errorMessage", "boom");
                assertThat(worker.acceptsTestOutput()).isFalse();
                assertThat(DistributionWorkerClient.forCoordinator(List.of(new TestEventMessage(event)), false))
                        .singleElement().satisfies(e -> assertThat(e.fields()).doesNotContainKey("output").containsEntry("errorMessage", "boom"));

                socket.close((short) 1012, "upgrade");
                var upgraded = peer.nextSocket();
                peer.nextMessage(WorkerWsMessage.WORKER_REGISTER);
                peer.write(upgraded, WorkerWsMessage.WORKER_REGISTERED, Map.of("protocolVersion", ProtocolVersion.WORKER, "workerId", "worker1","poolId","pool1","connectionCredential","test-connection",
                        WorkerWsMessage.TEST_EVENTS, true, WorkerWsMessage.TEST_OUTPUT, true));
                assertThat(worker.awaitRegistration(2, TimeUnit.SECONDS)).isTrue();
                assertThat(peer.nextMessage(WorkerWsMessage.TEST_EVENT).payload()).containsKey("output");
                assertThat(worker.acceptsTestOutput()).isTrue();
                assertThat(DistributionWorkerClient.forCoordinator(List.of(new TestEventMessage(event)), true))
                        .containsExactly(new TestEventMessage(event));
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void hostedWorkerRegistersItsDeclaredCapabilities() throws Exception {
        try (var peer = new WorkerPeer()) {
            Path directory = Files.createDirectories(tempDir.resolve("hosted"));
            var hosted = new DistributionWorkerConfig.Hosted("r-1", "session", "registration", "reconnect", "pool1",
                    "key1", "test-key", "ghcr.io/fixture/ctd-worker@sha256:" + "0".repeat(64),
                    directory.resolve("exchange"));
            Path bootstrap = Files.writeString(directory.resolve("bootstrap.json"), DistributionJson.toJson(hosted));
            var config = new DistributionWorkerConfig.Builder(new Properties(), Map.of(
                    "CITRUS_DIST_HOSTED_BOOTSTRAP", bootstrap.toString(),
                    "CITRUS_DIST_WORKER_CAPABILITIES", "docker,team=payments",
                    "CITRUS_DIST_EXECUTOR_MEMORY_MB", "6144")).reconnectDelayMs(50).cacheDir(directory.resolve("cache"))
                    .coordinatorUrl("https://127.0.0.1:" + peer.server.actualPort()).build();
            try (var worker = new DistributionWorkerClient(config)) {
                worker.start();
                peer.nextSocket();
                var register = peer.nextMessage(WorkerWsMessage.WORKER_REGISTER);
                assertThat((Map<String, Object>) register.payload().get("capabilities"))
                        .containsEntry("docker", "true").containsEntry("team", "payments")
                        .containsEntry("memoryMb", "6144").containsEntry("citrus-worker", "true")
                        .containsEntry("citrus.workspace.runner.v1", "true");
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void registrationReportsTheRunnerContractsThatTheWorkerSupports() throws Exception {
        try (var peer = new WorkerPeer(); var worker = new DistributionWorkerClient(peer.config(tempDir.resolve("cache")))) {
            worker.start();
            peer.nextSocket();
            var register = peer.nextMessage(WorkerWsMessage.WORKER_REGISTER);
            assertThat((Map<String, Object>) register.payload().get("capabilities"))
                    .containsEntry("citrus.workspace.runner.v1", "true").doesNotContainKey("citrus.workspace.runner.v2");
        }
    }

    private static class WorkerPeer implements AutoCloseable {
        private final Vertx vertx = Vertx.vertx();
        private final BlockingQueue<ServerWebSocket> sockets = new LinkedBlockingQueue<>();
        private final BlockingQueue<WorkerWsMessage> messages = new LinkedBlockingQueue<>();
        private final HttpServer server;

        WorkerPeer() throws Exception {
            server = vertx.createHttpServer(AuthenticatedTestCluster.serverTls()).webSocketHandler(socket -> {
                socket.textMessageHandler(json -> messages.add(DistributionJson.fromJson(json, WorkerWsMessage.class)));
                sockets.add(socket);
            }).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }

        DistributionWorkerConfig config(Path cacheDir) {
            return testWorkerBuilder().workerId("worker1").poolId("pool1").registrationKey("test-key")
                    .version("v1").registrationRenewalIntervalMs(150).reconnectDelayMs(50).cacheDir(cacheDir)
                    .coordinatorUrl("https://127.0.0.1:" + server.actualPort()).build();
        }

        ServerWebSocket nextSocket() throws InterruptedException {
            var socket = sockets.poll(5, TimeUnit.SECONDS);
            assertThat(socket).isNotNull();
            return socket;
        }

        WorkerWsMessage nextMessage(String type) throws InterruptedException {
            var message = messages.poll(5, TimeUnit.SECONDS);
            assertThat(message).isNotNull();
            assertThat(message.type()).isEqualTo(type);
            return message;
        }

        void write(ServerWebSocket socket, String type, Map<String, Object> payload) throws Exception {
            socket.writeTextMessage(DistributionJson.toJson(new WorkerWsMessage(type, payload)))
                    .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }

        @Override
        public void close() throws Exception {
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void shouldDownloadClasspathBlobExecuteJUnitTestAndStreamResultsToCoordinator() throws Exception {
        DistributionCoordinatorConfig coordinatorConfig = AuthenticatedTestCluster.configuration()
                .port(0)

                .cacheDir(tempDir.resolve("coordinator-cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build();

        try (DistributionCoordinatorServer coordinator = new DistributionCoordinatorServer(coordinatorConfig)) {
            AuthenticatedTestCluster.start(coordinator);

            DistributionWorkerConfig workerConfig = testWorkerBuilder()
                    .workerId("worker-1")
                    .coordinatorUrl(coordinator.baseUrl())
                    .poolId(AuthenticatedTestCluster.pool(coordinator, Map.of("zone","eu-central")).pool().poolId())
                    .registrationKeyId(AuthenticatedTestCluster.pool(coordinator, Map.of("zone","eu-central")).generatedKey().metadata().keyId())
                    .registrationKey(AuthenticatedTestCluster.pool(coordinator, Map.of("zone","eu-central")).generatedKey().secretKey())

                    .cacheDir(tempDir.resolve("worker-cache"))
                    .addCapabilitiesCsv("zone=eu-central")
                    .build();

            try (DistributionWorkerClient worker = new DistributionWorkerClient(workerConfig)) {
                worker.start();
                assertThat(worker.awaitRegistration(5, TimeUnit.SECONDS)).isTrue();

                List<ArtifactRef> classpath = testClasspath(coordinator);
                RunnerBundle runner = uploadRunner(coordinator);

                HttpResponse<String> createResp = postJson(
                        coordinator.baseUrl() + "/api/v1/sessions",
                        "worker-secret",
                        new CreateSessionRequest("citrus", "main", "1234567", List.of(), 4, 1));
                BuildSessionResponse session = DistributionJson.fromJson(createResp.body(), BuildSessionResponse.class);

                WorkUnitSpec unit = new WorkUnitSpec(
                        SampleRemoteTest.class.getName() + "#shouldPassOnWorker",
                        SampleRemoteTest.class.getName(),
                        "shouldPassOnWorker",
                        null,
                        Map.of("zone", "eu-central"),
                        500L);

                SubmitWorkRequest submitReq = new SubmitWorkRequest(
                        "sub-worker-1",
                        "worker-test",
                        classpath,
                        Map.of("sample.custom.prop", "hello-remote"),
                        List.of(unit),
                        0,
                        1,
                        List.of(),
                        List.of(),
                        false,
                        PartitionPolicy.LPT,
                        "",
                        null,
                        0,
                        runner);
                HttpResponse<String> submitResp = postJson(
                        coordinator.baseUrl() + "/api/v1/sessions/" + session.sessionId() + "/work",
                        "worker-secret",
                        submitReq);
                assertThat(submitResp.statusCode()).isEqualTo(200);

                // Poll session detail until partition completes
                SessionDetailResponse detail = awaitPartitionCompletion(coordinator.baseUrl(), "worker-secret", session.sessionId());
                assertThat(detail.partitions()).hasSize(1);
                assertThat(detail.partitions().get(0).state()).isEqualTo(PartitionState.COMPLETED);
                var timing = detail.partitions().getFirst().timing();
                assertThat(timing).isNotNull();
                assertThat(timing.downloadBytes()).isEqualTo(Stream.concat(classpath.stream(), runner.all().stream())
                        .mapToLong(ArtifactRef::sizeBytes).sum());
                assertThat(timing.downloads()).isEqualTo(classpath.size() + runner.all().size());
                assertThat(timing.cacheHits()).isZero();
                assertThat(timing.reusedJvm()).isFalse();
                assertThat(timing.executorStartupMs()).isPositive();
                assertThat(timing.junitStartupMs()).isNotNegative();
                assertThat(timing.executionMs()).isEqualTo(timing.testSumMs());
                assertThat(timing.reportingMs()).isNotNegative();
                assertThat(detail.tests()).anySatisfy(rec -> {
                    assertThat(rec.className()).isEqualTo(SampleRemoteTest.class.getName());
                    assertThat(rec.status()).isEqualTo(TestOutcomeStatus.PASSED);
                });

                postJson(
                        coordinator.baseUrl() + "/api/v1/sessions/" + session.sessionId() + "/complete",
                        "worker-secret",
                        new CompleteSessionRequest(0, 0, 0, 0L));

                SessionDetailResponse finalDetail = fetchDetail(coordinator.baseUrl(), "worker-secret", session.sessionId());
                assertThat(finalDetail.session().status()).isEqualTo(SessionStatus.PASSED);
                assertThat(finalDetail.session().passedTests()).isEqualTo(1);

                worker.drain(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void shouldIsolatePartitionSystemPropertiesAcrossConcurrentWorkersInSameJvm() throws Exception {
        DistributionCoordinatorConfig coordinatorConfig = AuthenticatedTestCluster.configuration()
                .port(0)

                .cacheDir(tempDir.resolve("coordinator-concurrent-cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .defaultMaxPartitionSize(1)
                .build();

        try (DistributionCoordinatorServer coordinator = new DistributionCoordinatorServer(coordinatorConfig)) {
            AuthenticatedTestCluster.start(coordinator);

            DistributionWorkerConfig alphaConfig = testWorkerBuilder()
                    .workerId("worker-alpha")
                    .coordinatorUrl(coordinator.baseUrl())
                    .poolId(AuthenticatedTestCluster.pool(coordinator).pool().poolId())
                    .registrationKeyId(AuthenticatedTestCluster.pool(coordinator).generatedKey().metadata().keyId())
                    .registrationKey(AuthenticatedTestCluster.pool(coordinator).generatedKey().secretKey())

                    .cacheDir(tempDir.resolve("worker-alpha-cache"))
                    .build();
            DistributionWorkerConfig betaConfig = testWorkerBuilder()
                    .workerId("worker-beta")
                    .coordinatorUrl(coordinator.baseUrl())
                    .poolId(AuthenticatedTestCluster.pool(coordinator).pool().poolId())
                    .registrationKeyId(AuthenticatedTestCluster.pool(coordinator).generatedKey().metadata().keyId())
                    .registrationKey(AuthenticatedTestCluster.pool(coordinator).generatedKey().secretKey())

                    .cacheDir(tempDir.resolve("worker-beta-cache"))
                    .build();

            try (DistributionWorkerClient workerAlpha = new DistributionWorkerClient(alphaConfig);
                 DistributionWorkerClient workerBeta = new DistributionWorkerClient(betaConfig)) {
                workerAlpha.start();
                workerBeta.start();
                assertThat(workerAlpha.awaitRegistration(5, TimeUnit.SECONDS)).isTrue();
                assertThat(workerBeta.awaitRegistration(5, TimeUnit.SECONDS)).isTrue();

                List<ArtifactRef> classpath = testClasspath(coordinator);
                RunnerBundle runner = uploadRunner(coordinator);

                HttpResponse<String> createResp = postJson(
                        coordinator.baseUrl() + "/api/v1/sessions",
                        "worker-secret",
                        new CreateSessionRequest("citrus", "main", "1234567", List.of(), 1, 0));
                BuildSessionResponse session = DistributionJson.fromJson(createResp.body(), BuildSessionResponse.class);

                WorkUnitSpec alphaUnit = new WorkUnitSpec(
                        AlphaTenantRemoteTest.class.getName() + "#shouldIsolateAlphaTenantProperty",
                        AlphaTenantRemoteTest.class.getName(),
                        "shouldIsolateAlphaTenantProperty",
                        null,
                        Map.of(),
                        500L);
                WorkUnitSpec betaUnit = new WorkUnitSpec(
                        BetaTenantRemoteTest.class.getName() + "#shouldIsolateBetaTenantProperty",
                        BetaTenantRemoteTest.class.getName(),
                        "shouldIsolateBetaTenantProperty",
                        null,
                        Map.of(),
                        500L);

                HttpResponse<String> submitAlpha = postJson(
                        coordinator.baseUrl() + "/api/v1/sessions/" + session.sessionId() + "/work",
                        "worker-secret",
                        new SubmitWorkRequest(
                                "sub-alpha",
                                "module-alpha",
                                classpath,
                                Map.of("custom.tenant.id", "alpha"),
                                List.of(alphaUnit),
                                0,
                                1,
                                List.of(),
                                List.of(),
                                false,
                                PartitionPolicy.LPT,
                                "",
                                null,
                                0,
                                runner));
                HttpResponse<String> submitBeta = postJson(
                        coordinator.baseUrl() + "/api/v1/sessions/" + session.sessionId() + "/work",
                        "worker-secret",
                        new SubmitWorkRequest(
                                "sub-beta",
                                "module-beta",
                                classpath,
                                Map.of("custom.tenant.id", "beta"),
                                List.of(betaUnit),
                                1,
                                0,
                                List.of(),
                                List.of(),
                                false,
                                PartitionPolicy.LPT,
                                "",
                                null,
                                0,
                                runner));
                assertThat(submitAlpha.statusCode()).isEqualTo(200);
                assertThat(submitBeta.statusCode()).isEqualTo(200);

                SessionDetailResponse detail = awaitPartitionsCompletion(
                        coordinator.baseUrl(), "worker-secret", session.sessionId(), 2);
                assertThat(detail.partitions()).hasSize(2);
                assertThat(detail.partitions()).allSatisfy(p ->
                        assertThat(p.state()).isEqualTo(PartitionState.COMPLETED));
                assertThat(detail.tests()).hasSize(2);
                assertThat(detail.tests()).allSatisfy(rec ->
                        assertThat(rec.status()).as("Test %s failed: %s", rec.className(), rec.errorMessage())
                                .isEqualTo(TestOutcomeStatus.PASSED));
                assertThat(System.getProperty("custom.tenant.id")).isNull();

                workerAlpha.drain(5, TimeUnit.SECONDS);
                workerBeta.drain(5, TimeUnit.SECONDS);
            }
        }
    }

    /** Runs in a forked partition JVM; plain JUnit so the child needs no assertion library. */
    public static class PinnedForkFixture {
        @Test
        void readInputAndWriteOutput() throws Exception {
            String greeting = Files.readString(Path.of("src/test/resources/greeting.txt"));
            if (!"hello".equals(greeting.trim())) {
                throw new AssertionError("input not materialized: " + greeting);
            }
            Files.createDirectories(Path.of("target/docs"));
            Files.writeString(Path.of("target/docs/report.html"), "<html>report</html>");
        }
    }

    /** Says that it runs and waits until it may finish, through files both processes see. */
    public static class BlockingPartitionFixture {
        @Test
        void shouldWaitOnWorker() throws Exception {
            Files.createFile(Path.of(System.getProperty("fixture.started")));
            Path release = Path.of(System.getProperty("fixture.release"));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!Files.exists(release)) {
                if (System.nanoTime() >= deadline) {
                    throw new AssertionError("test did not release the partition");
                }
                Thread.sleep(20);
            }
        }
    }

    private static void awaitFile(Path file) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!Files.exists(file) && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(file).exists();
    }

    @Test
    void shouldFailFastWhenSecondWorkerClientSharesCacheDirAndAllowReuseAfterClose() throws Exception {
        try (DistributionCoordinatorServer coordinator = startCoordinator("worker_shared_cache_");
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Path sharedCache = tempDir.resolve("shared-worker-cache");
            List<ArtifactRef> classpath = testClasspath(coordinator);
            RunnerBundle runner = uploadRunner(coordinator);
            Path started = tempDir.resolve("shared.started");
            Path release = tempDir.resolve("shared.release");
            WorkUnitSpec blockedUnit = unit(BlockingPartitionFixture.class, "shouldWaitOnWorker");

            try (DistributionWorkerClient worker2 = new DistributionWorkerClient(workerConfig("worker-two", coordinator, sharedCache).build())) {
                try (DistributionWorkerClient worker1 = new DistributionWorkerClient(workerConfig("worker-one", coordinator, sharedCache).build())) {
                    worker1.start();
                    assertThat(worker1.awaitRegistration(5, TimeUnit.SECONDS)).isTrue();
                    var partition = executor.submit(() -> runPartition(coordinator, classpath,
                            Map.of("fixture.started", started.toString(), "fixture.release", release.toString()),
                            blockedUnit, List.of(), List.of()));
                    try {
                        awaitFile(started);
                        assertThat(partition.isDone()).isFalse();
                        assertThat(worker1.blobClient().downloadRequests()).isEqualTo(classpath.size() + runner.all().size());
                        assertThatThrownBy(worker2::start)
                                .isInstanceOf(IllegalStateException.class)
                                .hasMessageContaining("--cache-dir");
                        assertThat(worker2.isConnected()).isFalse();
                        assertThat(worker1.isConnected()).isTrue();
                    } finally {
                        Files.createFile(release);
                    }
                    assertCompleted(partition.get(10, TimeUnit.SECONDS));
                }

                worker2.start();
                assertThat(worker2.awaitRegistration(5, TimeUnit.SECONDS)).isTrue();
                WorkUnitSpec warmUnit = unit(SampleRemoteTest.class, "shouldPassOnWorker");
                assertCompleted(runPartition(coordinator, classpath, warmUnit, List.of(), List.of()));
                assertThat(worker2.blobClient().downloadRequests())
                        .as("warm blobs reused, no blob GET issued to the coordinator").isZero();
            }
        }
    }

    @Test
    void shouldClosePromptlyWhileAPartitionDownloadIsStalled() throws Exception {
        CountDownLatch bodyStarted = new CountDownLatch(1);
        byte[] expected = new byte[1024];
        ArtifactRef artifact = new ArtifactRef("stalled.jar", ClasspathPackager.sha256Hex(expected),
                ArtifactKind.REGULAR_FILE, expected.length);
        PartitionAssignPayload assignment = SuppliedRunner.assign(new PartitionAssignPayload("stalled-partition", "s1", 1,
                List.of(artifact), Map.of(), List.of(unit(SampleRemoteTest.class, "shouldPassOnWorker"))), SuppliedRunner.NO_FILES);
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = DistributionJson.convert(assignment, Map.class);
        String assignmentMessage = DistributionJson.toJson(new WorkerWsMessage(WorkerWsMessage.PARTITION_ASSIGN, payload));

        Vertx vertx = Vertx.vertx();
        try {
            HttpServer coordinator = vertx.createHttpServer(AuthenticatedTestCluster.serverTls())
                    .requestHandler(request -> request.response().setChunked(true).write(Buffer.buffer(new byte[128]))
                            .onSuccess(ignored -> bodyStarted.countDown()))
                    .webSocketHandler(socket -> socket.textMessageHandler(message -> {
                        if (WorkerWsMessage.WORKER_REGISTER.equals(DistributionJson.fromJson(message, WorkerWsMessage.class).type())) {
                            socket.writeTextMessage(DistributionJson.toJson(new WorkerWsMessage(WorkerWsMessage.WORKER_REGISTERED,
                                    Map.of("protocolVersion", ProtocolVersion.WORKER, "poolId","pool1","connectionCredential","test-connection"))));
                            socket.writeTextMessage(assignmentMessage);
                        }
                    }))
                    .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            Path cacheDir = tempDir.resolve("stalled-worker-cache");
            DistributionWorkerConfig config = testWorkerBuilder()
                    .coordinatorUrl("https://127.0.0.1:" + coordinator.actualPort())
                    .cacheDir(cacheDir)
                    .cacheCleanup(false)
                    .build();
            try (DistributionWorkerClient worker = new DistributionWorkerClient(config)) {
                worker.start();
                assertThat(bodyStarted.await(5, TimeUnit.SECONDS)).isTrue();
                CompletableFuture.runAsync(worker::close).get(4, TimeUnit.SECONDS);
                try (Stream<Path> tmpFiles = Files.list(cacheDir.resolve("tmp"));
                     WorkerFileCache reopened = WorkerFileCache.open(cacheDir, false, 0L)) {
                    assertThat(tmpFiles).isEmpty();
                    assertThat(reopened.statsSnapshot().blobCount()).isZero();
                }
            }
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void shouldKeepClasspathInputsAndOutputsPinnedUnderZeroFreeSpace() throws Exception {
        try (DistributionCoordinatorServer coordinator = startCoordinator("worker_pinned_")) {
            Path cacheDir = tempDir.resolve("pressure-cache");
            BlobCacheDirectory seededStore = new BlobCacheDirectory(cacheDir);
            List<Path> seeded = new ArrayList<>();
            for (String content : List.of("older unpinned blob one", "older unpinned blob two")) {
                byte[] bytes = content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                seeded.add(seededStore.put(ClasspathPackager.sha256Hex(bytes), bytes));
            }

            // Test classes (archive) and the JUnit Jupiter jars (named jars): without pins, each download would evict
            // the previously published classpath entries.
            List<ArtifactRef> classpath = testClasspath(coordinator);
            assertThat(classpath).extracting(ArtifactRef::kind).contains(ArtifactKind.JAR);

            BlobCacheDirectory hostCache = new BlobCacheDirectory(tempDir.resolve("host-cache"));
            Path module = Files.createDirectories(tempDir.resolve("module/src/test/resources")).getParent().getParent().getParent();
            Files.writeString(module.resolve("src/test/resources/greeting.txt"), "hello");
            WorkspaceFileSet input = WorkspacePackager.packageInputToCache(hostCache, module, "src/test/resources", false).orElseThrow();
            uploadBytes(coordinator, input.artifact().sha256(), hostCache.readBytes(input.artifact().sha256()));

            DistributionWorkerConfig config = workerConfig("worker-pressure", coordinator, cacheDir)
                    .cacheFreeSpaceBufferBytes(Long.MAX_VALUE / 2)
                    .forkJvmArgs(List.of("-Xmx256m"))
                    .build();
            try (DistributionWorkerClient worker = new DistributionWorkerClient(config)) {
                worker.start();
                assertThat(worker.awaitRegistration(5, TimeUnit.SECONDS)).isTrue();
                assertThat(seeded).as("unpinned blobs evicted under disk pressure").allSatisfy(p -> assertThat(p).doesNotExist());

                assertCompleted(runPartition(coordinator, classpath, unit(SampleRemoteTest.class, "shouldPassOnWorker"),
                        List.of(), List.of()));
                assertCompleted(runPartition(coordinator, classpath, unit(PinnedForkFixture.class, "readInputAndWriteOutput"),
                        List.of(input), List.of("target/docs")));

                long deadline = System.currentTimeMillis() + 10_000L;
                while (!seededStore.listBlobs().isEmpty() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(50L);
                }
                assertThat(seededStore.listBlobs()).as("pins released after the partitions, blobs evicted").isEmpty();
                worker.drain(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void shouldNotHoldTheClientMonitorWhileCloseWaitsForTheCache() throws Exception {
        DistributionWorkerConfig config = testWorkerBuilder()
                .workerId("worker-close-latency")
                .coordinatorUrl("https://127.0.0.1:9")
                .cacheDir(tempDir.resolve("close-latency-cache"))
                .cacheCleanup(true)
                .cacheFreeSpaceBufferBytes(Long.MAX_VALUE / 2)
                .build();
        DistributionWorkerClient client = new DistributionWorkerClient(config);
        CountDownLatch evicting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            client.start();
            WorkerFileCache cache = client.workerCache();
            cache.blobIndex(new WorkerFileCache.BlobIndex() {
                @Override
                public List<BlobCacheDirectory.BlobEntry> listBlobs() {
                    evicting.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return List.of();
                }

                @Override
                public boolean delete(String sha256) {
                    return false;
                }
            });
            CompletableFuture<Void> eviction = CompletableFuture.runAsync(cache::evictAfterPartition);
            assertThat(evicting.await(10, TimeUnit.SECONDS)).isTrue();

            CompletableFuture<Void> closing = CompletableFuture.runAsync(client::close);
            long deadline = System.currentTimeMillis() + 15_000L;
            while (!cache.hasThreadsWaitingForEvictionLock() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }
            assertThat(cache.hasThreadsWaitingForEvictionLock()).as("close waits for the eviction").isTrue();
            CompletableFuture<Void> monitor = CompletableFuture.runAsync(() -> {
                synchronized (client) {
                    assertThat(closing).isNotDone();
                }
            });
            monitor.get(2, TimeUnit.SECONDS);

            release.countDown();
            eviction.get(10, TimeUnit.SECONDS);
            closing.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            client.close();
        }
    }

    private DistributionCoordinatorServer startCoordinator(String dbPrefix) throws Exception {
        DistributionCoordinatorServer coordinator = new DistributionCoordinatorServer(AuthenticatedTestCluster.configuration()
                .port(0)

                .cacheDir(tempDir.resolve("coordinator-" + dbPrefix + "cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build());
        AuthenticatedTestCluster.start(coordinator);
        return coordinator;
    }

    private static DistributionWorkerConfig.Builder workerConfig(String workerId, DistributionCoordinatorServer coordinator, Path cacheDir) {
        return connectedTo(coordinator, workerId, cacheDir, testWorkerBuilder());
    }

    private static DistributionWorkerConfig.Builder connectedTo(DistributionCoordinatorServer coordinator, String workerId,
                                                                Path cacheDir, DistributionWorkerConfig.Builder builder) {
        return builder
                .workerId(workerId)
                .coordinatorUrl(coordinator.baseUrl())
                .poolId(AuthenticatedTestCluster.pool(coordinator).pool().poolId())
                .registrationKeyId(AuthenticatedTestCluster.pool(coordinator).generatedKey().metadata().keyId())
                .registrationKey(AuthenticatedTestCluster.pool(coordinator).generatedKey().secretKey())
                .cacheDir(cacheDir)
                .cacheCleanup(true)
                .cacheFreeSpaceBufferBytes(0L);
    }

    /** The test classes, the JUnit Jupiter API and its engine, uploaded: what a test process needs from the build. */
    private List<ArtifactRef> testClasspath(DistributionCoordinatorServer coordinator) throws Exception {
        return List.of(upload(coordinator, packageClassesOf(DistributionWorkerClientTest.class)).ref(),
                upload(coordinator, packageClassesOf(Test.class)).ref(),
                upload(coordinator, packageClassesOf(Class.forName("org.junit.jupiter.engine.JupiterTestEngine"))).ref());
    }

    private RunnerBundle uploadRunner(DistributionCoordinatorServer coordinator) throws Exception {
        SuppliedRunner runner = SuppliedRunner.create();
        for (ClasspathPackager.PackagedArtifact file : runner.files()) {
            upload(coordinator, file);
        }
        return runner.bundle();
    }

    private static ClasspathPackager.PackagedArtifact packageClassesOf(Class<?> anchor) throws Exception {
        return ClasspathPackager.packagePath(Paths.get(anchor.getProtectionDomain().getCodeSource().getLocation().toURI()));
    }

    private ClasspathPackager.PackagedArtifact upload(DistributionCoordinatorServer coordinator, ClasspathPackager.PackagedArtifact packaged)
            throws Exception {
        uploadBytes(coordinator, packaged.ref().sha256(), packaged.bytes());
        return packaged;
    }

    private void uploadBytes(DistributionCoordinatorServer coordinator, String sha256, byte[] bytes) throws Exception {
        HttpResponse<String> response = AuthenticatedTestCluster.stage(
                AuthenticatedTestCluster.forUri(URI.create(coordinator.baseUrl())).stagingCache(),sha256,bytes);
        assertThat(response.statusCode()).isIn(200, 201);
    }

    private SessionDetailResponse runPartition(DistributionCoordinatorServer coordinator, List<ArtifactRef> classpath, WorkUnitSpec unit,
                                               List<WorkspaceFileSet> inputs, List<String> outputs) throws Exception {
        return runPartition(coordinator, classpath, Map.of(), unit, inputs, outputs);
    }

    private SessionDetailResponse runPartition(DistributionCoordinatorServer coordinator, List<ArtifactRef> classpath,
                                               Map<String, String> properties, WorkUnitSpec unit,
                                               List<WorkspaceFileSet> inputs, List<String> outputs) throws Exception {
        BuildSessionResponse session = DistributionJson.fromJson(postJson(coordinator.baseUrl() + "/api/v1/sessions",
                "worker-secret", new CreateSessionRequest("citrus", "main", "1234567", List.of(), 4, 1)).body(),
                BuildSessionResponse.class);
        HttpResponse<String> submit = postJson(coordinator.baseUrl() + "/api/v1/sessions/" + session.sessionId() + "/work",
                "worker-secret", new SubmitWorkRequest("sub-" + System.nanoTime(), "cache-module", classpath, properties,
                        List.of(unit), 0, classpath.size(), inputs, outputs, !inputs.isEmpty() || !outputs.isEmpty(),
                        PartitionPolicy.LPT, "", null, 0, uploadRunner(coordinator)));
        assertThat(submit.statusCode()).isEqualTo(200);
        long deadline = System.currentTimeMillis() + 60_000L;
        while (System.currentTimeMillis() < deadline) {
            SessionDetailResponse detail = fetchDetail(coordinator.baseUrl(), "worker-secret", session.sessionId());
            if (!detail.partitions().isEmpty() && detail.partitions().stream().allMatch(p ->
                    p.state() == PartitionState.COMPLETED || p.state() == PartitionState.FAILED)) {
                return detail;
            }
            Thread.sleep(100L);
        }
        return fetchDetail(coordinator.baseUrl(), "worker-secret", session.sessionId());
    }

    private static void assertCompleted(SessionDetailResponse detail) {
        assertThat(detail.partitions()).allSatisfy(p -> assertThat(p.state()).as(p.errorMessage())
                .isEqualTo(PartitionState.COMPLETED));
        assertThat(detail.tests()).isNotEmpty().allSatisfy(rec -> assertThat(rec.status())
                .as("Test %s failed: %s", rec.className(), rec.errorMessage()).isEqualTo(TestOutcomeStatus.PASSED));
    }

    private static WorkUnitSpec unit(Class<?> fixture, String method) {
        return new WorkUnitSpec(fixture.getName() + "#" + method, fixture.getName(), method, null, Map.of(), 500L);
    }

    @Test
    void shouldNormalizeWebSocketCoordinatorUrlsToHttpBaseUrl() {
        assertThat(testWorkerBuilder()
                .coordinatorUrl("ws://127.0.0.1:18080/ws/v1/worker")
                .build()
                .coordinatorUrl()).isEqualTo("http://127.0.0.1:18080");
        assertThat(testWorkerBuilder()
                .coordinatorUrl("wss://coordinator.example.org/ws/v1/worker/")
                .build()
                .coordinatorUrl()).isEqualTo("https://coordinator.example.org");
    }

    private SessionDetailResponse awaitPartitionsCompletion(String baseUrl, String token, String sessionId, int expectedPartitions) throws Exception {
        long deadline = System.currentTimeMillis() + 60_000L;
        while (System.currentTimeMillis() < deadline) {
            SessionDetailResponse detail = fetchDetail(baseUrl, token, sessionId);
            if (detail.partitions().size() >= expectedPartitions
                    && detail.partitions().stream().allMatch(p ->
                    p.state() == PartitionState.COMPLETED || p.state() == PartitionState.FAILED || p.state() == PartitionState.LOST)) {
                return detail;
            }
            Thread.sleep(50L);
        }
        return fetchDetail(baseUrl, token, sessionId);
    }

    private SessionDetailResponse awaitPartitionCompletion(String baseUrl, String token, String sessionId) throws Exception {
        long deadline = System.currentTimeMillis() + 60_000L;
        while (System.currentTimeMillis() < deadline) {
            SessionDetailResponse detail = fetchDetail(baseUrl, token, sessionId);
            if (!detail.partitions().isEmpty()
                    && detail.partitions().get(0).state() == PartitionState.COMPLETED) {
                return detail;
            }
            Thread.sleep(100L);
        }
        return fetchDetail(baseUrl, token, sessionId);
    }

    private SessionDetailResponse fetchDetail(String baseUrl, String token, String sessionId) throws Exception {
        HttpResponse<String> resp = httpClient.send(
                AuthenticatedTestCluster.ci(URI.create(baseUrl + "/api/v1/sessions/" + sessionId))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        return DistributionJson.fromJson(resp.body(), SessionDetailResponse.class);
    }

    private HttpResponse<String> postJson(String url, String token, Object payload) throws Exception {
        if (payload instanceof SubmitWorkRequest work) {
            var digests = new java.util.ArrayList<String>();
            work.classpathArtifacts().forEach(artifact -> digests.add(artifact.sha256()));
            work.runner().all().forEach(artifact -> digests.add(artifact.sha256()));
            work.inputArtifacts().forEach(input -> digests.add(input.artifact().sha256()));
            AuthenticatedTestCluster.declare(url.substring(0,url.lastIndexOf('/'))+"/cache",digests);
        }
        return httpClient.send(
                AuthenticatedTestCluster.ci(URI.create(url))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(DistributionJson.toJson(payload)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
