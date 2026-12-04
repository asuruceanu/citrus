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

package org.citrusframework.distribution.provisioning.github;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.sun.net.httpserver.HttpServer;
import org.citrusframework.distribution.provisioning.WorkerReservation;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.citrusframework.distribution.provisioning.github.GitHubActionsClient.JSON;

class GitHubWorkerIdentityVerifierTest {
    @Test
    void verifiesExactlyOneRepositoryWorkflowPoolRunAndAttempt() throws Exception {
        var key = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        var rsa = (RSAPublicKey) key.getPublic();
        var enc = Base64.getUrlEncoder().withoutPadding();
        var jwks = JSON.writeValueAsBytes(Map.of("keys", List.of(Map.of("kid", "one", "kty", "RSA", "use", "sig",
                "n", enc.encodeToString(rsa.getModulus().toByteArray()), "e", enc.encodeToString(rsa.getPublicExponent().toByteArray())))));
        var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/keys", x -> { x.sendResponseHeaders(200, jwks.length); x.getResponseBody().write(jwks); x.close(); });
        server.start();
        try {
            var verifier = new GitHubWorkerIdentityVerifier(URI.create("http://localhost:" + server.getAddress().getPort() + "/keys"),
                    Clock.fixed(Instant.ofEpochSecond(500), ZoneOffset.UTC));
            var reservation = new WorkerReservation("reserve", "session", "pool", 3, Map.of("repository", "org/repo",
                    "repositoryId", "7", "workflow", "ctd.yml", "ref", "main"), Map.of());
            var lookup = new WorkerReservation.Lookup(reservation, "42");
            var claims = Map.ofEntries(Map.entry("iss", "https://token.actions.githubusercontent.com"), Map.entry("aud", "urn:ctd:reservation:reserve"),
                    Map.entry("repository", "org/repo"), Map.entry("repository_id", "7"), Map.entry("ref", "refs/heads/main"),
                    Map.entry("workflow_ref", "org/repo/.github/workflows/ctd.yml@refs/heads/main"), Map.entry("run_id", "42"),
                    Map.entry("run_attempt", "1"), Map.entry("event_name", "workflow_dispatch"), Map.entry("environment", "ctd-pool"),
                    Map.entry("exp", "600"), Map.entry("nbf", "300"), Map.entry("iat", "400"));
            String header = enc.encodeToString(JSON.writeValueAsBytes(Map.of("alg", "RS256", "kid", "one")));
            for (String changed : java.util.stream.Stream.concat(java.util.stream.Stream.of("valid"), claims.keySet().stream()).toList()) {
                var payload = new HashMap<>(claims);
                if (!changed.equals("valid")) payload.put(changed, changed.equals("exp") ? "500" : "wrong");
                String signed = header + "." + enc.encodeToString(JSON.writeValueAsBytes(payload));
                var signature = Signature.getInstance("SHA256withRSA");
                signature.initSign(key.getPrivate());
                signature.update(signed.getBytes(StandardCharsets.US_ASCII));
                String token = signed + "." + enc.encodeToString(signature.sign());
                assertThat(verifier.verify(lookup, token).isPresent()).as(changed).isEqualTo(changed.equals("valid"));
                assertThat(verifier.verify(lookup, token + "a")).isEmpty();
            }
        } finally {
            server.stop(0);
        }
    }
}
