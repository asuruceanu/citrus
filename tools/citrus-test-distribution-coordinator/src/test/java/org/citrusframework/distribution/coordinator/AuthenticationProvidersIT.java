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
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;
import java.util.concurrent.TimeUnit;

import org.citrusframework.distribution.config.DistributionJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

@org.junit.jupiter.api.parallel.ResourceLock(org.junit.jupiter.api.parallel.Resources.SYSTEM_PROPERTIES)
class AuthenticationProvidersIT extends AccountHttpFixture {
    @Test
    void callbackMatchesVerifiedIdentityAndBindsEachBrowserChoice() throws Exception {
        var provider = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var profile = new java.util.concurrent.atomic.AtomicReference<>("{\"id\":123,\"login\":\"octo\",\"name\":\"First Last\"}");
        var emails = new java.util.concurrent.atomic.AtomicReference<>("[{\"primary\":true,\"verified\":true,\"email\":\"private@example.org\"}]");
        var orgs = new java.util.concurrent.atomic.AtomicReference<>("[{\"login\":\"Team\"}]");
        provider.createContext("/", exchange -> {
            String json = switch (exchange.getRequestURI().getPath()) {
                case "/login/oauth/access_token" -> "{\"access_token\":\"fixture-token\",\"token_type\":\"bearer\"}";
                case "/user" -> profile.get();
                case "/user/emails" -> emails.get();
                case "/user/orgs" -> orgs.get();
                default -> "{}";
            };
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            byte[] bytes = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        provider.start();
        String site = "http://127.0.0.1:" + provider.getAddress().getPort();
        String previous = System.getProperty("citrus.test.distribution.encryptionKey");
        System.setProperty("citrus.test.distribution.encryptionKey", "base64:" + java.util.Base64.getEncoder().encodeToString(new byte[32]));
        try (var server = new DistributionCoordinatorServer(config(), UnaryOperator.identity(), 8192, System::currentTimeMillis,
                new org.citrusframework.distribution.auth.GitHubLoginService.Endpoints(site, site))) {
            server.start();
            String[] admin = adminHeaders(server);
            String path = "/api/admin/authentication-providers/github";
            String[] headers = {"X-CSRF-Token", admin[1], "Content-Type", "application/json"};
            for (var invalid : java.util.Map.of("clientId", "x".repeat(256),
                    "clientSecret", "x".repeat(3039), "allowedOrganizations", java.util.List.of("bad/org")).entrySet()) {
                String body = org.citrusframework.distribution.config.DistributionJson.mapper()
                        .writeValueAsString(java.util.Map.of(invalid.getKey(), invalid.getValue()));
                var rejected = browser("PATCH", path, admin[0], body, headers);
                assertThat(rejected.statusCode()).isEqualTo(400);
                assertThat(org.citrusframework.distribution.config.DistributionJson.mapper().readTree(rejected.body())
                        .get("field").asString()).isEqualTo(invalid.getKey());
            }
            assertThat(toggle(admin[0], admin[1], "{\"enabled\":false}").statusCode()).isEqualTo(200);
            assertThat(browser("PATCH", path, admin[0], """
                    {"enabled":true,"clientId":"client","clientSecret":"secret","allowedOrganizations":["team"]}
                    """, headers).statusCode()).isEqualTo(200);
            var checked = beginAttempt(true);
            var unchecked = beginAttempt(false);
            var first = callback(unchecked);
            assertThat(first.headers().firstValue("Location")).contains("/ui/index.html");
            assertThat(first.headers().allValues("Set-Cookie")).noneMatch(v -> v.startsWith("CTD_REMEMBER=") && !v.contains("Max-Age=0"));
            String session = cookie(first, "CTD_SESSION");
            var account = browser("GET", "/api/account", session, "");
            assertThat(field(account, "firstName")).isEqualTo("First");
            assertThat(DistributionJson.mapper().readTree(account.body()).get("canChangePassword").asBoolean()).isFalse();
            String csrf = field(account, "csrfToken");
            String[] human = {"X-CSRF-Token", csrf, "Content-Type", "application/json"};
            assertThat(browser("POST", "/api/account/change-password", session, "{}", human).statusCode()).isEqualTo(403);
            assertThat(browser("POST", "/api/account", session, "{\"firstName\":\"Edited\",\"lastName\":\"\"}", human).statusCode()).isEqualTo(200);
            profile.set("{\"id\":123,\"login\":\"octo\",\"name\":\"Different Name\"}");
            var second = callback(checked);
            assertThat(cookie(second, "CTD_REMEMBER")).isNotEqualTo("CTD_REMEMBER=");
            var returning = browser("GET", "/api/account", cookie(second, "CTD_SESSION"), "");
            assertThat(field(returning, "firstName")).isEqualTo("Edited");
            assertThat(field(returning, "lastName")).isEmpty();
            assertDenied(callback(checked));
            var pending = beginAttempt(false);
            browser("PATCH", path, admin[0], "{\"enabled\":false}", headers);
            browser("PATCH", path, admin[0], "{\"enabled\":true}", headers);
            assertDenied(callback(pending));
            assertThat(browser("GET", "/api/account", session, "").statusCode()).isEqualTo(200);
            profile.set("{\"id\":456,\"login\":\"different\"}");
            assertDenied(callback(beginAttempt(false)));
            emails.set("[{\"primary\":true,\"verified\":false,\"email\":\"x@example.org\"}]");
            assertDenied(callback(beginAttempt(false)));
            emails.set("[{\"primary\":true,\"verified\":true,\"email\":\"x@example.org\"}]");
            orgs.set("[]");
            assertDenied(callback(beginAttempt(false)));
            orgs.set("[{\"login\":\"team\"}]");
            profile.set("{\"id\":123,\"login\":\"octo\",\"email\":\"public@example.org\"}");
            emails.set("[]");
            assertDenied(callback(beginAttempt(false)));
            emails.set("[{\"primary\":true,\"verified\":true,\"email\":\"renamed@example.org\"}]");
            var renamed = callback(beginAttempt(false));
            var current = browser("GET", "/api/account", cookie(renamed, "CTD_SESSION"), "");
            assertThat(field(current, "firstName")).isEqualTo("Edited");
            assertThat(field(current, "email")).isEqualTo("renamed@example.org");
            assertThat(browser("DELETE", "/api/users/" + field(current, "id"), admin[0], "", headers).statusCode()).isEqualTo(200);
            assertDenied(callback(beginAttempt(false)));
            profile.set("{\"id\":567,\"login\":\"fallback\"}");
            emails.set("[{\"primary\":true,\"verified\":true,\"email\":\"new@example.org\"}]");
            var fallback = callback(beginAttempt(false));
            assertThat(field(browser("GET", "/api/account", cookie(fallback, "CTD_SESSION"), ""), "firstName")).isEqualTo("fallback");
        } finally {
            provider.stop(0);
            if (previous == null) System.clearProperty("citrus.test.distribution.encryptionKey");
            else System.setProperty("citrus.test.distribution.encryptionKey", previous);
        }
    }

    private String[] beginAttempt(boolean remember) throws Exception {
        var start = browser("GET", "/oauth2/authorization/github?rememberMe=" + remember, "", "");
        String query = URI.create(start.headers().firstValue("Location").orElseThrow()).getQuery();
        String state = java.util.Arrays.stream(query.split("&")).filter(v -> v.startsWith("state=")).findFirst().orElseThrow().substring(6);
        return new String[]{state, cookie(start, "CTD_GH_" + state)};
    }

    private HttpResponse<String> callback(String[] attempt) throws Exception {
        return browser("GET", "/login/oauth2/code/github?code=fixture&state=" + attempt[0], attempt[1], "");
    }

    private void assertDenied(HttpResponse<String> response) {
        assertThat(response.headers().firstValue("Location")).contains("/ui/index.html#/login?error=github");
        assertThat(response.headers().allValues("Set-Cookie")).noneMatch(v -> v.startsWith("CTD_SESSION=") || v.startsWith("CTD_REMEMBER="));
    }

    @Test
    void atomicSettingsPreserveSecretsAndDisableNewAttempts() throws Exception {
        String previous = System.getProperty("citrus.test.distribution.encryptionKey");
        try {
            System.setProperty("citrus.test.distribution.encryptionKey", "base64:" +
                    java.util.Base64.getEncoder().encodeToString(new byte[32]));
            try (var server = new DistributionCoordinatorServer(config())) {
                server.start();
                var admin = adminHeaders(server);
                String path = "/api/admin/authentication-providers/github";
                String[] headers = {"X-CSRF-Token", admin[1], "Content-Type", "application/json"};
                var settings = browser("GET", path, admin[0], "");
                assertThat(settings.statusCode()).isEqualTo(200);
                assertThat(settings.body()).contains("\"secretConfigured\":false");
                assertThat(browser("PATCH", path, admin[0], "{\"enabled\":true}", headers).statusCode()).isEqualTo(400);
                var save = browser("PATCH", path, admin[0], """
                        {"enabled":true,"clientId":"gh-client","clientSecret":"sensitive","allowedOrganizations":["team"]}
                        """, headers);
                assertThat(save.statusCode()).isEqualTo(200);
                assertThat(save.body()).contains("\"secretConfigured\":true").doesNotContain("sensitive");
                assertThat(browser("GET", "/api/auth/info", "", "").body()).contains("\"github\":{\"enabled\":true}");
                var begin = browser("GET", "/oauth2/authorization/github?rememberMe=true", "", "");
                assertThat(begin.statusCode()).isEqualTo(302);
                assertThat(begin.headers().firstValue("Location").orElseThrow()).contains("github.com", "state=", "gh-client");
                assertThat(browser("PATCH", path, admin[0], "{\"enabled\":false,\"clientSecret\":\"\"}", headers)
                        .body()).contains("\"secretConfigured\":true");
                assertPublicRegistration(true);
                assertThat(browser("GET", "/api/account", admin[0], "").statusCode()).isEqualTo(200);
                assertThat(browser("PATCH", path, admin[0], "{\"enabled\":false,\"clearSecret\":true}", headers)
                        .body()).contains("\"secretConfigured\":false");
            }
        } finally {
            if (previous == null) {
                System.clearProperty("citrus.test.distribution.encryptionKey");
            } else {
                System.setProperty("citrus.test.distribution.encryptionKey", previous);
            }
        }
    }
}
