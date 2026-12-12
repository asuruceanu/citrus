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

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WorkerProvisioningRoutesIT extends AccountHttpFixture {
    @Test
    void maintainerCannotCheckCredentialsChangeBindingOrReadAudit() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            String[] admin = adminHeaders(server);
            assertThat(toggle(admin[0], admin[1], "{\"enabled\":true}").statusCode()).isEqualTo(200);
            assertThat(registerMember("{\"email\":\"member@example.org\",\"password\":\"Fixture-Member1234\"}").statusCode()).isEqualTo(200);
            var users = org.citrusframework.distribution.config.DistributionJson.mapper().readTree(
                    browser("GET", "/api/users", admin[0], "").body());
            String id = null;
            for (var user : users) if ("member@example.org".equals(user.path("email").asString())) id = user.path("id").asString();
            assertThat(id).isNotNull();
            assertThat(browser("PUT", "/api/users/" + id, admin[0], "{\"authorities\":[\"ROLE_MAINTAINER\"]}",
                    "Content-Type", "application/json", "X-CSRF-Token", admin[1]).statusCode()).isEqualTo(200);
            String session = cookie(browser("POST", "/api/authenticate", "",
                    "username=member%40example.org&password=Fixture-Member1234", "Content-Type", "application/x-www-form-urlencoded"), "CTD_SESSION");
            String csrf = field(browser("GET", "/api/account", session, ""), "csrfToken");
            String[] headers = {"Content-Type", "application/json", "X-CSRF-Token", csrf};
            assertThat(browser("POST", "/api/v1/provisioning/validate", session, "{}", headers).statusCode()).isEqualTo(403);
            assertThat(browser("PUT", "/api/v1/agent-pools/pool/provisioning", session, "{}", headers).statusCode()).isEqualTo(403);
            assertThat(browser("GET", "/api/v1/provisioning/audit", session, "").statusCode()).isEqualTo(403);
            assertThat(browser("POST", "/api/v1/provisioning/audit/reservations/id/reconcile", session, "{}", headers).statusCode()).isEqualTo(403);
        }
    }

    @Test
    void reportsAndAuditsUnresolvedCredentialWithoutPublishingSettings() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            var admin = adminHeaders(server);
            var invalidLimit = browser("POST", "/api/v1/provisioning/validate", admin[0], """
                    {"providerId":"github-actions","maxSlotsPerWorker":3}
                    """, "Content-Type", "application/json", "X-CSRF-Token", admin[1]);
            assertThat(invalidLimit.statusCode()).isEqualTo(400);
            assertThat(invalidLimit.body()).contains("maxSlotsPerWorker");
            var response = browser("POST", "/api/v1/provisioning/validate?details=true", admin[0], """
                    {"providerId":"github-actions","runnerProfile":"linux-jdk21","settings":{"credentialRef":"missing-fixture",
                    "repository":"fixture/repo","workflow":"worker.yml","ref":"main"},"maxConcurrentWorkers":1}
                    """, "Content-Type", "application/json", "X-CSRF-Token", admin[1]);
            assertThat(response.statusCode()).isEqualTo(200);
            var json = org.citrusframework.distribution.config.DistributionJson.mapper();
            var report = json.readTree(response.body());
            assertThat(report.path("errors").get(0).path("fieldKey").asString()).isEqualTo("credentialRef");
            assertThat(report.path("checks").get(0).path("outcome").asString()).isEqualTo("UNVERIFIED");
            var operations = json.readTree(browser("GET", "/api/v1/provisioning/audit?poolId=draft", admin[0], "").body());
            var events = browser("GET", "/api/v1/provisioning/audit/" + operations.get(0).path("id").asString(), admin[0], "");
            assertThat(events.body()).contains("CREDENTIAL_REFERENCE", "SKIPPED", "CONFIGURATION_CHECK", "FAILED")
                    .doesNotContain("missing-fixture", "fixture/repo");
        }
    }

    @Test
    void missingProviderLeavesNoPartiallyConfiguredPool() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            var admin = adminHeaders(server);
            var response = browser("POST", "/api/v1/agent-pools", admin[0], """
                    {"displayName":"Unusable","provisioning":{"providerId":"missing","runnerProfile":"small",
                      "settings":{},"maxConcurrentWorkers":1}}
                    """, "Content-Type", "application/json", "X-CSRF-Token", admin[1]);
            assertThat(response.statusCode()).isGreaterThanOrEqualTo(400);
            assertThat(browser("GET", "/api/v1/agent-pools", admin[0], "").body()).doesNotContain("Unusable");
        }
    }
}
