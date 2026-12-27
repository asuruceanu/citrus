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

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import io.vertx.core.Vertx;
import io.vertx.core.http.ServerWebSocket;
import org.citrusframework.distribution.testsupport.PostgresTestDatabase;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.config.WorkerCacheCliOptions;
import org.citrusframework.distribution.coordinator.DistributionCoordinatorConfig;
import org.citrusframework.distribution.coordinator.DistributionCoordinatorServer;
import org.citrusframework.distribution.model.WorkerWsMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class DistributionWorkerMainTest {
    @org.junit.jupiter.api.BeforeAll
    static void trustLocalCoordinator() throws java.security.NoSuchAlgorithmException {
        AuthenticatedTestCluster.trustTestCoordinator();
    }

    @org.junit.jupiter.api.AfterAll
    static void restoreCoordinatorTrust() {
        AuthenticatedTestCluster.restoreTrust();
    }

    @TempDir
    Path tempDir;

    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(output, true, StandardCharsets.UTF_8);

    private String output() {
        return output.toString(StandardCharsets.UTF_8);
    }

    @Test
    void shouldListWorkerCacheOptionsInHelp() {
        assertThat(DistributionWorkerMain.run(new String[]{"--help"}, out)).isZero();
        assertThat(output())
                .contains("Usage: java -jar citrus-test-distribution-worker.jar [options]")
                .contains("https://localhost:8765")
                .contains("--cache-dir")
                .contains("--cache-cleanup")
                .contains("--no-cache-cleanup")
                .contains("--cache-free-space-buffer-size");
    }

    @Test
    void shouldValidateCacheOptionsEvenWithHelp() {
        assertThat(DistributionWorkerMain.run(new String[]{"--help", "--cache-cleanup=maybe"}, out)).isEqualTo(1);
        assertThat(output()).contains("Invalid Citrus Test Distribution Worker options: ")
                .contains(cacheOptionError("--cache-cleanup=maybe"));

        output.reset();
        assertThat(DistributionWorkerMain.run(new String[]{"--help"}, out)).isZero();
        assertThat(output()).contains("--cache-free-space-buffer-size").contains("--registration-key");
    }

    /** Input, expected cache dir, expected cleanup flag, expected buffer bytes, expected coordinator URL (null = unchecked). */
    static Stream<Arguments> validWorkerStartArgs() {
        return Stream.of(
                Arguments.of(List.of("--cache-dir", "/tmp/c1"), "/tmp/c1", null, null, null),
                Arguments.of(List.of("--cache-dir=/tmp/c1"), "/tmp/c1", null, null, null),
                Arguments.of(List.of("--cache-cleanup"), null, true, null, null),
                Arguments.of(List.of("--cache-cleanup", "TRUE"), null, true, null, null),
                Arguments.of(List.of("--no-cache-cleanup"), null, false, null, null),
                Arguments.of(List.of("--no-cache-cleanup=true"), null, false, null, null),
                Arguments.of(List.of("--cache-cleanup=false"), null, false, null, null),
                Arguments.of(List.of("--cache-cleanup", "false"), null, false, null, null),
                Arguments.of(List.of("--no-cache-cleanup=false"), null, true, null, null),
                Arguments.of(List.of("--no-cache-cleanup", "false"), null, true, null, null),
                Arguments.of(List.of("--no-cache-cleanup", "--cache-cleanup"), null, true, null, null),
                Arguments.of(List.of("--cache-cleanup", "--no-cache-cleanup"), null, false, null, null),
                Arguments.of(List.of("--no-cache-cleanup", "--coordinator-url", "http://coordinator:9000"),
                        null, false, null, "http://coordinator:9000"),
                Arguments.of(List.of("--no-cache-cleanup", "-u", "http://coordinator:9000"),
                        null, false, null, "http://coordinator:9000"),
                Arguments.of(List.of("--cache-free-space-buffer-size", "512MiB"), null, null, 536_870_912L, null),
                Arguments.of(List.of("--no-cache-cleanup", "--cache-cleanup=true"), null, true, null, null),
                Arguments.of(List.of("--cache-dir", "/tmp/c1", "--worker-id", "w1", "--cache-cleanup"),
                        "/tmp/c1", true, null, null),
                Arguments.of(List.of("--cache-free-space-buffer-size=512MiB"), null, null, 536_870_912L, null));
    }

    @ParameterizedTest
    @MethodSource("validWorkerStartArgs")
    void shouldBindValidWorkerCacheArgs(List<String> input, String cacheDir, Boolean cacheCleanup,
                                        Long bufferBytes, String coordinatorUrl) {
        DistributionWorkerConfig config = DistributionWorkerMain.parse(input.toArray(String[]::new)).config();
        if (cacheDir != null) {
            assertThat(config.cacheDir()).isEqualTo(Path.of(cacheDir));
        }
        if (cacheCleanup != null) {
            assertThat(config.cacheCleanup()).isEqualTo(cacheCleanup);
        }
        if (bufferBytes != null) {
            assertThat(config.cacheFreeSpaceBufferBytes()).isEqualTo(bufferBytes);
        }
        if (coordinatorUrl != null) {
            assertThat(config.coordinatorUrl()).isEqualTo(coordinatorUrl);
        }
    }

    @Test
    void shouldNotTreatCacheLikeValuesOfOtherOptionsAsCacheOptions() {
        // The token after a value option is never parsed as a cache option; the shared parser then rejects it
        // as a missing value (values starting with '-' are only accepted with '=')
        assertThatThrownBy(() -> DistributionWorkerMain.parse(
                new String[]{"--registration-key-id", "--cache-x", "--worker-id", "--no-cache-cleanup"}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Missing parameter value for --registration-key-id option");
        assertThatThrownBy(() -> DistributionWorkerMain.parse(
                new String[]{"--pool", "--cache-dir", "--registration-key", "--cache-x"}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Missing parameter value for --pool option");
    }

    static Stream<Arguments> invalidWorkerStartArgs() {
        return Stream.of(
                Arguments.of(List.of("--cache"), "Unknown cache option: --cache"),
                Arguments.of(List.of("--cache-foo"), "Unknown cache option: --cache-foo"),
                Arguments.of(List.of("--no-cache"), "Unknown cache option: --no-cache"),
                Arguments.of(List.of("--cache-cleanup", "flase"), "cache-cleanup"),
                Arguments.of(List.of("--cache-cleanup=flase"), "cache-cleanup"),
                Arguments.of(List.of("--cache-cleanup="), "cache-cleanup"),
                Arguments.of(List.of("--no-cache-cleanup=maybe"), "cache-cleanup"),
                Arguments.of(List.of("--no-cache-cleanup="), "cache-cleanup"),
                Arguments.of(List.of("--cache-dir"), "--cache-dir"),
                Arguments.of(List.of("--cache-dir="), "--cache-dir"),
                Arguments.of(List.of("--cache-dir=  "), "--cache-dir"),
                Arguments.of(List.of("--cache-dir", " "), "--cache-dir"),
                Arguments.of(List.of("--cache-dir", "--coordinator-url", "http://x"), "--cache-dir"),
                Arguments.of(List.of("--cache-free-space-buffer-size"), "--cache-free-space-buffer-size"),
                Arguments.of(List.of("--cache-free-space-buffer-size="), "--cache-free-space-buffer-size"),
                Arguments.of(List.of("--cache-free-space-buffer-size", "--coordinator-url", "http://x"),
                        "--cache-free-space-buffer-size"),
                Arguments.of(List.of("--cache-free-space-buffer-size=2GB"), "--cache-free-space-buffer-size"),
                Arguments.of(List.of("--cache", "--help"), "Unknown cache option: --cache"));
    }

    @ParameterizedTest
    @MethodSource("invalidWorkerStartArgs")
    void shouldRejectInvalidWorkerCacheArgs(List<String> input, String expectedMessagePart) {
        assertThatThrownBy(() -> DistributionWorkerMain.parse(input.toArray(String[]::new)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(expectedMessagePart);
    }

    static Stream<Arguments> invalidWorkerStartCommandLines() {
        return Stream.of(
                Arguments.of(List.of("--cache"), "--cache"),
                Arguments.of(List.of("--cache-cleanup", "flase"), "flase"),
                Arguments.of(List.of("--cache-dir", "--coordinator-url", "http://x"), "--cache-dir"),
                Arguments.of(List.of("--cache-free-space-buffer-size="), "--cache-free-space-buffer-size"),
                Arguments.of(List.of("--cache-dir", " "), "Missing parameter value for --cache-dir option"),
                Arguments.of(List.of("--cache-dir="), "Missing parameter value for --cache-dir option"));
    }

    @ParameterizedTest
    @MethodSource("invalidWorkerStartCommandLines")
    void shouldFailWorkerStartOnInvalidCacheArgs(List<String> input, String expectedMessagePart) {
        assertThat(DistributionWorkerMain.run(input.toArray(String[]::new), out)).isEqualTo(1);
        assertThat(output()).contains("Invalid Citrus Test Distribution Worker options: ").contains(expectedMessagePart);
    }

    @Test
    void shouldRejectUnknownOption() {
        assertThat(DistributionWorkerMain.run(new String[]{"--nope"}, out)).isEqualTo(1);
        assertThat(output()).startsWith("Invalid Citrus Test Distribution Worker options: Unknown option: --nope")
                .contains("Usage: java -jar citrus-test-distribution-worker.jar [options]")
                .contains("--cache-free-space-buffer-size");
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void workerStartRejectsAnInvalidDrainTimeout() {
        String property = DistributionSettings.WORKER_DRAIN_TIMEOUT_PROPERTY;
        String previous = System.setProperty(property, "10");
        try {
            assertThat(DistributionWorkerMain.run(new String[0], out)).isEqualTo(1);
            assertThat(output()).contains("Invalid Citrus Test Distribution Worker options");
        } finally {
            restore(property, previous);
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void shouldResolveWorkerCoordinatorUrlFromPropertyWhenCliUrlAbsent() {
        String property = DistributionSettings.COORDINATOR_URL_PROPERTY;
        String previous = System.setProperty(property, "http://worker-prop:9200/");
        try {
            assertThat(DistributionWorkerMain.parse(new String[0]).config().coordinatorUrl())
                    .isEqualTo("http://worker-prop:9200");
            assertThat(DistributionWorkerMain.parse(new String[]{"-u", "http://worker-cli:9201"}).config().coordinatorUrl())
                    .isEqualTo("http://worker-cli:9201");
        } finally {
            restore(property, previous);
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void shouldInheritWorkerSettingsWhenPoolOptionsAreAbsent() {
        var settings = Map.of(DistributionSettings.WORKER_POOL_PROPERTY, "inherited",
                DistributionSettings.WORKER_REGISTRATION_KEY_PROPERTY, "inherited-key",
                DistributionSettings.WORKER_CAPABILITIES_PROPERTY, "specialized=true");
        var saved = new HashMap<String, String>();
        settings.forEach((key, value) -> saved.put(key, System.setProperty(key, value)));
        try {
            var config = DistributionWorkerMain.parse(new String[0]).config();
            var expected = DistributionWorkerConfig.fromSettings();
            assertThat(config.poolId()).isEqualTo(expected.poolId());
            assertThat(expected.registrationKey().equals(config.registrationKey())).as("inherited registration key").isTrue();
            assertThat(config.capabilities()).containsAllEntriesOf(expected.capabilities());
        } finally {
            saved.forEach(DistributionWorkerMainTest::restore);
        }
    }

    @Test
    void shouldBindPoolCredentialsAndPreserveCacheFlags() {
        var config = DistributionWorkerMain.parse(
                new String[]{"-p", "pool1", "-k", "ctrk_1_2", "--no-cache-cleanup"}).config();
        assertThat(config.poolId()).isEqualTo("pool1");
        assertThat(config.registrationKey()).isEqualTo("ctrk_1_2");
        assertThat(config.cacheCleanup()).isFalse();
    }

    @Test
    void shouldBuildWorkerConfigFromCacheOptions() {
        DistributionWorkerConfig config = DistributionWorkerMain.parse(new String[]{
                "--coordinator-url", "http://localhost:8765",
                "--cache-dir", tempDir.resolve("cfg-cache").toString(),
                "--cache-cleanup=false",
                "--cache-free-space-buffer-size", "64MiB"}).config();
        assertThat(config.cacheDir()).isEqualTo(tempDir.resolve("cfg-cache"));
        assertThat(config.cacheCleanup()).isFalse();
        assertThat(config.cacheFreeSpaceBufferBytes()).isEqualTo(64L * 1024 * 1024);

        assertThat(DistributionWorkerMain.parse(new String[]{"--coordinator-url", "http://localhost:8765",
                "--no-cache-cleanup"}).config().cacheCleanup()).isFalse();
    }

    static Stream<Arguments> boundCacheCommandLines() {
        return Stream.of(
                Arguments.of(List.of("--no-cache-cleanup", "--cache-free-space-buffer-size=64MiB"), false),
                Arguments.of(List.of("--cache-cleanup=false", "--cache-free-space-buffer-size", "64MiB"), false),
                Arguments.of(List.of("--cache-cleanup", "--no-cache-cleanup",
                        "--cache-free-space-buffer-size=64MiB"), false),
                Arguments.of(List.of("--cache-cleanup", "--cache-free-space-buffer-size=64MiB"), true),
                Arguments.of(List.of("--no-cache-cleanup", "--cache-cleanup=true",
                        "--cache-free-space-buffer-size", "64MiB"), true));
    }

    @ParameterizedTest
    @MethodSource("boundCacheCommandLines")
    void shouldBindCacheOptions(List<String> input, boolean expectedCleanup) {
        DistributionWorkerConfig config = DistributionWorkerMain.parse(Stream.concat(Stream.of(
                "--cache-dir", tempDir.resolve("bound-cache").toString()), input.stream()).toArray(String[]::new)).config();

        assertThat(config.cacheDir()).isEqualTo(tempDir.resolve("bound-cache"));
        assertThat(config.cacheCleanup()).isEqualTo(expectedCleanup);
        assertThat(config.cacheFreeSpaceBufferBytes()).isEqualTo(67_108_864L);
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void shouldPreserveWhitespaceInBoundCacheDirectory() {
        Path cacheDir = tempDir.resolve(" worker cache ");
        DistributionWorkerConfig config = DistributionWorkerMain.parse(
                new String[]{"--cache-dir", cacheDir.toString()}).config();

        assertThat(config.cacheDir()).isEqualTo(cacheDir);
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void shouldInheritSystemPropertyForUnsetCacheOptions() {
        String property = DistributionSettings.WORKER_CACHE_FREE_SPACE_BUFFER_SIZE_PROPERTY;
        String previous = System.setProperty(property, "1MiB");
        try {
            DistributionWorkerConfig config = DistributionWorkerMain.parse(new String[0]).config();
            assertThat(config.cacheFreeSpaceBufferBytes()).isEqualTo(1_048_576L);
        } finally {
            restore(property, previous);
        }
    }

    @Test
    void shouldStartWorkerAgainstCoordinatorWithBoundedDuration() throws Exception {
        try (DistributionCoordinatorServer coordinator = startCoordinator("bounded")) {
            assertThat(DistributionWorkerMain.run(new String[]{
                    "--no-cache-cleanup", "-u", coordinator.baseUrl(),
                    "--pool", AuthenticatedTestCluster.pool(coordinator).pool().poolId(),
                    "--registration-key-id", AuthenticatedTestCluster.pool(coordinator).generatedKey().metadata().keyId(),
                    "--registration-key", AuthenticatedTestCluster.pool(coordinator).generatedKey().secretKey(),
                    "--worker-id", "main-worker-1",
                    "--cache-dir", tempDir.resolve("wcache").toString(),
                    "--duration-seconds", "1"}, out)).isZero();
            assertThat(output()).contains("Citrus Test Distribution Worker main-worker-1 connected to " + coordinator.baseUrl());
        }
    }

    @Test
    void shouldStartWorkerWithCacheOptionsAndBoundedDuration() throws Exception {
        try (DistributionCoordinatorServer coordinator = startCoordinator("cache_opts")) {
            assertThat(DistributionWorkerMain.run(new String[]{
                    "--coordinator-url", coordinator.baseUrl(),
                    "--pool", AuthenticatedTestCluster.pool(coordinator).pool().poolId(),
                    "--registration-key-id", AuthenticatedTestCluster.pool(coordinator).generatedKey().metadata().keyId(),
                    "--registration-key", AuthenticatedTestCluster.pool(coordinator).generatedKey().secretKey(),
                    "--worker-id", "main-cache-worker",
                    "--cache-dir", tempDir.resolve("cache-opts-wcache").toString(),
                    "--no-cache-cleanup",
                    "--cache-free-space-buffer-size=64MiB",
                    "--duration-seconds", "1"}, out)).isZero();
            assertThat(output()).contains("main-cache-worker");
        }
    }

    @Test
    void shouldReleaseWorkerCacheLockBeforeRunReturns() throws Exception {
        Path workerCache = tempDir.resolve("lock-wcache");
        try (DistributionCoordinatorServer coordinator = startCoordinator("lock")) {
            for (String workerId : new String[]{"main-lock-worker-1", "main-lock-worker-2"}) {
                output.reset();
                assertThat(DistributionWorkerMain.run(new String[]{
                        "--coordinator-url", coordinator.baseUrl(),
                        "--pool", AuthenticatedTestCluster.pool(coordinator).pool().poolId(),
                        "--registration-key-id", AuthenticatedTestCluster.pool(coordinator).generatedKey().metadata().keyId(),
                        "--registration-key", AuthenticatedTestCluster.pool(coordinator).generatedKey().secretKey(),
                        "--worker-id", workerId,
                        "--cache-dir", workerCache.toString(),
                        "--duration-seconds", "1"}, out)).isZero();
                assertThat(output()).contains(workerId);
            }
        }
    }

    @Test
    void shouldExitIndefiniteWorkerOnRegistrationRejection() throws Exception {
        var config = AuthenticatedTestCluster.configuration().port(0).requireAgentPool(true)
                .cacheDir(tempDir.resolve("coordinator"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password()).build();
        try (var coordinator = new DistributionCoordinatorServer(config)) {
            AuthenticatedTestCluster.start(coordinator);
            assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                    assertThat(DistributionWorkerMain.run(new String[]{"-u", coordinator.baseUrl(),
                            "-p", "missing-pool", "-k", "test-key", "--registration-key-id", "missing-id",
                            "--cache-dir", tempDir.resolve("worker").toString()}, out)).isEqualTo(1));
            assertThat(output()).contains("INVALID_REGISTRATION_KEY").doesNotContain("test-key");
        }
    }

    @Test
    void shouldExitIndefiniteWorkerOnRenewalRejection() throws Exception {
        withFakeCoordinator((socket, type) -> {
            if (WorkerWsMessage.WORKER_REGISTER.equals(type)) {
                socket.writeTextMessage(DistributionJson.toJson(new WorkerWsMessage(WorkerWsMessage.WORKER_REGISTERED, Map.of("protocolVersion", ProtocolVersion.CURRENT, "poolId","pool1","connectionCredential","test-connection"))));
            } else if (WorkerWsMessage.WORKER_RENEW.equals(type)) {
                socket.writeTextMessage(DistributionJson.toJson(new WorkerWsMessage(WorkerWsMessage.WORKER_REJECTED,
                        Map.of("code", "INVALID_REGISTRATION_KEY", "message", "Key revoked: test-secret"))));
            }
        }, port -> {
            var config = DistributionWorkerConfig.builder().coordinatorUrl("https://127.0.0.1:" + port)
                    .poolId("pool1").registrationKeyId("key1").registrationKey("test-secret").registrationRenewalIntervalMs(100)
                    .cacheDir(tempDir.resolve("worker")).build();
            assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> assertThat(DistributionWorkerMain.runWorker(config, 0, out)).isEqualTo(1));
            assertThat(output()).contains("INVALID_REGISTRATION_KEY", "Key revoked").doesNotContain("test-secret");
        });
    }

    @Test
    void shouldExitZeroOnCoordinatorDrainRequest() throws Exception {
        withFakeCoordinator((socket, type) -> {
            if (WorkerWsMessage.WORKER_REGISTER.equals(type)) {
                socket.writeTextMessage(DistributionJson.toJson(new WorkerWsMessage(WorkerWsMessage.WORKER_REGISTERED, Map.of("protocolVersion", ProtocolVersion.CURRENT, "poolId","pool1","connectionCredential","test-connection"))));
                socket.writeTextMessage(DistributionJson.toJson(new WorkerWsMessage(WorkerWsMessage.WORKER_DRAIN, Map.of())));
            }
        }, port -> {
            var config = DistributionWorkerConfig.builder().coordinatorUrl("https://127.0.0.1:" + port)
                    .poolId("pool1").registrationKeyId("key1").registrationKey("test-secret").workerId("drain-worker").drainTimeout(Duration.ofSeconds(2))
                    .cacheDir(tempDir.resolve("drain-worker")).build();
            assertTimeoutPreemptively(Duration.ofSeconds(10),
                    () -> assertThat(DistributionWorkerMain.runWorker(config, 0, out)).isZero());
            assertThat(output()).contains("Citrus Test Distribution Worker drain-worker connected to");
        });
    }

    @Test
    void workerExitsWithOneWhenExecutorOptionsAreInvalid() throws Exception {
        var messages = new AtomicInteger();
        withFakeCoordinator((socket, type) -> messages.incrementAndGet(), port -> {
            var hosted = new DistributionWorkerConfig.Hosted("r-1", "session", "registration", "reconnect", "pool1",
                    "key1", "test-secret", "ghcr.io/fixture/ctd-worker@sha256:" + "0".repeat(64),
                    tempDir.resolve("exchange"));
            Path bootstrap = Files.writeString(tempDir.resolve("bootstrap.json"), DistributionJson.toJson(hosted));
            var environment = Map.of("CITRUS_DIST_HOSTED_BOOTSTRAP", bootstrap.toString(),
                    DistributionSettings.EXECUTOR_NETWORK_ENV, "host");
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThat(DistributionWorkerMain.run(new String[]{
                    "--coordinator-url", "https://127.0.0.1:" + port, "--cache-dir",
                    tempDir.resolve("hosted-worker").toString()}, out, new Properties(), environment)).isEqualTo(1));
            assertThat(output()).contains("Invalid Citrus Test Distribution Worker options",
                    DistributionSettings.EXECUTOR_NETWORK_ENV).doesNotContain("connected to");
            assertThat(messages).as("no registration attempted").hasValue(0);
        });
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void shouldExitZeroOnInterruptSignal() throws Exception {
        Path trustStore = tempDir.resolve("trust.p12");
        AuthenticatedTestCluster.writeTrustStore(trustStore);
        try (var coordinator = startCoordinator("signal")) {
            var pool = AuthenticatedTestCluster.pool(coordinator);
            Path log = tempDir.resolve("signal-worker.log");
            var worker = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Djavax.net.ssl.trustStore=" + trustStore, "-Djavax.net.ssl.trustStorePassword=changeit",
                    "-cp", System.getProperty("java.class.path"), DistributionWorkerMain.class.getName(),
                    "--coordinator-url", coordinator.baseUrl(), "--pool", pool.pool().poolId(),
                    "--registration-key-id", pool.generatedKey().metadata().keyId(),
                    "--registration-key", pool.generatedKey().secretKey(), "--worker-id", "signal-worker",
                    "--cache-dir", tempDir.resolve("signal-wcache").toString())
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
                    while (worker.isAlive() && !Files.readString(log).contains("signal-worker connected to")) {
                        Thread.sleep(50);
                    }
                    assertThat(worker.isAlive()).as("worker exited before connecting").isTrue();
                });
                assertThat(new ProcessBuilder("kill", "-INT", Long.toString(worker.pid())).start().waitFor()).isZero();
                assertThat(worker.waitFor(10, TimeUnit.SECONDS)).isTrue();
                assertThat(worker.exitValue()).isZero();
            } finally {
                worker.destroyForcibly();
            }
        }
    }

    @Test
    void registrationOverridesTheIndependentSlotFallback() {
        assertThat(DistributionWorkerMain.slotCount(1, "2")).isEqualTo(1);
        assertThat(DistributionWorkerMain.slotCount(2, "1")).isEqualTo(2);
        assertThat(DistributionWorkerMain.slotCount(null, "2")).isEqualTo(2);
        assertThat(DistributionWorkerMain.slotCount(null, null)).isEqualTo(1);
        assertThatThrownBy(() -> DistributionWorkerMain.slotCount(3, "2"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldHoldShutdownHookUntilWorkerClientIsClosed() throws Exception {
        CountDownLatch stop = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        Thread hook = DistributionWorkerMain.shutdownHook(stop::countDown, closed, 10_000L);
        assertThat(hook.getName()).isEqualTo("citrus-dist-worker-shutdown");

        hook.start();
        assertThat(stop.await(5, TimeUnit.SECONDS)).isTrue();
        hook.join(200);
        assertThat(hook.isAlive()).as("hook must wait for the client to be closed").isTrue();

        closed.countDown();
        hook.join(5_000);
        assertThat(hook.isAlive()).isFalse();
    }

    private DistributionCoordinatorServer startCoordinator(String name) throws Exception {
        DistributionCoordinatorConfig config = AuthenticatedTestCluster.configuration()
                .port(0)
                .cacheDir(tempDir.resolve(name + "-coordinator-cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build();
        DistributionCoordinatorServer coordinator = new DistributionCoordinatorServer(config);
        AuthenticatedTestCluster.start(coordinator);
        return coordinator;
    }

    /** Runs the test against a Vert.x WebSocket server that answers each worker message type with the handler. */
    private static void withFakeCoordinator(FakeCoordinatorHandler handler, FakeCoordinatorTest test) throws Exception {
        var vertx = Vertx.vertx();
        try {
            var server = vertx.createHttpServer(AuthenticatedTestCluster.serverTls()).webSocketHandler(socket -> socket.textMessageHandler(json ->
                    handler.handle(socket, DistributionJson.fromJson(json, WorkerWsMessage.class).type())))
                    .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            test.run(server.actualPort());
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @FunctionalInterface
    private interface FakeCoordinatorHandler {
        void handle(ServerWebSocket socket, String type);
    }

    @FunctionalInterface
    private interface FakeCoordinatorTest {
        void run(int port) throws Exception;
    }

    private static void restore(String property, String previous) {
        if (previous == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, previous);
        }
    }

    /** The error message {@link WorkerCacheCliOptions} produces for the given arguments. */
    private static String cacheOptionError(String... args) {
        try {
            WorkerCacheCliOptions.parse(List.of(args), null);
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
        throw new AssertionError("Expected cache options to be rejected: " + List.of(args));
    }
}
