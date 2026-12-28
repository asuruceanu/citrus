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
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.WorkerRegisterPayload;
import org.citrusframework.distribution.model.WorkerWsMessage;

import static org.assertj.core.api.Assertions.assertThat;

/** HTTP and WebSocket helpers that drive a {@link DistributionCoordinatorServer} like a client and a worker. */
final class WorkerTestClient {

    private static final HttpClient HTTP_CLIENT = AuthenticatedTestCluster.http;

    private WorkerTestClient() {
    }

    static HttpResponse<String> api(String method, String url, Object body) throws Exception {
        var request = AuthenticatedTestCluster.request(URI.create(url)).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(DistributionJson.toJson(body)));
        return HTTP_CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    static HttpResponse<String> postJson(String url, Object body) throws Exception {
        URI uri = URI.create(url);
        if (body instanceof org.citrusframework.distribution.model.SubmitWorkRequest work && work.classpathArtifacts() != null) {
            String cache = url.substring(0,url.lastIndexOf('/'))+"/cache";
            var files = new java.util.LinkedHashSet<>(work.classpathArtifacts());
            if (work.runner() != null) files.addAll(work.runner().all());
            for (var artifact : files) {
                assertThat(AuthenticatedTestCluster.declare(cache, java.util.List.of(artifact.sha256())).statusCode()).isEqualTo(200);
                var upload = AuthenticatedTestCluster.ci(URI.create(cache+"/blobs/"+artifact.sha256()))
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[Math.toIntExact(artifact.sizeBytes())])).build();
                assertThat(HTTP_CLIENT.send(upload,HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(201);
            }
        }
        var builder = uri.getPath().startsWith("/api/v1/sessions") ? AuthenticatedTestCluster.ci(uri) : AuthenticatedTestCluster.request(uri);
        return HTTP_CLIENT.send(builder.header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(DistributionJson.toJson(body))).build(), HttpResponse.BodyHandlers.ofString());
    }

    static WebSocket connectWorker(String wsUrl, WsCollector collector, WorkerRegisterPayload registerPayload) {
        var fixture = AuthenticatedTestCluster.forUri(URI.create(wsUrl));
        String pool = registerPayload.poolId();
        String secret = registerPayload.registrationKey();
        String keyId;
        if (pool == null) {
            var testPool = fixture.workerPool(registerPayload.capabilities());
            pool = testPool.pool().poolId();
            secret = testPool.generatedKey().secretKey();
            keyId = testPool.generatedKey().metadata().keyId();
        } else {
            String candidate = secret;
            keyId = fixture.server.store().listRegistrationKeys(pool).stream()
                    .filter(key -> RegistrationKeyCrypto.verifySecret(candidate,key.keyHash()))
                    .findFirst().orElseThrow().metadata().keyId();
        }
        WebSocket ws = HTTP_CLIENT.newWebSocketBuilder().header("X-CTD-Pool-Id",pool)
                .header("X-CTD-Registration-Key-Id",keyId).header("Authorization","Bearer "+secret)
                .buildAsync(URI.create(wsUrl), collector).join();
        @SuppressWarnings("unchecked")
        Map<String, Object> payloadMap = DistributionJson.convert(registerPayload, Map.class);
        payloadMap.remove("registrationKey");
        payloadMap.put("poolId",pool);
        sendWs(ws, WorkerWsMessage.WORKER_REGISTER, payloadMap);
        return ws;
    }

    static void sendWs(WebSocket ws, String type, Map<String, Object> payload) {
        ws.sendText(DistributionJson.toJson(new WorkerWsMessage(type, payload)), true).join();
    }

    static final class WsCollector implements WebSocket.Listener {
        final CompletableFuture<Integer> closeCode = new CompletableFuture<>();
        volatile String closeReason;
        private final StringBuilder buffer = new StringBuilder();
        private final BlockingQueue<WorkerWsMessage> messages = new LinkedBlockingQueue<>();

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                String json = buffer.toString();
                buffer.setLength(0);
                messages.offer(DistributionJson.fromJson(json, WorkerWsMessage.class));
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closeReason = reason;
            closeCode.complete(statusCode);
            return null;
        }

        WorkerWsMessage nextMessage() throws InterruptedException {
            WorkerWsMessage msg = messages.poll(5, TimeUnit.SECONDS);
            assertThat(msg).as("Expected WebSocket message within 5s").isNotNull();
            return msg;
        }

        WorkerWsMessage pollMessage(long timeoutMs) throws InterruptedException {
            return messages.poll(timeoutMs, TimeUnit.MILLISECONDS);
        }
    }
}
