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
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

import org.citrusframework.distribution.testsupport.PostgresTestDatabase;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.coordinator.WorkerTestClient.WsCollector;
import org.citrusframework.distribution.model.ArtifactKind;
import org.citrusframework.distribution.model.ArtifactRef;
import org.citrusframework.distribution.model.BuildSessionResponse;
import org.citrusframework.distribution.model.CreateSessionRequest;
import org.citrusframework.distribution.model.PartitionAssignPayload;
import org.citrusframework.distribution.model.PartitionCompletedPayload;
import org.citrusframework.distribution.model.PartitionRecord;
import org.citrusframework.distribution.model.PartitionState;
import org.citrusframework.distribution.model.SessionStatus;
import org.citrusframework.distribution.model.SubmitWorkRequest;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerRecord;
import org.citrusframework.distribution.model.WorkerRegisterPayload;
import org.citrusframework.distribution.model.WorkerState;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.citrusframework.distribution.model.WorkerWsMessage;
import org.citrusframework.distribution.store.ConnectionHold;
import org.citrusframework.distribution.store.ConnectionPoolSettings;
import org.citrusframework.distribution.store.DistributionStore;
import org.citrusframework.distribution.store.JdbcDistributionStore;
import org.citrusframework.distribution.store.StoreUnavailableException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.citrusframework.distribution.coordinator.SubmittedRunner.withRunner;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.citrusframework.distribution.coordinator.WorkerTestClient.connectWorker;
import static org.citrusframework.distribution.coordinator.WorkerTestClient.postJson;
import static org.citrusframework.distribution.coordinator.WorkerTestClient.sendWs;

/**
 * Exhausts the coordinator's real connection pool and checks that every caller fails within the configured wait and
 * recovers once connections are free again: worker batches, REST calls, SSE subscriptions, the background writers,
 * maintenance and startup.
 */
class CoordinatorPoolExhaustionTest {

    private static final int POOL_SIZE = 2;
    private static final long MAX_WAIT_MS = 500L;
    private static final long BOUND_SECONDS = 10L;

    @TempDir
    Path tempDir;

    private final HttpClient httpClient = HttpClient.newBuilder().sslContext(AuthenticatedTestCluster.tls).connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    void shouldNotAcknowledgeATestBatchWhoseCommitCannotGetAConnection() throws Exception {
        var gate = new PoolGate();
        try (var server = new DistributionCoordinatorServer(config("batch").build(), gate)) {
            AuthenticatedTestCluster.start(server);
            BuildSessionResponse session = createSession(server);
            WorkUnitSpec unit = new WorkUnitSpec("org.example.PoolIT", "org.example.PoolIT", null, null, Map.of(), 1_000L);
            submitWork(server, session, unit);

            WsCollector collector = new WsCollector();
            WebSocket ws = connectWorker(server.wsUrl(), collector, new WorkerRegisterPayload("worker-pool", "host", Map.of()));
            try {
                assertThat(collector.nextMessage().type()).isEqualTo(WorkerWsMessage.WORKER_REGISTERED);
                PartitionAssignPayload assign = DistributionJson.convert(collector.nextMessage().payload(), PartitionAssignPayload.class);
                sendWs(ws, WorkerWsMessage.PARTITION_STARTED, Map.of("partitionId", assign.partitionId(), "sessionId", session.sessionId()));
                String warmUp = sendBatch(ws, assign, session, unit, "first", TestOutcomeStatus.STARTED);
                assertThat(acksUntil(collector, warmUp)).containsExactly(warmUp);
                // Nothing may be waiting to be written while the pool is held.
                server.coordinator().flushWritesForTest();

                gate.exhaustOn("appendTestEvents");
                String delivery = sendBatch(ws, assign, session, unit, "first", TestOutcomeStatus.PASSED);
                assertThat(gate.awaitFailure("appendTestEvents")).as("commit failed on the exhausted pool").isTrue();
                gate.release();

                // The worker resends what was not acknowledged; the coordinator handles one connection's messages in order.
                sendBatch(ws, assign, session, unit, "first", TestOutcomeStatus.PASSED, delivery);
                String later = sendBatch(ws, assign, session, unit, "second", TestOutcomeStatus.STARTED);
                assertThat(acksUntil(collector, later)).as("acknowledgements up to the later batch")
                        .containsExactly(delivery, later);

                assertThat(server.coordinator().pendingResultBatches(session.sessionId())).isZero();
                assertThat(server.store().listTestExecutions(session.sessionId()))
                        .filteredOn(execution -> "first".equals(execution.testName()))
                        .hasSize(1);
            } finally {
                gate.release();
                ws.abort();
            }
        }
    }

    @Test
    void shouldAcceptAResentCompletionWhoseFirstCommitCouldNotGetAConnection() throws Exception {
        var gate = new PoolGate();
        try (var server = new DistributionCoordinatorServer(config("completion").build(), gate)) {
            AuthenticatedTestCluster.start(server);
            BuildSessionResponse session = createSession(server);
            WorkUnitSpec unit = new WorkUnitSpec("org.example.PoolIT", "org.example.PoolIT", null, null, Map.of(), 1_000L);
            submitWork(server, session, unit);

            WsCollector collector = new WsCollector();
            WebSocket ws = connectWorker(server.wsUrl(), collector, new WorkerRegisterPayload("worker-done", "host", Map.of()));
            try {
                assertThat(collector.nextMessage().type()).isEqualTo(WorkerWsMessage.WORKER_REGISTERED);
                PartitionAssignPayload assign = DistributionJson.convert(collector.nextMessage().payload(), PartitionAssignPayload.class);
                sendWs(ws, WorkerWsMessage.PARTITION_STARTED, Map.of("partitionId", assign.partitionId(), "sessionId", session.sessionId()));
                String result = sendBatch(ws, assign, session, unit, "only", TestOutcomeStatus.PASSED);
                assertThat(acksUntil(collector, result)).containsExactly(result);
                server.coordinator().flushWritesForTest();

                String completion = String.format("%019d", System.nanoTime()) + "-" + UUID.randomUUID();
                @SuppressWarnings("unchecked")
                Map<String, Object> completed = new java.util.HashMap<>(DistributionJson.convert(
                        new PartitionCompletedPayload(assign.partitionId(), session.sessionId(), assign.attempt(), true,
                                null, List.of()), Map.class));
                completed.put(WorkerWsMessage.DELIVERY_ID, completion);

                gate.exhaustOn("appendEvent");
                sendWs(ws, WorkerWsMessage.PARTITION_COMPLETED, completed);
                assertThat(gate.awaitFailure("appendEvent")).as("completion commit failed on the exhausted pool").isTrue();
                gate.release();

                sendWs(ws, WorkerWsMessage.PARTITION_COMPLETED, completed);
                assertThat(acksUntil(collector, completion)).containsExactly(completion);
                assertThat(server.store().listPartitions(session.sessionId()))
                        .filteredOn(partition -> partition.partitionId().equals(assign.partitionId()))
                        .extracting(PartitionRecord::state)
                        .containsExactly(PartitionState.COMPLETED);
            } finally {
                gate.release();
                ws.abort();
            }
        }
    }

    @Test
    void shouldKeepAPartitionAssignedWhenItsStartCannotBeCommitted() throws Exception {
        var gate = new PoolGate();
        try (var server = new DistributionCoordinatorServer(config("started").build(), gate)) {
            AuthenticatedTestCluster.start(server);
            BuildSessionResponse session = createSession(server);
            WorkUnitSpec unit = new WorkUnitSpec("org.example.PoolIT", "org.example.PoolIT", null, null, Map.of(), 1_000L);
            submitWork(server, session, unit);

            WsCollector collector = new WsCollector();
            WebSocket ws = connectWorker(server.wsUrl(), collector, new WorkerRegisterPayload("worker-start", "host", Map.of()));
            try {
                assertThat(collector.nextMessage().type()).isEqualTo(WorkerWsMessage.WORKER_REGISTERED);
                PartitionAssignPayload assign = DistributionJson.convert(collector.nextMessage().payload(), PartitionAssignPayload.class);
                server.coordinator().flushWritesForTest();

                gate.exhaustOn("appendEvent");
                sendWs(ws, WorkerWsMessage.PARTITION_STARTED, Map.of("partitionId", assign.partitionId(),
                        "sessionId", session.sessionId(), "attempt", assign.attempt()));
                assertThat(gate.awaitFailure("appendEvent")).as("start commit failed on the exhausted pool").isTrue();
                // The handler holds the coordinator's monitor until it gives up, so this reads its final state.
                PartitionRecord inMemory = server.coordinator().partitionRecord(assign.partitionId());
                gate.release();

                assertThat(inMemory.state()).as("in-memory state matches the store").isEqualTo(PartitionState.ASSIGNED);
                assertThat(storedAttempt(server, session, assign).state()).isEqualTo(PartitionState.ASSIGNED);

                // The attempt is still live, so the worker's later results and its completion are accepted.
                String result = sendBatch(ws, assign, session, unit, "after-start", TestOutcomeStatus.PASSED);
                assertThat(acksUntil(collector, result)).containsExactly(result);
            } finally {
                gate.release();
                ws.abort();
            }
        }
    }

    @Test
    void shouldKeepInputPreparationUnchangedWhenItCannotBeCommitted() throws Exception {
        var gate = new PoolGate();
        try (var server = new DistributionCoordinatorServer(config("inputs").build(), gate)) {
            AuthenticatedTestCluster.start(server);
            BuildSessionResponse session = createSession(server);
            WorkUnitSpec unit = new WorkUnitSpec("org.example.PoolIT", "org.example.PoolIT", null, null, Map.of(), 1_000L);
            submitWork(server, session, unit);

            WsCollector collector = new WsCollector();
            WebSocket ws = connectWorker(server.wsUrl(), collector, new WorkerRegisterPayload("worker-inputs", "host", Map.of()));
            try {
                assertThat(collector.nextMessage().type()).isEqualTo(WorkerWsMessage.WORKER_REGISTERED);
                PartitionAssignPayload assign = DistributionJson.convert(collector.nextMessage().payload(), PartitionAssignPayload.class);
                server.coordinator().flushWritesForTest();

                gate.exhaustOn("appendEvent");
                sendWs(ws, WorkerWsMessage.PARTITION_INPUTS_READY, Map.of("partitionId", assign.partitionId(),
                        "sessionId", session.sessionId(), "attempt", assign.attempt(),
                        "inputPreparation", Map.of("startedAt", 1_000L, "readyAt", 1_500L, "waitMs", 500L)));
                assertThat(gate.awaitFailure("appendEvent")).as("inputs-ready commit failed on the exhausted pool").isTrue();
                PartitionRecord inMemory = server.coordinator().partitionRecord(assign.partitionId());
                gate.release();

                assertThat(inMemory.inputPreparation()).as("in-memory record matches the store").isNull();
                assertThat(storedAttempt(server, session, assign).inputPreparation()).isNull();
            } finally {
                gate.release();
                ws.abort();
            }
        }
    }

    @Test
    void shouldNotCancelAStalledWorkerUntilTheLeaseSweepCommitsTheRequeue() throws Exception {
        var gate = new PoolGate();
        var clock = new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis());
        long leaseMs = 60_000L;
        var config = config("sweep").leaseTimeoutMs(leaseMs).clock(clock::get).build();
        try (var server = new DistributionCoordinatorServer(config, gate)) {
            AuthenticatedTestCluster.start(server);
            BuildSessionResponse session = createSession(server);
            WorkUnitSpec unit = new WorkUnitSpec("org.example.PoolIT", "org.example.PoolIT", null, null, Map.of(), 1_000L);
            submitWork(server, session, unit);

            WsCollector collector = new WsCollector();
            WebSocket ws = connectWorker(server.wsUrl(), collector, new WorkerRegisterPayload("worker-stalled", "host", Map.of()));
            try {
                assertThat(collector.nextMessage().type()).isEqualTo(WorkerWsMessage.WORKER_REGISTERED);
                PartitionAssignPayload assign = DistributionJson.convert(collector.nextMessage().payload(), PartitionAssignPayload.class);
                sendWs(ws, WorkerWsMessage.PARTITION_STARTED, Map.of("partitionId", assign.partitionId(), "sessionId", session.sessionId()));
                String started = sendBatch(ws, assign, session, unit, "stalled", TestOutcomeStatus.STARTED);
                assertThat(acksUntil(collector, started)).containsExactly(started);
                server.coordinator().flushWritesForTest();

                gate.exhaustOn("appendEvent");
                clock.addAndGet(leaseMs + 1);
                // The coordinator's periodic sweep may get there first; either way one sweep fails on the pool.
                sweepIgnoringUnavailable(server);
                assertThat(gate.awaitFailure("appendEvent")).as("requeue commit failed on the exhausted pool").isTrue();
                PartitionRecord inMemory = server.coordinator().partitionRecord(assign.partitionId());
                gate.release();

                assertThat(inMemory.state()).as("in-memory state matches the store").isEqualTo(PartitionState.RUNNING);
                assertThat(inMemory.attempt()).isEqualTo(assign.attempt());
                // Messages to one worker arrive in order: a cancel sent by the failed sweep would precede this ack.
                String probe = sendBatch(ws, assign, session, unit, "probe", TestOutcomeStatus.STARTED);
                List<String> types = new ArrayList<>();
                List<String> acks = new ArrayList<>();
                while (!acks.contains(probe)) {
                    WorkerWsMessage message = collector.nextMessage();
                    types.add(message.type());
                    if (WorkerWsMessage.RESULT_ACK.equals(message.type())) {
                        acks.add((String) message.payload().get(WorkerWsMessage.DELIVERY_ID));
                    }
                }
                assertThat(types).doesNotContain(WorkerWsMessage.PARTITION_CANCEL);

                // The probe counted as progress. Once the lease expires again, the next sweep commits the requeue and
                // only then cancels the stalled attempt (the periodic sweep may again be the one that does it).
                clock.addAndGet(leaseMs + 1);
                server.coordinator().sweepExpiredLeases();
                WorkerWsMessage cancel;
                do {
                    cancel = collector.nextMessage();
                } while (!WorkerWsMessage.PARTITION_CANCEL.equals(cancel.type()));
                assertThat(server.store().listPartitions(session.sessionId()))
                        .filteredOn(partition -> partition.partitionId().equals(assign.partitionId())
                                && partition.attempt() == assign.attempt())
                        .extracting(PartitionRecord::state)
                        .containsExactly(PartitionState.LOST);
            } finally {
                gate.release();
                ws.abort();
            }
        }
    }

    @Test
    void shouldLeaveTheSessionRunningWhenItsAbortCannotBeCommitted() throws Exception {
        var gate = new PoolGate();
        try (var server = new DistributionCoordinatorServer(config("abort").build(), gate)) {
            AuthenticatedTestCluster.start(server);
            BuildSessionResponse session = createSession(server);
            WorkUnitSpec unit = new WorkUnitSpec("org.example.PoolIT", "org.example.PoolIT", null, null, Map.of(), 1_000L);
            submitWork(server, session, unit);

            WsCollector collector = new WsCollector();
            WebSocket ws = connectWorker(server.wsUrl(), collector, new WorkerRegisterPayload("worker-abort", "host", Map.of()));
            try {
                assertThat(collector.nextMessage().type()).isEqualTo(WorkerWsMessage.WORKER_REGISTERED);
                PartitionAssignPayload assign = DistributionJson.convert(collector.nextMessage().payload(), PartitionAssignPayload.class);
                sendWs(ws, WorkerWsMessage.PARTITION_STARTED, Map.of("partitionId", assign.partitionId(), "sessionId", session.sessionId()));
                String started = sendBatch(ws, assign, session, unit, "aborted", TestOutcomeStatus.STARTED);
                assertThat(acksUntil(collector, started)).containsExactly(started);
                server.coordinator().flushWritesForTest();

                String abortUrl = server.baseUrl() + "/api/v1/sessions/" + session.sessionId() + "/abort";
                // The abort writes the ended attempts and terminal session status in one transaction.
                gate.exhaustOn("finishSession");
                HttpResponse<String> failed = postJson(abortUrl, Map.of("reason", "stop"));
                assertThat(gate.awaitFailure("finishSession")).as("abort commit failed on the exhausted pool").isTrue();
                PartitionRecord inMemory = server.coordinator().partitionRecord(assign.partitionId());
                gate.release();

                assertThat(failed.statusCode()).isEqualTo(503);
                assertThat(inMemory.state()).as("in-memory state matches the store").isEqualTo(PartitionState.RUNNING);
                assertThat(storedAttempt(server, session, assign).state()).isEqualTo(PartitionState.RUNNING);
                assertThat(server.store().findSession(session.sessionId()).orElseThrow().status())
                        .isEqualTo(SessionStatus.RUNNING);
                // Messages to one worker arrive in order: a cancel sent by the failed abort would precede this ack.
                String probe = sendBatch(ws, assign, session, unit, "probe", TestOutcomeStatus.STARTED);
                assertThat(typesUntilAck(collector, probe)).doesNotContain(WorkerWsMessage.PARTITION_CANCEL);

                // Retrying the abort finishes it, and only then cancels the running attempt.
                HttpResponse<String> retried = postJson(abortUrl, Map.of("reason", "stop"));
                assertThat(retried.statusCode()).isEqualTo(200);
                WorkerWsMessage cancel;
                do {
                    cancel = collector.nextMessage();
                } while (!WorkerWsMessage.PARTITION_CANCEL.equals(cancel.type()));
                assertThat(server.store().findSession(session.sessionId()).orElseThrow().status())
                        .isEqualTo(SessionStatus.ABORTED);
                assertThat(storedAttempt(server, session, assign).state()).isEqualTo(PartitionState.LOST);
            } finally {
                gate.release();
                ws.abort();
            }
        }
    }

    /** Message types received up to and including the acknowledgement of {@code deliveryId}. */
    private static List<String> typesUntilAck(WsCollector collector, String deliveryId) throws InterruptedException {
        List<String> types = new ArrayList<>();
        while (true) {
            WorkerWsMessage message = collector.nextMessage();
            types.add(message.type());
            if (WorkerWsMessage.RESULT_ACK.equals(message.type())
                    && deliveryId.equals(message.payload().get(WorkerWsMessage.DELIVERY_ID))) {
                return types;
            }
        }
    }

    private static void sweepIgnoringUnavailable(DistributionCoordinatorServer server) {
        try {
            server.coordinator().sweepExpiredLeases();
        } catch (StoreUnavailableException expected) {
            // Counted by the gate.
        }
    }

    private static PartitionRecord storedAttempt(DistributionCoordinatorServer server, BuildSessionResponse session,
                                                 PartitionAssignPayload assign) {
        return server.store().listPartitions(session.sessionId()).stream()
                .filter(partition -> partition.partitionId().equals(assign.partitionId())
                        && partition.attempt() == assign.attempt())
                .findFirst().orElseThrow();
    }

    @Test
    void shouldAnswerRestCallsWithServiceUnavailableWhileThePoolIsExhausted() throws Exception {
        var gate = new PoolGate();
        try (var server = new DistributionCoordinatorServer(config("rest").build(), gate)) {
            AuthenticatedTestCluster.start(server);
            try {
                gate.hold();
                HttpResponse<String> list = get(server.baseUrl() + "/api/v1/sessions");
                assertThat(list.statusCode()).isEqualTo(503);
                assertThat(list.headers().firstValue("Retry-After")).isPresent();
                assertThat(list.body()).contains("connection pool").doesNotContain("Exception").doesNotContain("\tat ");

                HttpResponse<String> create = postJson(server.baseUrl() + "/api/v1/sessions",
                        new CreateSessionRequest("citrus", "main", "abc", List.of(), 1, 1));
                assertThat(create.statusCode()).isEqualTo(503);
            } finally {
                gate.release();
            }
            assertThat(get(server.baseUrl() + "/api/v1/sessions").statusCode()).isEqualTo(200);
        }
    }

    @Test
    void demandAnswers503WithoutACountWhenNoConnectionIsFree() throws Exception {
        var gate = new PoolGate();
        try (var server = new DistributionCoordinatorServer(config("demand").build(), gate)) {
            AuthenticatedTestCluster.start(server);
            var pool = DistributionJson.mapper().readTree(postAsAdmin(server.baseUrl() + "/api/v1/agent-pools",
                    "{\"displayName\":\"Scaled\",\"minWorkers\":1,\"maxWorkers\":20}")).get("pool").get("poolId").asString();
            String key = DistributionJson.mapper().readTree(postAsAdmin(server.baseUrl() + "/api/admin/autoscaler-keys",
                    "{\"name\":\"Cluster\",\"poolIds\":[\"" + pool + "\"]}")).get("key").asString();
            var demand = HttpRequest.newBuilder(URI.create(server.baseUrl() + "/api/v1/agent-pools/" + pool + "/demand"))
                    .header("Authorization", "Bearer " + key).timeout(Duration.ofSeconds(BOUND_SECONDS)).GET().build();
            try {
                gate.hold();
                HttpResponse<String> response = httpClient.send(demand, HttpResponse.BodyHandlers.ofString());
                assertThat(response.statusCode()).isEqualTo(503);
                assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
                assertThat(response.headers().firstValue("Retry-After")).isPresent();
                assertThat(response.body()).doesNotContain("wantedWorkers");
            } finally {
                gate.release();
            }
            assertThat(httpClient.send(demand, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
        }
    }

    private String postAsAdmin(String url, String body) throws Exception {
        return httpClient.send(AuthenticatedTestCluster.request(URI.create(url)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    @Test
    void shouldEndEventStreamsWhoseReplayCannotGetAConnection() throws Exception {
        var gate = new PoolGate();
        try (var server = new DistributionCoordinatorServer(config("sse").build(), gate)) {
            AuthenticatedTestCluster.start(server);
            BuildSessionResponse session = createSession(server);
            try {
                // Exhaust the pool only after the authenticated stream begins replay.
                for (String path : List.of("/api/v1/events/stream", "/api/v1/sessions/" + session.sessionId() + "/events")) {
                    gate.exhaustOn("replayEvents");
                    HttpResponse<String> stream = httpClient.sendAsync(
                            AuthenticatedTestCluster.request(URI.create(server.baseUrl() + path)).GET().build(),
                            HttpResponse.BodyHandlers.ofString()).get(BOUND_SECONDS, TimeUnit.SECONDS);
                    assertThat(stream.statusCode()).as(path).isEqualTo(200);
                    assertThat(stream.body()).as(path).startsWith(": connected");
                    assertThat(gate.awaitFailure("replayEvents")).isTrue();
                    gate.release();
                }
            } finally {
                gate.release();
            }
        }
    }

    @Test
    void shouldKeepAndRetryAWorkerRowTheWriterCouldNotStore() throws Exception {
        var settings = new ConnectionPoolSettings(POOL_SIZE, 0, Duration.ofMillis(MAX_WAIT_MS));
        try (var store = new JdbcDistributionStore(PostgresTestDatabase.newDatabaseUrl(), PostgresTestDatabase.username(), PostgresTestDatabase.password(), settings)) {
            store.initialize();
            var failures = new Semaphore(0);
            try (var writer = new LatestValueWriter<WorkerRecord>("pool-test-writer", (id, row) -> {
                try {
                    store.upsertWorker(row);
                } catch (StoreUnavailableException e) {
                    failures.release();
                    throw e;
                }
            })) {
                try (var held = ConnectionHold.all(store)) {
                    writer.submit("w1", new WorkerRecord("w1", "host", Map.of(), WorkerState.IDLE, null, 1L, 1L));
                    assertThat(failures.tryAcquire(BOUND_SECONDS, TimeUnit.SECONDS)).isTrue();
                    assertThat(writer.pending()).containsKey("w1");
                }
                writer.flush();
                assertThat(writer.pending()).isEmpty();
                assertThat(store.listWorkers()).extracting(WorkerRecord::workerId).containsExactly("w1");
            }
        }
    }

    @Test
    void shouldKeepSamplingUsageAfterTheStoreWasUnavailable() throws Exception {
        var gate = new PoolGate();
        try (var server = new DistributionCoordinatorServer(config("maintenance").usageSampleIntervalMs(50L).build(), gate)) {
            AuthenticatedTestCluster.start(server);
            try {
                gate.hold();
                assertThat(gate.awaitFailures("recordUsageSample", 2)).as("failed samples while held").isTrue();
            } finally {
                gate.release();
            }
            assertThat(gate.awaitSuccess("recordUsageSample")).as("a sample after the pool drained").isTrue();
        }
    }

    @Test
    void shouldFailStartupWithinTheWaitWhenRestoringCannotGetAConnection() {
        var gate = new PoolGate();
        gate.exhaustOn("listWorkers");
        var server = new DistributionCoordinatorServer(config("startup").build(), gate);
        try {
            long started = System.nanoTime();
            assertThatThrownBy(server::start)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("restore")
                    .hasMessageContaining("connection pool exhausted")
                    .hasRootCauseInstanceOf(java.util.NoSuchElementException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(BOUND_SECONDS));
            assertThat(server.store()).isNull();
        } finally {
            gate.release();
            server.close();
        }
    }

    private DistributionCoordinatorConfig.Builder config(String name) {
        return AuthenticatedTestCluster.configuration()
                .port(0)
                .cacheDir(tempDir.resolve(name + "-cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .jdbcPoolMaxTotal(POOL_SIZE)
                .jdbcPoolMinIdle(0)
                .jdbcPoolMaxWaitMs(MAX_WAIT_MS);
    }

    private HttpResponse<String> get(String url) throws Exception {
        return httpClient.send(AuthenticatedTestCluster.request(URI.create(url)).timeout(Duration.ofSeconds(BOUND_SECONDS)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static BuildSessionResponse createSession(DistributionCoordinatorServer server) throws Exception {
        HttpResponse<String> response = postJson(server.baseUrl() + "/api/v1/sessions",
                new CreateSessionRequest("citrus", "main", "abc", List.of(), 1, 1));
        assertThat(response.statusCode()).isEqualTo(201);
        return DistributionJson.fromJson(response.body(), BuildSessionResponse.class);
    }

    private static void submitWork(DistributionCoordinatorServer server, BuildSessionResponse session, WorkUnitSpec unit)
            throws Exception {
        ArtifactRef artifact = AuthenticatedTestCluster.artifact(128);
        assertThat(postJson(server.baseUrl() + "/api/v1/sessions/" + session.sessionId() + "/work",
                withRunner(new SubmitWorkRequest("sub-1", "citrus-http", List.of(artifact), Map.of(), List.of(unit), 1, 0)))
                .statusCode()).isEqualTo(200);
    }

    private static String sendBatch(WebSocket ws, PartitionAssignPayload assign, BuildSessionResponse session,
                                    WorkUnitSpec unit, String testName, TestOutcomeStatus status) {
        return sendBatch(ws, assign, session, unit, testName, status,
                String.format("%019d", System.nanoTime()) + "-" + UUID.randomUUID());
    }

    private static String sendBatch(WebSocket ws, PartitionAssignPayload assign, BuildSessionResponse session,
                                    WorkUnitSpec unit, String testName, TestOutcomeStatus status, String deliveryId) {
        @SuppressWarnings("unchecked")
        Map<String, Object> event = DistributionJson.convert(new WorkerTestEventPayload(assign.partitionId(),
                session.sessionId(), assign.attempt(), unit.key(), unit.className(), testName, status, 10L, null, null,
                List.of()), Map.class);
        sendWs(ws, WorkerWsMessage.TEST_EVENTS, Map.of(WorkerWsMessage.DELIVERY_ID, deliveryId, "events", List.of(event)));
        return deliveryId;
    }

    /** Delivery ids of the acknowledgements received up to and including the one for {@code last}. */
    private static List<String> acksUntil(WsCollector collector, String last) throws InterruptedException {
        List<String> acks = new ArrayList<>();
        while (!acks.contains(last)) {
            WorkerWsMessage message = collector.nextMessage();
            if (WorkerWsMessage.RESULT_ACK.equals(message.type())) {
                acks.add((String) message.payload().get(WorkerWsMessage.DELIVERY_ID));
            }
        }
        return acks;
    }

    /**
     * Wraps the coordinator's store. It can take every pooled connection, at once or when a given store method is
     * first called, and counts which calls failed for lack of a connection and which succeeded.
     */
    private static final class PoolGate implements UnaryOperator<DistributionStore> {
        private volatile DistributionStore delegate;
        private volatile String exhaustOn;
        private ConnectionHold hold;
        private final Map<String, Semaphore> failures = new ConcurrentHashMap<>();
        private final Map<String, Semaphore> successes = new ConcurrentHashMap<>();

        @Override
        public DistributionStore apply(DistributionStore store) {
            this.delegate = store;
            return (DistributionStore) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {DistributionStore.class}, (proxy, method, args) -> {
                        String name = method.getName();
                        if (name.equals(exhaustOn)) {
                            exhaustOn = null;
                            hold();
                        }
                        try {
                            Object result = method.invoke(delegate, args);
                            counter(successes, name).release();
                            return result;
                        } catch (InvocationTargetException e) {
                            if (e.getCause() instanceof StoreUnavailableException) {
                                counter(failures, name).release();
                            }
                            throw e.getCause();
                        }
                    });
        }

        void exhaustOn(String method) {
            exhaustOn = method;
        }

        synchronized void hold() throws SQLException {
            if (hold == null) {
                hold = ConnectionHold.all(delegate);
            }
        }

        synchronized void release() {
            if (hold != null) {
                hold.close();
                hold = null;
            }
        }

        boolean awaitFailure(String method) throws InterruptedException {
            return awaitFailures(method, 1);
        }

        boolean awaitFailures(String method, int count) throws InterruptedException {
            return counter(failures, method).tryAcquire(count, BOUND_SECONDS, TimeUnit.SECONDS);
        }

        boolean awaitSuccess(String method) throws InterruptedException {
            counter(successes, method).drainPermits();
            return counter(successes, method).tryAcquire(BOUND_SECONDS, TimeUnit.SECONDS);
        }

        private static Semaphore counter(Map<String, Semaphore> counters, String method) {
            return counters.computeIfAbsent(method, m -> new Semaphore(0));
        }
    }
}
