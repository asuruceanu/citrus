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

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** All authenticated calls stay on the configured API origin. Response bodies never enter diagnostics. */
final class GitHubActionsClient {
    static final JsonMapper JSON = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final URI origin;
    private final AtomicLong retryAt = new AtomicLong();

    GitHubActionsClient(URI origin) {
        this.origin = origin;
    }

    static class RetryableFailure extends IOException {
        RetryableFailure(String message, Throwable cause) { super(message, cause); }
    }

    static final class RetryWindowActive extends RetryableFailure {
        RetryWindowActive() { super("GitHub retry window is active", null); }
    }

    record Reply(int status, JsonNode body, boolean throttled) {
        JsonNode require(int expected) throws IOException {
            if (throttled || status >= 500) throw new RetryableFailure("GitHub returned HTTP " + status, null);
            if (status != expected) throw new IOException("GitHub returned HTTP " + status);
            return body;
        }
    }

    static HttpResponse<String> send(HttpClient client, HttpRequest request) throws IOException, InterruptedException {
        var exchange = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return exchange.get(request.timeout().orElseThrow().toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException failure) {
            exchange.cancel(true);
            throw new RetryableFailure("GitHub request failed", failure);
        } catch (InterruptedException interrupted) {
            exchange.cancel(true);
            throw interrupted;
        }
    }

    Reply call(String method, String path, String bearer, Object payload) throws IOException {
        if (Instant.now().toEpochMilli() < retryAt.get()) throw new RetryWindowActive();
        if (!path.startsWith("/") || path.startsWith("//")) throw new IllegalArgumentException("Invalid API path");
        var builder = HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(15))
                .header("Accept", "application/vnd.github+json")
                .header("Authorization", "Bearer " + bearer)
                .header("X-GitHub-Api-Version", "2026-03-10");
        if (payload != null) builder.header("Content-Type", "application/json");
        var request = builder.method(method, payload == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload))).build();
        try {
            var response = send(http, request);
            boolean throttled = response.statusCode() == 429;
            if (response.statusCode() == 403 || throttled) {
                long retry = response.headers().firstValueAsLong("Retry-After").orElse(0);
                long reset = response.headers().firstValue("X-RateLimit-Remaining").filter("0"::equals)
                        .map(v -> response.headers().firstValueAsLong("X-RateLimit-Reset").orElse(0)).orElse(0L);
                Instant now = Instant.now();
                throttled |= retry > 0 || reset > now.getEpochSecond() || response.body().contains("secondary rate limit");
                if (throttled && retry <= 0 && reset <= now.getEpochSecond()) {
                    retry = 60;
                }
                retryAt.accumulateAndGet(Math.max(now.plusSeconds(retry).toEpochMilli(),
                        Instant.ofEpochSecond(reset).toEpochMilli()), Math::max);
            }
            var data = response.statusCode() >= 400 || response.body().isBlank()
                    ? JSON.createObjectNode() : JSON.readTree(response.body());
            return new Reply(response.statusCode(), data, throttled);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while contacting GitHub", e);
        }
    }
}
