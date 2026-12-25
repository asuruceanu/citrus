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

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

import org.citrusframework.distribution.config.DistributionJson;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AutoscalerKeysIT extends AccountHttpFixture {
    private static final String PATH = "/api/admin/autoscaler-keys";

    @Test
    void administratorIssuesListsAndRevokesAKey() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            var admin = adminHeaders(server);
            String[] headers = {"Content-Type", "application/json", "X-CSRF-Token", admin[1]};
            String pool = createPool(admin[0], headers);

            var issued = browser("POST", PATH, admin[0], "{\"name\":\"Cluster\",\"poolIds\":[\"" + pool + "\"]}", headers);

            String id = field(issued, "id");
            String key = field(issued, "key");
            assertThat(key).matches("ctas_[a-z0-9]{8}_[a-z0-9]{32}").startsWith(field(issued, "keyPrefix") + "_");
            assertThat(issued.headers().firstValue("Cache-Control")).contains("no-store");
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
            var listed = browser("GET", PATH, admin[0], "");
            assertThat(listed.statusCode()).isEqualTo(200);
            assertThat(listed.body()).contains(id, pool, "Cluster", "Active").doesNotContain(key, hash);

            var revoked = browser("DELETE", PATH + "/" + id, admin[0], "", headers);

            assertThat(revoked.statusCode()).isEqualTo(204);
            var row = DistributionJson.mapper().readTree(browser("GET", PATH, admin[0], "").body()).get(0);
            assertThat(row.get("status").asString()).isEqualTo("Revoked");
            assertThat(browser("DELETE", PATH + "/unknown", admin[0], "", headers).statusCode()).isEqualTo(404);
        }
    }

    @Test
    void refusedNamesAndPoolChoicesNameTheirField() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            var admin = adminHeaders(server);
            String[] headers = {"Content-Type", "application/json", "X-CSRF-Token", admin[1]};
            String pool = createPool(admin[0], headers);

            assertRefused("name", browser("POST", PATH, admin[0], "{\"poolIds\":[\"" + pool + "\"]}", headers));
            assertRefused("poolIds", browser("POST", PATH, admin[0], "{\"name\":\"Cluster\"}", headers));
            assertRefused("poolIds", browser("POST", PATH, admin[0], "{\"name\":\"Cluster\",\"poolIds\":[\"gone\"]}", headers));
        }
    }

    @Test
    void onlyAdministratorsWithACsrfTokenManageKeys() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            var admin = adminHeaders(server);
            assertThat(registerMember("{\"email\":\"member@example.org\",\"password\":\"Team-Fixture1234\"}").statusCode())
                    .isEqualTo(200);
            String member = cookie(browser("POST", "/api/authenticate", "", "username=member%40example.org&password=Team-Fixture1234",
                    "Content-Type", "application/x-www-form-urlencoded"), "CTD_SESSION");
            String memberCsrf = field(browser("GET", "/api/account", member, ""), "csrfToken");
            String body = "{\"name\":\"Cluster\",\"poolIds\":[\"pool\"]}";
            String[] json = {"Content-Type", "application/json"};
            String[] memberHeaders = {"Content-Type", "application/json", "X-CSRF-Token", memberCsrf};

            assertThat(browser("GET", PATH, member, "").statusCode()).isEqualTo(403);
            assertThat(browser("POST", PATH, member, body, memberHeaders).statusCode()).isEqualTo(403);
            assertThat(browser("DELETE", PATH + "/any", member, "", memberHeaders).statusCode()).isEqualTo(403);
            assertThat(browser("GET", PATH, "", "").statusCode()).isEqualTo(401);
            assertThat(browser("POST", PATH, "", body, json).statusCode()).isEqualTo(401);
            assertThat(browser("DELETE", PATH + "/any", "", "").statusCode()).isEqualTo(401);
            assertThat(browser("POST", PATH, admin[0], body, json).statusCode()).isEqualTo(403);
            assertThat(browser("DELETE", PATH + "/any", admin[0], "").statusCode()).isEqualTo(403);
        }
    }

    @Test
    void keyReadsDemandOfItsPoolAndNothingElse() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            var admin = adminHeaders(server);
            String[] headers = {"Content-Type", "application/json", "X-CSRF-Token", admin[1]};
            String a = createLimitedPool(admin[0], headers);
            String b = createLimitedPool(admin[0], headers);
            var issued = issueKey(admin[0], headers, a);
            String id = field(issued, "id");
            String key = field(issued, "key");
            String path = "/api/v1/agent-pools/" + a + "/demand";

            var demand = withKey(key, "GET", path);
            var otherInQuery = withKey(key, "GET", path + "?poolId=" + b);

            assertThat(otherInQuery.statusCode()).isEqualTo(200);
            assertThat(DistributionJson.mapper().readTree(otherInQuery.body()).get("poolId").asString()).isEqualTo(a);
            assertThat(demand.statusCode()).isEqualTo(200);
            assertThat(demand.headers().firstValue("Cache-Control")).hasValue("no-store");
            assertThat(DistributionJson.mapper().readTree(demand.body()).propertyNames()).containsExactly("poolId",
                    "waitingPartitions", "runningPartitions", "connectedWorkers", "busyWorkers", "slotsPerWorker",
                    "wantedWorkers", "minWorkers", "maxWorkers");
            assertThat(DistributionJson.mapper().readTree(demand.body()).get("wantedWorkers").asInt()).isEqualTo(1);

            assertForbidden(key, "GET", "/api/v1/agent-pools/" + b + "/demand", "/api/v1/agent-pools/unknown/demand",
                    "/api/v1/agent-pools", "/api/v1/agent-pools/" + a, "/api/v1/agent-pools/" + a + "/keys",
                    "/api/v1/sessions", "/api/v1/sessions/any/events", "/api/v1/workers", "/api/v1/usage",
                    "/api/v1/events/stream", "/api/v1/cache/blobs/" + "0".repeat(64),
                    "/api/v1/agent-pools/" + a + "%2Fdemand", "/api/v1/agent-pools/" + a + "/DEMAND",
                    path + "/", path + "/x", path + "/%2e%2e/keys", "/api/v1/agent-pools/" + a + "/%2e%2e/" + b + "/demand");
            for (String method : List.of("POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS")) {
                assertForbidden(key, method, path);
            }
            assertForbidden(key, "POST", "/api/v1/sessions", "/api/v1/cache/missing");

            assertThat(withKey(key, "GET", "/api/account").statusCode()).isEqualTo(401);
            assertThat(withKey(key, "GET", PATH).statusCode()).isEqualTo(401);
            String pair = Base64.getEncoder().encodeToString((id + ":" + key).getBytes(StandardCharsets.UTF_8));
            for (String authorization : List.of("Basic " + pair, "Bearer " + key)) {
                var token = browser("POST", "/token", "", "grant_type=client_credentials", "Content-Type",
                        "application/x-www-form-urlencoded", "Authorization", authorization);
                assertThat(token.statusCode()).isEqualTo(401);
            }
        }
    }

    @Test
    void keyIsNoWorkerCredential() throws Exception {
        // Plain HTTP is allowed so that the worker routes reach their credential check instead of asking for TLS.
        var config = DistributionCoordinatorConfig.builder().port(0).cacheDir(directory.resolve("cache"))
                .jdbcUrl("jdbc:hsqldb:file:" + directory.resolve("db") + ";shutdown=true").allowInsecureHttp(true).build();
        try (var server = new DistributionCoordinatorServer(config)) {
            server.start();
            var admin = adminHeaders(server);
            String[] headers = {"Content-Type", "application/json", "X-CSRF-Token", admin[1]};
            String pool = createLimitedPool(admin[0], headers);
            var issued = issueKey(admin[0], headers, pool);
            String[] worker = {"Authorization", "Bearer " + field(issued, "key"), "X-CTD-Pool-Id", pool,
                    "X-CTD-Registration-Key-Id", field(issued, "id")};

            assertThat(browser("GET", "/ws/v1/worker", "", "", worker).statusCode()).isEqualTo(401);
            assertThat(browser("POST", "/api/v1/worker-reservations/any/identity", "", "{}", worker).statusCode())
                    .isEqualTo(401);
        }
    }

    @Test
    void revokedKeyIsRefusedOnTheNextCall() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            var admin = adminHeaders(server);
            String[] headers = {"Content-Type", "application/json", "X-CSRF-Token", admin[1]};
            String pool = createLimitedPool(admin[0], headers);
            var issued = issueKey(admin[0], headers, pool);
            String key = field(issued, "key");
            String path = "/api/v1/agent-pools/" + pool + "/demand";
            assertThat(withKey(key, "GET", path).statusCode()).isEqualTo(200);
            assertThat(browser("DELETE", PATH + "/" + field(issued, "id"), admin[0], "", headers).statusCode()).isEqualTo(204);

            for (String refused : List.of(key, "ctas_unknown0_" + "0".repeat(32))) {
                var response = withKey(refused, "GET", path);

                assertThat(response.statusCode()).isEqualTo(401);
                assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
                assertThat(response.body()).doesNotContain("wantedWorkers", refused);
            }
        }
    }

    @Test
    void keyWorksAfterItsIssuerIsDeactivated() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            var admin = adminHeaders(server);
            String[] headers = {"Content-Type", "application/json", "X-CSRF-Token", admin[1]};
            String pool = createLimitedPool(admin[0], headers);
            String member = registeredMember(admin);
            String issuer = field(browser("GET", "/api/account", member, ""), "id");
            assertThat(browser("PUT", "/api/users/" + issuer, admin[0], "{\"authorities\":[\"ROLE_ADMIN\"]}", headers)
                    .statusCode()).isEqualTo(200);
            member = memberSession();
            String[] memberHeaders = {"Content-Type", "application/json", "X-CSRF-Token",
                    field(browser("GET", "/api/account", member, ""), "csrfToken")};
            String key = field(issueKey(member, memberHeaders, pool), "key");

            assertThat(browser("PUT", "/api/users/" + issuer, admin[0], "{\"activated\":false}", headers).statusCode())
                    .isEqualTo(200);

            assertThat(browser("GET", "/api/account", member, "").statusCode()).isEqualTo(401);
            assertThat(withKey(key, "GET", "/api/v1/agent-pools/" + pool + "/demand").statusCode()).isEqualTo(200);
        }
    }

    @Test
    void deletedPoolIsForbiddenForItsKey() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            var admin = adminHeaders(server);
            String[] headers = {"Content-Type", "application/json", "X-CSRF-Token", admin[1]};
            String pool = createLimitedPool(admin[0], headers);
            String key = field(issueKey(admin[0], headers, pool), "key");
            assertThat(browser("DELETE", "/api/v1/agent-pools/" + pool, admin[0], "", headers).statusCode()).isEqualTo(200);

            assertForbidden(key, "GET", "/api/v1/agent-pools/" + pool + "/demand");
        }
    }

    @Test
    void demandExplainsWhyThereIsNoCount() throws Exception {
        withFakeProvider(() -> {
            try (var server = new DistributionCoordinatorServer(config())) {
                server.start();
                var admin = adminHeaders(server);
                String[] headers = {"Content-Type", "application/json", "X-CSRF-Token", admin[1]};
                String unlimited = createPool(admin[0], headers);
                String key = field(issueKey(admin[0], headers, unlimited), "key");

                var withoutLimits = withKey(key, "GET", "/api/v1/agent-pools/" + unlimited + "/demand");

                assertThat(withoutLimits.statusCode()).isEqualTo(409);
                assertThat(withoutLimits.headers().firstValue("Cache-Control")).hasValue("no-store");
                assertThat(withoutLimits.body()).contains("Set minimum and maximum workers on this pool first")
                        .doesNotContain("wantedWorkers");

                var created = browser("POST", "/api/v1/agent-pools", admin[0], """
                        {"displayName":"Hosted","provisioning":{"providerId":"fake","capabilities":{},
                          "settings":{},"maxConcurrentWorkers":1}}
                        """, headers);
                assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
                String onDemand = DistributionJson.mapper().readTree(created.body()).get("pool").get("poolId").asString();

                var hosted = browser("GET", "/api/v1/agent-pools/" + onDemand + "/demand", admin[0], "");

                assertThat(hosted.statusCode()).isEqualTo(409);
                assertThat(hosted.headers().firstValue("Cache-Control")).hasValue("no-store");
                assertRefused("poolIds", issueKey(admin[0], headers, onDemand));
                assertThat(hosted.body()).contains("On-demand pools").doesNotContain("wantedWorkers");
            }
            return null;
        });
    }

    @Test
    void signedInUsersReadDemandButBuildAndPoolCredentialsDoNot() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            var admin = adminHeaders(server);
            String[] headers = {"Content-Type", "application/json", "X-CSRF-Token", admin[1]};
            var provisioner = browser("POST", "/api/admin/provisioner-credentials", admin[0],
                    "{\"name\":\"Provisioner\",\"poolNames\":[\"Scaled\"]}", headers);
            String provisionerToken = token(field(provisioner, "clientId"), field(provisioner, "clientSecret"));
            var created = browser("POST", "/api/v1/agent-pools", "",
                    "{\"displayName\":\"Scaled\",\"minWorkers\":1,\"maxWorkers\":20}", "Content-Type", "application/json",
                    "Authorization", provisionerToken);
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            String pool = DistributionJson.mapper().readTree(created.body()).get("pool").get("poolId").asString();
            var credential = browser("POST", "/api/account/api-credentials", admin[0],
                    "{\"name\":\"CI\",\"scopeMode\":\"INHERIT_USER\"}", headers);
            String accountToken = token(field(credential, "clientId"), field(credential, "clientSecret"));
            String member = registeredMember(admin);
            String path = "/api/v1/agent-pools/" + pool + "/demand";

            var seen = browser("GET", path, member, "");

            assertThat(seen.statusCode()).isEqualTo(200);
            assertThat(seen.headers().firstValue("Cache-Control")).hasValue("no-store");
            assertThat(seen.body()).contains("wantedWorkers");
            var unknown = browser("GET", "/api/v1/agent-pools/unknown/demand", member, "");
            assertThat(unknown.statusCode()).isEqualTo(404);
            assertThat(unknown.headers().firstValue("Cache-Control")).hasValue("no-store");
            for (String machine : List.of(accountToken, provisionerToken)) {
                var refused = browser("GET", path, "", "", "Authorization", machine);

                assertThat(refused.statusCode()).isEqualTo(403);
                assertThat(refused.headers().firstValue("Cache-Control")).hasValue("no-store");
                assertThat(refused.body()).doesNotContain("wantedWorkers");
            }
        }
    }

    private String createPool(String session, String[] headers) throws Exception {
        return createPool(session, headers, "{\"displayName\":\"Independent\"}");
    }

    private String createLimitedPool(String session, String[] headers) throws Exception {
        return createPool(session, headers, "{\"displayName\":\"Scaled\",\"minWorkers\":1,\"maxWorkers\":20}");
    }

    private String createPool(String session, String[] headers, String body) throws Exception {
        var created = browser("POST", "/api/v1/agent-pools", session, body, headers);
        assertThat(created.statusCode()).isEqualTo(201);
        return DistributionJson.mapper().readTree(created.body()).get("pool").get("poolId").asString();
    }

    private HttpResponse<String> issueKey(String session, String[] headers, String pool) throws Exception {
        return browser("POST", PATH, session, "{\"name\":\"Cluster\",\"poolIds\":[\"" + pool + "\"]}", headers);
    }

    private HttpResponse<String> withKey(String key, String method, String path) throws Exception {
        return browser(method, path, "", "", "Authorization", "Bearer " + key);
    }

    private void assertForbidden(String key, String method, String... paths) throws Exception {
        for (String path : paths) {
            var response = withKey(key, method, path);

            assertThat(response.statusCode()).as(method + " " + path).isEqualTo(403);
            assertThat(response.body()).as(method + " " + path).doesNotContain("wantedWorkers", key);
            if (path.endsWith("/demand")) {
                assertThat(response.headers().firstValue("Cache-Control")).as(method + " " + path).hasValue("no-store");
            }
        }
    }

    private String token(String clientId, String clientSecret) throws Exception {
        String pair = Base64.getEncoder().encodeToString((clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
        return "Bearer " + field(browser("POST", "/token", "", "grant_type=client_credentials", "Content-Type",
                "application/x-www-form-urlencoded", "Authorization", "Basic " + pair), "access_token");
    }

    /** Lets people register, adds one with the default role and signs them in. */
    private String registeredMember(String[] admin) throws Exception {
        assertThat(toggle(admin[0], admin[1], "{\"enabled\":true}").statusCode()).isEqualTo(200);
        assertThat(registerMember("{\"email\":\"member@example.org\",\"password\":\"Team-Fixture1234\"}").statusCode())
                .isEqualTo(200);
        return memberSession();
    }

    private String memberSession() throws Exception {
        return cookie(browser("POST", "/api/authenticate", "", "username=member%40example.org&password=Team-Fixture1234",
                "Content-Type", "application/x-www-form-urlencoded"), "CTD_SESSION");
    }

    private void assertRefused(String field, HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(DistributionJson.mapper().readTree(response.body()).get("field").asString()).isEqualTo(field);
    }
}
