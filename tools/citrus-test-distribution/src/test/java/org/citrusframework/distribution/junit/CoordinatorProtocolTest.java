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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import com.sun.net.httpserver.HttpServer;

import org.citrusframework.distribution.config.ProtocolVersion;
import org.citrusframework.distribution.model.CreateSessionRequest;
import org.citrusframework.distribution.model.SubmitWorkRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CoordinatorProtocolTest {

    private static final CreateSessionRequest CREATE = new CreateSessionRequest("citrus", "main", "abc", List.of(), 5, 0);

    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> sentProtocols = new CopyOnWriteArrayList<>();
    private final List<String> sentOwners = new CopyOnWriteArrayList<>();
    private HttpServer coordinator;

    @AfterEach
    void stopCoordinator() {
        coordinator.stop(0);
    }

    @Test
    void sendsItsProtocolAndAcceptsACoordinatorWithTheSameNumber() throws Exception {
        var client = coordinator(201, Integer.toString(ProtocolVersion.CURRENT), "{\"sessionId\":\"sess-1\"}");

        assertThat(client.createSession(CREATE).sessionId()).isEqualTo("sess-1");
        assertThat(sentProtocols).containsOnly(Integer.toString(ProtocolVersion.CURRENT));
    }

    @Test
    void abortsTheSessionAnOldCoordinatorCreatedAndRefusesIt() throws Exception {
        var client = coordinator(201, null, "{\"sessionId\":\"sess-1\"}");

        assertThatThrownBy(() -> client.createSession(CREATE))
                .isInstanceOf(ProtocolMismatchException.class)
                .hasMessageContaining("coordinator uses no protocol number")
                .hasMessageContaining("Upgrade the coordinator");
        assertThat(requests).containsExactly("/api/v1/sessions", "/api/v1/sessions/sess-1/abort");
    }

    @Test
    void abortsAManagedSessionAsItsOwner() throws Exception {
        var client = coordinator(201, null, """
                {"sessionId":"sess-1","placement":{"poolId":"pool","configurationRevision":1,"ownershipGeneration":3,
                "startupState":"NOT_STARTED","startupChangedAt":0,"eventHighWaterMark":0}}""");
        client.owner("owner-token", 0);

        assertThatThrownBy(() -> client.createSession(CREATE)).isInstanceOf(ProtocolMismatchException.class);

        assertThat(requests).containsExactly("/api/v1/sessions", "/api/v1/sessions/sess-1/abort");
        assertThat(sentOwners).containsExactly("owner-token/null", "owner-token/3");
    }

    @Test
    void refusesAnOldCoordinatorOnSubmission() throws Exception {
        var client = coordinator(200, null, "{\"partitionIds\":[]}");

        assertThatThrownBy(() -> client.submitWork("sess-1", new SubmitWorkRequest("s", "m", List.of(), java.util.Map.of(),
                List.of(), 0, 0, List.of(), List.of(), false, null, "", null, 0, null)))
                .isInstanceOf(ProtocolMismatchException.class);
    }

    @Test
    void reportsTheRefusalOfACoordinator() throws Exception {
        var client = coordinator(409, Integer.toString(ProtocolVersion.CURRENT + 1), "{\"error\":\"Protocol mismatch: upgrade the build\",\"code\":\"PROTOCOL_MISMATCH\"}");

        assertThatThrownBy(() -> client.createSession(CREATE))
                .isInstanceOf(ProtocolMismatchException.class)
                .hasMessage("Protocol mismatch: upgrade the build");
        assertThat(requests).containsExactly("/api/v1/sessions");
    }

    @Test
    void reportsOtherErrorsAsThemselves() throws Exception {
        var client = coordinator(401, null, "{\"error\":\"Unauthorized\"}");

        assertThatThrownBy(() -> client.createSession(CREATE))
                .isInstanceOf(IOException.class)
                .isNotInstanceOf(ProtocolMismatchException.class)
                .hasMessageContaining("Coordinator HTTP 401");
    }

    private CoordinatorHttpClient coordinator(int status, String protocol, String body) throws IOException {
        coordinator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        coordinator.createContext("/", exchange -> {
            try (exchange) {
                requests.add(exchange.getRequestURI().getPath());
                sentProtocols.add(String.valueOf(exchange.getRequestHeaders().getFirst(ProtocolVersion.PROTOCOL_HEADER)));
                sentOwners.add(exchange.getRequestHeaders().getFirst("X-CTD-Owner") + "/"
                        + exchange.getRequestHeaders().getFirst("X-CTD-Owner-Generation"));
                if (protocol != null) {
                    exchange.getResponseHeaders().add(ProtocolVersion.PROTOCOL_HEADER, protocol);
                }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        coordinator.start();
        return new CoordinatorHttpClient("http://127.0.0.1:" + coordinator.getAddress().getPort(), "", 2000);
    }
}
