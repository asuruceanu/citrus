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

package org.citrusframework.mvn.distribution;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.http.WebSocketBase;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketClientOptions;
import io.vertx.core.http.WebSocketConnectOptions;
import org.citrusframework.distribution.coordinator.AuthenticatedTestCluster;

/** Stands between a worker and the coordinator. Passes everything on unchanged and records what a test needs to see. */
final class RecordingProxy implements AutoCloseable {

    private static final String HOST = "localhost";
    private static final String BLOBS = "/api/v1/cache/blobs/";
    /** As much as the coordinator accepts. */
    private static final int MAX_MESSAGE_BYTES = 2 * 1024 * 1024;
    /** Belong to one connection, so each side of the proxy sets its own. */
    private static final Set<String> CONNECTION_HEADERS = Set.of("host", "connection", "upgrade", "transfer-encoding");

    private final Vertx vertx = Vertx.vertx();
    private final int coordinatorPort;
    private final HttpClient http;
    private final WebSocketClient webSockets;
    private final HttpServer server;
    private final List<String> toCoordinator = new CopyOnWriteArrayList<>();
    private final List<String> toWorker = new CopyOnWriteArrayList<>();
    private final List<String> downloads = new CopyOnWriteArrayList<>();

    RecordingProxy(int coordinatorPort) throws Exception {
        this.coordinatorPort = coordinatorPort;
        // The coordinator's certificate is made for this test run only.
        http = vertx.createHttpClient(new HttpClientOptions().setSsl(true).setTrustAll(true).setVerifyHost(false));
        webSockets = vertx.createWebSocketClient(new WebSocketClientOptions().setSsl(true).setTrustAll(true).setVerifyHost(false)
                .setMaxFrameSize(MAX_MESSAGE_BYTES).setMaxMessageSize(MAX_MESSAGE_BYTES));
        server = vertx.createHttpServer(AuthenticatedTestCluster.serverTls()
                        .setMaxWebSocketFrameSize(MAX_MESSAGE_BYTES).setMaxWebSocketMessageSize(MAX_MESSAGE_BYTES))
                .requestHandler(this::forward).listen(0, HOST)
                .toCompletionStage().toCompletableFuture().get(1, TimeUnit.MINUTES);
    }

    String baseUrl() {
        return "https://" + HOST + ":" + server.actualPort();
    }

    /** The WebSocket messages from the worker, as they arrive at the coordinator. */
    List<String> toCoordinator() {
        return List.copyOf(toCoordinator);
    }

    /** The WebSocket messages from the coordinator. */
    List<String> toWorker() {
        return List.copyOf(toWorker);
    }

    /** The digests of the files that the worker asked for, in order. */
    List<String> downloads() {
        return List.copyOf(downloads);
    }

    private void forward(HttpServerRequest request) {
        request.pause();
        Future<Void> forwarded = "websocket".equalsIgnoreCase(request.getHeader("Upgrade"))
                ? connect(request) : send(request);
        forwarded.onFailure(error -> {
            if (!request.response().ended()) {
                request.response().setStatusCode(502).end(error.toString());
            }
        });
    }

    private Future<Void> send(HttpServerRequest request) {
        if (request.method() == HttpMethod.GET && request.path().startsWith(BLOBS)) {
            downloads.add(request.path().substring(BLOBS.length()));
        }
        return http.request(new RequestOptions().setHost(HOST).setPort(coordinatorPort).setMethod(request.method())
                        .setURI(request.uri()).setHeaders(endToEnd(request.headers())))
                .compose(outgoing -> outgoing.send(request))
                .compose(incoming -> {
                    var response = request.response().setStatusCode(incoming.statusCode());
                    response.headers().addAll(endToEnd(incoming.headers()));
                    if (!response.headers().contains("Content-Length")) {
                        response.setChunked(true);
                    }
                    return incoming.pipeTo(response);
                });
    }

    private Future<Void> connect(HttpServerRequest request) {
        return webSockets.connect(new WebSocketConnectOptions().setHost(HOST).setPort(coordinatorPort)
                        .setURI(request.uri()).setHeaders(endToEnd(request.headers())))
                .compose(coordinator -> {
                    coordinator.pause();
                    var upgrade = request.toWebSocket();
                    request.resume();
                    return upgrade.<Void>map(worker -> {
                        relay(worker, coordinator, toCoordinator);
                        relay(coordinator, worker, toWorker);
                        coordinator.resume();
                        return null;
                    });
                });
    }

    private static void relay(WebSocketBase from, WebSocketBase to, List<String> messages) {
        from.textMessageHandler(message -> {
            messages.add(message);
            to.writeTextMessage(message);
        });
        from.closeHandler(closed -> to.close());
    }

    private static MultiMap endToEnd(MultiMap headers) {
        MultiMap kept = MultiMap.caseInsensitiveMultiMap();
        headers.forEach((name, value) -> {
            String lowerCase = name.toLowerCase(Locale.ROOT);
            if (!CONNECTION_HEADERS.contains(lowerCase) && !lowerCase.startsWith("sec-websocket-")) {
                kept.add(name, value);
            }
        });
        return kept;
    }

    @Override
    public void close() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(1, TimeUnit.MINUTES);
    }
}
