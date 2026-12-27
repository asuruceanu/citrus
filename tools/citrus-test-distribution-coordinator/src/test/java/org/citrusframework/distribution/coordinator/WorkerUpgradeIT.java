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
import java.net.http.*;
import java.nio.file.*;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.*;
import org.citrusframework.distribution.config.DistributionJson;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** Exercises TLS and upgrade status with the same JVM hostname and CA checks as the worker. */
class WorkerUpgradeIT extends AccountHttpFixture {
    @Test
    void upgradesOnlyWithTrustedTlsAndTheBoundActiveKey() throws Exception {
        Path keys = directory.resolve("keys.p12");
        var keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        var generate = new ProcessBuilder(keytool, "-genkeypair", "-alias", "server", "-keyalg", "RSA",
                "-storetype", "PKCS12", "-keystore", keys.toString(), "-storepass", "temporary",
                "-dname", "CN=localhost", "-ext", "SAN=IP:127.0.0.1,DNS:localhost").start();
        assertThat(generate.waitFor()).isZero();
        var keyStore = KeyStore.getInstance(keys.toFile(), "temporary".toCharArray());
        Path cert = pem("CERTIFICATE", keyStore.getCertificate("server").getEncoded());
        Path key = pem("PRIVATE KEY", keyStore.getKey("server", "temporary".toCharArray()).getEncoded());
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(keyStore);
        var ssl = SSLContext.getInstance("TLS");
        ssl.init(null, trust.getTrustManagers(), null);
        client = HttpClient.newBuilder().sslContext(ssl).build();
        var config = DistributionCoordinatorConfig.builder().host("127.0.0.1").port(0).tls(cert, key)
                .cacheDir(directory.resolve("cache")).jdbcUrl("jdbc:hsqldb:file:" + directory.resolve("db")).build();
        try (var server = new DistributionCoordinatorServer(config)) {
            server.start();
            var admin = adminHeaders(server);
            String[] headers = {"Content-Type", "application/json", "X-CSRF-Token", admin[1]};
            var result = browser("POST", "/api/v1/agent-pools", admin[0],
                    "{\"displayName\":\"TLS pool\",\"generateRegistrationKey\":true}", headers);
            var pool = DistributionJson.mapper().readTree(result.body());
            String id = pool.get("pool").get("poolId").asString();
            var generated = pool.get("generatedKey");
            String keyId = generated.get("metadata").get("keyId").asString();
            String secret = generated.get("secretKey").asString();
            URI uri = URI.create(baseUrl.replace("https:", "wss:") + "/ws/v1/worker");
            assertThatThrownBy(() -> HttpClient.newHttpClient().newWebSocketBuilder()
                    .buildAsync(uri, new WebSocket.Listener() {}).join()).hasRootCauseInstanceOf(java.security.cert.CertPathBuilderException.class);
            assertUnauthorized(uri, id, "wrong", secret);
            var closed = new CompletableFuture<Integer>();
            var ws = handshake(uri, id, keyId, secret, new WebSocket.Listener() {
                @Override public java.util.concurrent.CompletionStage<?> onClose(WebSocket s, int code, String reason) {
                    closed.complete(code);
                    return null;
                }
            }).get(5, TimeUnit.SECONDS);
            var revoked = browser("POST", "/api/v1/agent-pools/" + id + "/keys/" + keyId + "/revoke", admin[0], "", headers);
            assertThat(revoked.statusCode()).isBetween(200, 204);
            ws.sendText("{\"type\":\"worker.register\",\"payload\":{\"workerId\":\"unit\"}}", true).join();
            ws.request(4);
            assertThat(closed.get(5, TimeUnit.SECONDS)).isEqualTo(4003);
            assertUnauthorized(uri, id, keyId, secret);
        }
    }

    private CompletableFuture<WebSocket> handshake(URI uri, String pool, String id, String secret, WebSocket.Listener listener) {
        return client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5)).header("X-CTD-Pool-Id", pool)
                .header("X-CTD-Registration-Key-Id", id).header("Authorization", "Bearer " + secret).buildAsync(uri, listener);
    }

    private void assertUnauthorized(URI uri, String pool, String id, String secret) {
        assertThatThrownBy(() -> handshake(uri, pool, id, secret, new WebSocket.Listener() {}).join())
                .cause().isInstanceOfSatisfying(WebSocketHandshakeException.class,
                        e -> assertThat(e.getResponse().statusCode()).isEqualTo(401));
    }

    private Path pem(String type, byte[] data) throws Exception {
        return Files.writeString(directory.resolve(type + ".pem"), "-----BEGIN " + type + "-----\n"
                + Base64.getMimeEncoder(64, new byte[]{10}).encodeToString(data) + "\n-----END " + type + "-----\n");
    }
}
