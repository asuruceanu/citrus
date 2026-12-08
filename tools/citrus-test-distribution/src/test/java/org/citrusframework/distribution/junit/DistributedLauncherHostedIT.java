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

package org.citrusframework.distribution.junit;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.citrusframework.distribution.coordinator.AuthenticatedTestCluster;
import org.citrusframework.testsupport.PostgresTestDatabase;
import org.citrusframework.distribution.coordinator.DistributionCoordinatorServer;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.model.CreateSessionRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.citrusframework.distribution.junit.DistributedLauncherTest.Outcome;
import org.citrusframework.distribution.junit.DistributedLauncherTest.LocalPinnedFixture;
import org.citrusframework.distribution.junit.DistributedLauncherTest.RemoteSampleFixture;
import org.citrusframework.distribution.junit.DistributedLauncherTest.SiblingFailingFixture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.citrusframework.distribution.junit.DistributedLauncherTest.run;

class DistributedLauncherHostedIT {
    @org.junit.jupiter.api.BeforeAll
    static void trustCoordinator() throws java.security.NoSuchAlgorithmException {
        AuthenticatedTestCluster.trustTestCoordinator();
    }

    @org.junit.jupiter.api.AfterAll
    static void restoreCoordinatorTrust() {
        AuthenticatedTestCluster.restoreTrust();
    }

    @TempDir
    Path tempDir;

    private String outerRole;

    @BeforeEach
    void enterLauncherRole() {
        // Each test acts as the launcher of its own distribution session.
        outerRole = System.getProperty(DistributionSettings.ROLE_PROPERTY);
        System.clearProperty(DistributionSettings.ROLE_PROPERTY);
    }

    @AfterEach
    void resetProps() {
        if (outerRole != null) {
            System.setProperty(DistributionSettings.ROLE_PROPERTY, outerRole);
        }
        System.clearProperty(DistributionSettings.CI_CLIENT_ID_PROPERTY);
        System.clearProperty(DistributionSettings.CI_CLIENT_SECRET_PROPERTY);
        System.clearProperty(DistributionSettings.ENABLED_PROPERTY);
        System.clearProperty(DistributionSettings.COORDINATOR_URL_PROPERTY);
        System.clearProperty(DistributionSettings.FALLBACK_LOCAL_PROPERTY);
        System.clearProperty(DistributionSettings.REPORT_DIR_PROPERTY);
        System.clearProperty(DistributionSettings.CONNECT_TIMEOUT_MS_PROPERTY);
        System.clearProperty(DistributionSettings.SESSION_ID_PROPERTY);
        System.clearProperty(DistributionSettings.BASEDIR_PROPERTY);
        System.clearProperty(DistributionSettings.INPUTS_PROPERTY);
        System.clearProperty(DistributionSettings.OUTPUTS_PROPERTY);
        System.clearProperty(DistributionSettings.MAX_PARTITION_SIZE_PROPERTY);
        System.clearProperty(DistributionSettings.MIN_REMOTE_DURATION_MS_PROPERTY);
        System.clearProperty(DistributionSettings.MIN_REMOTE_COLD_UNITS_PROPERTY);
        System.clearProperty(DistributionSettings.OUTPUT_CAPTURE_PROPERTY);
        System.clearProperty("custom.data.dir");
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "CTD_TEST_WORKER_IMAGE", matches = ".+")
    void managedBuildReportsLocalAndIsolatedRemoteResults() throws Exception {
        verifyManagedBuild("local");
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "CTD_TEST_WORKER_IMAGE", matches = ".+")
    void managedActionsBuildReportsLocalAndIsolatedRemoteResults() throws Exception {
        verifyManagedBuild("github-actions");
    }

    private void verifyManagedBuild(String origin) throws Exception {
        String image = System.getenv("CTD_TEST_WORKER_IMAGE");
        var builder = AuthenticatedTestCluster.configuration().port(0).cacheDir(tempDir.resolve("cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl()).jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password());
        String pool;
        org.citrusframework.distribution.coordinator.SessionCoordinator.CreatedAgentPool created;
        AuthenticatedTestCluster identity;
        try (var setup = new DistributionCoordinatorServer(builder.build())) {
            identity = AuthenticatedTestCluster.start(setup);
            created = AuthenticatedTestCluster.pool(setup, Map.of());
            pool = created.pool().poolId();
            setup.store().workerReservations().configure(pool, 0,
                    new org.citrusframework.distribution.store.JdbcWorkerReservationStore.Configuration("fake", "small", 1,
                            Map.of("jdk", "21", "citrus.workspace.jvm-layout.v1", "true"),
                            Map.of("registrationKeyId", created.generatedKey().metadata().keyId()), 1, 60_000));
        }
        ClassLoader parent = Thread.currentThread().getContextClassLoader();
        var services = Files.createDirectories(tempDir.resolve("META-INF/services"));
        Files.writeString(services.resolve("org.citrusframework.distribution.provisioning.WorkerProvisioner"),
                "org.citrusframework.distribution.coordinator.FakeWorkerProvisioner");
        try (var loader = new java.net.URLClassLoader(new java.net.URL[]{tempDir.toUri().toURL()}, parent);
             var server = new DistributionCoordinatorServer(builder.poolUseGrants(Map.of(pool, Set.of(identity.clientId))).build())) {
            Thread.currentThread().setContextClassLoader(loader);
            server.start();
            System.setProperty(DistributionSettings.CI_CLIENT_ID_PROPERTY, identity.clientId);
            System.setProperty(DistributionSettings.CI_CLIENT_SECRET_PROPERTY, identity.clientSecret);
            var client = new CoordinatorHttpClient(server.baseUrl(), identity.clientId, identity.clientSecret, 10_000);
            String history = client.createSession(new CreateSessionRequest(
                    "managed-fixture", "main", "abc", List.of(), 1, 1, List.of(), "managed-fixture", null)).sessionId();
            DistributedLauncherTest.seedDuration(client, history, DistributedLauncherTest.AtThresholdFixture.class, 4999);
            System.setProperty(DistributionSettings.PROJECT_KEY_PROPERTY, "managed-fixture");
            System.setProperty(DistributionSettings.MIN_REMOTE_DURATION_MS_PROPERTY, "5000");
            var owner = java.util.UUID.randomUUID().toString() + java.util.UUID.randomUUID();
            client.owner(owner, 0);
            var session = client.createSession(new CreateSessionRequest(
                    "managed-fixture", "main", "abc", List.of(), 1, 1, List.of(), "managed-fixture", null, pool, true, origin));
            var ownerFile = Files.writeString(tempDir.resolve("owner"), owner);
            System.setProperty(CoordinatorHttpClient.OWNER_FILE_PROPERTY, ownerFile.toString());
            System.setProperty(CoordinatorHttpClient.OWNER_GENERATION_PROPERTY, Long.toString(session.placement().ownershipGeneration()));
            System.setProperty(DistributionSettings.POOL_ID_PROPERTY, pool);
            System.setProperty(DistributionSettings.SESSION_ID_PROPERTY, session.sessionId());
            System.setProperty(DistributionSettings.ENABLED_PROPERTY, "true");
            System.setProperty(DistributionSettings.FALLBACK_LOCAL_PROPERTY, "true");
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, server.baseUrl());
            System.setProperty(DistributionSettings.REPORT_DIR_PROPERTY, tempDir.resolve("reports").toString());
            var ledger = server.store().workerReservations();
            long waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (ledger.outstanding().stream().noneMatch(slot -> slot.handle() != null) && System.nanoTime() < waitUntil) Thread.sleep(100);
            var slot = ledger.outstanding().getFirst();
            var id = slot.reservation().reservationId();
            var key = created.generatedKey();
            var request = HttpRequest.newBuilder(URI.create(server.baseUrl() + "/api/v1/worker-reservations/" + id + "/identity"))
                    .header("X-CTD-Pool-Id", pool).header("X-CTD-Registration-Key-Id", key.metadata().keyId())
                    .header("Authorization", "Bearer " + key.secretKey())
                    .POST(HttpRequest.BodyPublishers.ofString("test-identity-" + slot.handle())).build();
            var response = AuthenticatedTestCluster.http.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            var bootstrap = tempDir.resolve("bootstrap.json");
            var exchange = Files.createDirectory(tempDir.resolve("exchange"));
            Files.writeString(bootstrap, DistributionJson.toJson(Map.of("reservationId", id, "sessionId", session.sessionId(), "poolId", pool,
                    "keyId", key.metadata().keyId(), "poolSecret", key.secretKey(), "reconnectSecret", owner + "-worker",
                    "registrationCredential", DistributionJson.mapper().readTree(response.body()).path("registrationCredential").asString(),
                    "image", image, "exchange", exchange.toString())));
            // The supervisor can connect to the local TLS coordinator; its child workload uses the same pinned OCI digest as production.
            var module = Path.of(DistributedLauncherTest.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getParent().getParent();
            var jar = module.resolveSibling("citrus-test-distribution-worker").resolve("target/citrus-test-distribution-worker.jar");
            assertThat(jar).isRegularFile();
            Path trust = tempDir.resolve("test-trust.p12");
            var importCa = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/keytool").toString(), "-importcert", "-noprompt",
                    "-alias", "ctd", "-file", builder.build().tlsCertificate().toString(), "-keystore", trust.toString(), "-storepass", "changeit").start();
            assertThat(importCa.waitFor()).isZero();
            var worker = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
                    "-Djavax.net.ssl.trustStore=" + trust, "-Djavax.net.ssl.trustStorePassword=changeit", "-jar", jar.toString())
                    .directory(tempDir.toFile()).redirectErrorStream(true).redirectOutput(tempDir.resolve("supervisor.log").toFile());
            worker.environment().put("CITRUS_DIST_HOSTED_BOOTSTRAP", bootstrap.toString());
            worker.environment().put("CITRUS_DIST_WORKER_CACHE_DIR", tempDir.resolve("supervisor-cache").toString());
            worker.environment().put("CITRUS_DIST_COORDINATOR_URL", server.baseUrl());
            var running = worker.start();
            try {
                long expires = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                while (running.isAlive() && ledger.outstanding().getFirst().registeredAt() == null && System.nanoTime() < expires) Thread.sleep(100);
                assertThat(ledger.outstanding().getFirst().registeredAt()).as("supervisor registration").isNotNull();
                System.setProperty(DistributionSettings.MAVEN_TEST_EXECUTION_PROPERTY, "fixture/surefire");
                LocalPinnedFixture.EXECUTED_ON_LAUNCHER_HOST.set(false);
                RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.set(false);
                assertThat(run(LocalPinnedFixture.class, DistributedLauncherTest.AtThresholdFixture.class, RemoteSampleFixture.class))
                        .isEqualTo(new Outcome(3, 0));
                assertThat(LocalPinnedFixture.EXECUTED_ON_LAUNCHER_HOST).isTrue();
                assertThat(RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST).isFalse();
                assertThat(server.store().listTestExecutions(session.sessionId()))
                        .extracting(e -> e.className() + ":" + "local".equals(e.partitionId()))
                        .containsExactlyInAnyOrder(LocalPinnedFixture.class.getName() + ":true",
                                DistributedLauncherTest.AtThresholdFixture.class.getName() + ":true",
                                RemoteSampleFixture.class.getName() + ":false");
                for (Class<?> fixture : List.of(LocalPinnedFixture.class, DistributedLauncherTest.AtThresholdFixture.class,
                        RemoteSampleFixture.class)) {
                    assertThat(tempDir.resolve("reports/TEST-" + fixture.getName() + ".xml")).isRegularFile();
                }
                var originalPartitions = server.store().listPartitions(session.sessionId());
                assertThat(client.getSessionDetail(session.sessionId()).partitions()).singleElement().satisfies(partition -> {
                    var timing = partition.timing();
                    assertThat(timing).isNotNull();
                    assertThat(timing.downloads()).isPositive();
                    assertThat(timing.downloadBytes()).isPositive();
                    assertThat(timing.preparationMs()).isNotNegative();
                    assertThat(timing.executorStartupMs()).isPositive();
                    assertThat(timing.reusedJvm()).isFalse();
                    assertThat(timing.junitStartupMs()).isNotNegative();
                    assertThat(timing.executionMs()).isNotNegative();
                    assertThat(timing.testSumMs()).isNotNegative();
                    assertThat(timing.reportingMs()).isNotNegative();
                });
                String remoteKey = RemoteSampleFixture.class.getName();
                assertThat(client.findHistoricalDurations(List.of(remoteKey), 10, "key:managed-fixture").orElseThrow().get(remoteKey))
                        .isBetween(0L, 4999L);
                assertThat(run(LocalPinnedFixture.class, DistributedLauncherTest.AtThresholdFixture.class, RemoteSampleFixture.class))
                        .isEqualTo(new Outcome(3, 0));
                assertThat(RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST).isFalse();
                assertThat(server.store().listPartitions(session.sessionId())).isEqualTo(originalPartitions);
                assertThat(run(SiblingFailingFixture.class)).isEqualTo(new Outcome(0, 1));
                assertThat(server.store().findSession(session.sessionId()).orElseThrow().submissionOrigin()).isEqualTo(origin);
                assertThat(server.store().listPartitions(session.sessionId())).allMatch(p -> ("worker-" + id).equals(p.workerId()));
                assertThat(server.store().provisioningAudit().events(slot.operationId(), 0, 100))
                        .filteredOn(e -> e.step().name().equals("FIRST_ASSIGNMENT")).hasSize(1);
                assertThat(tempDir.resolve("reports")).isDirectory();
            } finally {
                running.destroy();
                if (!running.waitFor(10, TimeUnit.SECONDS)) running.destroyForcibly();
            }
        } finally {
            Thread.currentThread().setContextClassLoader(parent);
            for (String property : List.of(CoordinatorHttpClient.OWNER_FILE_PROPERTY, CoordinatorHttpClient.OWNER_GENERATION_PROPERTY,
                    DistributionSettings.POOL_ID_PROPERTY, DistributionSettings.PROJECT_KEY_PROPERTY,
                    DistributionSettings.MAVEN_TEST_EXECUTION_PROPERTY)) System.clearProperty(property);
        }
    }

}
