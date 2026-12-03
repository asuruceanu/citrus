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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.coordinator.WorkerTestClient.WsCollector;
import org.citrusframework.distribution.model.ArtifactKind;
import org.citrusframework.distribution.model.ArtifactRef;
import org.citrusframework.distribution.model.BuildSessionResponse;
import org.citrusframework.distribution.model.CreateSessionRequest;
import org.citrusframework.distribution.model.PartitionAssignPayload;
import org.citrusframework.distribution.model.PartitionCompletedPayload;
import org.citrusframework.distribution.model.SessionDetailResponse;
import org.citrusframework.distribution.model.SubmitWorkRequest;
import org.citrusframework.distribution.model.SubmitWorkResponse;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerRegisterPayload;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.citrusframework.distribution.model.WorkerWsMessage;
import org.citrusframework.distribution.store.PostgresTestDatabase;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.citrusframework.distribution.coordinator.WorkerTestClient.api;
import static org.citrusframework.distribution.coordinator.WorkerTestClient.connectWorker;
import static org.citrusframework.distribution.coordinator.WorkerTestClient.postJson;
import static org.citrusframework.distribution.coordinator.WorkerTestClient.sendWs;

/**
 * Throughput benchmark of the coordinator through its real HTTP and WebSocket interfaces: 8 workers each report
 * 250 two-event batches while a reader polls the session detail. The {@code dashboard} scenario instead runs
 * {@value #DASHBOARD_READERS} concurrent readers that cycle without pause through the dashboard's REST reads, which
 * compete with ingest for Vert.x worker threads and pooled connections. It prints one {@code BENCHMARK} line per store
 * and scenario and asserts only the stored result count, never a timing, so it cannot fail because the machine is
 * slow. Readers count non-200 answers (such as 503 from an exhausted pool) instead of failing.
 */
class CoordinatorThroughputIT {

    private static final int WORKERS = 8;
    private static final int BATCHES_PER_WORKER = 250;
    private static final int EVENTS_PER_BATCH = 2;
    private static final long WAIT_SECONDS = 180;
    private static final int DASHBOARD_READERS = 12;

    /** The reader tolerates slow reads (they are what the benchmark measures) instead of timing out after 5s. */
    private static final HttpClient READER = AuthenticatedTestCluster.http;

    @TempDir
    Path tempDir;

    @Test
    void benchmarkOnHsqldbFile() throws Exception {
        runBenchmark("hsqldb", hsqldb("bench"), false);
    }

    @Test
    void benchmarkOnPostgres() throws Exception {
        Assumptions.assumeTrue(PostgresTestDatabase.start(), "Docker is not available");
        runBenchmark("postgres", postgres(), false);
    }

    @Test
    void benchmarkDashboardReadersOnHsqldbFile() throws Exception {
        runBenchmark("hsqldb", hsqldb("bench-dashboard"), true);
    }

    @Test
    void benchmarkDashboardReadersOnPostgres() throws Exception {
        Assumptions.assumeTrue(PostgresTestDatabase.start(), "Docker is not available");
        runBenchmark("postgres", postgres(), true);
    }

    @Test
    void dashboardAndWorkerResultsRemainAvailableDuringAuthenticationLoad() throws Exception {
        runBenchmark("hsqldb", hsqldb("bench-auth"), true, true);
    }

    private DistributionCoordinatorConfig.Builder hsqldb(String name) {
        return AuthenticatedTestCluster.configuration().port(0).cacheDir(tempDir.resolve(name + "-cache"))
                .jdbcUrl("jdbc:hsqldb:file:" + tempDir.resolve(name) + ";shutdown=true");
    }

    private DistributionCoordinatorConfig.Builder postgres() {
        return AuthenticatedTestCluster.configuration().port(0).cacheDir(tempDir.resolve("cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password());
    }

    private void runBenchmark(String store, DistributionCoordinatorConfig.Builder configBuilder, boolean dashboard)
            throws Exception {
        runBenchmark(store, configBuilder, dashboard, false);
    }

    private void runBenchmark(String store, DistributionCoordinatorConfig.Builder configBuilder, boolean dashboard,
                              boolean authenticationLoad) throws Exception {
        DistributionCoordinatorConfig config = configBuilder.build();
        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(config)) {
            var identity = AuthenticatedTestCluster.start(server);
            String sessionUrl = createSessionAndSubmitWork(server);
            List<String> readUrls = dashboard ? List.of(sessionUrl, server.baseUrl() + "/api/v1/sessions",
                    server.baseUrl() + "/api/v1/tests/history", server.baseUrl() + "/api/v1/workers") : List.of(sessionUrl);
            int readers = dashboard ? DASHBOARD_READERS : 1;
            Metrics metrics = new Metrics();
            AtomicBoolean reading = new AtomicBoolean(true);
            ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
            int authClients = authenticationLoad ? 12 : 0;
            ExecutorService pool = Executors.newFixedThreadPool(WORKERS + readers + authClients);
            try {
                List<Future<?>> readerTasks = new ArrayList<>();
                for (int i = 0; i < readers; i++) {
                    int offset = i;
                    readerTasks.add(pool.submit(() -> readRepeatedly(readUrls, offset, dashboard ? 0 : 20, reading, metrics)));
                }
                for (int i = 0; i < authClients; i++) {
                    boolean exchange = i % 2 == 0;
                    readerTasks.add(pool.submit(() -> {
                        sendAuthRequests(server.baseUrl(), identity, exchange, reading, metrics);
                        return null;
                    }));
                }
                List<Future<?>> workers = new ArrayList<>();
                for (int i = 0; i < WORKERS; i++) {
                    int index = i;
                    workers.add(pool.submit(() -> {
                        runWorker(server.wsUrl(), "bench-worker-" + index, scheduler, metrics);
                        return null;
                    }));
                }
                for (Future<?> worker : workers) {
                    await(worker, "worker");
                }
                reading.set(false);
                for (Future<?> reader : readerTasks) {
                    await(reader, "reader");
                }
            } finally {
                reading.set(false);
                scheduler.shutdownNow();
                pool.shutdownNow();
            }

            SessionDetailResponse detail = DistributionJson.fromJson(api("GET", sessionUrl, null).body(),
                    SessionDetailResponse.class);
            assertThat(detail.session().passedTests()).isEqualTo(WORKERS * BATCHES_PER_WORKER);

            long wallMs = TimeUnit.NANOSECONDS.toMillis(metrics.lastAckNanos.get() - metrics.firstAssignNanos.get());
            int events = WORKERS * BATCHES_PER_WORKER * EVENTS_PER_BATCH;
            List<Long> reads = new ArrayList<>(metrics.readNanos);
            Collections.sort(reads);
            System.out.printf("BENCHMARK store=%s scenario=%s poolMaxTotal=%d workers=%d readers=%d events=%d wallMs=%d "
                            + "eventsPerSec=%d reads=%d readErrors=%d readP50Ms=%d readP95Ms=%d readMaxMs=%d%n", store,
                    authenticationLoad ? "authentication" : dashboard ? "dashboard" : "single-reader", config.jdbcPool().maxTotal(), WORKERS, readers, events,
                    wallMs, wallMs == 0 ? 0 : events * 1000L / wallMs, reads.size(), metrics.readErrors.get(),
                    percentileMs(reads, 0.50), percentileMs(reads, 0.95), percentileMs(reads, 1.0));
            if (authenticationLoad) {
                assertThat(metrics.readErrors.get()).isZero();
                assertThat(metrics.authAttempts.get()).isPositive();
                System.out.printf("Authentication requests=%d retryable=%d%n", metrics.authAttempts.get(), metrics.overloaded.get());
            }
        }
    }

    private void sendAuthRequests(String base, AuthenticatedTestCluster identity, boolean exchange,
                                  AtomicBoolean reading, Metrics metrics) throws Exception {
        String path = exchange ? "/token" : "/api/authenticate";
        String form = exchange ? "grant_type=client_credentials" : "username=fixture%40example.org&password=incorrect";
        var request = HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form));
        if (exchange) {
            String credentials = identity.clientId + ":" + identity.clientSecret;
            request.header("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString(
                    credentials.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }
        var probe = request.build();
        while (reading.get()) {
            var reply = READER.send(probe, HttpResponse.BodyHandlers.discarding());
            metrics.authAttempts.incrementAndGet();
            if (reply.statusCode() == 503) {
                assertThat(reply.headers().firstValue("Retry-After")).isPresent();
                metrics.overloaded.incrementAndGet();
                Thread.sleep(100);
            } else {
                assertThat(reply.statusCode()).isEqualTo(exchange ? 200 : 401);
            }
        }
    }

    private String createSessionAndSubmitWork(DistributionCoordinatorServer server) throws Exception {
        var created = postJson(server.baseUrl() + "/api/v1/sessions",
                new CreateSessionRequest("citrus", "feature/bench", "abc1234", List.of("pom.xml"), BATCHES_PER_WORKER, 1));
        assertThat(created.statusCode()).isEqualTo(201);
        BuildSessionResponse session = DistributionJson.fromJson(created.body(), BuildSessionResponse.class);

        List<WorkUnitSpec> units = new ArrayList<>();
        for (int i = 0; i < WORKERS * BATCHES_PER_WORKER; i++) {
            String className = "org.example.Bench" + i;
            units.add(new WorkUnitSpec(className, className, null, null, Map.of(), 1_000L));
        }
        var artifact = AuthenticatedTestCluster.artifact(128);
        var submitted = postJson(server.baseUrl() + "/api/v1/sessions/" + session.sessionId() + "/work",
                new SubmitWorkRequest("bench", "citrus-bench", List.of(artifact), Map.of(), units, 1, 0));
        assertThat(submitted.statusCode()).isEqualTo(200);
        assertThat(DistributionJson.fromJson(submitted.body(), SubmitWorkResponse.class).partitionsCreated())
                .as("partitions of %d units with maxPartitionSize %d", units.size(), BATCHES_PER_WORKER)
                .isEqualTo(WORKERS);
        return server.baseUrl() + "/api/v1/sessions/" + session.sessionId();
    }

    private void runWorker(String wsUrl, String workerId, ScheduledExecutorService scheduler, Metrics metrics) {
        try {
            WsCollector collector = new WsCollector();
            WebSocket ws = connectWorker(wsUrl, collector, new WorkerRegisterPayload(workerId, "host", Map.of()));
            Object sendLock = new Object();
            long assignDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
            WorkerWsMessage assigned;
            do {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(assignDeadline - System.nanoTime());
                assigned = remainingMs <= 0 ? null : collector.pollMessage(remainingMs);
                assertThat(assigned).as("%s: no PARTITION_ASSIGN within %ds", workerId, WAIT_SECONDS).isNotNull();
            } while (!WorkerWsMessage.PARTITION_ASSIGN.equals(assigned.type()));
            PartitionAssignPayload assign = DistributionJson.convert(assigned.payload(), PartitionAssignPayload.class);
            metrics.firstAssignNanos.accumulateAndGet(System.nanoTime(), Math::min);
            assertThat(assign.workUnits()).hasSize(BATCHES_PER_WORKER);

            var heartbeat = scheduler.scheduleAtFixedRate(() -> {
                synchronized (sendLock) {
                    sendWs(ws, WorkerWsMessage.WORKER_HEARTBEAT, Map.of("activePartitionId", assign.partitionId()));
                }
            }, 100, 100, TimeUnit.MILLISECONDS);
            try {
                synchronized (sendLock) {
                    sendWs(ws, WorkerWsMessage.PARTITION_STARTED, Map.of(
                            "partitionId", assign.partitionId(), "sessionId", assign.sessionId()));
                }
                Map<String, Boolean> pending = new HashMap<>();
                for (WorkUnitSpec unit : assign.workUnits()) {
                    String deliveryId = String.format("%019d-%s", System.nanoTime(), UUID.randomUUID());
                    pending.put(deliveryId, Boolean.TRUE);
                    synchronized (sendLock) {
                        sendWs(ws, WorkerWsMessage.TEST_EVENTS, Map.of(WorkerWsMessage.DELIVERY_ID, deliveryId,
                                "events", List.of(event(assign, unit, TestOutcomeStatus.STARTED),
                                        event(assign, unit, TestOutcomeStatus.PASSED))));
                    }
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
                while (!pending.isEmpty()) {
                    long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    WorkerWsMessage message = remainingMs <= 0 ? null : collector.pollMessage(remainingMs);
                    assertThat(message).as("%s: %d of %d RESULT_ACKs missing after %ds", workerId, pending.size(),
                            BATCHES_PER_WORKER, WAIT_SECONDS).isNotNull();
                    if (WorkerWsMessage.RESULT_ACK.equals(message.type())) {
                        pending.remove((String) message.payload().get(WorkerWsMessage.DELIVERY_ID));
                    }
                }
                metrics.lastAckNanos.accumulateAndGet(System.nanoTime(), Math::max);
                synchronized (sendLock) {
                    sendWs(ws, WorkerWsMessage.PARTITION_COMPLETED, DistributionJson.convert(
                            new PartitionCompletedPayload(assign.partitionId(), assign.sessionId(), assign.attempt(),
                                    true, null, List.of()), Map.class));
                }
            } finally {
                heartbeat.cancel(false);
            }
            synchronized (sendLock) {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(workerId + " interrupted", e);
        }
    }

    private static Map<String, Object> event(PartitionAssignPayload assign, WorkUnitSpec unit, TestOutcomeStatus status) {
        @SuppressWarnings("unchecked")
        Map<String, Object> event = DistributionJson.convert(new WorkerTestEventPayload(assign.partitionId(),
                assign.sessionId(), assign.attempt(), unit.key(), unit.className(), "shouldRun", status, 5L, null, null,
                List.of()), Map.class);
        return event;
    }

    /** Reads {@code urls} round robin, starting at {@code offset}, until {@code reading} turns false. */
    private void readRepeatedly(List<String> urls, int offset, long pauseMs, AtomicBoolean reading, Metrics metrics) {
        try {
            for (int i = offset; reading.get(); i++) {
                String url = urls.get(i % urls.size());
                long start = System.nanoTime();
                var response = READER.send(AuthenticatedTestCluster.request(URI.create(url))
                        .timeout(Duration.ofSeconds(WAIT_SECONDS)).GET().build(), HttpResponse.BodyHandlers.discarding());
                metrics.readNanos.add(System.nanoTime() - start);
                if (response.statusCode() != 200) {
                    metrics.readErrors.incrementAndGet();
                }
                if (pauseMs > 0) {
                    TimeUnit.MILLISECONDS.sleep(pauseMs);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            throw new IllegalStateException("Session read failed", e);
        }
    }

    private static void await(Future<?> future, String what) throws Exception {
        try {
            future.get(WAIT_SECONDS + 30, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new AssertionError("Timed out waiting for the " + what, e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw e;
        }
    }

    private static long percentileMs(List<Long> sortedNanos, double fraction) {
        if (sortedNanos.isEmpty()) {
            return 0;
        }
        int index = (int) Math.min(sortedNanos.size() - 1, Math.ceil(fraction * sortedNanos.size()) - 1);
        return TimeUnit.NANOSECONDS.toMillis(sortedNanos.get(Math.max(0, index)));
    }

    private static final class Metrics {
        final AtomicLong firstAssignNanos = new AtomicLong(Long.MAX_VALUE);
        final AtomicLong lastAckNanos = new AtomicLong(Long.MIN_VALUE);
        final List<Long> readNanos = Collections.synchronizedList(new ArrayList<>());
        final AtomicLong authAttempts = new AtomicLong();
        final AtomicLong overloaded = new AtomicLong();
        final AtomicLong readErrors = new AtomicLong();
    }
}
