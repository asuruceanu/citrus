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

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.citrusframework.distribution.config.ProtocolVersion;
import org.citrusframework.distribution.testsupport.PostgresTestDatabase;
import org.citrusframework.distribution.cache.BlobCacheDirectory;
import org.citrusframework.distribution.cache.ClasspathPackager;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.coordinator.WorkerTestClient.WsCollector;
import org.citrusframework.distribution.model.AgentPoolSummary;
import org.citrusframework.distribution.model.ArtifactKind;
import org.citrusframework.distribution.model.ArtifactRef;
import org.citrusframework.distribution.model.BuildSessionResponse;
import org.citrusframework.distribution.model.CompleteSessionRequest;
import org.citrusframework.distribution.model.CoordinatorEvent;
import org.citrusframework.distribution.model.CreateSessionRequest;
import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.GeneratedRegistrationKey;
import org.citrusframework.distribution.model.HistoricalDurationsRequest;
import org.citrusframework.distribution.model.HistoricalDurationsResponse;
import org.citrusframework.distribution.model.HistoricalUsageResponse;
import org.citrusframework.distribution.model.MissingDigestsRequest;
import org.citrusframework.distribution.model.MissingDigestsResponse;
import org.citrusframework.distribution.model.OutputChunk;
import org.citrusframework.distribution.model.PartitionAssignPayload;
import org.citrusframework.distribution.model.PartitionCompletedPayload;
import org.citrusframework.distribution.model.PartitionPolicy;
import org.citrusframework.distribution.model.PartitionState;
import org.citrusframework.distribution.model.RegistrationKeyRecord;
import org.citrusframework.distribution.model.ReportLocalTestsRequest;
import org.citrusframework.distribution.model.RunnerBundle;
import org.citrusframework.distribution.model.SessionDetailResponse;
import org.citrusframework.distribution.model.SessionStatus;
import org.citrusframework.distribution.model.SubmitWorkRequest;
import org.citrusframework.distribution.model.SubmitWorkResponse;
import org.citrusframework.distribution.model.TestExecutionRecord;
import org.citrusframework.distribution.model.TestHistorySummary;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.TestOutputState;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerRegisterPayload;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.citrusframework.distribution.model.WorkerWsMessage;
import org.citrusframework.distribution.store.DistributionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import static org.citrusframework.distribution.coordinator.SubmittedRunner.withRunner;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.citrusframework.distribution.coordinator.WorkerTestClient.api;
import static org.citrusframework.distribution.coordinator.WorkerTestClient.connectWorker;
import static org.citrusframework.distribution.coordinator.WorkerTestClient.postJson;
import static org.citrusframework.distribution.coordinator.WorkerTestClient.sendWs;

class DistributionCoordinatorServerTest {

    private static final TypeReference<Map<String, Object>> JSON_OBJECT = new TypeReference<>() { };
    private static final TypeReference<List<Map<String, Object>>> JSON_ARRAY = new TypeReference<>() { };

    @TempDir
    Path tempDir;

    private final HttpClient httpClient = HttpClient.newBuilder().sslContext(AuthenticatedTestCluster.tls)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void shouldReadCoordinatorSettingsAndDefaultCachePath() {
        String durationKey = "citrus.test.distribution.coordinator.minPartitionDurationMs";
        String wavesKey = "citrus.test.distribution.coordinator.maxWavesPerWorker";
        String previousDuration = System.setProperty(durationKey, "7250");
        String previousWaves = System.setProperty(wavesKey, "4");
        try {
            DistributionCoordinatorConfig config = AuthenticatedTestCluster.configuration().build();
            assertThat(config.cacheDir()).isEqualTo(
                    Path.of(System.getProperty("user.home"), ".citrus", "dist-coordinator-cache"));
            assertThat(config.minPartitionDurationMs()).isEqualTo(7_250L);
            assertThat(config.maxWavesPerWorker()).isEqualTo(4);
        } finally {
            restoreProperty(durationKey, previousDuration);
            restoreProperty(wavesKey, previousWaves);
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void shouldReadBoundedConnectionPoolSettings() {
        var defaults = AuthenticatedTestCluster.configuration().build().jdbcPool();
        assertThat(defaults.maxTotal()).isEqualTo(24);
        assertThat(defaults.minIdle()).isEqualTo(1);
        assertThat(defaults.maxWait()).isEqualTo(Duration.ofSeconds(10));

        String maxTotalKey = "citrus.test.distribution.coordinator.jdbcPoolMaxTotal";
        String minIdleKey = "citrus.test.distribution.coordinator.jdbcPoolMinIdle";
        String maxWaitKey = "citrus.test.distribution.coordinator.jdbcPoolMaxWaitMs";
        String previousMaxTotal = System.setProperty(maxTotalKey, "40");
        String previousMinIdle = System.setProperty(minIdleKey, "4");
        String previousMaxWait = System.setProperty(maxWaitKey, "2500");
        try {
            var pool = AuthenticatedTestCluster.configuration().build().jdbcPool();
            assertThat(pool.maxTotal()).isEqualTo(40);
            assertThat(pool.minIdle()).isEqualTo(4);
            assertThat(pool.maxWait()).isEqualTo(Duration.ofMillis(2_500));

            // A wait of zero or less would mean waiting forever in DBCP, so it is rejected.
            System.setProperty(maxWaitKey, "-1");
            assertThatThrownBy(() -> AuthenticatedTestCluster.configuration().build())
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("maxWait");
            assertThatThrownBy(() -> AuthenticatedTestCluster.configuration().jdbcPoolMaxWaitMs(1_000)
                    .jdbcPoolMaxTotal(2).jdbcPoolMinIdle(3).build())
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("minIdle");
        } finally {
            restoreProperty(maxTotalKey, previousMaxTotal);
            restoreProperty(minIdleKey, previousMinIdle);
            restoreProperty(maxWaitKey, previousMaxWait);
        }
    }

    private static void restoreProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }

    @Test
    void shouldAcceptWorkerTrafficOverPlainHttpOnlyWhenAllowed() throws Exception {
        for (boolean allowed : new boolean[] {false, true}) {
            var config = DistributionCoordinatorConfig.builder().host("127.0.0.1").port(0)
                    .cacheDir(tempDir.resolve("plain-cache-" + allowed))
                    .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                    .jdbcUsername(PostgresTestDatabase.username())
                    .jdbcPassword(PostgresTestDatabase.password())
                    .allowInsecureHttp(allowed).build();
            try (var server = new DistributionCoordinatorServer(config)) {
                server.start();
                assertThat(server.baseUrl()).startsWith("http://");
                var transfer = httpClient.send(HttpRequest.newBuilder(URI.create(server.baseUrl() + "/api/v1/usage"))
                        .header("Authorization", "Bearer ctdw_unknown").build(), HttpResponse.BodyHandlers.ofString());
                var identity = httpClient.send(HttpRequest.newBuilder(URI.create(server.baseUrl()
                                + "/api/v1/worker-reservations/r1/identity"))
                        .header("Authorization", "Bearer ctrk_unknown").header("X-CTD-Pool-Id", "p1")
                        .header("X-CTD-Registration-Key-Id", "k1")
                        .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
                assertThat(transfer.statusCode()).isEqualTo(401);
                assertThat(identity.statusCode()).isEqualTo(401);
                var upgrade = httpClient.send(HttpRequest.newBuilder(URI.create(server.baseUrl() + "/ws/v1/worker"))
                        .header("Authorization", "Bearer unknown").build(), HttpResponse.BodyHandlers.ofString());
                // Over plain HTTP without the opt-in, the worker learns that TLS is missing, not that its key is wrong.
                assertThat(upgrade.statusCode()).isEqualTo(allowed ? 401 : 426);
                if (allowed) {
                    assertThat(transfer.body()).doesNotContain("TLS required");
                    assertThat(identity.body()).doesNotContain("Worker authentication required");
                } else {
                    assertThat(transfer.body()).contains("TLS required");
                    assertThat(identity.body()).contains("Worker authentication required");
                }
            }
        }
    }

    @Test
    void shouldManagePoolsAndReturnSecretsOnlyOnCreation() throws Exception {
        var config = poolConfig().build();
        try (var server = new DistributionCoordinatorServer(config)) {
            AuthenticatedTestCluster.start(server);
            String pools = server.baseUrl() + "/api/v1/agent-pools";
            assertThat(httpClient.send(HttpRequest.newBuilder(URI.create(pools)).POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);
            assertThat(httpClient.send(HttpRequest.newBuilder(URI.create(server.baseUrl() + "/api/v1/usage")).build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);

            var created = api("POST", pools, Map.of("displayName", "Linux", "capabilities", Map.of("os", "linux"),
                    "generateRegistrationKey", true, "keyDescription", "Bootstrap"));
            assertThat(created.statusCode()).isEqualTo(201);
            assertThat(created.headers().firstValue("Cache-Control")).contains("no-store");
            var result = DistributionJson.fromJson(created.body(), SessionCoordinator.CreatedAgentPool.class);
            String poolId = result.pool().poolId();
            String pool = pools + "/" + poolId;
            var preflight = httpClient.send(AuthenticatedTestCluster.request(URI.create(pool))
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).header("Origin", "https://example.org")
                    .header("Access-Control-Request-Method", "DELETE").build(), HttpResponse.BodyHandlers.discarding());
            assertThat(preflight.statusCode()).isEqualTo(204);
            assertThat(preflight.headers().firstValue("Access-Control-Allow-Methods").orElseThrow()).contains("DELETE");
            var first = result.generatedKey();
            assertThat(first.secretKey()).isNotBlank();
            assertThat(first.metadata().description()).isEqualTo("Bootstrap");

            var detail = api("GET", pool, null);
            assertThat(detail.statusCode()).isEqualTo(200);
            assertThat(detail.body()).doesNotContain("secretKey", "keyHash", first.secretKey());
            assertThat(DistributionJson.fromJson(detail.body(), SessionCoordinator.AgentPoolDetail.class).registrationKeys())
                    .containsExactly(first.metadata());
            assertThat(api("PUT", pool, Map.of()).statusCode()).isEqualTo(400);
            var replaced = api("PUT", pool, Map.of("displayName", "Renamed"));
            assertThat(replaced.statusCode()).isEqualTo(200);
            var updated = DistributionJson.fromJson(replaced.body(), AgentPoolSummary.class);
            assertThat(updated.displayName()).isEqualTo("Renamed");
            assertThat(updated.capabilities()).isEmpty();

            var nextKey = api("POST", pool + "/keys", null);
            assertThat(nextKey.statusCode()).isEqualTo(201);
            assertThat(nextKey.headers().firstValue("Cache-Control")).contains("no-store");
            var second = DistributionJson.fromJson(nextKey.body(), GeneratedRegistrationKey.class);
            assertThat(second.secretKey()).isNotBlank().isNotEqualTo(first.secretKey());
            var revoke = api("POST", pool + "/keys/" + first.metadata().keyId() + "/revoke", null);
            assertThat(revoke.statusCode()).isEqualTo(200);
            var revoked = DistributionJson.fromJson(revoke.body(), RegistrationKeyRecord.class);
            assertThat(revoked.revokedAt()).isNotNull();
            var keys = api("GET", pool + "/keys", null);
            assertThat(keys.statusCode()).isEqualTo(200);
            assertThat(keys.body()).doesNotContain("secretKey", "keyHash", first.secretKey(), second.secretKey());
            assertThat(DistributionJson.fromJson(keys.body(), RegistrationKeyRecord[].class))
                    .containsExactlyInAnyOrder(revoked, second.metadata());

            var deleted = api("DELETE", pool, null);
            assertThat(deleted.statusCode()).isEqualTo(200);
            assertThat(DistributionJson.mapper().readTree(deleted.body()))
                    .isEqualTo(DistributionJson.mapper().valueToTree(Map.of("deleted", true, "poolId", poolId)));
            assertThat(api("GET", pool, null).statusCode()).isEqualTo(404);
            assertThat(api("PUT", pool, Map.of("displayName", "Gone")).statusCode()).isEqualTo(404);
            assertThat(api("DELETE", pool, null).statusCode()).isEqualTo(404);
            assertThat(api("GET", pool + "/keys", null).statusCode()).isEqualTo(404);
            assertThat(api("POST", pool + "/keys", Map.of("description", "Gone")).statusCode()).isEqualTo(404);
            assertThat(api("POST", pool + "/keys/missing/revoke", null).statusCode()).isEqualTo(404);
            assertThat(api("POST", pools, null).statusCode()).isEqualTo(400);
            assertThat(api("POST", pools, Map.of("displayName", " ")).statusCode()).isEqualTo(400);
            for (var invalid : List.of(Map.of("displayName", 123), Map.of("displayName", "Bad", "capabilities", List.of("linux")),
                    Map.of("displayName", "Bad", "capabilities", Map.of("jdk", 21)),
                    Map.of("displayName", "Bad", "generateRegistrationKey", "true"))) {
                assertThat(api("POST", pools, invalid).statusCode()).isEqualTo(400);
            }
            var withoutKey = api("POST", pools, Map.of("displayName", "No credentials"));
            assertThat(withoutKey.statusCode()).isEqualTo(201);
            assertThat(DistributionJson.fromJson(withoutKey.body(), SessionCoordinator.CreatedAgentPool.class).generatedKey())
                    .isNull();
        }
    }

    @Test
    void shouldReorderPoolsThroughPriorityRoute() throws Exception {
        try (var server = new DistributionCoordinatorServer(poolConfig().build())) {
            AuthenticatedTestCluster.start(server);
            String pools = server.baseUrl() + "/api/v1/agent-pools";
            String first = createPool(pools, "First", Map.of()).pool().poolId();
            String second = createPool(pools, "Second", Map.of()).pool().poolId();
            var result = api("PUT", pools + "/priority", Map.of("poolIds", List.of(second, first)));
            assertThat(result.statusCode()).isEqualTo(200);
            assertThat(DistributionJson.fromJson(result.body(), AgentPoolSummary[].class))
                    .extracting(AgentPoolSummary::poolId).containsExactly(second, first);
            for (var invalid : List.of(Map.of(), Map.of("poolIds", List.of(second)),
                    Map.of("poolIds", List.of(first, first)), Map.of("poolIds", List.of(second, "unknown")))) {
                assertThat(api("PUT", pools + "/priority", invalid).statusCode()).isEqualTo(400);
            }
            var listed = api("GET", pools, null);
            assertThat(listed.statusCode()).isEqualTo(200);
            assertThat(DistributionJson.fromJson(listed.body(), AgentPoolSummary[].class))
                    .extracting(AgentPoolSummary::poolId).containsExactly(second, first);
        }
    }

    @Test
    void independentPoolSlotsCanBeSetPreservedAndCleared() throws Exception {
        try (var server = new DistributionCoordinatorServer(poolConfig().build())) {
            AuthenticatedTestCluster.start(server);
            String pools = server.baseUrl() + "/api/v1/agent-pools";
            var created = api("POST", pools, Map.of("displayName", "Local", "maxSlotsPerWorker", 2));
            assertThat(created.statusCode()).isEqualTo(201);
            var pool = DistributionJson.fromJson(created.body(), SessionCoordinator.CreatedAgentPool.class).pool();
            assertThat(pool.maxSlotsPerWorker()).isEqualTo(2);
            String url = pools + "/" + pool.poolId();
            var unchanged = api("PUT", url, Map.of("displayName", "Renamed"));
            assertThat(DistributionJson.fromJson(unchanged.body(), AgentPoolSummary.class).maxSlotsPerWorker()).isEqualTo(2);
            for (Object invalid : List.of(0, 3, "2", 1.5)) {
                assertThat(api("PUT", url, Map.of("displayName", "Local", "maxSlotsPerWorker", invalid)).statusCode())
                        .isEqualTo(400);
            }
            var lowered = api("PUT", url, Map.of("displayName", "Local", "maxSlotsPerWorker", 1));
            assertThat(DistributionJson.fromJson(lowered.body(), AgentPoolSummary.class).maxSlotsPerWorker()).isOne();
            var cleared = new java.util.HashMap<String, Object>();
            cleared.put("displayName", "Local");
            cleared.put("maxSlotsPerWorker", null);
            assertThat(api("PUT", url, cleared).statusCode()).isEqualTo(200);
            assertThat(DistributionJson.fromJson(api("GET", url, null).body(), SessionCoordinator.AgentPoolDetail.class)
                    .pool().maxSlotsPerWorker()).isNull();
        }
    }

    @Test
    void workerLimitsCanBeSetPreservedAndCleared() throws Exception {
        try (var server = new DistributionCoordinatorServer(poolConfig().build())) {
            AuthenticatedTestCluster.start(server);
            String pools = server.baseUrl() + "/api/v1/agent-pools";
            var created = api("POST", pools, Map.of("displayName", "Local", "minWorkers", 1, "maxWorkers", 20));
            assertThat(created.statusCode()).isEqualTo(201);
            var pool = DistributionJson.fromJson(created.body(), SessionCoordinator.CreatedAgentPool.class).pool();
            assertThat(pool).extracting(AgentPoolSummary::minWorkers, AgentPoolSummary::maxWorkers).containsExactly(1, 20);
            String url = pools + "/" + pool.poolId();

            var renamed = api("PUT", url, Map.of("displayName", "Renamed"));
            assertThat(renamed.statusCode()).isEqualTo(200);
            assertWorkerLimits(renamed.body(), 1, 20);
            var lowered = api("PUT", url, Map.of("displayName", "Local", "maxWorkers", 5));
            assertThat(lowered.statusCode()).isEqualTo(200);
            assertWorkerLimits(lowered.body(), 1, 5);
            var cleared = new java.util.HashMap<String, Object>();
            cleared.put("displayName", "Local");
            cleared.put("minWorkers", null);
            assertThat(api("PUT", url, cleared).statusCode()).isEqualTo(400);
            var detail = DistributionJson.fromJson(api("GET", url, null).body(), SessionCoordinator.AgentPoolDetail.class);
            assertThat(detail.pool()).extracting(AgentPoolSummary::minWorkers, AgentPoolSummary::maxWorkers)
                    .containsExactly(1, 5);
            cleared.put("maxWorkers", null);
            var both = api("PUT", url, cleared);
            assertThat(both.statusCode()).isEqualTo(200);
            assertWorkerLimits(both.body(), null, null);

            for (var invalid : List.<Map<String, Object>>of(Map.of("minWorkers", -1, "maxWorkers", 5),
                    Map.of("minWorkers", 6, "maxWorkers", 5), Map.of("minWorkers", 0, "maxWorkers", 0),
                    Map.of("minWorkers", 0, "maxWorkers", 1001), Map.of("minWorkers", 1),
                    Map.of("minWorkers", "1", "maxWorkers", 5), Map.of("minWorkers", 1.5, "maxWorkers", 5))) {
                var request = new java.util.HashMap<String, Object>(invalid);
                request.put("displayName", "Local");
                assertThat(api("POST", pools, request).statusCode()).as("%s", invalid).isEqualTo(400);
            }
            var tooLarge = api("POST", pools, Map.of("displayName", "Local", "minWorkers", 1, "maxWorkers", 3_000_000_000L));
            assertThat(tooLarge.statusCode()).isEqualTo(400);
            assertThat(tooLarge.body()).contains("1 <= maxWorkers <= 1000");
            var hugeUpdate = api("PUT", url, Map.of("displayName", "Local",
                    "maxWorkers", new java.math.BigInteger("30000000000000000000")));
            assertThat(hugeUpdate.statusCode()).isEqualTo(400);
            assertThat(hugeUpdate.body()).contains("1 <= maxWorkers <= 1000");
        }
    }

    private static void assertWorkerLimits(String body, Integer minWorkers, Integer maxWorkers) {
        assertThat(DistributionJson.fromJson(body, AgentPoolSummary.class))
                .extracting(AgentPoolSummary::minWorkers, AgentPoolSummary::maxWorkers)
                .containsExactly(minWorkers, maxWorkers);
    }

    @Test
    void updatesSplitAheadWorkersOfAPoolWithoutChangingOtherFields() throws Exception {
        try (var server = new DistributionCoordinatorServer(poolConfig().build())) {
            AuthenticatedTestCluster.start(server);
            String pools = server.baseUrl() + "/api/v1/agent-pools";
            var created = createPool(pools, "Local", Map.of()).pool();
            assertThat(created.splitAheadWorkers()).isEqualTo(0);
            String url = pools + "/" + created.poolId();
            var raised = api("PUT", url, Map.of("displayName", "Local", "capabilities", Map.of(), "splitAheadWorkers", 2));
            assertThat(raised.statusCode()).isEqualTo(200);
            assertThat(DistributionJson.fromJson(raised.body(), AgentPoolSummary.class).splitAheadWorkers()).isEqualTo(2);
            var renamed = api("PUT", url, Map.of("displayName", "Renamed", "capabilities", Map.of()));
            assertThat(renamed.statusCode()).isEqualTo(200);
            var summary = DistributionJson.fromJson(renamed.body(), AgentPoolSummary.class);
            assertThat(summary.displayName()).isEqualTo("Renamed");
            assertThat(summary.splitAheadWorkers()).isEqualTo(2);
        }
    }

    @Test
    void rejectsSplitAheadWorkersOutsideZeroToOneHundred() throws Exception {
        try (var server = new DistributionCoordinatorServer(poolConfig().build())) {
            AuthenticatedTestCluster.start(server);
            String pools = server.baseUrl() + "/api/v1/agent-pools";
            String url = pools + "/" + createPool(pools, "Local", Map.of()).pool().poolId();
            for (int invalid : new int[] {-1, 101}) {
                assertThat(api("PUT", url, Map.of("displayName", "Local", "capabilities", Map.of(),
                        "splitAheadWorkers", invalid)).statusCode()).isEqualTo(400);
            }
            assertThat(api("PUT", url, Map.of("displayName", "Local", "capabilities", Map.of(),
                    "splitAheadWorkers", 100)).statusCode()).isEqualTo(200);
        }
    }

    @Test
    void shouldQueryAndSampleFilteredHistoricalUsage() throws Exception {
        try (var server = new DistributionCoordinatorServer(poolConfig().usageSampleIntervalMs(100).build())) {
            AuthenticatedTestCluster.start(server);
            String usage = server.baseUrl() + "/api/v1/usage";
            var defaultWindow = api("GET", usage, null);
            assertThat(defaultWindow.statusCode()).isEqualTo(200);
            assertThat(DistributionJson.fromJson(defaultWindow.body(), HistoricalUsageResponse.class).window()).isEqualTo("1h");
            assertThat(api("GET", usage + "?window=bad", null).statusCode()).isEqualTo(400);
            assertThat(api("GET", usage + "?window=1h&filter=a=b=c", null).statusCode()).isEqualTo(400);

            String pools = server.baseUrl() + "/api/v1/agent-pools";
            var matching = createPool(pools, "JDK 21", Map.of("jdk", "21"));
            createPool(pools, "JDK 17", Map.of("jdk", "17"));
            var collector = new WsCollector();
            var worker = connectWorker(server.wsUrl(), collector, new WorkerRegisterPayload("worker", "host", null,
                    matching.pool().poolId(), matching.generatedKey().secretKey(), Map.of("jdk", "21"), null));
            try {
                assertThat(collector.nextMessage().type()).isEqualTo(WorkerWsMessage.WORKER_REGISTERED);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                HistoricalUsageResponse response;
                do {
                    var filtered = api("GET", usage + "?window=1h&filter=jdk=21", null);
                    assertThat(filtered.statusCode()).isEqualTo(200);
                    response = DistributionJson.fromJson(filtered.body(), HistoricalUsageResponse.class);
                    if (response.series().stream().anyMatch(point -> point.connected() == 1)) {
                        break;
                    }
                    Thread.sleep(25);
                } while (System.nanoTime() < deadline);
                assertThat(response.series()).hasSize(60).anyMatch(point -> point.connected() == 1);
                assertThat(response.pools()).singleElement().satisfies(pool -> {
                    assertThat(pool.poolId()).isEqualTo(matching.pool().poolId());
                    assertThat(pool.points()).hasSize(60).anyMatch(point -> point.connected() == 1);
                });
            } finally {
                worker.abort();
            }
        }
    }

    @Test
    void shouldRecordUsageOnStartupBeforeTheFirstPeriodicSample() throws Exception {
        try (var server = new DistributionCoordinatorServer(poolConfig().usageSampleIntervalMs(60_000).build())) {
            AuthenticatedTestCluster.start(server);
            assertThat(server.store().listUsageSamples(0, System.currentTimeMillis())).hasSize(1);
        }
    }

    @Test
    void shouldCloseAfterRejectingTheInitialWorkerRegistration() throws Exception {
        try (var server = new DistributionCoordinatorServer(poolConfig().requireAgentPool(true).build())) {
            AuthenticatedTestCluster.start(server);
            assertThatThrownBy(() -> httpClient.newWebSocketBuilder().buildAsync(URI.create(server.wsUrl()), new WsCollector()).join())
                    .cause().isInstanceOfSatisfying(java.net.http.WebSocketHandshakeException.class,
                            e -> assertThat(e.getResponse().statusCode()).isEqualTo(401));
        }
    }

    @Test
    void refusesBuildsThatSpeakAnotherProtocol() throws Exception {
        try (var server = new DistributionCoordinatorServer(poolConfig().build())) {
            AuthenticatedTestCluster.start(server);
            var uri = URI.create(server.baseUrl() + "/api/v1/sessions");
            var body = DistributionJson.toJson(new CreateSessionRequest("protocol", "main", "abc", List.of(), 1, 0));
            String newer = Integer.toString(ProtocolVersion.CURRENT + 1);
            for (String protocol : new String[] {null, newer, "abc"}) {
                var request = AuthenticatedTestCluster.withoutProtocol(uri).header("Content-Type", "application/json");
                if (protocol != null) request.header(ProtocolVersion.PROTOCOL_HEADER, protocol);
                var response = httpClient.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(response.statusCode()).isEqualTo(409);
                assertThat(response.body()).contains(ProtocolVersion.MISMATCH_CODE,
                        newer.equals(protocol) ? "Upgrade the coordinator" : "Upgrade the build");
                assertThat(response.headers().firstValue(ProtocolVersion.PROTOCOL_HEADER))
                        .hasValue(Integer.toString(ProtocolVersion.CURRENT));
            }
            assertThat(server.coordinator().listSessions(10)).isEmpty();

            var created = httpClient.send(AuthenticatedTestCluster.request(uri).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(created.statusCode()).isEqualTo(201);
        }
    }

    @Test
    void namesItsVersionOnlyToAuthenticatedBuilds() throws Exception {
        try (var server = new DistributionCoordinatorServer(poolConfig().build())) {
            AuthenticatedTestCluster.start(server);
            var sessions = URI.create(server.baseUrl() + "/api/v1/sessions");
            var body = DistributionJson.toJson(new CreateSessionRequest("protocol", "main", "abc", List.of(), 1, 0));

            var health = httpClient.send(HttpRequest.newBuilder(URI.create(server.baseUrl() + "/health")).build(),
                    HttpResponse.BodyHandlers.ofString());
            var unauthenticated = httpClient.send(HttpRequest.newBuilder(sessions).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(health.statusCode()).isEqualTo(200);
            assertThat(unauthenticated.statusCode()).isEqualTo(401);
            for (var response : List.of(health, unauthenticated)) {
                assertThat(response.headers().firstValue(ProtocolVersion.PROTOCOL_HEADER)).isPresent();
                assertThat(response.headers().firstValue(ProtocolVersion.VERSION_HEADER)).isEmpty();
            }

            var created = httpClient.send(AuthenticatedTestCluster.request(sessions).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(created.statusCode()).isEqualTo(201);
            assertThat(created.headers().firstValue(ProtocolVersion.VERSION_HEADER)).hasValue(ProtocolVersion.releaseVersion());
        }
    }

    @Test
    void shouldSendDashboardChangeTypesWithoutReplayingEarlierEvents() throws Exception {
        try (var server = new DistributionCoordinatorServer(poolConfig().build())) {
            AuthenticatedTestCluster.start(server);
            createPool(server.baseUrl() + "/api/v1/agent-pools", "Existing", Map.of());
            var request = AuthenticatedTestCluster.request(URI.create(server.baseUrl() + "/api/v1/events/stream?mode=dashboard")).build();
            var stream = httpClient.send(request, HttpResponse.BodyHandlers.ofLines());
            try (var lines = stream.body()) {
                var frame = CompletableFuture.supplyAsync(() -> lines.filter(line -> line.startsWith("data: "))
                        .findFirst().orElseThrow());
                var create = new CreateSessionRequest("dashboard-test", "main", "abc", List.of(), 1, 0);
                assertThat(api("POST", server.baseUrl() + "/api/v1/sessions", create).statusCode()).isEqualTo(201);
                assertThat(frame.get(5, TimeUnit.SECONDS)).isEqualTo("data: [\"session.created\"]");
            }
        }
    }

    @Test
    void shouldSendSafePoolAndWarningEventsAndRejectWorkerBeforeClosing() throws Exception {
        try (var server = new DistributionCoordinatorServer(poolConfig().build())) {
            AuthenticatedTestCluster.start(server);
            String pools = server.baseUrl() + "/api/v1/agent-pools";
            var created = createPool(pools, "Builders", Map.of());
            String poolId = created.pool().poolId();
            String pool = pools + "/" + poolId;
            var key = created.generatedKey();
            String hash = server.store().findRegistrationKey(key.metadata().keyId()).orElseThrow().keyHash();
            var collector = new WsCollector();
            var worker = connectWorker(server.wsUrl(), collector, new WorkerRegisterPayload("worker", "host", null,
                    poolId, key.secretKey(), Map.of(), null));
            try {
                var acknowledgement = collector.nextMessage();
                assertThat(acknowledgement.type()).isEqualTo(WorkerWsMessage.WORKER_REGISTERED);
                assertThat(acknowledgement.payload()).containsKey("connectionCredential").containsAllEntriesOf(
                        Map.of("workerId", "worker", "poolId", poolId, WorkerWsMessage.TEST_EVENTS, true,
                                WorkerWsMessage.TEST_OUTPUT, true));
                var stream = httpClient.send(AuthenticatedTestCluster.request(URI.create(server.baseUrl() + "/api/v1/events/stream"))
                        .build(), HttpResponse.BodyHandlers.ofLines());
                assertThat(stream.statusCode()).isEqualTo(200);
                try (var lines = stream.body()) {
                    var delivered = CompletableFuture.supplyAsync(() -> collectUntilPoolDeleted(lines));
                    assertThat(api("POST", pool + "/keys/" + key.metadata().keyId() + "/revoke", null).statusCode())
                            .isEqualTo(200);
                    assertThat(api("GET", server.baseUrl() + "/api/v1/workers", null).body()).contains("KEY_REVOKED");
                    sendWs(worker, WorkerWsMessage.WORKER_RENEW, Map.of("workerId", "worker", "poolId", poolId));
                    var rejection = collector.nextMessage();
                    assertThat(rejection.type()).isEqualTo(WorkerWsMessage.WORKER_REJECTED);
                    assertThat(rejection.payload()).containsEntry("code", "REVOKED_REGISTRATION_KEY");
                    assertThat(DistributionJson.toJson(rejection)).doesNotContain(key.secretKey(), hash, "keyHash");
                    assertThat(collector.closeCode.get(5, TimeUnit.SECONDS)).isEqualTo(4003);
                    assertThat(collector.closeReason).doesNotContain(key.secretKey(), hash);
                    assertThat(api("DELETE", pool, null).statusCode()).isEqualTo(200);
                    var events = delivered.get(5, TimeUnit.SECONDS);
                    // worker.updated is published by the coordinator's background status writer, so only its presence
                    // is guaranteed, not its position among the events published under the coordinator lock.
                    assertThat(events).extracting(CoordinatorEvent::type).containsSubsequence("pool.updated",
                            "worker.registered", "pool.updated", "worker.rejected", "pool.deleted");
                    assertThat(events).extracting(CoordinatorEvent::type).contains("worker.updated");
                    assertThat(events).filteredOn(event -> event.type().equals("worker.rejected")).singleElement()
                            .satisfies(event -> assertThat(event.data()).containsEntry("code", "REVOKED_REGISTRATION_KEY"));
                    assertThat(DistributionJson.toJson(events)).doesNotContain(key.secretKey(), hash, "secretKey", "keyHash");
                }
            } finally {
                worker.abort();
            }
        }
    }

    /** Collects until both pool.deleted and the asynchronously published worker.updated have arrived. */
    private static List<CoordinatorEvent> collectUntilPoolDeleted(Stream<String> lines) {
        var events = new ArrayList<CoordinatorEvent>();
        var data = lines.filter(line -> line.startsWith("data: ")).iterator();
        boolean poolDeleted = false;
        boolean workerUpdated = false;
        while (data.hasNext()) {
            var event = DistributionJson.fromJson(data.next().substring("data: ".length()), CoordinatorEvent.class);
            events.add(event);
            poolDeleted |= "pool.deleted".equals(event.type());
            workerUpdated |= "worker.updated".equals(event.type());
            if (poolDeleted && workerUpdated) {
                break;
            }
        }
        return events;
    }

    @Test
    void shouldStopTheWriterThreadsWhenStartFailsAfterCreatingTheCoordinator() throws InterruptedException {
        var duringStart = new java.util.concurrent.atomic.AtomicReference<Set<Thread>>();
        UnaryOperator<DistributionStore> failRestore = delegate -> (DistributionStore) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {DistributionStore.class}, (proxy, method, args) -> {
                    if ("listWorkers".equals(method.getName())) {
                        // The coordinator exists here, so its writer threads are running.
                        duringStart.set(writerThreads());
                        throw new IllegalStateException("restore failed");
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        DistributionCoordinatorConfig config = AuthenticatedTestCluster.configuration()
                .port(0)
                .cacheDir(tempDir.resolve("failed-start-cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build();
        var server = new DistributionCoordinatorServer(config, failRestore);
        Set<Thread> before = writerThreads();

        org.assertj.core.api.Assertions.assertThatThrownBy(server::start)
                .isInstanceOf(IllegalStateException.class).hasMessage("restore failed");

        // Only the writer threads this start created count; other tests' coordinators may still have theirs.
        Set<Thread> created = new HashSet<>(duringStart.get());
        created.removeAll(before);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (created.stream().anyMatch(Thread::isAlive) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(server.store()).isNull();
        assertThat(created).as("writer threads of the failed start").isNotEmpty();
        assertThat(created.stream().filter(Thread::isAlive).map(Thread::getName).toList())
                .as("writer threads still alive after the failed start").isEmpty();
    }

    private static Set<Thread> writerThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.isAlive() && t.getName().startsWith("coordinator-") && t.getName().endsWith("-writer"))
                .collect(Collectors.toCollection(HashSet::new));
    }

    @Test
    void shouldServeSessionDetailWhileAWorkerMessageIsBlocked() throws Exception {
        var appendStarted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        UnaryOperator<DistributionStore> blockAppends = delegate -> (DistributionStore) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {DistributionStore.class}, (proxy, method, args) -> {
                    if ("appendTestEvents".equals(method.getName())) {
                        appendStarted.countDown();
                        release.await(30, TimeUnit.SECONDS);
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        DistributionCoordinatorConfig config = AuthenticatedTestCluster.configuration()
                .port(0)
                .cacheDir(tempDir.resolve("blocked-cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build();

        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(config, blockAppends)) {
            AuthenticatedTestCluster.start(server);
            BuildSessionResponse session = DistributionJson.fromJson(postJson(server.baseUrl() + "/api/v1/sessions",
                    new CreateSessionRequest("citrus", "main", "abc", List.of(), 1, 1)).body(), BuildSessionResponse.class);
            WorkUnitSpec unit = new WorkUnitSpec("org.example.SlowIT", "org.example.SlowIT", null, null, Map.of(), 1_000L);
            ArtifactRef artifact = AuthenticatedTestCluster.artifact(128);
            assertThat(postJson(server.baseUrl() + "/api/v1/sessions/" + session.sessionId() + "/work",
                    withRunner(TestWork.submission("sub-1", "citrus-http", List.of(artifact), Map.of(), List.of(unit), 1, 0)))
                    .statusCode()).isEqualTo(200);

            WsCollector collector = new WsCollector();
            WebSocket ws = connectWorker(server.wsUrl(), collector, new WorkerRegisterPayload("worker-slow", "host", Map.of()));
            try {
                assertThat(collector.nextMessage().type()).isEqualTo(WorkerWsMessage.WORKER_REGISTERED);
                PartitionAssignPayload assign = DistributionJson.convert(collector.nextMessage().payload(), PartitionAssignPayload.class);
                sendWs(ws, WorkerWsMessage.PARTITION_STARTED, Map.of("partitionId", assign.partitionId(), "sessionId", session.sessionId()));

                @SuppressWarnings("unchecked")
                Map<String, Object> event = DistributionJson.convert(new WorkerTestEventPayload(assign.partitionId(),
                        session.sessionId(), assign.attempt(), unit.key(), unit.className(), "slow",
                        TestOutcomeStatus.PASSED, 10L, null, null, List.of()), Map.class);
                sendWs(ws, WorkerWsMessage.TEST_EVENTS, Map.of(WorkerWsMessage.DELIVERY_ID, "0000000000000000001-" + java.util.UUID.randomUUID(), "events", List.of(event)));
                assertThat(appendStarted.await(10, TimeUnit.SECONDS)).isTrue();

                var detail = httpClient.sendAsync(AuthenticatedTestCluster.request(
                        URI.create(server.baseUrl() + "/api/v1/sessions/" + session.sessionId())).GET().build(),
                        HttpResponse.BodyHandlers.ofString()).get(2, TimeUnit.SECONDS);
                assertThat(detail.statusCode()).isEqualTo(200);
            } finally {
                release.countDown();
                ws.abort();
            }
        }
    }

    private boolean workerMessagesApplied(DistributionCoordinatorServer server, String sessionId) throws Exception {
        HttpResponse<String> response = httpClient.send(
                AuthenticatedTestCluster.request(URI.create(server.baseUrl() + "/api/v1/sessions/" + sessionId)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        SessionDetailResponse detail = DistributionJson.fromJson(response.body(), SessionDetailResponse.class);
        return detail.partitions().size() == 2 && detail.partitions().get(1).state() == PartitionState.COMPLETED;
    }

    private DistributionCoordinatorConfig.Builder poolConfig() {
        return AuthenticatedTestCluster.configuration().port(0).cacheDir(tempDir.resolve("pool-cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password());
    }

    private SessionCoordinator.CreatedAgentPool createPool(String url, String name, Map<String, String> capabilities)
            throws Exception {
        var response = api("POST", url, Map.of("displayName", name, "capabilities", capabilities,
                "generateRegistrationKey", true));
        assertThat(response.statusCode()).isEqualTo(201);
        return DistributionJson.fromJson(response.body(), SessionCoordinator.CreatedAgentPool.class);
    }

    @Test
    void shouldServeHistoricalDurationsEndpointAndValidateBounds() throws Exception {
        DistributionCoordinatorConfig config = AuthenticatedTestCluster.configuration()
                .port(0)

                .cacheDir(tempDir.resolve("cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build();

        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(config)) {
            AuthenticatedTestCluster.start(server);
            String key = "pkg.SampleTest";
            server.store().saveTestExecution(new TestExecutionRecord("test-duration", "history", "part", "worker",
                    key, key, "test", TestOutcomeStatus.PASSED, 250L, 1, false, null, null, List.of(), 1L));
            String url = server.baseUrl() + "/api/v1/history/durations";

            assertThat(httpClient.send(HttpRequest.newBuilder(URI.create(url)).POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
            HttpResponse<String> known = postHistoricalDurations(url,
                    DistributionJson.toJson(new HistoricalDurationsRequest(Arrays.asList(key, "pkg.Unknown", "", null, key), 10)));
            assertThat(known.statusCode()).isEqualTo(200);
            assertThat(DistributionJson.fromJson(known.body(), HistoricalDurationsResponse.class).durationsMs())
                    .isEqualTo(Map.of(key, 250L));

            HttpResponse<String> empty = postHistoricalDurations(url, "{\"testKeys\":[],\"limit\":10}");
            assertThat(empty.statusCode()).isEqualTo(200);
            assertThat(DistributionJson.fromJson(empty.body(), HistoricalDurationsResponse.class).durationsMs()).isEmpty();
            assertThat(postHistoricalDurations(url, DistributionJson.toJson(
                    new HistoricalDurationsRequest(Collections.nCopies(10_001, key), 10))).statusCode()).isEqualTo(400);
            for (String invalid : List.of("", "{", "null", "{} {}", "{\"testKeys\":{}}")) {
                assertThat(postHistoricalDurations(url, invalid).statusCode()).isEqualTo(400);
            }
        }
    }

    private HttpResponse<String> postHistoricalDurations(String url, String body) throws Exception {
        return httpClient.send(
                AuthenticatedTestCluster.request(URI.create(url))

                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void shouldEnforceBearerAuthExceptHealthEndpoint() throws Exception {
        DistributionCoordinatorConfig config = AuthenticatedTestCluster.configuration()
                .port(0)

                .cacheDir(tempDir.resolve("cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build();

        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(config)) {
            AuthenticatedTestCluster.start(server);

            HttpResponse<String> health = httpClient.send(
                    HttpRequest.newBuilder(URI.create(server.baseUrl() + "/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(health.statusCode()).isEqualTo(200);
            assertThat(health.body()).contains("UP");
            assertThat(DistributionJson.fromJson(health.body(), JSON_OBJECT)).containsEntry("sseSlowClientDisconnects", 0);

            HttpResponse<String> unauth = httpClient.send(
                    HttpRequest.newBuilder(URI.create(server.baseUrl() + "/api/v1/sessions")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(unauth.statusCode()).isEqualTo(401);

            HttpResponse<String> wrongAuth = httpClient.send(
                    HttpRequest.newBuilder(URI.create(server.baseUrl() + "/api/v1/sessions"))
                            .header("Authorization", "Bearer wrong")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(wrongAuth.statusCode()).isEqualTo(401);

            HttpResponse<String> validAuth = httpClient.send(
                    AuthenticatedTestCluster.request(URI.create(server.baseUrl() + "/api/v1/sessions"))

                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(validAuth.statusCode()).isEqualTo(200);
        }
    }

    @Test
    void drainEndpointReturns404ForUnknownWorkerAnd401WithoutToken() throws Exception {
        DistributionCoordinatorConfig config = AuthenticatedTestCluster.configuration()
                .port(0)

                .cacheDir(tempDir.resolve("cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build();

        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(config)) {
            AuthenticatedTestCluster.start(server);
            URI uri = URI.create(server.baseUrl() + "/api/v1/workers/nobody/drain");

            HttpResponse<String> unauth = httpClient.send(
                    HttpRequest.newBuilder(uri).POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(unauth.statusCode()).isEqualTo(401);

            HttpResponse<String> unknown = httpClient.send(
                    AuthenticatedTestCluster.request(uri)

                            .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(unknown.statusCode()).isEqualTo(404);
            assertThat(unknown.body()).contains("Worker not found");
        }
    }

    @Test
    void streamingBlobUploadsRequireTheToken() throws Exception {
        Path cacheDir = tempDir.resolve("auth-blob-cache");
        DistributionCoordinatorConfig config = AuthenticatedTestCluster.configuration()
                .port(0)

                .cacheDir(cacheDir)
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build();
        byte[] payload = randomBytes(64 * 1024);
        String sha256 = ClasspathPackager.sha256Hex(payload);

        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(config)) {
            AuthenticatedTestCluster.start(server);
            HttpResponse<String> session = httpClient.send(AuthenticatedTestCluster.request(URI.create(server.baseUrl() + "/api/v1/sessions"))

                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(DistributionJson.toJson(
                                    new CreateSessionRequest("citrus", "main", "abc", List.of(), 1, 1))))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(session.statusCode()).as(session.body()).isEqualTo(201);
            String sessionId = DistributionJson.fromJson(session.body(), BuildSessionResponse.class).sessionId();

            for (String url : List.of(server.baseUrl() + "/api/v1/cache/blobs/" + sha256,
                    server.baseUrl() + "/api/v1/sessions/" + sessionId + "/test-log-blobs/" + sha256)) {
                for (String authorization : java.util.Arrays.asList(null, "Bearer wrong")) {
                    HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                            .version(HttpClient.Version.HTTP_1_1)
                            .timeout(Duration.ofSeconds(30))
                            .PUT(HttpRequest.BodyPublishers.ofByteArray(payload));
                    if (authorization != null) {
                        request.header("Authorization", authorization);
                    }
                    HttpResponse<String> response = httpClient.send(request.build(), HttpResponse.BodyHandlers.ofString());
                    assertThat(response.statusCode()).as(url + " with " + authorization).isEqualTo(401);
                }
            }
            assertThat(new BlobCacheDirectory(cacheDir).contains(sha256)).isFalse();
            assertThat(cacheDir.resolve("test-logs").resolve(sessionId).resolve(sha256 + ".gz")).doesNotExist();
            assertThat(tempFiles(cacheDir)).isEmpty();
            assertThat(logTempFiles(cacheDir)).isEmpty();
        }
    }

    @Test
    void shouldRefuseAWorkerOwnedCache() throws Exception {
        Path cacheDir = tempDir.resolve("worker-owned");
        BlobCacheDirectory.recordOwnerIfAbsent(cacheDir, BlobCacheDirectory.OWNER_WORKER);
        DistributionCoordinatorConfig config = AuthenticatedTestCluster.configuration().port(0).cacheDir(cacheDir).build();
        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(config)) {
            assertThatThrownBy(server::start)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContainingAll(cacheDir.toString(), "owned by worker", "--cache-dir");
        }
    }

    @Test
    void shouldDeduplicateAndValidateContentAddressedBlobs() throws Exception {
        DistributionCoordinatorConfig config = AuthenticatedTestCluster.configuration()
                .port(0)
                .cacheDir(tempDir.resolve("blob-cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build();

        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(config)) {
            AuthenticatedTestCluster.start(server);

            byte[] payload = "citrus-test-jar-bytes".getBytes(StandardCharsets.UTF_8);
            String sha256 = ClasspathPackager.sha256Hex(payload);
            String cache = server.baseUrl()+"/api/v1/sessions/"+createSession(server)+"/cache";
            String otherSha = "a".repeat(64);

            HttpResponse<String> missingBefore = AuthenticatedTestCluster.declare(cache, List.of(sha256, otherSha));
            assertThat(missingBefore.statusCode()).isEqualTo(200);
            MissingDigestsResponse beforeBody = DistributionJson.fromJson(missingBefore.body(), MissingDigestsResponse.class);
            assertThat(beforeBody.missing()).containsExactly(sha256, otherSha);

            HttpResponse<String> badDigest = httpClient.send(
                    AuthenticatedTestCluster.ci(URI.create(cache + "/blobs/not-a-sha256"))
                            .PUT(HttpRequest.BodyPublishers.ofByteArray(payload))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(badDigest.statusCode()).isEqualTo(400);

            HttpResponse<String> mismatchDigest = httpClient.send(
                    AuthenticatedTestCluster.ci(URI.create(cache + "/blobs/" + otherSha))
                            .PUT(HttpRequest.BodyPublishers.ofByteArray(payload))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(mismatchDigest.statusCode()).isEqualTo(400);

            HttpResponse<String> uploadOk = httpClient.send(
                    AuthenticatedTestCluster.ci(URI.create(cache + "/blobs/" + sha256))
                            .PUT(HttpRequest.BodyPublishers.ofByteArray(payload))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(uploadOk.statusCode()).isEqualTo(201);

            HttpResponse<String> missingAfter = AuthenticatedTestCluster.declare(cache, List.of(sha256, otherSha));
            MissingDigestsResponse afterBody = DistributionJson.fromJson(missingAfter.body(), MissingDigestsResponse.class);
            assertThat(afterBody.missing()).containsExactly(otherSha);

            assertThat(java.nio.file.Files.readAllBytes(new BlobCacheDirectory(config.cacheDir()).resolveBlobPath(sha256)))
                    .isEqualTo(payload);
        }
    }

    @Test
    void putBlobStreamsToDisk() throws Exception {
        Path cacheDir = tempDir.resolve("stream-cache");
        byte[] payload = randomBytes(8 * 1024 * 1024);
        String sha256 = ClasspathPackager.sha256Hex(payload);

        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(blobConfig(cacheDir, "stream"))) {
            AuthenticatedTestCluster.start(server);

            HttpResponse<String> upload = putBlob(server, sha256, HttpRequest.BodyPublishers.ofByteArray(payload));
            assertThat(upload.statusCode()).as(upload.body()).isEqualTo(201);
            assertThat(DistributionJson.fromJson(upload.body(), JSON_OBJECT))
                    .containsEntry("sha256", sha256)
                    .containsEntry("sizeBytes", payload.length);
            assertThat(java.nio.file.Files.readAllBytes(new BlobCacheDirectory(cacheDir).resolveBlobPath(sha256)))
                    .isEqualTo(payload);

            // A second upload of the same blob keeps the stored copy and leaves no temporary file behind.
            HttpResponse<String> again = putBlob(server, sha256,
                    HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(payload)));
            assertThat(again.statusCode()).as(again.body()).isEqualTo(201);
            assertThat(tempFiles(cacheDir)).isEmpty();
        }
    }

    @Test
    void putBlobRejectsDigestMismatch() throws Exception {
        Path cacheDir = tempDir.resolve("mismatch-cache");
        byte[] payload = randomBytes(512 * 1024);
        String otherSha = "b".repeat(64);

        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(blobConfig(cacheDir, "mismatch"))) {
            AuthenticatedTestCluster.start(server);

            HttpResponse<String> upload = putBlob(server, otherSha, HttpRequest.BodyPublishers.ofByteArray(payload));
            assertThat(upload.statusCode()).as(upload.body()).isEqualTo(400);
            assertThat(upload.body()).contains("SHA-256 mismatch");
            assertThat(new BlobCacheDirectory(cacheDir).contains(otherSha)).isFalse();
            assertThat(tempFiles(cacheDir)).isEmpty();
        }
    }

    @Test
    void putBlobRejectsOversizedBody() throws Exception {
        Path cacheDir = tempDir.resolve("oversized-cache");
        byte[] payload = randomBytes(2 * 1024 * 1024);
        String sha256 = ClasspathPackager.sha256Hex(payload);

        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(
                blobConfig(cacheDir, "oversized"), UnaryOperator.identity(), 1024 * 1024)) {
            AuthenticatedTestCluster.start(server);

            // No Content-Length: the limit is enforced while streaming.
            HttpResponse<String> upload = putBlob(server, sha256,
                    HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(payload)));
            assertThat(upload.statusCode()).as(upload.body()).isEqualTo(413);
            assertThat(new BlobCacheDirectory(cacheDir).contains(sha256)).isFalse();
            assertThat(tempFiles(cacheDir)).isEmpty();

            // The server is still usable afterwards.
            byte[] small = randomBytes(1024);
            HttpResponse<String> ok = putBlob(server, ClasspathPackager.sha256Hex(small),
                    HttpRequest.BodyPublishers.ofByteArray(small));
            assertThat(ok.statusCode()).as(ok.body()).isEqualTo(201);
        }
    }

    @Test
    void putBlobRejectsOversizedContentLengthBeforeReadingTheBody() throws Exception {
        Path cacheDir = tempDir.resolve("content-length-cache");
        byte[] payload = randomBytes(2 * 1024 * 1024);
        String sha256 = ClasspathPackager.sha256Hex(payload);

        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(
                blobConfig(cacheDir, "content_length"), UnaryOperator.identity(), 1024 * 1024)) {
            AuthenticatedTestCluster.start(server);

            HttpResponse<String> upload = putBlob(server, sha256, HttpRequest.BodyPublishers.ofByteArray(payload));
            assertThat(upload.statusCode()).as(upload.body()).isEqualTo(413);
            assertThat(new BlobCacheDirectory(cacheDir).contains(sha256)).isFalse();
            assertThat(tempFiles(cacheDir)).isEmpty();
        }
    }

    @Test
    void putBlobDeletesTheTemporaryFileWhenTheClientDisconnects() throws Exception {
        Path cacheDir = tempDir.resolve("disconnect-cache");
        String sha256 = "c".repeat(64);

        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(blobConfig(cacheDir, "disconnect"))) {
            AuthenticatedTestCluster.start(server);

            String cache = "/api/v1/sessions/"+createSession(server)+"/cache";
            AuthenticatedTestCluster.declare(server.baseUrl()+cache, List.of(sha256));
            var fixture = AuthenticatedTestCluster.forUri(URI.create(server.baseUrl()));
            try (var socket = AuthenticatedTestCluster.tls.getSocketFactory().createSocket("127.0.0.1", server.port())) {
                var out = socket.getOutputStream();
                out.write(("PUT "+cache+"/blobs/" + sha256 + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer "+fixture.bearer+"\r\n"
                        + "Content-Length: 4194304\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(randomBytes(256 * 1024));
                out.flush();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (tempFiles(cacheDir).isEmpty() && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertThat(tempFiles(cacheDir)).as("temporary file while the upload runs").hasSize(1);
            }

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!tempFiles(cacheDir).isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(tempFiles(cacheDir)).isEmpty();
            assertThat(new BlobCacheDirectory(cacheDir).contains(sha256)).isFalse();
        }
    }

    @Test
    void logBlobUploadDownloadDelete() throws Exception {
        Path cacheDir = tempDir.resolve("log-cache");
        byte[] log = randomBytes(300 * 1024);
        String sha256 = ClasspathPackager.sha256Hex(log);

        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(blobConfig(cacheDir, "logs"))) {
            AuthenticatedTestCluster.start(server);
            String sessionId = createSession(server);
            String url = server.baseUrl() + "/api/v1/sessions/" + sessionId + "/test-log-blobs/" + sha256;

            assignLogWorker(server,sessionId);
            HttpResponse<String> upload = logRequest(url, "PUT", HttpRequest.BodyPublishers.ofByteArray(log));
            assertThat(upload.statusCode()).as(upload.body()).isEqualTo(201);
            assertThat(DistributionJson.fromJson(upload.body(), JSON_OBJECT))
                    .containsEntry("sha256", sha256)
                    .containsEntry("sizeBytes", log.length);
            assertThat(cacheDir.resolve("test-logs").resolve(sessionId).resolve(sha256 + ".gz")).exists();
            assertThat(new BlobCacheDirectory(cacheDir).contains(sha256)).as("kept apart from the blob cache").isFalse();
            assertThat(AuthenticatedTestCluster.declare(server.baseUrl()+"/api/v1/sessions/"+sessionId+"/cache",List.of(sha256)).body())
                    .contains(sha256);

            HttpResponse<byte[]> downloaded = httpClient.send(AuthenticatedTestCluster.request(URI.create(url)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(downloaded.statusCode()).isEqualTo(200);
            assertThat(downloaded.headers().firstValue("Content-Type")).contains("application/octet-stream");
            assertThat(downloaded.body()).isEqualTo(log);

            assertThat(logRequest(url, "DELETE", HttpRequest.BodyPublishers.noBody()).statusCode()).isEqualTo(204);
            assertThat(logRequest(url, "GET", HttpRequest.BodyPublishers.noBody()).statusCode()).isEqualTo(404);
            assertThat(logRequest(url, "DELETE", HttpRequest.BodyPublishers.noBody()).statusCode())
                    .as("deleting a blob that is already gone").isEqualTo(204);

            String otherSha = "d".repeat(64);
            HttpResponse<String> mismatch = logRequest(server.baseUrl() + "/api/v1/sessions/" + sessionId
                    + "/test-log-blobs/" + otherSha, "PUT", HttpRequest.BodyPublishers.ofByteArray(log));
            assertThat(mismatch.statusCode()).isEqualTo(400);
            assertThat(logRequest(server.baseUrl() + "/api/v1/sessions/" + sessionId + "/test-log-blobs/not-a-digest",
                    "GET", HttpRequest.BodyPublishers.noBody()).statusCode()).isEqualTo(400);
            assertThat(logRequest(server.baseUrl() + "/api/v1/sessions/sess-unknown/test-log-blobs/" + sha256,
                    "PUT", HttpRequest.BodyPublishers.ofByteArray(log)).statusCode())
                    .as("no logs are stored for an unknown session").isEqualTo(403);
            assertThat(cacheDir.resolve("test-logs").resolve("sess-unknown")).doesNotExist();
            assertThat(logTempFiles(cacheDir)).isEmpty();
        }
    }

    @Test
    void logBlobsDeletedWhenSessionCompletes() throws Exception {
        Path cacheDir = tempDir.resolve("log-cleanup-cache");
        // Left by an earlier run for a session the store does not know: removed on startup.
        Path ghost = java.nio.file.Files.createDirectories(cacheDir.resolve("test-logs").resolve("sess-ghost"));
        java.nio.file.Files.writeString(ghost.resolve("e".repeat(64) + ".gz"), "old");
        byte[] log = randomBytes(64 * 1024);
        String sha256 = ClasspathPackager.sha256Hex(log);

        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(blobConfig(cacheDir, "log_cleanup"))) {
            AuthenticatedTestCluster.start(server);
            assertThat(ghost).doesNotExist();

            String completed = createSession(server);
            String aborted = createSession(server);
            for (String sessionId : List.of(completed, aborted)) {
                assignLogWorker(server,sessionId);
                HttpResponse<String> upload = logRequest(server.baseUrl() + "/api/v1/sessions/" + sessionId
                        + "/test-log-blobs/" + sha256, "PUT", HttpRequest.BodyPublishers.ofByteArray(log));
                assertThat(upload.statusCode()).as(upload.body()).isEqualTo(201);
            }

            assertThat(postJson(server.baseUrl() + "/api/v1/sessions/" + completed + "/complete",
                    new CompleteSessionRequest(0, 0, 0, 0L)).statusCode()).isEqualTo(200);
            assertThat(postJson(server.baseUrl() + "/api/v1/sessions/" + aborted + "/abort",
                    Map.of("reason", "stop")).statusCode()).isEqualTo(200);

            for (String sessionId : List.of(completed, aborted)) {
                Path sessionDir = cacheDir.resolve("test-logs").resolve(sessionId);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (java.nio.file.Files.exists(sessionDir) && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertThat(sessionDir).doesNotExist();
                assertThat(logRequest(server.baseUrl() + "/api/v1/sessions/" + sessionId + "/test-log-blobs/" + sha256,
                        "PUT", HttpRequest.BodyPublishers.ofByteArray(log)).statusCode())
                        .as("no logs are stored for a finished session").isIn(403,404);
                assertThat(sessionDir).doesNotExist();
            }
        }
    }

    @Test
    void terminalSessionsOnlyAcknowledgePreviouslyCommittedLocalReceiptsOverHttp() throws Exception {
        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(
                blobConfig(tempDir.resolve("terminal-local-receipts"), "terminal_local_receipts"))) {
            AuthenticatedTestCluster.start(server);
            for (boolean aborted : List.of(false, true)) {
                String sessionId = createSession(server);
                String sessionUrl = server.baseUrl() + "/api/v1/sessions/" + sessionId;
                String localUrl = sessionUrl + "/local-tests";
                String existingId = "0000000000000000001-" + UUID.randomUUID();
                String lateId = "0000000000000000002-" + UUID.randomUUID();
                var original = new WorkerTestEventPayload("local", sessionId, 1, "unit", "Test", "original",
                        TestOutcomeStatus.PASSED, 2L, null, null, List.of());
                var late = new WorkerTestEventPayload("local", sessionId, 1, "unit", "Test", "late",
                        TestOutcomeStatus.FAILED, 2L, "late failure", null, List.of());
                var single = new ReportLocalTestsRequest("local-host", List.of(original), existingId);
                assertThat(postJson(localUrl, single).statusCode()).isEqualTo(200);

                var finalResponse = aborted
                        ? postJson(sessionUrl + "/abort", Map.of("reason", "stop"))
                        : postJson(sessionUrl + "/complete", new CompleteSessionRequest(0, 0, 0, 0L));
                assertThat(finalResponse.statusCode()).as(finalResponse.body()).isEqualTo(200);
                var frozen = server.store().findSession(sessionId).orElseThrow();

                var duplicateSingle = postJson(localUrl, single);
                assertThat(duplicateSingle.statusCode()).isEqualTo(200);
                assertThat(duplicateSingle.body()).contains("\"recorded\":0");
                var existing = new ReportLocalTestsRequest.Delivery(existingId, original);
                var unrecorded = new ReportLocalTestsRequest.Delivery(lateId, late);
                var duplicateBatch = postJson(localUrl, ReportLocalTestsRequest.batch("local-host", List.of(existing)));
                assertThat(duplicateBatch.statusCode()).isEqualTo(200);
                assertThat(duplicateBatch.body()).contains("\"recorded\":0", "\"batchAccepted\":true");

                for (var request : List.of(new ReportLocalTestsRequest("local-host", List.of(late)),
                        new ReportLocalTestsRequest("local-host", List.of(late), lateId),
                        ReportLocalTestsRequest.batch("local-host", List.of(existing, unrecorded)))) {
                    var rejected = postJson(localUrl, request);
                    assertThat(rejected.statusCode()).as(rejected.body()).isEqualTo(409);
                    assertThat(rejected.body()).contains("Run is closed");
                }
                assertThat(server.store().listTestExecutions(sessionId))
                        .extracting(TestExecutionRecord::id).containsExactly(existingId);
                var history = new ArrayList<CoordinatorEvent>();
                server.store().replayEvents(sessionId, 0, 0, history::add);
                assertThat(history).filteredOn(event -> event.type().equals("test.event")).hasSize(1);
                assertThat(server.store().findSession(sessionId)).contains(frozen);
            }
        }
    }

    @Test
    void testLogsRestEndpoints() throws Exception {
        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(
                blobConfig(tempDir.resolve("test-logs-cache"), "test_logs"))) {
            AuthenticatedTestCluster.start(server);
            String sessionId = createSession(server);
            String logs = server.baseUrl() + "/api/v1/sessions/" + sessionId + "/test-logs";
            assertThat(logRequest(logs, "GET", HttpRequest.BodyPublishers.noBody()).body()).isEqualTo("[]");

            var output = new FailureOutput(TestOutputState.CAPTURED,
                    List.of(OutputChunk.out("hello\n"), OutputChunk.gap(10), OutputChunk.err("bye\n")), 22, 12, true);
            HttpResponse<String> reported = postJson(server.baseUrl() + "/api/v1/sessions/" + sessionId + "/local-tests",
                    new ReportLocalTestsRequest("maven-host", List.of(new WorkerTestEventPayload("local", sessionId, 1,
                            "org.example.LocalIT#fails", "org.example.LocalIT", "fails", TestOutcomeStatus.FAILED, 5L,
                            "boom", null, List.of(), "uid", null, output))));
            assertThat(reported.statusCode()).as(reported.body()).isEqualTo(200);

            HttpResponse<String> list = logRequest(logs, "GET", HttpRequest.BodyPublishers.noBody());
            assertThat(list.statusCode()).as(list.body()).isEqualTo(200);
            List<Map<String, Object>> summaries = DistributionJson.fromJson(list.body(), JSON_ARRAY);
            assertThat(summaries).singleElement().satisfies(summary -> assertThat(summary)
                    .containsOnlyKeys("executionId", "state", "totalBytes", "keptBytes", "truncated")
                    .containsEntry("state", "CAPTURED").containsEntry("totalBytes", 22)
                    .containsEntry("keptBytes", 12).containsEntry("truncated", true));
            String executionId = (String) summaries.getFirst().get("executionId");

            HttpResponse<String> detail = logRequest(logs + "/" + executionId, "GET", HttpRequest.BodyPublishers.noBody());
            assertThat(detail.statusCode()).as(detail.body()).isEqualTo(200);
            Map<String, Object> record = DistributionJson.fromJson(detail.body(), JSON_OBJECT);
            assertThat(record).containsEntry("executionId", executionId)
                    .containsEntry("reportFile", "TEST-org.example.LocalIT.xml");
            assertThat(record.get("chunks")).isEqualTo(List.of(
                    Map.of("stream", "OUT", "text", "hello\n"),
                    Map.of("stream", "GAP", "droppedBytes", 10),
                    Map.of("stream", "ERR", "text", "bye\n")));

            HttpResponse<String> missing = logRequest(logs + "/unknown", "GET", HttpRequest.BodyPublishers.noBody());
            assertThat(missing.statusCode()).isEqualTo(404);
            assertThat(DistributionJson.fromJson(missing.body(), JSON_OBJECT)).containsKey("error");
            assertThat(logRequest(server.baseUrl() + "/api/v1/sessions/sess-unknown/test-logs", "GET",
                    HttpRequest.BodyPublishers.noBody()).body()).isEqualTo("[]");

            HttpResponse<String> sessionDetail = logRequest(server.baseUrl() + "/api/v1/sessions/" + sessionId, "GET",
                    HttpRequest.BodyPublishers.noBody());
            assertThat(sessionDetail.body()).doesNotContain("hello").doesNotContain("\"output\"");
        }
    }

    @Test
    void failedEventWithFullOutputPassesWebSocket() throws Exception {
        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(
                blobConfig(tempDir.resolve("full-output-cache"), "full_output"))) {
            AuthenticatedTestCluster.start(server);
            BuildSessionResponse session = DistributionJson.fromJson(postJson(server.baseUrl() + "/api/v1/sessions",
                    new CreateSessionRequest("citrus", "main", "abc", List.of(), 1, 1)).body(), BuildSessionResponse.class);
            WorkUnitSpec unit = new WorkUnitSpec("org.example.NoisyIT", "org.example.NoisyIT", null, null, Map.of(), 1_000L);
            ArtifactRef artifact = AuthenticatedTestCluster.artifact(128);
            assertThat(postJson(server.baseUrl() + "/api/v1/sessions/" + session.sessionId() + "/work",
                    withRunner(TestWork.submission("sub-1", "citrus-http", List.of(artifact), Map.of(), List.of(unit), 1, 0)))
                    .statusCode()).isEqualTo(200);

            WsCollector collector = new WsCollector();
            WebSocket ws = connectWorker(server.wsUrl(), collector, new WorkerRegisterPayload("worker-noisy", "host", Map.of()));
            try {
                assertThat(collector.nextMessage().type()).isEqualTo(WorkerWsMessage.WORKER_REGISTERED);
                PartitionAssignPayload assign = DistributionJson.convert(collector.nextMessage().payload(), PartitionAssignPayload.class);
                sendWs(ws, WorkerWsMessage.PARTITION_STARTED, Map.of("partitionId", assign.partitionId(), "sessionId", session.sessionId()));

                // 64 KiB of output (first 32 KiB + last 32 KiB) of control characters that JSON-escape to six bytes each,
                // so the message is well above the default 64 KiB frame and 256 KiB message limits.
                String half = "\u0001".repeat(32 * 1024);
                var output = new FailureOutput(TestOutputState.CAPTURED,
                        List.of(OutputChunk.out(half), OutputChunk.gap(1_000), OutputChunk.err(half)),
                        64 * 1024 + 1_000, 64 * 1024, true);
                @SuppressWarnings("unchecked")
                Map<String, Object> event = DistributionJson.convert(new WorkerTestEventPayload(assign.partitionId(),
                        session.sessionId(), assign.attempt(), unit.key(), unit.className(), "noisy",
                        TestOutcomeStatus.FAILED, 10L, "boom", null, List.of(), "uid", null, output), Map.class);
                String deliveryId = "0000000000000000001-" + java.util.UUID.randomUUID();
                Map<String, Object> payload = Map.of(WorkerWsMessage.DELIVERY_ID, deliveryId, "events", List.of(event));
                assertThat(DistributionJson.toJson(new WorkerWsMessage(WorkerWsMessage.TEST_EVENTS, payload)).length())
                        .isGreaterThan(262_144);
                sendWs(ws, WorkerWsMessage.TEST_EVENTS, payload);

                WorkerWsMessage ack = collector.nextMessage();
                assertThat(ack.type()).isEqualTo(WorkerWsMessage.RESULT_ACK);
                assertThat(ack.payload()).containsEntry(WorkerWsMessage.DELIVERY_ID, deliveryId);
                assertThat(collector.closeCode).isNotDone();

                HttpResponse<String> logs = logRequest(server.baseUrl() + "/api/v1/sessions/" + session.sessionId()
                        + "/test-logs", "GET", HttpRequest.BodyPublishers.noBody());
                assertThat(logs.statusCode()).as(logs.body()).isEqualTo(200);
                List<Map<String, Object>> summaries = DistributionJson.fromJson(logs.body(), JSON_ARRAY);
                assertThat(summaries).singleElement().satisfies(summary ->
                        assertThat(summary).containsEntry("keptBytes", 64 * 1024));
            } finally {
                ws.abort();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"status, FUTURE_STATUS, true", "status, FUTURE_STATUS, false", "durationMs, soon, true", "durationMs, soon, false"})
    void anUnreadableTestEventFailsThePartitionAndKeepsItsNeighbours(String field, String value, boolean batch) throws Exception {
        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(
                blobConfig(tempDir.resolve("unreadable-cache"), "unreadable"))) {
            AuthenticatedTestCluster.start(server);
            String session = createSession(server);
            WorkUnitSpec unit = new WorkUnitSpec("org.example.LaterIT", "org.example.LaterIT", null, null, Map.of(), 1_000L);
            assertThat(postJson(server.baseUrl() + "/api/v1/sessions/" + session + "/work",
                    withRunner(TestWork.submission("sub-1", "module", List.of(AuthenticatedTestCluster.artifact(128)), Map.of(), List.of(unit), 1, 0)))
                    .statusCode()).isEqualTo(200);
            WsCollector collector = new WsCollector();
            WebSocket ws = connectWorker(server.wsUrl(), collector, new WorkerRegisterPayload("worker-later", "host", Map.of()));
            try {
                assertThat(collector.nextMessage().type()).isEqualTo(WorkerWsMessage.WORKER_REGISTERED);
                PartitionAssignPayload assign = DistributionJson.convert(collector.nextMessage().payload(), PartitionAssignPayload.class);
                Map<String, Object> unreadable = eventOf(assign, "unreadable", TestOutcomeStatus.PASSED);
                unreadable.put(field, value);
                String delivery = "0000000000000000001-" + java.util.UUID.randomUUID();
                if (batch) {
                    sendWs(ws, WorkerWsMessage.TEST_EVENTS, Map.of(WorkerWsMessage.DELIVERY_ID, delivery, "events", List.of(
                            eventOf(assign, "passes", TestOutcomeStatus.PASSED), unreadable, eventOf(assign, "fails", TestOutcomeStatus.FAILED))));
                } else {
                    unreadable.put(WorkerWsMessage.DELIVERY_ID, delivery);
                    sendWs(ws, WorkerWsMessage.TEST_EVENT, unreadable);
                }
                WorkerWsMessage ack = collector.nextMessage();
                assertThat(ack.type()).isEqualTo(WorkerWsMessage.RESULT_ACK);
                assertThat(ack.payload()).containsEntry(WorkerWsMessage.DELIVERY_ID, delivery);

                String completion = "0000000000000000002-" + java.util.UUID.randomUUID();
                sendWs(ws, WorkerWsMessage.PARTITION_COMPLETED, Map.of("partitionId", assign.partitionId(), "sessionId", session,
                        "attempt", assign.attempt(), "success", true, WorkerWsMessage.DELIVERY_ID, completion));
                assertThat(collector.nextMessage().payload()).containsEntry(WorkerWsMessage.DELIVERY_ID, completion);

                SessionDetailResponse detail = DistributionJson.fromJson(logRequest(server.baseUrl() + "/api/v1/sessions/" + session,
                        "GET", HttpRequest.BodyPublishers.noBody()).body(), SessionDetailResponse.class);
                assertThat(detail.partitions()).singleElement().satisfies(partition -> {
                    assertThat(partition.state()).isEqualTo(PartitionState.FAILED);
                    assertThat(partition.errorMessage()).isEqualTo("The test runner reported a result that the coordinator cannot read.");
                });
                assertThat(detail.tests().stream().map(test -> test.testName() + " " + test.status()))
                        .containsExactlyInAnyOrder(batch ? new String[] {"passes PASSED", "fails FAILED"} : new String[0]);
            } finally {
                ws.abort();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> eventOf(PartitionAssignPayload assign, String test, TestOutcomeStatus status) {
        return DistributionJson.convert(new WorkerTestEventPayload(assign.partitionId(), assign.sessionId(), assign.attempt(),
                "org.example.LaterIT", "org.example.LaterIT", test, status, 10L, null, null, List.of()), Map.class);
    }

    private String createSession(DistributionCoordinatorServer server) throws Exception {
        HttpResponse<String> created = postJson(server.baseUrl() + "/api/v1/sessions",
                new CreateSessionRequest("citrus", "main", "abc", List.of(), 1, 0));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        return DistributionJson.fromJson(created.body(), BuildSessionResponse.class).sessionId();
    }

    private final Map<String,String> logWorkers = new java.util.HashMap<>();

    private void assignLogWorker(DistributionCoordinatorServer server,String run) throws Exception {
        var collector = new WsCollector();
        var ws = connectWorker(server.wsUrl(),collector,new WorkerRegisterPayload(run, "host",Map.of()));
        var ack = collector.nextMessage();
        logWorkers.put(run, (String)ack.payload().get("connectionCredential"));
        var unit = new WorkUnitSpec("logs","logs",null,null,Map.of(),1000);
        server.coordinator().submitWork(run,withRunner(TestWork.submission("logs","logs",List.of(),Map.of(),List.of(unit),1,0)));
        assertThat(collector.nextMessage().type()).isEqualTo(WorkerWsMessage.PARTITION_ASSIGN);
    }

    private HttpResponse<String> logRequest(String url, String method, HttpRequest.BodyPublisher body) throws Exception {
        URI uri = URI.create(url);
        var request = AuthenticatedTestCluster.request(uri);
        if (method.equals("PUT")) {
            String run = uri.getPath().split("/")[4];
            String credential = logWorkers.getOrDefault(run,logWorkers.values().iterator().next());
            request = HttpRequest.newBuilder(uri).header("Authorization","Bearer "+credential);
        }
        return httpClient.send(request
                        .version(HttpClient.Version.HTTP_1_1)
                        .timeout(Duration.ofSeconds(30))
                        .method(method, body)
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static List<Path> logTempFiles(Path cacheDir) throws java.io.IOException {
        Path root = cacheDir.resolve("test-logs");
        if (!java.nio.file.Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> files = java.nio.file.Files.walk(root)) {
            return files.filter(p -> p.getFileName().toString().endsWith(".tmp")).toList();
        }
    }

    private DistributionCoordinatorConfig blobConfig(Path cacheDir, String name) {
        return AuthenticatedTestCluster.configuration()
                .port(0)
                .cacheDir(cacheDir)
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build();
    }

    private HttpResponse<String> putBlob(DistributionCoordinatorServer server, String sha256,
                                         HttpRequest.BodyPublisher body) throws Exception {
        String cache = server.baseUrl()+"/api/v1/sessions/"+createSession(server)+"/cache";
        assertThat(AuthenticatedTestCluster.declare(cache,List.of(sha256)).statusCode()).isEqualTo(200);
        return httpClient.send(
                AuthenticatedTestCluster.ci(URI.create(cache+"/blobs/"+sha256))
                        .version(HttpClient.Version.HTTP_1_1)
                        .timeout(Duration.ofSeconds(30))
                        .PUT(body)
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        new java.util.Random(size).nextBytes(bytes);
        return bytes;
    }

    private static List<Path> tempFiles(Path cacheDir) throws java.io.IOException {
        Path tmp = cacheDir.resolve("tmp");
        if (!java.nio.file.Files.isDirectory(tmp)) {
            return List.of();
        }
        try (Stream<Path> files = java.nio.file.Files.list(tmp)) {
            return files.toList();
        }
    }

    @Test
    void shouldDispatchPartitionsMatchCapabilitiesRequeueOnDisconnectAndReplaySse() throws Exception {
        DistributionCoordinatorConfig config = AuthenticatedTestCluster.configuration()
                .port(0)
                .cacheDir(tempDir.resolve("dispatch-cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build();

        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(config)) {
            AuthenticatedTestCluster.start(server);

            HttpResponse<String> createdResp = postJson(
                    server.baseUrl() + "/api/v1/sessions",
                    new CreateSessionRequest("citrus", "feature/dist", "abc1234", List.of("pom.xml"), 2, 1));
            assertThat(createdResp.statusCode()).isEqualTo(201);
            BuildSessionResponse session = DistributionJson.fromJson(createdResp.body(), BuildSessionResponse.class);

            WorkUnitSpec dockerUnit = new WorkUnitSpec(
                    "org.example.DockerIT",
                    "org.example.DockerIT",
                    null,
                    null,
                    Map.of("docker", "true"),
                    2_000L);
            ArtifactRef artifact = AuthenticatedTestCluster.artifact(128);

            SubmitWorkRequest submitReq = withRunner(TestWork.submission(
                    "sub-1",
                    "citrus-http",
                    List.of(artifact),
                    Map.of("env", "ci"),
                    List.of(dockerUnit),
                    1,
                    0));
            HttpResponse<String> submitResp = postJson(
                    server.baseUrl() + "/api/v1/sessions/" + session.sessionId() + "/work",
                    submitReq);
            assertThat(submitResp.statusCode()).isEqualTo(200);
            SubmitWorkResponse submitBody = DistributionJson.fromJson(submitResp.body(), SubmitWorkResponse.class);
            assertThat(submitBody.partitionsCreated()).isEqualTo(1);

            // Idempotent submission check
            HttpResponse<String> duplicateSubmit = postJson(
                    server.baseUrl() + "/api/v1/sessions/" + session.sessionId() + "/work",
                    submitReq);
            SubmitWorkResponse dupBody = DistributionJson.fromJson(duplicateSubmit.body(), SubmitWorkResponse.class);
            assertThat(dupBody.partitionIds()).isEqualTo(submitBody.partitionIds());

            // Connect non-docker worker: should NOT receive docker=true partition
            WsCollector nonDockerCollector = new WsCollector();
            WebSocket nonDockerWs = connectWorker(server.wsUrl(), nonDockerCollector,
                    new WorkerRegisterPayload("worker-nodocker", "host-a", Map.of("docker", "false")));
            WorkerWsMessage regAckA = nonDockerCollector.nextMessage();
            assertThat(regAckA.type()).isEqualTo(WorkerWsMessage.WORKER_REGISTERED);
            assertThat(nonDockerCollector.pollMessage(200)).isNull();

            // Connect docker worker-1: receives partition, then abruptly disconnects mid-partition!
            WsCollector dockerCollector1 = new WsCollector();
            WebSocket dockerWs1 = connectWorker(server.wsUrl(), dockerCollector1,
                    new WorkerRegisterPayload("worker-docker-1", "host-b", Map.of("docker", "true")));
            assertThat(dockerCollector1.nextMessage().type()).isEqualTo(WorkerWsMessage.WORKER_REGISTERED);
            WorkerWsMessage assign1 = dockerCollector1.nextMessage();
            assertThat(assign1.type()).isEqualTo(WorkerWsMessage.PARTITION_ASSIGN);
            PartitionAssignPayload assignPayload1 = DistributionJson.convert(assign1.payload(), PartitionAssignPayload.class);
            assertThat(assignPayload1.attempt()).isEqualTo(1);

            // Abruptly close worker-docker-1 without completing partition
            dockerWs1.abort();

            // Connect docker worker-2: receives requeued partition with attempt=2 and completes it!
            WsCollector dockerCollector2 = new WsCollector();
            WebSocket dockerWs2 = connectWorker(server.wsUrl(), dockerCollector2,
                    new WorkerRegisterPayload("worker-docker-2", "host-c", Map.of("docker", "true")));
            assertThat(dockerCollector2.nextMessage().type()).isEqualTo(WorkerWsMessage.WORKER_REGISTERED);
            WorkerWsMessage assign2 = dockerCollector2.nextMessage();
            assertThat(assign2.type()).isEqualTo(WorkerWsMessage.PARTITION_ASSIGN);
            PartitionAssignPayload assignPayload2 = DistributionJson.convert(assign2.payload(), PartitionAssignPayload.class);
            assertThat(assignPayload2.partitionId()).isEqualTo(assignPayload1.partitionId());
            assertThat(assignPayload2.attempt()).isEqualTo(2);

            sendWs(dockerWs2, WorkerWsMessage.PARTITION_STARTED, Map.of(
                    "partitionId", assignPayload2.partitionId(),
                    "sessionId", session.sessionId()));

            @SuppressWarnings("unchecked")
            Map<String, Object> testEventMap = DistributionJson.convert(new WorkerTestEventPayload(
                    assignPayload2.partitionId(),
                    session.sessionId(),
                    2,
                    dockerUnit.key(),
                    dockerUnit.className(),
                    "shouldRunInDocker",
                    TestOutcomeStatus.PASSED,
                    420L,
                    null,
                    null,
                    List.of("httpClient")), Map.class);
            sendWs(dockerWs2, WorkerWsMessage.TEST_EVENT, testEventMap);

            @SuppressWarnings("unchecked")
            Map<String, Object> doneMap = DistributionJson.convert(
                    new PartitionCompletedPayload(assignPayload2.partitionId(), session.sessionId(),
                            assignPayload2.attempt(), true, null, List.of()),
                    Map.class);
            sendWs(dockerWs2, WorkerWsMessage.PARTITION_COMPLETED, doneMap);

            // Worker messages and REST calls no longer share one queue, so wait until the worker's messages are applied.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!workerMessagesApplied(server, session.sessionId()) && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertThat(workerMessagesApplied(server, session.sessionId()))
                    .as("worker messages (partition 2 COMPLETED) applied within 10s").isTrue();

            HttpResponse<String> completeResp = postJson(
                    server.baseUrl() + "/api/v1/sessions/" + session.sessionId() + "/complete",
                    new CompleteSessionRequest(1, 0, 0, 100L));
            assertThat(completeResp.statusCode()).isEqualTo(200);

            HttpResponse<String> detailResp = httpClient.send(
                    AuthenticatedTestCluster.request(URI.create(server.baseUrl() + "/api/v1/sessions/" + session.sessionId()))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            SessionDetailResponse detail = DistributionJson.fromJson(detailResp.body(), SessionDetailResponse.class);
            assertThat(detail.session().status()).isEqualTo(SessionStatus.PASSED);
            assertThat(detail.session().passedTests()).isEqualTo(2);
            assertThat(detail.partitions()).hasSize(2);
            assertThat(detail.partitions().get(0).attempt()).isEqualTo(1);
            assertThat(detail.partitions().get(0).state()).isEqualTo(PartitionState.LOST);
            assertThat(detail.partitions().get(0).workerId()).isEqualTo("worker-docker-1");
            assertThat(detail.partitions().get(1).attempt()).isEqualTo(2);
            assertThat(detail.partitions().get(1).state()).isEqualTo(PartitionState.COMPLETED);
            assertThat(detail.partitions().get(1).workerId()).isEqualTo("worker-docker-2");

            // Replay SSE history from sequence 0 (completed session closes SSE stream cleanly after replay)
            HttpResponse<String> sseReplay = httpClient.send(
                    AuthenticatedTestCluster.request(URI.create(server.baseUrl() + "/api/v1/sessions/" + session.sessionId() + "/events?afterSeq=0"))
                            .timeout(Duration.ofSeconds(5))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(sseReplay.statusCode()).isEqualTo(200);
            assertThat(sseReplay.body())
                    .contains("event: partition.requeued")
                    .contains("event: test.event")
                    .contains("event: partition.completed")
                    .contains("event: session.completed");

            nonDockerWs.sendClose(WebSocket.NORMAL_CLOSURE, "bye").join();
            dockerWs2.sendClose(WebSocket.NORMAL_CLOSURE, "bye").join();
        }
    }

    @Test
    void shouldRejectConflictingCapabilitiesForSharedOutputsWithBadRequest() throws Exception {
        DistributionCoordinatorConfig config = AuthenticatedTestCluster.configuration()
                .port(0)
                .cacheDir(tempDir.resolve("single-cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build();

        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(config)) {
            AuthenticatedTestCluster.start(server);
            BuildSessionResponse session = DistributionJson.fromJson(postJson(server.baseUrl() + "/api/v1/sessions",
                    new CreateSessionRequest("citrus", "main", "abc", List.of(), 0, 1)).body(), BuildSessionResponse.class);

            SubmitWorkRequest conflicting = withRunner(new SubmitWorkRequest("sub-single", "citrus-http", List.of(), Map.of(),
                    List.of(new WorkUnitSpec("u1", "pkg.A", "m", null, Map.of("os", "linux"), 0L),
                            new WorkUnitSpec("u2", "pkg.B", "m", null, Map.of("os", "windows"), 0L)),
                    0, 0, List.of(), List.of("target/shared"), false, PartitionPolicy.LPT, "", null, 0, null));
            HttpResponse<String> response = postJson(
                    server.baseUrl() + "/api/v1/sessions/" + session.sessionId() + "/work", conflicting);

            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(response.body()).contains("\"error\"").contains("os");
        }
    }

    @Test
    void submissionWithRunnerFileOfAnotherCallerIsRefused() throws Exception {
        try (var server = new DistributionCoordinatorServer(blobConfig(tempDir.resolve("runner-staging-cache"), "runner-staging"))) {
            AuthenticatedTestCluster.start(server);
            String caller = AuthenticatedTestCluster.forUri(URI.create(server.baseUrl())).bearer;
            String otherCaller = anotherCaller(server);
            byte[] content = randomBytes(64);
            ArtifactRef file = jar("runner.jar", content);
            stage(server, otherCaller, createSession(server, otherCaller), content);
            String sessionId = createSession(server, caller);
            byte[] ownContent = randomBytes(65);
            ArtifactRef own = jar("own.jar", ownContent);
            stage(server, caller, sessionId, ownContent);

            HttpResponse<String> classpath = submit(server, caller, sessionId, work("classpath", List.of(file), new RunnerBundle(1, List.of(own), List.of())));
            HttpResponse<String> artifact = submit(server, caller, sessionId,
                    work("artifact", List.of(), new RunnerBundle(1, List.of(file), List.of())));
            HttpResponse<String> library = submit(server, caller, sessionId,
                    work("library", List.of(), new RunnerBundle(1, List.of(own), List.of(file))));

            assertThat(classpath.statusCode()).as(classpath.body()).isEqualTo(409);
            assertThat(artifact.statusCode()).as(artifact.body()).isEqualTo(classpath.statusCode());
            assertThat(library.statusCode()).as(library.body()).isEqualTo(classpath.statusCode());
            assertThat(server.store().listPartitions(sessionId)).isEmpty();

            stage(server, caller, sessionId, content);
            HttpResponse<String> staged = submit(server, caller, sessionId,
                    work("staged", List.of(), new RunnerBundle(1, List.of(file), List.of(file))));
            assertThat(staged.statusCode()).as(staged.body()).isEqualTo(200);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "{}", "{\"contract\":1}", "{\"contract\":1,\"artifacts\":[]}",
            "{\"contract\":0,\"artifacts\":[%s]}", "{\"contract\":-1,\"artifacts\":[%s]}"})
    void workWithoutAUsableTestRunnerIsRefused(String runner) throws Exception {
        try (var server = new DistributionCoordinatorServer(blobConfig(tempDir.resolve("no-runner-cache"), "no-runner"))) {
            AuthenticatedTestCluster.start(server);
            String caller = AuthenticatedTestCluster.forUri(URI.create(server.baseUrl())).bearer;
            String sessionId = createSession(server, caller);
            byte[] content = randomBytes(64);
            stage(server, caller, sessionId, content);
            Map<String, Object> request = new java.util.HashMap<>(DistributionJson.fromJson(
                    DistributionJson.toJson(work("no-runner", List.of(), null)), JSON_OBJECT));
            request.put("runner", DistributionJson.mapper().readTree(
                    runner.formatted(DistributionJson.toJson(jar("runner.jar", content)))));

            HttpResponse<String> response = submit(server, caller, sessionId, request);

            assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
            assertThat(DistributionJson.fromJson(response.body(), JSON_OBJECT)).containsEntry("error",
                    "This submission names no test runner. Upgrade Test Distribution in the build.");
            assertThat(server.store().listPartitions(sessionId)).isEmpty();
        }
    }

    @Test
    void submissionWithoutWorkNeedsNoTestRunner() throws Exception {
        try (var server = new DistributionCoordinatorServer(blobConfig(tempDir.resolve("no-work-cache"), "no-work"))) {
            AuthenticatedTestCluster.start(server);
            String caller = AuthenticatedTestCluster.forUri(URI.create(server.baseUrl())).bearer;

            HttpResponse<String> response = submit(server, caller, createSession(server, caller),
                    TestWork.submission("no-work", "module", List.of(), Map.of(), List.of(), 0, 0));

            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        }
    }

    @Test
    void workerMayDownloadTheRunnerOfItsPartitionOnly() throws Exception {
        try (var server = new DistributionCoordinatorServer(blobConfig(tempDir.resolve("runner-download-cache"), "runner-download"))) {
            AuthenticatedTestCluster.start(server);
            String caller = AuthenticatedTestCluster.forUri(URI.create(server.baseUrl())).bearer;
            byte[] ownArtifact = randomBytes(64);
            byte[] ownLibrary = randomBytes(65);
            byte[] otherArtifact = randomBytes(66);
            byte[] otherLibrary = randomBytes(67);

            WsCollector own = new WsCollector();
            WebSocket ownSocket = connectWorker(server.wsUrl(), own, new WorkerRegisterPayload("runner-own", "host", Map.of()));
            String ownCredential = (String) own.nextMessage().payload().get("connectionCredential");
            submitWithRunner(server, caller, ownArtifact, ownLibrary);
            PartitionAssignPayload assignment = nextAssignment(own);

            WsCollector other = new WsCollector();
            connectWorker(server.wsUrl(), other, new WorkerRegisterPayload("runner-other", "host", Map.of()));
            String otherCredential = (String) other.nextMessage().payload().get("connectionCredential");
            submitWithRunner(server, caller, otherArtifact, otherLibrary);
            nextAssignment(other);

            for (byte[] content : List.of(ownArtifact, ownLibrary)) {
                HttpResponse<byte[]> allowed = download(server, ownCredential, content);
                assertThat(allowed.statusCode()).isEqualTo(200);
                assertThat(allowed.body()).isEqualTo(content);
                assertThat(download(server, otherCredential, content).statusCode()).isEqualTo(403);
            }
            for (byte[] content : List.of(otherArtifact, otherLibrary)) {
                assertThat(download(server, otherCredential, content).statusCode()).isEqualTo(200);
                assertThat(download(server, ownCredential, content).statusCode()).isEqualTo(403);
            }

            sendWs(ownSocket, WorkerWsMessage.PARTITION_COMPLETED, DistributionJson.fromJson(DistributionJson.toJson(
                    new PartitionCompletedPayload(assignment.partitionId(), assignment.sessionId(), assignment.attempt(),
                            true, null, List.of())), JSON_OBJECT));
            awaitPartitionState(server, assignment.sessionId(), PartitionState.COMPLETED);
            assertThat(download(server, ownCredential, ownArtifact).statusCode())
                    .as("the worker no longer holds the partition").isEqualTo(403);
        }
    }

    private void submitWithRunner(DistributionCoordinatorServer server, String bearer, byte[] artifact, byte[] library)
            throws Exception {
        String sessionId = createSession(server, bearer);
        stage(server, bearer, sessionId, artifact);
        stage(server, bearer, sessionId, library);
        HttpResponse<String> response = submit(server, bearer, sessionId, work("runner", List.of(),
                new RunnerBundle(1, List.of(jar("runner.jar", artifact)), List.of(jar("library.jar", library)))));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    }

    private static PartitionAssignPayload nextAssignment(WsCollector worker) throws InterruptedException {
        WorkerWsMessage message = worker.nextMessage();
        assertThat(message.type()).isEqualTo(WorkerWsMessage.PARTITION_ASSIGN);
        return DistributionJson.convert(message.payload(), PartitionAssignPayload.class);
    }

    private static void awaitPartitionState(DistributionCoordinatorServer server, String sessionId, PartitionState state)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (server.store().listPartitions(sessionId).getLast().state() != state && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(server.store().listPartitions(sessionId).getLast().state()).isEqualTo(state);
    }

    private HttpResponse<byte[]> download(DistributionCoordinatorServer server, String credential, byte[] content) throws Exception {
        return httpClient.send(HttpRequest.newBuilder(URI.create(server.baseUrl() + "/api/v1/cache/blobs/"
                        + ClasspathPackager.sha256Hex(content))).header("Authorization", "Bearer " + credential).build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private static ArtifactRef jar(String name, byte[] content) {
        return new ArtifactRef(name, ClasspathPackager.sha256Hex(content), ArtifactKind.JAR, content.length);
    }

    private static SubmitWorkRequest work(String submissionId, List<ArtifactRef> classpath, RunnerBundle runner) {
        return new SubmitWorkRequest(submissionId, "module", classpath, Map.of(),
                List.of(new WorkUnitSpec("probe", "Probe", null, null, Map.of(), 1L)), 0, 0, List.of(), List.of(), false,
                PartitionPolicy.LPT, "", null, 0, runner);
    }

    /** The access token of a second API credential, which owns its own sessions and staged files. */
    private String anotherCaller(DistributionCoordinatorServer server) throws Exception {
        var created = DistributionJson.mapper().readTree(postJson(server.baseUrl() + "/api/account/api-credentials",
                Map.of("name", "Other build", "scopeMode", "INHERIT_USER")).body());
        String basic = java.util.Base64.getEncoder().encodeToString((created.get("clientId").asString() + ":"
                + created.get("clientSecret").asString()).getBytes(StandardCharsets.UTF_8));
        HttpResponse<String> token = httpClient.send(HttpRequest.newBuilder(URI.create(server.baseUrl() + "/token"))
                .header("Authorization", "Basic " + basic).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials")).build(),
                HttpResponse.BodyHandlers.ofString());
        return DistributionJson.mapper().readTree(token.body()).get("access_token").asString();
    }

    private String createSession(DistributionCoordinatorServer server, String bearer) throws Exception {
        HttpResponse<String> created = postAs(bearer, server.baseUrl() + "/api/v1/sessions",
                new CreateSessionRequest("citrus", "main", "abc", List.of(), 1, 1));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        return DistributionJson.fromJson(created.body(), BuildSessionResponse.class).sessionId();
    }

    private void stage(DistributionCoordinatorServer server, String bearer, String sessionId, byte[] content) throws Exception {
        String cache = server.baseUrl() + "/api/v1/sessions/" + sessionId + "/cache";
        String sha256 = ClasspathPackager.sha256Hex(content);
        assertThat(postAs(bearer, cache + "/missing", new MissingDigestsRequest(List.of(sha256))).statusCode()).isEqualTo(200);
        assertThat(httpClient.send(HttpRequest.newBuilder(URI.create(cache + "/blobs/" + sha256))
                .header("Authorization", "Bearer " + bearer).PUT(HttpRequest.BodyPublishers.ofByteArray(content)).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode()).isBetween(200, 201);
    }

    private HttpResponse<String> submit(DistributionCoordinatorServer server, String bearer, String sessionId, Object work)
            throws Exception {
        return postAs(bearer, server.baseUrl() + "/api/v1/sessions/" + sessionId + "/work", work);
    }

    private HttpResponse<String> postAs(String bearer, String url, Object body) throws Exception {
        return httpClient.send(HttpRequest.newBuilder(URI.create(url)).header("Authorization", "Bearer " + bearer)
                .header("Content-Type", "application/json")
                .header(ProtocolVersion.PROTOCOL_HEADER, Integer.toString(ProtocolVersion.CURRENT))
                .POST(HttpRequest.BodyPublishers.ofString(DistributionJson.toJson(body))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void shouldDeduplicateWorkSubmissionAcrossCoordinatorRestart() throws Exception {
        String jdbcUrl = PostgresTestDatabase.newDatabaseUrl();
        Path sharedCache = tempDir.resolve("restart-cache");

        WorkUnitSpec unit = new WorkUnitSpec(
                "org.example.RestartIT#shouldRunOnce",
                "org.example.RestartIT",
                "shouldRunOnce",
                null,
                Map.of(),
                1_000L);
        ArtifactRef artifact = AuthenticatedTestCluster.artifact(256);
        SubmitWorkRequest submitReq = withRunner(TestWork.submission(
                "sub-restart-1",
                "citrus-http",
                List.of(artifact),
                Map.of("env", "ci"),
                List.of(unit),
                1,
                0));

        String sessionId;
        SubmitWorkResponse firstSubmit;

        DistributionCoordinatorConfig config1 = AuthenticatedTestCluster.configuration()
                .port(0)
                .cacheDir(sharedCache)
                .jdbcUrl(jdbcUrl)
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build();
        try (DistributionCoordinatorServer server1 = new DistributionCoordinatorServer(config1)) {
            AuthenticatedTestCluster.start(server1);

            HttpResponse<String> createdResp = postJson(
                    server1.baseUrl() + "/api/v1/sessions",
                    new CreateSessionRequest("citrus", "main", "def5678", List.of("pom.xml"), 2, 1));
            assertThat(createdResp.statusCode()).isEqualTo(201);
            BuildSessionResponse session = DistributionJson.fromJson(createdResp.body(), BuildSessionResponse.class);
            sessionId = session.sessionId();

            HttpResponse<String> submitResp1 = postJson(
                    server1.baseUrl() + "/api/v1/sessions/" + sessionId + "/work",
                    submitReq);
            assertThat(submitResp1.statusCode()).isEqualTo(200);
            firstSubmit = DistributionJson.fromJson(submitResp1.body(), SubmitWorkResponse.class);
            assertThat(firstSubmit.partitionIds()).hasSize(1);
        }

        DistributionCoordinatorConfig config2 = AuthenticatedTestCluster.configuration()
                .port(0)
                .cacheDir(sharedCache)
                .jdbcUrl(jdbcUrl)
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build();
        try (DistributionCoordinatorServer server2 = new DistributionCoordinatorServer(config2)) {
            AuthenticatedTestCluster.start(server2);

            HttpResponse<String> submitResp2 = postJson(
                    server2.baseUrl() + "/api/v1/sessions/" + sessionId + "/work",
                    submitReq);
            assertThat(submitResp2.statusCode()).isEqualTo(200);
            SubmitWorkResponse secondSubmit = DistributionJson.fromJson(submitResp2.body(), SubmitWorkResponse.class);
            assertThat(secondSubmit.partitionIds()).isEqualTo(firstSubmit.partitionIds());

            HttpResponse<String> detailResp = httpClient.send(
                    AuthenticatedTestCluster.request(URI.create(server2.baseUrl() + "/api/v1/sessions/" + sessionId))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(detailResp.statusCode()).isEqualTo(200);
            SessionDetailResponse detail = DistributionJson.fromJson(detailResp.body(), SessionDetailResponse.class);
            assertThat(detail.partitions()).hasSize(1);
        }
    }

    @Test
    void shouldSupportLocalTestsReportingHistoryFieldsAndAbortEndpointOverHttp() throws Exception {
        DistributionCoordinatorConfig config = AuthenticatedTestCluster.configuration()
                .port(0)
                .cacheDir(tempDir.resolve("abort-cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build();

        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(config)) {
            AuthenticatedTestCluster.start(server);

            BuildSessionResponse session = DistributionJson.fromJson(postJson(
                    server.baseUrl() + "/api/v1/sessions",
                    new CreateSessionRequest("citrus", "feature/ui", "1234567", List.of("README.md"), 4, 1)).body(),
                    BuildSessionResponse.class);

            HttpResponse<String> localResp = postJson(
                    server.baseUrl() + "/api/v1/sessions/" + session.sessionId() + "/local-tests",
                    new ReportLocalTestsRequest("maven-host", List.of(
                            new WorkerTestEventPayload("local", session.sessionId(), 1,
                                    "org.example.LocalIT#shouldVerifyLocal", "org.example.LocalIT", "shouldVerifyLocal",
                                    TestOutcomeStatus.PASSED, 180L, null, null, List.of("localEndpoint")))));
            assertThat(localResp.statusCode()).isEqualTo(200);
            assertThat(localResp.body()).contains("\"recorded\":1");

            HttpResponse<String> historyResp = httpClient.send(
                    AuthenticatedTestCluster.request(URI.create(server.baseUrl() + "/api/v1/tests/history?limit=10")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(historyResp.statusCode()).isEqualTo(200);
            TestHistorySummary[] history = DistributionJson.fromJson(historyResp.body(), TestHistorySummary[].class);
            assertThat(history).hasSize(1);
            assertThat(history[0].passedRuns()).isEqualTo(1);
            assertThat(history[0].maxDurationMs()).isEqualTo(180L);
            assertThat(history[0].lastStatus()).isEqualTo(TestOutcomeStatus.PASSED);

            HttpResponse<String> abortResp = postJson(
                    server.baseUrl() + "/api/v1/sessions/" + session.sessionId() + "/abort",
                    Map.of("reason", "Manual abort from UI"));
            assertThat(abortResp.statusCode()).isEqualTo(200);
            assertThat(abortResp.body()).contains("\"status\":\"ABORTED\"");

            HttpResponse<String> sseReplay = httpClient.send(
                    AuthenticatedTestCluster.request(URI.create(server.baseUrl() + "/api/v1/sessions/" + session.sessionId() + "/events?afterSeq=0"))
                            .timeout(Duration.ofSeconds(5))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(sseReplay.statusCode()).isEqualTo(200);
            assertThat(sseReplay.body()).contains("event: session.aborted");
        }
    }

    @Test
    void shouldMarkItsBlobCacheAsCoordinatorOwnedButKeepAnExistingOwner() throws Exception {
        Path fresh = tempDir.resolve("owned-cache");
        Path adopted = tempDir.resolve("adopted-cache");
        BlobCacheDirectory.recordOwnerIfAbsent(adopted, BlobCacheDirectory.OWNER_LAUNCHER);

        for (Path cacheDir : List.of(fresh, adopted)) {
            DistributionCoordinatorConfig config = AuthenticatedTestCluster.configuration()
                    .port(0)
                    .cacheDir(cacheDir)
                    .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                    .jdbcUsername(PostgresTestDatabase.username())
                    .jdbcPassword(PostgresTestDatabase.password())
                    .build();
            try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(config)) {
                AuthenticatedTestCluster.start(server);
            }
        }

        assertThat(BlobCacheDirectory.readOwner(fresh)).contains(BlobCacheDirectory.OWNER_COORDINATOR);
        assertThat(BlobCacheDirectory.readOwner(adopted)).contains(BlobCacheDirectory.OWNER_LAUNCHER);
    }

    @Test
    void shouldBindLoopbackWhenEphemeralPortRequestedWithWildcardHost() {
        DistributionCoordinatorConfig ephemeralWildcard = AuthenticatedTestCluster.configuration()
            .host("0.0.0.0")
            .port(0)
            .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
            .jdbcUsername(PostgresTestDatabase.username())
            .jdbcPassword(PostgresTestDatabase.password())
            .cacheDir(tempDir.resolve("ephemeral-cache"))
            .build();
        DistributionCoordinatorConfig explicitPortWildcard = AuthenticatedTestCluster.configuration()
            .host("0.0.0.0")
            .port(8765)
            .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
            .jdbcUsername(PostgresTestDatabase.username())
            .jdbcPassword(PostgresTestDatabase.password())
            .cacheDir(tempDir.resolve("explicit-cache"))
            .build();

        org.assertj.core.api.Assertions.assertThatIllegalArgumentException().isThrownBy(() ->
                DistributionCoordinatorVerticle.resolveListenHost(DistributionCoordinatorConfig.builder().host("0.0.0.0").port(8765).build()));
        assertThat(DistributionCoordinatorVerticle.resolveListenHost(ephemeralWildcard)).isEqualTo("127.0.0.1");
        assertThat(DistributionCoordinatorVerticle.resolveListenHost(explicitPortWildcard)).isEqualTo("0.0.0.0");
        org.assertj.core.api.Assertions.assertThatIllegalArgumentException().isThrownBy(() ->
                DistributionCoordinatorVerticle.resolveListenHost(DistributionCoordinatorConfig.builder().host("0.0.0.0")
                        .port(8765).allowInsecureHttp(false).build()))
                .withMessageContaining("CITRUS_DIST_ALLOW_INSECURE_HTTP=true");
        assertThat(DistributionCoordinatorVerticle.resolveListenHost(DistributionCoordinatorConfig.builder()
                .host("0.0.0.0").port(8765).allowInsecureHttp(true).build())).isEqualTo("0.0.0.0");
    }
}
