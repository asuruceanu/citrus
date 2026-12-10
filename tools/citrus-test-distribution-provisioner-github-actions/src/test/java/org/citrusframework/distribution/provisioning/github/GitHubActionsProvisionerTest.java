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

import java.util.Map;
import java.util.ServiceLoader;

import org.citrusframework.distribution.provisioning.WorkerProvisioner;
import org.citrusframework.distribution.provisioning.WorkerReservation;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class GitHubActionsProvisionerTest {
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path mount;

    @Test
    void resolvesInstallationPermissionsAndRecoversOnlyCorrelatedRuns() throws Exception {
        var key = java.security.KeyPairGenerator.getInstance("RSA").generateKeyPair();
        java.nio.file.Files.writeString(mount.resolve("app.pem"), "-----BEGIN PRIVATE KEY-----\n"
                + java.util.Base64.getMimeEncoder().encodeToString(key.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n");
        var signingKey = new java.util.concurrent.atomic.AtomicReference<>(key.getPublic());
        var catalogue = java.nio.file.Files.writeString(mount.resolve("catalogue.json"),
                "{\"build\":{\"appId\":1,\"installationId\":7,\"signingKey\":\"app.pem\"}}");
        var grant = new java.util.concurrent.atomic.AtomicReference<>("write");
        var runState = new java.util.concurrent.atomic.AtomicReference<>("queued");
        var duplicateOnSecondPage = new java.util.concurrent.atomic.AtomicBoolean();
        var sent = new java.util.concurrent.atomic.AtomicInteger();
        var dispatchInputs = new java.util.concurrent.atomic.AtomicReference<tools.jackson.databind.JsonNode>();
        var installationStatus = new java.util.concurrent.atomic.AtomicInteger(200);
        var cancelStatus = new java.util.concurrent.atomic.AtomicInteger(202);
        var cancellation = new java.util.concurrent.atomic.AtomicInteger();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("localhost", 0), 0);
        server.createContext("/", x -> {
            int status = 200;
            Object data;
            String path = x.getRequestURI().getPath();
            var run = Map.of("display_title", "CTD worker r1", "event", "workflow_dispatch", "head_branch", "main",
                    "path", ".github/workflows/worker.yml@main", "repository", Map.of("id", 8), "id", 17, "status", runState.get());
            if (path.endsWith("/installation")) {
                status = installationStatus.get();
                String jwt = x.getRequestHeaders().getFirst("Authorization").substring("Bearer ".length());
                String[] parts = jwt.split("\\.");
                try {
                    var verifier = java.security.Signature.getInstance("SHA256withRSA");
                    verifier.initVerify(signingKey.get());
                    verifier.update((parts[0] + "." + parts[1]).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    if (!verifier.verify(java.util.Base64.getUrlDecoder().decode(parts[2]))) status = 401;
                } catch (java.security.GeneralSecurityException invalid) {
                    status = 401;
                }
                data = Map.of("id", 7, "permissions", Map.of("actions", grant.get()));
            }
            else if (path.endsWith("/access_tokens")) { status = 201; data = Map.of("token", "local", "permissions", Map.of("actions", grant.get())); }
            else if (path.equals("/repos/org/repo")) data = Map.of("id", 8, "full_name", "org/repo");
            else if (path.endsWith("/worker.yml")) data = Map.of("state", "active", "path", ".github/workflows/worker.yml");
            else if (path.endsWith("/dispatches")) {
                dispatchInputs.set(GitHubActionsClient.JSON.readTree(x.getRequestBody()).path("inputs"));
                sent.incrementAndGet();
                status = 502;
                data = Map.of();
            }
            else if (path.endsWith("/runs") && duplicateOnSecondPage.get() && x.getRequestURI().getQuery().endsWith("page=1")) {
                var page = new java.util.ArrayList<Object>(java.util.Collections.nCopies(99, Map.of()));
                page.add(run);
                data = Map.of("workflow_runs", page);
            } else if (path.endsWith("/runs")) data = Map.of("workflow_runs", java.util.List.of(run));
            else if (path.endsWith("/17")) data = run;
            else if (path.endsWith("/17/cancel")) { cancellation.incrementAndGet(); status = cancelStatus.get(); data = Map.of(); }
            else { status = 404; data = Map.of(); }
            byte[] response = GitHubActionsClient.JSON.writeValueAsBytes(data);
            x.sendResponseHeaders(status, response.length);
            x.getResponseBody().write(response);
            x.close();
        });
        server.start();
        try {
            var provider = new GitHubActionsProvisioner(java.net.URI.create("http://localhost:" + server.getAddress().getPort()), catalogue.toString());
            var settings = Map.of("repository", "org/repo", "ref", "main", "credentialRef", "build",
                    "workflow", "worker.yml", "registrationKeyId", "poolkey");
            var report = provider.checkConfiguration(settings);
            assertThat(report.errors()).isEmpty();
            assertThat(report.checks()).hasSize(WorkerProvisioner.CheckStage.values().length)
                    .allMatch(check -> check.outcome() == WorkerProvisioner.CheckOutcome.PASSED);
            grant.set("read");
            report = provider.checkConfiguration(settings);
            assertThat(report.errors()).extracting(e -> e.message()).contains("Actions write permission required");
            assertThat(report.checks()).contains(new WorkerProvisioner.Check(WorkerProvisioner.CheckStage.EXECUTION_PERMISSION,
                    WorkerProvisioner.CheckOutcome.FAILED));
            grant.set("");
            report = provider.checkConfiguration(settings);
            assertThat(report.errors()).extracting(e -> e.message()).contains("Actions write grant unverified");
            assertThat(report.checks()).contains(new WorkerProvisioner.Check(WorkerProvisioner.CheckStage.EXECUTION_PERMISSION,
                    WorkerProvisioner.CheckOutcome.UNVERIFIED));
            assertThat(sent).hasValue(0);
            grant.set("write");
            var reservation = new WorkerReservation("r1", "session", "pool", 1, provider.snapshot(settings), Map.of());
            installationStatus.set(503);
            assertThat(provider.request(reservation).reason()).isEqualTo(WorkerReservation.Diagnostic.RETRY_BEFORE_DISPATCH);
            assertThat(sent).hasValue(0);
            installationStatus.set(200);
            assertThat(provider.request(reservation).state()).isEqualTo(WorkerReservation.State.UNKNOWN);
            assertThat(dispatchInputs.get().has("docker_enabled")).isFalse();
            var lost = new WorkerReservation.Lookup(reservation, null);
            duplicateOnSecondPage.set(true);
            assertThat(provider.lookup(lost).state()).isEqualTo(WorkerReservation.State.UNKNOWN);
            duplicateOnSecondPage.set(false);
            assertThat(provider.lookup(lost).handle()).isEqualTo("17");
            assertThat(provider.release(lost).state()).isEqualTo(WorkerReservation.State.QUEUED);
            assertThat(cancellation).hasValue(1);
            cancelStatus.set(409);
            var unconfirmed = provider.release(lost);
            assertThat(unconfirmed.handle()).isEqualTo("17");
            assertThat(unconfirmed.state()).isEqualTo(WorkerReservation.State.QUEUED);
            assertThat(unconfirmed.reason()).isNull();
            grant.set("read");
            assertThat(provider.release(lost).state()).isEqualTo(WorkerReservation.State.QUEUED);
            assertThat(cancellation).hasValue(2);
            runState.set("completed");
            assertThat(provider.lookup(lost).state()).isEqualTo(WorkerReservation.State.TERMINAL);
            grant.set("write");
            var rotated = java.security.KeyPairGenerator.getInstance("RSA").generateKeyPair();
            signingKey.set(rotated.getPublic());
            assertThat(provider.lookup(lost).state()).isEqualTo(WorkerReservation.State.UNKNOWN);
            java.nio.file.Files.writeString(mount.resolve("app.pem"), "-----BEGIN PRIVATE KEY-----\n"
                    + java.util.Base64.getMimeEncoder().encodeToString(rotated.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n");
            runState.set("completed");
            assertThat(provider.release(lost).state()).isEqualTo(WorkerReservation.State.TERMINAL);
            assertThat(cancellation).hasValue(2);
            assertThat(sent).hasValue(1);

            var dockerSettings = new java.util.HashMap<>(provider.snapshot(settings));
            dockerSettings.put("dockerEnabled", "true");
            var docker = new WorkerReservation("r2", "docker-session", "docker-pool", 1, dockerSettings, Map.of());
            assertThat(provider.request(docker).state()).isEqualTo(WorkerReservation.State.UNKNOWN);
            assertThat(dispatchInputs.get().path("docker_enabled").asString()).isEqualTo("true");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void linuxJdk21ProfileSupportsTransferredQuarkusBootstraps() {
        var provider = ServiceLoader.load(WorkerProvisioner.class).findFirst().orElseThrow();
        var profile = provider.descriptor().profiles().get("linux-jdk21");
        assertThat(profile.version()).isEqualTo(2);
        assertThat(profile.capabilities()).containsEntry("citrus.workspace.quarkus.v1", "true");
    }

    @Test
    void dockerRequiresAnOptInRunnerProfile() {
        var provider = ServiceLoader.load(WorkerProvisioner.class).findFirst().orElseThrow();
        var profiles = provider.descriptor().profiles();
        var standard = profiles.get("linux-jdk21");
        assertThat(standard.capabilities()).doesNotContainKey("docker");
        assertThat(profiles).containsKey("linux-jdk21-docker");
        var docker = profiles.get("linux-jdk21-docker");
        assertThat(docker.version()).isOne();
        assertThat(docker.capabilities()).containsAllEntriesOf(standard.capabilities()).containsEntry("docker", "true");
    }

    @Test
    void discoversWithoutCredentialsAndRejectsUntrustedPathsBeforeNetworkAccess() {
        var provider = ServiceLoader.load(WorkerProvisioner.class).findFirst().orElseThrow();
        assertThat(provider.descriptor().id()).isEqualTo("github-actions");
        assertThat(provider.validate(Map.of("credentialRef", "../key.pem"))).isNotEmpty();
        var invalid = new WorkerReservation("r1", "s1", "pool-1", 1, Map.of(), Map.of());
        assertThat(provider.request(invalid).state()).isEqualTo(WorkerReservation.State.ABSENT);
        assertThat(provider.lookup(new WorkerReservation.Lookup(invalid, null)).state())
                .isEqualTo(WorkerReservation.State.UNKNOWN);
    }
}
