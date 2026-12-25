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

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.util.List;

import org.citrusframework.distribution.config.DistributionJson;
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
                    {"providerId":"github-actions","settings":{"credentialRef":"missing-fixture",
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
                    {"displayName":"Unusable","provisioning":{"providerId":"missing",
                      "settings":{},"maxConcurrentWorkers":1}}
                    """, "Content-Type", "application/json", "X-CSRF-Token", admin[1]);
            assertThat(response.statusCode()).isGreaterThanOrEqualTo(400);
            assertThat(browser("GET", "/api/v1/agent-pools", admin[0], "").body()).doesNotContain("Unusable");
        }
    }

    private String[] json(String[] admin) {
        return new String[]{"Content-Type", "application/json", "X-CSRF-Token", admin[1]};
    }

    private <T> T withFakeProvider(java.util.concurrent.Callable<T> body) throws Exception {
        var services = Files.createDirectories(directory.resolve("providers/META-INF/services"));
        Files.writeString(services.resolve("org.citrusframework.distribution.provisioning.WorkerProvisioner"),
                FakeWorkerProvisioner.class.getName());
        ClassLoader parent = Thread.currentThread().getContextClassLoader();
        try (var loader = new URLClassLoader(new java.net.URL[]{directory.resolve("providers").toUri().toURL()}, parent)) {
            Thread.currentThread().setContextClassLoader(loader);
            return body.call();
        } finally {
            Thread.currentThread().setContextClassLoader(parent);
        }
    }

    private String createPool(String[] admin, String capabilities) throws Exception {
        var created = browser("POST", "/api/v1/agent-pools", admin[0], """
                {"displayName":"Hosted","provisioning":{"providerId":"fake","capabilities":%s,
                  "settings":{},"maxConcurrentWorkers":1}}
                """.formatted(capabilities), json(admin));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        return DistributionJson.mapper().readTree(created.body()).path("pool").path("poolId").asString();
    }

    private long revision(String[] admin, String poolId) throws Exception {
        return DistributionJson.mapper().readTree(browser("GET", "/api/v1/agent-pools/" + poolId + "/provisioning",
                admin[0], "").body()).path("revision").asLong();
    }

    private String binding(String capabilities, long expected) {
        return binding(capabilities, 1, expected);
    }

    private String binding(String capabilities, int slots, long expected) {
        return """
                {"providerId":"fake","capabilities":%s,"settings":{},"maxConcurrentWorkers":1,
                 "maxSlotsPerWorker":%d,"expectedRevision":%d}
                """.formatted(capabilities, slots, expected);
    }

    @Test
    void savesCapabilitiesAsANewRevision() throws Exception {
        withFakeProvider(() -> {
            try (var server = new DistributionCoordinatorServer(config())) {
                server.start();
                var admin = adminHeaders(server);
                String poolId = createPool(admin, "{\"os\":\"linux\"}");
                long previous = revision(admin, poolId);
                var saved = browser("PUT", "/api/v1/agent-pools/" + poolId + "/provisioning", admin[0],
                        binding("{\"os\":\"linux\",\"docker\":\"true\"}", previous), json(admin));
                assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
                var view = DistributionJson.mapper().readTree(browser("GET",
                        "/api/v1/agent-pools/" + poolId + "/provisioning", admin[0], "").body());
                assertThat(view.path("revision").asLong()).isEqualTo(previous + 1);
                var configuration = view.path("configuration");
                assertThat(configuration.path("capabilities").path("os").asString()).isEqualTo("linux");
                assertThat(configuration.path("capabilities").path("docker").asString()).isEqualTo("true");
                var summary = DistributionJson.mapper().readTree(browser("GET", "/api/v1/agent-pools/" + poolId,
                        admin[0], "").body()).path("pool").path("capabilities");
                assertThat(summary.size()).isEqualTo(2);
                assertThat(summary.path("os").asString()).isEqualTo("linux");
                assertThat(summary.path("docker").asString()).isEqualTo("true");
            }
            return null;
        });
    }

    @Test
    void acceptsDockerCapabilityWithTwoSlots() throws Exception {
        withFakeProvider(() -> {
            try (var server = new DistributionCoordinatorServer(config())) {
                server.start();
                var admin = adminHeaders(server);
                String poolId = createPool(admin, "{\"os\":\"linux\"}");
                long revision = revision(admin, poolId);
                String path = "/api/v1/agent-pools/" + poolId + "/provisioning";
                String body = binding("{\"docker\":\"true\"}", 2, revision);
                for (String target : List.of(path + "/validate", "/api/v1/provisioning/validate")) {
                    var check = browser("POST", target, admin[0], body, json(admin));
                    assertThat(check.statusCode()).as(target + ": " + check.body()).isEqualTo(200);
                }
                var save = browser("PUT", path, admin[0], body, json(admin));
                assertThat(save.statusCode()).as(save.body()).isEqualTo(200);
                var view = DistributionJson.mapper().readTree(browser("GET", path, admin[0], "").body());
                assertThat(view.path("revision").asLong()).isEqualTo(revision + 1);
                assertThat(view.path("configuration").path("capabilities").path("docker").asString()).isEqualTo("true");
                assertThat(view.path("configuration").path("settings").path("maxSlotsPerWorker").asString()).isEqualTo("2");
            }
            return null;
        });
    }

    @Test
    void ignoresLegacyTestSandboxInProvisioning() throws Exception {
        withFakeProvider(() -> {
            try (var server = new DistributionCoordinatorServer(config())) {
                server.start();
                var admin = adminHeaders(server);
                String poolId = createPool(admin, "{\"os\":\"linux\"}");
                long revision = revision(admin, poolId);
                String path = "/api/v1/agent-pools/" + poolId + "/provisioning";
                String body = binding("{\"os\":\"linux\"}", revision)
                        .replace("\"settings\"", "\"testSandbox\":{\"docker\":\"isolated\"},\"settings\"");
                assertThat(body).contains("testSandbox");
                var save = browser("PUT", path, admin[0], body, json(admin));
                assertThat(save.statusCode()).as(save.body()).isEqualTo(200);
                var view = browser("GET", path, admin[0], "");
                assertThat(view.body()).doesNotContain("testSandbox");
            }
            return null;
        });
    }

    @Test
    void rejectsWorkerReportedKeysInPoolCapabilities() throws Exception {
        withFakeProvider(() -> {
            try (var server = new DistributionCoordinatorServer(config())) {
                server.start();
                var admin = adminHeaders(server);
                String poolId = createPool(admin, "{\"os\":\"linux\"}");
                long revision = revision(admin, poolId);
                String path = "/api/v1/agent-pools/" + poolId + "/provisioning";
                String body = binding("{\"jdk\":\"21\"}", revision);
                for (var request : List.of(List.of("PUT", path), List.of("POST", path + "/validate"),
                        List.of("POST", "/api/v1/provisioning/validate"))) {
                    var rejected = browser(request.get(0), request.get(1), admin[0], body, json(admin));
                    assertThat(rejected.statusCode()).as(request + ": " + rejected.body()).isEqualTo(400);
                    assertThat(rejected.body())
                            .contains("jdk and citrus.workspace.* are reported by the worker image; remove jdk");
                }
                assertThat(revision(admin, poolId)).isEqualTo(revision);
            }
            return null;
        });
    }

    @Test
    void aSaveWithoutCapabilitiesKeepsTheCommittedDeclarationWhenTheRegistryIsStale() throws Exception {
        withFakeProvider(() -> {
            try (var server = new DistributionCoordinatorServer(config())) {
                server.start();
                var admin = adminHeaders(server);
                String poolId = createPool(admin, "{\"os\":\"linux\"}");
                // A save committed, but refreshing the in-memory pool registry afterwards failed.
                server.store().workerReservations().configurePool(poolId, revision(admin, poolId),
                        new org.citrusframework.distribution.store.JdbcWorkerReservationStore.Configuration("fake",
                                java.util.Map.of("os", "linux", "docker", "true"),
                                java.util.Map.of("maxSlotsPerWorker", "1"), 1, 600_000), 1);

                // A retry with the freshly read revision that leaves capabilities out keeps the committed ones.
                String path = "/api/v1/agent-pools/" + poolId + "/provisioning";
                var save = browser("PUT", path, admin[0], binding("null", revision(admin, poolId))
                        .replace("\"maxConcurrentWorkers\":1", "\"maxConcurrentWorkers\":2"), json(admin));
                assertThat(save.statusCode()).as(save.body()).isEqualTo(200);
                var capabilities = DistributionJson.mapper().readTree(browser("GET", path, admin[0], "").body())
                        .path("configuration").path("capabilities");
                assertThat(capabilities.size()).isEqualTo(2);
                assertThat(capabilities.path("docker").asString()).isEqualTo("true");
            }
            return null;
        });
    }

    @Test
    void savesUnrelatedSettingsOfARevisionThatDeclaresBuiltIns() throws Exception {
        withFakeProvider(() -> {
            try (var server = new DistributionCoordinatorServer(config())) {
                server.start();
                var admin = adminHeaders(server);
                String poolId = createPool(admin, "{\"os\":\"linux\"}");
                // A revision saved from the linux-jdk21 runner profile, before workers reported their built-ins.
                long legacy = server.store().workerReservations().configure(poolId, revision(admin, poolId),
                        new org.citrusframework.distribution.store.JdbcWorkerReservationStore.Configuration("fake",
                                java.util.Map.of("os", "linux", "jdk", "21", "citrus.workspace.v1", "true"),
                                java.util.Map.of("maxSlotsPerWorker", "1"), 1, 600_000));
                String path = "/api/v1/agent-pools/" + poolId + "/provisioning";
                var view = DistributionJson.mapper().readTree(browser("GET", path, admin[0], "").body());
                var capabilities = view.path("configuration").path("capabilities");
                assertThat(capabilities.size()).isEqualTo(1);
                assertThat(capabilities.path("os").asString()).isEqualTo("linux");

                // Send the editable binding back, as the dashboard does, with only the worker limit changed.
                var save = browser("PUT", path, admin[0], binding(capabilities.toString(), legacy)
                        .replace("\"maxConcurrentWorkers\":1", "\"maxConcurrentWorkers\":2"), json(admin));
                assertThat(save.statusCode()).as(save.body()).isEqualTo(200);
                assertThat(revision(admin, poolId)).isEqualTo(legacy + 1);
            }
            return null;
        });
    }

    @Test
    void draftCheckOfAnUnknownPoolIsRejected() throws Exception {
        withFakeProvider(() -> {
            try (var server = new DistributionCoordinatorServer(config())) {
                server.start();
                var admin = adminHeaders(server);
                String body = """
                        {"providerId":"fake","settings":{},"maxConcurrentWorkers":1}
                        """;
                var draft = browser("POST", "/api/v1/provisioning/validate", admin[0], body, json(admin));
                assertThat(draft.statusCode()).as(draft.body()).isEqualTo(200);
                var unknown = browser("POST", "/api/v1/agent-pools/missing-pool/provisioning/validate", admin[0],
                        body, json(admin));
                assertThat(unknown.statusCode()).as(unknown.body()).isEqualTo(400);
                assertThat(unknown.body()).contains("Unknown worker pool: missing-pool");
            }
            return null;
        });
    }

    @Test
    void refusesCapabilityChangeOutsideProvisioning() throws Exception {
        withFakeProvider(() -> {
            try (var server = new DistributionCoordinatorServer(config())) {
                server.start();
                var admin = adminHeaders(server);
                String poolId = createPool(admin, "{\"os\":\"linux\"}");
                String path = "/api/v1/agent-pools/" + poolId;
                var changed = browser("PUT", path, admin[0],
                        "{\"displayName\":\"Hosted\",\"capabilities\":{\"os\":\"linux\",\"gpu\":\"yes\"}}", json(admin));
                assertThat(changed.statusCode()).isEqualTo(400);
                assertThat(changed.body()).contains("Edit an on-demand pool's capabilities in its provisioning settings");
                var renamed = browser("PUT", path, admin[0],
                        "{\"displayName\":\"Renamed\",\"capabilities\":{\"os\":\"linux\"}}", json(admin));
                assertThat(renamed.statusCode()).as(renamed.body()).isEqualTo(200);
            }
            return null;
        });
    }

    @Test
    void onDemandPoolRefusesWorkerLimits() throws Exception {
        String refusal = "Worker limits apply to independently managed pools";
        withFakeProvider(() -> {
            try (var server = new DistributionCoordinatorServer(config())) {
                server.start();
                var admin = adminHeaders(server);
                String poolId = createPool(admin, "{\"os\":\"linux\"}");
                String path = "/api/v1/agent-pools/" + poolId;
                var limited = browser("PUT", path, admin[0],
                        "{\"displayName\":\"Hosted\",\"minWorkers\":1,\"maxWorkers\":5}", json(admin));
                assertThat(limited.statusCode()).isEqualTo(400);
                assertThat(limited.body()).contains(refusal);
                var created = browser("POST", "/api/v1/agent-pools", admin[0], """
                        {"displayName":"Limited","minWorkers":1,"maxWorkers":5,
                         "provisioning":{"providerId":"fake","capabilities":{},"settings":{},"maxConcurrentWorkers":1}}
                        """, json(admin));
                assertThat(created.statusCode()).isEqualTo(400);
                assertThat(created.body()).contains(refusal);
                assertThat(browser("GET", "/api/v1/agent-pools", admin[0], "").body()).doesNotContain("Limited");
                var renamed = browser("PUT", path, admin[0], "{\"displayName\":\"Renamed\"}", json(admin));
                assertThat(renamed.statusCode()).as(renamed.body()).isEqualTo(200);
            }
            return null;
        });
    }

    @Test
    void providerCatalogueHasNoRunnerProfiles() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            var admin = adminHeaders(server);
            var catalogue = browser("GET", "/api/v1/provisioning/providers", admin[0], "");
            assertThat(catalogue.statusCode()).isEqualTo(200);
            assertThat(catalogue.body()).doesNotContain("profiles");
        }
    }
}
