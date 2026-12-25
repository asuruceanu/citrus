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
import java.util.HexFormat;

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

    private String createPool(String session, String[] headers) throws Exception {
        var created = browser("POST", "/api/v1/agent-pools", session, "{\"displayName\":\"Independent\"}", headers);
        assertThat(created.statusCode()).isEqualTo(201);
        return DistributionJson.mapper().readTree(created.body()).get("pool").get("poolId").asString();
    }

    private void assertRefused(String field, HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(DistributionJson.mapper().readTree(response.body()).get("field").asString()).isEqualTo(field);
    }
}
