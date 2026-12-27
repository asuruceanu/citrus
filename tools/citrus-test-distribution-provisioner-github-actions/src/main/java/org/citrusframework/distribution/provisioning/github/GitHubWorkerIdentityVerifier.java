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

import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import org.citrusframework.distribution.provisioning.WorkerProvisioner.Identity;
import org.citrusframework.distribution.provisioning.WorkerReservation.Lookup;

import static org.citrusframework.distribution.provisioning.github.GitHubActionsClient.JSON;

final class GitHubWorkerIdentityVerifier {
    private static final String ISSUER = "https://token.actions.githubusercontent.com";
    private final URI jwks;
    private final Clock clock;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private Map<String, PublicKey> keys = Map.of();
    private long refreshAt;
    private long nextRefreshAttempt;

    GitHubWorkerIdentityVerifier() {
        this(URI.create(ISSUER + "/.well-known/jwks"), Clock.systemUTC());
    }

    GitHubWorkerIdentityVerifier(URI jwks, Clock clock) {
        this.jwks = jwks;
        this.clock = clock;
    }

    Optional<Identity> verify(Lookup lookup, String assertion) {
        if (lookup.handle() == null || assertion == null || assertion.length() > 32768) return Optional.empty();
        try {
            String[] parts = assertion.split("\\.", -1);
            if (parts.length != 3) return Optional.empty();
            var decoder = Base64.getUrlDecoder();
            var header = JSON.readTree(decoder.decode(parts[0]));
            if (!"RS256".equals(header.path("alg").asString(""))) return Optional.empty();
            var key = signingKey(header.path("kid").asString(""));
            if (key == null) return Optional.empty();
            var verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(key);
            verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!verifier.verify(decoder.decode(parts[2]))) return Optional.empty();
            var claims = JSON.readTree(decoder.decode(parts[1]));
            var reservation = lookup.reservation();
            var settings = reservation.settings();
            String ref = "refs/heads/" + settings.get("ref");
            long now = clock.instant().getEpochSecond();
            long expiry = claims.path("exp").asLong(0);
            String repository = claims.path("repository").asString("");
            if (!repository.equalsIgnoreCase(settings.get("repository"))) return Optional.empty();
            var expected = Map.ofEntries(
                    Map.entry("iss", ISSUER), Map.entry("aud", "urn:ctd:reservation:" + reservation.reservationId()),
                    Map.entry("repository_id", settings.get("repositoryId")),
                    Map.entry("ref", ref),
                    Map.entry("workflow_ref", repository + "/.github/workflows/" + settings.get("workflow") + "@" + ref),
                    Map.entry("run_id", lookup.handle()), Map.entry("run_attempt", "1"),
                    Map.entry("event_name", "workflow_dispatch"), Map.entry("environment", "ctd-" + reservation.poolId()));
            if (expiry <= now || claims.path("nbf").asLong(Long.MAX_VALUE) > now
                    || claims.path("iat").asLong(Long.MAX_VALUE) > now
                    || expected.entrySet().stream().anyMatch(e -> !e.getValue().equals(claims.path(e.getKey()).asString("")))) {
                return Optional.empty();
            }
            return Optional.of(new Identity(lookup.handle(), "1", Instant.ofEpochSecond(expiry)));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception invalid) {
            return Optional.empty();
        }
    }

    private synchronized PublicKey signingKey(String id) throws Exception {
        long now = clock.millis();
        if (now >= nextRefreshAttempt && (now >= refreshAt || !keys.containsKey(id))) {
            nextRefreshAttempt = now + 5_000;
            var request = HttpRequest.newBuilder(jwks).timeout(Duration.ofSeconds(10)).build();
            var response = GitHubActionsClient.send(http, request);
            if (response.statusCode() != 200) return null;
            var loaded = new HashMap<String, PublicKey>();
            for (var item : JSON.readTree(response.body()).path("keys")) {
                if (!"RSA".equals(item.path("kty").asString("")) || !"sig".equals(item.path("use").asString("sig"))) continue;
                var decoder = Base64.getUrlDecoder();
                var n = new BigInteger(1, decoder.decode(item.path("n").asString("")));
                var e = new BigInteger(1, decoder.decode(item.path("e").asString("")));
                if (n.bitLength() >= 2048) loaded.put(item.path("kid").asString(""),
                        KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(n, e)));
            }
            keys = Map.copyOf(loaded);
            refreshAt = clock.millis() + 60_000;
        }
        return now < refreshAt ? keys.get(id) : null;
    }
}
