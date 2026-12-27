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

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import com.sun.net.httpserver.HttpServer;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.ReportLocalTestsRequest;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class LocalResultDeliveryTest {

    @TempDir
    Path home;

    @Test
    void sendsResultsInBoundedOrderedRequests() throws Exception {
        withJournal((client, requests) -> {
            var delivery = new LocalResultDelivery(client, "run", "local-host", 0);
            int executions = 1_100;
            for (int i = 0; i < executions; i++) {
                delivery.accept(event(i, null));
            }
            delivery.flush();

            assertThat(requests).hasSize(Math.ceilDiv(executions, ReportLocalTestsRequest.MAX_BATCH_EVENTS));
            assertThat(requests).allSatisfy(request -> {
                assertThat(request.batch()).isTrue();
                assertThat(request.executions()).isEmpty();
                assertThat(request.deliveries()).hasSizeBetween(2, ReportLocalTestsRequest.MAX_BATCH_EVENTS);
                assertThat(DistributionJson.mapper().writeValueAsBytes(request).length)
                        .isLessThanOrEqualTo(ReportLocalTestsRequest.MAX_BATCH_BYTES);
            });
            assertThat(requests.stream().flatMap(request -> executions(request).stream())
                    .map(WorkerTestEventPayload::testName)).containsExactlyElementsOf(
                    IntStream.range(0, executions).mapToObj(i -> "test-" + i).toList());
            assertThat(requests.stream().flatMap(request -> request.deliveries().stream())
                    .map(ReportLocalTestsRequest.Delivery::id).distinct().count())
                    .isEqualTo(executions);
            LocalResultDelivery.flushSession(client, "run");
            assertThat(requests).hasSize(Math.ceilDiv(executions, ReportLocalTestsRequest.MAX_BATCH_EVENTS));
        }, 0, false);
    }

    @Test
    void marksResultsOfARerun() throws Exception {
        withJournal((client, requests) -> {
            var delivery = new LocalResultDelivery(client, "run", "local-host", 2);
            delivery.accept(event(1, null));
            delivery.flush();

            assertThat(requests).singleElement().satisfies(request -> assertThat(executions(request)).singleElement()
                    .satisfies(result -> assertThat(result.rerun()).isEqualTo(2)));
        }, 0, false);
    }

    @Test
    void replaysTheSameIdsAfterAnUnacknowledgedResponse() throws Exception {
        withJournal((client, requests) -> {
            var delivery = new LocalResultDelivery(client, "run", "local-host", 0);
            delivery.accept(event(1, null));
            delivery.accept(event(2, null));
            delivery.flush();
            assertThat(requests).hasSize(1);

            LocalResultDelivery.flushSession(client, "run");
            assertThat(requests).hasSize(2);
            assertThat(requests.getLast()).isEqualTo(requests.getFirst());
            LocalResultDelivery.flushSession(client, "run");
            assertThat(requests).hasSize(2);
        }, 1, false);
    }

    @Test
    void finalUploadAttemptsIndependentForkJournalsAfterOneFails() throws Exception {
        withJournal((client, requests) -> {
            for (int i = 0; i < 3; i++) {
                new LocalResultDelivery(client, "run", "fork-" + i, 0).accept(event(i, null));
            }
            assertThatThrownBy(() -> LocalResultDelivery.flushSession(client, "run")).hasMessageContaining("503")
                    .satisfies(first -> assertThat(first.getSuppressed()).singleElement()
                            .satisfies(second -> assertThat(second).hasMessageContaining("503")));
            assertThat(requests).extracting(ReportLocalTestsRequest::workerId)
                    .containsExactlyInAnyOrder("fork-0", "fork-1", "fork-2");

            // A subsequent flush before completion retries only the unacknowledged entries with their original IDs.
            LocalResultDelivery.flushSession(client, "run");
            assertThat(requests).hasSize(5);
            assertThat(requests.subList(3, 5)).containsExactlyInAnyOrderElementsOf(requests.subList(0, 2));
        }, 2, false);
    }

    @Test
    void fallsBackToOriginalIdsOnACoordinatorThatIgnoresTheBatchFormat() throws Exception {
        withJournal((client, requests) -> {
            var delivery = new LocalResultDelivery(client, "run", "local-host", 0);
            delivery.accept(event(1, null));
            delivery.accept(event(2, null));
            delivery.flush();
            assertThat(requests).hasSize(3);
            var batch = requests.getFirst();
            assertThat(batch.batch()).isTrue();
            assertThat(requests.subList(1, 3)).extracting(ReportLocalTestsRequest::deliveryId)
                    .containsExactlyElementsOf(batch.deliveries().stream().map(ReportLocalTestsRequest.Delivery::id).toList());
            LocalResultDelivery.flushSession(client, "run");
            assertThat(requests).hasSize(3);
        }, 0, true);
    }

    @Test
    void preservesAnOversizeResultBySendingItOnItsOwnInJournalOrder() throws Exception {
        withJournal((client, requests) -> {
            var delivery = new LocalResultDelivery(client, "run", "local-host", 0);
            String large = "é".repeat(ReportLocalTestsRequest.MAX_BATCH_BYTES / 2);
            delivery.accept(event(1, null));
            delivery.accept(event(2, large));
            delivery.accept(event(3, null));
            delivery.accept(event(4, null));
            delivery.flush();
            assertThat(requests).hasSize(3);
            assertThat(requests.get(1).batch()).isFalse();
            assertThat(requests.get(1).executions()).singleElement()
                    .satisfies(event -> assertThat(event.errorMessage()).isEqualTo(large));
            assertThat(requests.getLast().batch()).isTrue();
            assertThat(requests.stream().flatMap(request -> executions(request).stream())
                    .map(WorkerTestEventPayload::testName)).containsExactly("test-1", "test-2", "test-3", "test-4");
        }, 0, false);
    }

    private static List<WorkerTestEventPayload> executions(ReportLocalTestsRequest request) {
        return request.batch() ? request.deliveries().stream().map(ReportLocalTestsRequest.Delivery::execution).toList()
                : request.executions();
    }

    private static WorkerTestEventPayload event(int index, String error) {
        return new WorkerTestEventPayload("local", "", 1, "unit", "pkg.Test", "test-" + index,
                error == null ? TestOutcomeStatus.PASSED : TestOutcomeStatus.FAILED, 1L, error, null, List.of());
    }

    private void withJournal(Scenario scenario, int failedRequests, boolean legacyCoordinator) throws Exception {
        var attempts = new AtomicInteger();
        String previousHome = System.getProperty("user.home");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<ReportLocalTestsRequest> requests = new CopyOnWriteArrayList<>();
        server.createContext("/api/v1/sessions/run/local-tests", exchange -> {
            try (exchange) {
                var request = DistributionJson.fromJson(
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
                        ReportLocalTestsRequest.class);
                requests.add(request);
                if (attempts.getAndIncrement() < failedRequests) {
                    exchange.sendResponseHeaders(503, -1);
                } else {
                    var body = DistributionJson.mapper().writeValueAsBytes(request.batch() && !legacyCoordinator
                            ? Map.of("recorded", request.deliveries().size(), ReportLocalTestsRequest.BATCH_ACCEPTED, true)
                            : Map.of("recorded", request.executions().size()));
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            }
        });
        server.start();
        try {
            System.setProperty("user.home", home.toString());
            var client = new CoordinatorHttpClient("http://127.0.0.1:" + server.getAddress().getPort(), null, 5_000);
            scenario.run(client, requests);
        } finally {
            server.stop(0);
            System.setProperty("user.home", previousHome);
        }
    }

    @FunctionalInterface
    private interface Scenario {
        void run(CoordinatorHttpClient client, List<ReportLocalTestsRequest> requests) throws Exception;
    }
}
