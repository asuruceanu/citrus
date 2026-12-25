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

package org.citrusframework.mvn.distribution;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import io.vertx.core.Vertx;
import org.apache.maven.MavenExecutionException;
import org.citrusframework.distribution.config.ProtocolVersion;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.coordinator.AuthenticatedTestCluster;
import org.citrusframework.distribution.junit.CoordinatorHttpClient;
import org.citrusframework.distribution.model.CreateSessionRequest;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestDistributionPrewarmIT {
    @TempDir Path directory;

    @Test
    void strictPlacementTravelsToBothTestPluginsAndLegacyReceiptFailsClosed() throws Exception {
        var creation = new AtomicReference<CreateSessionRequest>();
        var owner = new AtomicReference<String>();
        var generation = new AtomicReference<String>();
        var receipt = new AtomicReference<>("""
                {"sessionId":"sess-test","status":"RUNNING","placement":{"poolId":"pool-selected",
                "configurationRevision":1,"ownershipGeneration":3,"startupState":"NOT_STARTED"}}
                """);
        AuthenticatedTestCluster.trustTestCoordinator();
        var vertx = Vertx.vertx();
        try {
            var server = vertx.createHttpServer(AuthenticatedTestCluster.serverTls()).requestHandler(request ->
                    request.bodyHandler(body -> {
                        if (request.path().equals("/api/v1/sessions")) {
                            creation.set(DistributionJson.fromJson(body.toString(), CreateSessionRequest.class));
                            owner.set(request.getHeader("X-CTD-Owner"));
                        } else if (request.path().endsWith("/complete")) {
                            generation.set(request.getHeader("X-CTD-Owner-Generation"));
                        }
                        request.response().putHeader("Content-Type", "application/json")
                                .putHeader(ProtocolVersion.PROTOCOL_HEADER, Integer.toString(ProtocolVersion.CURRENT)).end(receipt.get());
                    })).listen(0, "localhost").toCompletionStage().toCompletableFuture().get();
            var fixture = new TestDistributionMavenExtensionTest();
            fixture.tempDir = directory;
            var project = fixture.createSampleProject("module", directory);
            var properties = new Properties();
            properties.setProperty(DistributionSettings.ENABLED_PROPERTY, "true");
            properties.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, "https://localhost:" + server.actualPort());
            properties.setProperty(DistributionSettings.POOL_ID_PROPERTY, "pool-selected");
            properties.setProperty(DistributionSettings.PREWARM_PROPERTY, "true");
            properties.setProperty(DistributionSettings.FALLBACK_LOCAL_PROPERTY, "true");
            var session = fixture.mockSession(List.of(project), properties);
            var participant = new TestDistributionLifecycleParticipant();
            participant.afterProjectsRead(session);
            Path key = null;
            try {
                assertThat(creation.get().prewarm()).isTrue();
                assertThat(creation.get().poolId()).isEqualTo("pool-selected");
                for (var plugin : project.getBuild().getPlugins()) {
                    var settings = ((Xpp3Dom) plugin.getConfiguration()).getChild("systemPropertyVariables");
                    assertThat(settings.getChild(DistributionSettings.POOL_ID_PROPERTY).getValue()).isEqualTo("pool-selected");
                    assertThat(settings.getChild(DistributionSettings.FALLBACK_LOCAL_PROPERTY).getValue()).isEqualTo("false");
                    key = Path.of(settings.getChild(CoordinatorHttpClient.OWNER_FILE_PROPERTY).getValue());
                    assertThat(Files.readString(key)).hasSizeGreaterThanOrEqualTo(40).isEqualTo(owner.get());
                    assertThat(settings.toString()).doesNotContain(owner.get());
                }
            } finally {
                participant.afterSessionEnd(session);
            }
            assertThat(key).doesNotExist();
            assertThat(generation.get()).isEqualTo("3");
            receipt.set("{\"sessionId\":\"sess-legacy\",\"status\":\"RUNNING\"}");
            assertThatThrownBy(() -> participant.afterProjectsRead(session)).isInstanceOf(MavenExecutionException.class)
                    .hasRootCauseMessage("Coordinator did not acknowledge strict placement on worker pool pool-selected");
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get();
            AuthenticatedTestCluster.restoreTrust();
        }
    }
}
