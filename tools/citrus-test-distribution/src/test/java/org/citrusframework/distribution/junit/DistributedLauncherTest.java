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

package org.citrusframework.distribution.junit;

import org.citrusframework.distribution.config.ProtocolVersion;
import org.citrusframework.distribution.coordinator.AuthenticatedTestCluster;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.Stream;

import com.sun.net.httpserver.HttpServer;
import org.citrusframework.distribution.testsupport.PostgresTestDatabase;
import org.citrusframework.distribution.annotations.AgentRequirement;
import org.citrusframework.distribution.annotations.LocalOnly;
import org.citrusframework.distribution.annotations.RemoteOnly;
import org.citrusframework.distribution.coordinator.DistributionCoordinatorConfig;
import org.citrusframework.distribution.coordinator.DistributionCoordinatorServer;
import org.citrusframework.distribution.cache.BlobCacheDirectory;
import org.citrusframework.distribution.cache.ClasspathPackager;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.config.RunnerContract;
import org.citrusframework.distribution.workspace.WorkspaceLease;
import org.citrusframework.distribution.model.ArtifactRef;
import org.citrusframework.distribution.model.CreateSessionRequest;
import org.citrusframework.distribution.model.MissingDigestsRequest;
import org.citrusframework.distribution.model.MissingDigestsResponse;
import org.citrusframework.distribution.model.ReportLocalTestsRequest;
import org.citrusframework.distribution.model.RunnerBundle;
import org.citrusframework.distribution.model.PartitionPolicy;
import org.citrusframework.distribution.model.SubmitWorkRequest;
import org.citrusframework.distribution.model.SubmitWorkResponse;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerCacheStats;
import org.citrusframework.distribution.model.WorkerRecord;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.citrusframework.distribution.runner.TestRunnerMain;
import org.citrusframework.distribution.worker.DistributionWorkerClient;
import org.citrusframework.distribution.worker.DistributionWorkerConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DynamicContainer;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DistributedLauncherTest {
    @org.junit.jupiter.api.BeforeAll
    static void trustCoordinator() throws java.security.NoSuchAlgorithmException {
        AuthenticatedTestCluster.trustTestCoordinator();
    }

    @org.junit.jupiter.api.AfterAll
    static void restoreCoordinatorTrust() {
        AuthenticatedTestCluster.restoreTrust();
    }

    @TempDir
    Path tempDir;

    private String outerRole;

    @BeforeEach
    void enterLauncherRole() {
        // Each test acts as the launcher of its own distribution session.
        outerRole = System.getProperty(DistributionSettings.ROLE_PROPERTY);
        System.clearProperty(DistributionSettings.ROLE_PROPERTY);
    }

    @AfterEach
    void resetProps() {
        if (outerRole != null) {
            System.setProperty(DistributionSettings.ROLE_PROPERTY, outerRole);
        }
        // Every test stands for a build with its own test JVM, though some share a session id.
        TestLaunches.reset();
        System.clearProperty(DistributionSettings.CI_CLIENT_ID_PROPERTY);
        System.clearProperty(DistributionSettings.CI_CLIENT_SECRET_PROPERTY);
        System.clearProperty(DistributionSettings.ENABLED_PROPERTY);
        System.clearProperty(DistributionSettings.COORDINATOR_URL_PROPERTY);
        System.clearProperty(DistributionSettings.FALLBACK_LOCAL_PROPERTY);
        System.clearProperty(DistributionSettings.REPORT_DIR_PROPERTY);
        System.clearProperty(DistributionSettings.CONNECT_TIMEOUT_MS_PROPERTY);
        System.clearProperty(DistributionSettings.SESSION_TIMEOUT_MS_PROPERTY);
        System.clearProperty(DistributionSettings.SESSION_ID_PROPERTY);
        System.clearProperty(DistributionSettings.BASEDIR_PROPERTY);
        System.clearProperty(DistributionSettings.INPUTS_PROPERTY);
        System.clearProperty(DistributionSettings.OUTPUTS_PROPERTY);
        System.clearProperty(DistributionSettings.MAX_PARTITION_SIZE_PROPERTY);
        System.clearProperty(DistributionSettings.MIN_REMOTE_DURATION_MS_PROPERTY);
        System.clearProperty(DistributionSettings.MIN_REMOTE_COLD_UNITS_PROPERTY);
        System.clearProperty(DistributionSettings.OUTPUT_CAPTURE_PROPERTY);
        System.clearProperty("custom.data.dir");
        System.clearProperty(DistributionSettings.REQUIRES_PROPERTY);
    }

    @Test
    void launcherRequiresHttpsBeforeExchangingClientCredentials() {
        assertThatThrownBy(() -> new CoordinatorHttpClient("http://127.0.0.1:1", "client", "secret", 500, false))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("HTTPS");
    }

    @Test
    void launcherSendsClientCredentialsOverPlainHttpOnlyWhenAllowed() {
        assertThatThrownBy(() -> new CoordinatorHttpClient("http://127.0.0.1:1", "client", "secret", 500, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CITRUS_DIST_ALLOW_INSECURE_HTTP=true");
        assertThat(new CoordinatorHttpClient("http://127.0.0.1:1/", "client", "secret", 500, true).baseUrl())
                .isEqualTo("http://127.0.0.1:1");
        assertThatThrownBy(() -> new CoordinatorHttpClient("http://user@127.0.0.1:1", "client", "secret", 500, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CoordinatorHttpClient("ftp://127.0.0.1:1", "client", "secret", 500, true))
                .isInstanceOf(IllegalArgumentException.class);

        System.setProperty(DistributionSettings.ALLOW_INSECURE_HTTP_PROPERTY, "true");
        try {
            assertThat(new CoordinatorHttpClient("http://127.0.0.1:1", "client", "secret", 500).baseUrl())
                    .isEqualTo("http://127.0.0.1:1");
        } finally {
            System.clearProperty(DistributionSettings.ALLOW_INSECURE_HTTP_PROPERTY);
        }
    }

    @Test
    void shouldExecuteEndToEndWithDeclaredInputsOutputsBasedirRewriteAndSiblingSessionIsolation() throws Exception {
        try (Cluster cluster = Cluster.start(tempDir)) {
            Path module = Files.createDirectories(tempDir.resolve("module"));
            Files.createDirectories(module.resolve("src/test/resources"));
            Files.writeString(module.resolve("src/test/resources/data.txt"), "remote-data");

            String sessionId = cluster.createSession();
            // A sibling module on the same reactor session: two partitions whose test class the worker does not find.
            RunnerBundle runner = uploadRunner(cluster.client, sessionId);
            cluster.client.submitWork(sessionId, new SubmitWorkRequest("sibling-1", "sibling", List.of(), Map.of(),
                    List.of(unit(SiblingFailingFixture.class)), 0, 0, List.of(), List.of(), false, PartitionPolicy.LPT,
                    "", null, 0, runner));
            cluster.client.submitWork(sessionId, new SubmitWorkRequest("sibling-2", "sibling", List.of(), Map.of(),
                    List.of(new WorkUnitSpec("missing", "org.example.Missing", null, null, Map.of(), 0L)), 0, 0,
                    List.of(), List.of("target/citrus-docs"), true, PartitionPolicy.LPT, "", null, 0, runner));
            // A succeeding sibling partition that writes a different file under the same output path.
            cluster.client.submitWork(sessionId, cluster.siblingWithOutputs(sessionId, SiblingOutputFixture.class));

            System.setProperty(DistributionSettings.ENABLED_PROPERTY, "true");
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, cluster.coordinator.baseUrl());
            System.setProperty(DistributionSettings.SESSION_ID_PROPERTY, sessionId);
            System.setProperty(DistributionSettings.BASEDIR_PROPERTY, module.toString());
            System.setProperty(DistributionSettings.INPUTS_PROPERTY, "src/test/resources");
            System.setProperty(DistributionSettings.OUTPUTS_PROPERTY, "target/citrus-docs");
            System.setProperty("custom.data.dir", module.resolve("src/test/resources").toString());

            Outcome outcome = run(RemoteWorkspaceFixture.class);

            assertThat(outcome.failed()).as("sibling module events are ignored").isZero();
            assertThat(outcome.passed()).isEqualTo(1);
            assertThat(module.resolve("target/citrus-docs/snippet.adoc")).hasContent("snippet from remote-data");
            try (Stream<Path> root = Files.list(module)) {
                assertThat(root.map(p -> p.getFileName().toString())).containsExactlyInAnyOrder("src", "target");
            }
            assertThat(module.resolve("target/citrus-docs/sibling.txt")).as("sibling outputs are not collected").doesNotExist();
            try (Stream<Path> outputs = Files.list(module.resolve("target/.citrus-dist-outputs"))) {
                assertThat(outputs.map(p -> p.getFileName().toString())).noneMatch(name -> name.startsWith("tx-"));
            }
        }
    }

    @Test
    void shouldFailRunWhenRemotePartitionCrashesWithoutTestEvents() throws Exception {
        try (Cluster cluster = Cluster.start(tempDir)) {
            Path module = Files.createDirectories(tempDir.resolve("module-crash"));
            System.setProperty(DistributionSettings.ENABLED_PROPERTY, "true");
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, cluster.coordinator.baseUrl());
            System.setProperty(DistributionSettings.BASEDIR_PROPERTY, module.toString());
            System.setProperty(DistributionSettings.OUTPUTS_PROPERTY, "target/citrus-docs");

            assertThatThrownBy(() -> run(RemoteCrashingFixture.class))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("failed")
                    .hasMessageContaining("exited with code 7");
        }
    }

    @Test
    void shouldReplayRemoteResultsAgainstTheTestPlanInsideStartedClassContainers() throws Exception {
        try (Cluster cluster = Cluster.start(tempDir)) {
            System.setProperty(DistributionSettings.ENABLED_PROPERTY, "true");
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, cluster.coordinator.baseUrl());

            SurefireLikeListener listener = new SurefireLikeListener();
            new DistributedLauncher(LauncherFactory.create()).execute(LauncherDiscoveryRequestBuilder.request()
                    .selectors(DiscoverySelectors.selectClass(RemoteMixedFixture.class))
                    .build(), listener);

            assertThat(listener.problems).as("events Surefire could not attribute to a test set").isEmpty();
            assertThat(listener.finishedTests).containsOnlyKeys(
                    planMethodId(listener.plan, RemoteMixedFixture.class, "passes"),
                    planMethodId(listener.plan, RemoteMixedFixture.class, "fails"));
            assertThat(listener.finishedTests.get(planMethodId(listener.plan, RemoteMixedFixture.class, "fails")))
                    .isEqualTo(TestExecutionResult.Status.FAILED);
            assertThat(listener.finishedContainers).as("class test set completed")
                    .contains(RemoteMixedFixture.class.getName());
        }
    }

    @Test
    void shouldReportAClassSplitBetweenLocalAndRemoteUnitsAsOneTestSet() throws Exception {
        try (Cluster cluster = Cluster.start(tempDir)) {
            System.setProperty(DistributionSettings.ENABLED_PROPERTY, "true");
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, cluster.coordinator.baseUrl());

            SurefireLikeListener listener = new SurefireLikeListener();
            new DistributedLauncher(LauncherFactory.create()).execute(LauncherDiscoveryRequestBuilder.request()
                    .selectors(DiscoverySelectors.selectClass(SplitFixture.class))
                    .build(), listener);

            assertThat(listener.classStarts).containsEntry(SplitFixture.class.getName(), 1);
            assertThat(listener.problems).isEmpty();
            assertThat(listener.finishedTests).containsOnlyKeys(
                    planMethodId(listener.plan, SplitFixture.class, "onHost"),
                    planMethodId(listener.plan, SplitFixture.class, "onWorker"));
        }
    }

    @Test
    void shouldReportEachTestOnceToListenersRegisteredOnTheLauncher() throws Exception {
        try (Cluster cluster = Cluster.start(tempDir)) {
            System.setProperty(DistributionSettings.ENABLED_PROPERTY, "true");
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, cluster.coordinator.baseUrl());

            List<String> finished = new CopyOnWriteArrayList<>();
            DistributedLauncher launcher = new DistributedLauncher(LauncherFactory.create());
            launcher.registerTestExecutionListeners(new TestExecutionListener() {
                @Override
                public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                    if (id.isTest()) {
                        finished.add(id.getDisplayName());
                    }
                }
            });
            launcher.execute(LauncherDiscoveryRequestBuilder.request()
                    .selectors(DiscoverySelectors.selectClass(SplitFixture.class))
                    .build());

            assertThat(finished).containsExactlyInAnyOrder("onHost()", "onWorker()");
        }
    }

    @Test
    void shouldReportLocallyRunTestsLiveWithTheirRealDurationAndOutcome() throws Exception {
        try (Cluster cluster = Cluster.start(tempDir)) {
            System.setProperty(DistributionSettings.ENABLED_PROPERTY, "true");
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, cluster.coordinator.baseUrl());

            Map<String, Long> startedAt = new java.util.concurrent.ConcurrentHashMap<>();
            Map<String, Long> durations = new java.util.concurrent.ConcurrentHashMap<>();
            Map<String, TestExecutionResult.Status> outcomes = new java.util.concurrent.ConcurrentHashMap<>();
            new DistributedLauncher(LauncherFactory.create()).execute(LauncherDiscoveryRequestBuilder.request()
                    .selectors(DiscoverySelectors.selectClass(LocalTimingFixture.class))
                    .build(), new TestExecutionListener() {
                @Override
                public void executionStarted(TestIdentifier id) {
                    startedAt.put(id.getDisplayName(), System.nanoTime());
                }

                @Override
                public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                    if (id.isTest()) {
                        durations.put(id.getDisplayName(), (System.nanoTime() - startedAt.get(id.getDisplayName())) / 1_000_000);
                        outcomes.put(id.getDisplayName(), result.getStatus());
                    }
                }
            });

            assertThat(durations.get("slow()")).as("listeners see the test while it runs").isGreaterThanOrEqualTo(250L);
            assertThat(outcomes).containsEntry("assumed()", TestExecutionResult.Status.ABORTED)
                    .containsEntry("remote()", TestExecutionResult.Status.SUCCESSFUL);
        }
    }

    private static String planMethodId(TestPlan plan, Class<?> type, String method) {
        java.util.List<TestIdentifier> found = new ArrayList<>();
        java.util.ArrayDeque<TestIdentifier> queue = new java.util.ArrayDeque<>(plan.getRoots());
        while (!queue.isEmpty()) {
            TestIdentifier id = queue.poll();
            queue.addAll(plan.getChildren(id));
            if (id.getSource().orElse(null) instanceof org.junit.platform.engine.support.descriptor.MethodSource ms
                    && ms.getClassName().equals(type.getName()) && ms.getMethodName().equals(method)) {
                found.add(id);
            }
        }
        assertThat(found).hasSize(1);
        return found.getFirst().getUniqueId();
    }

    /** Mirrors what Surefire's RunListenerAdapter needs: tests from the plan, nested in a started class container. */
    private static final class SurefireLikeListener implements TestExecutionListener {
        private TestPlan plan;
        private final Set<String> startedContainers = new HashSet<>();
        private final Map<String, Integer> classStarts = new java.util.concurrent.ConcurrentHashMap<>();
        private final Map<String, TestExecutionResult.Status> finishedTests = new java.util.concurrent.ConcurrentHashMap<>();
        private final Set<String> finishedContainers = java.util.concurrent.ConcurrentHashMap.newKeySet();
        private final List<String> problems = new CopyOnWriteArrayList<>();

        @Override
        public void testPlanExecutionStarted(TestPlan testPlan) {
            plan = testPlan;
        }

        @Override
        public void executionStarted(TestIdentifier id) {
            if (id.isContainer()) {
                startedContainers.add(id.getUniqueId());
                if (id.getSource().orElse(null) instanceof org.junit.platform.engine.support.descriptor.ClassSource cs) {
                    classStarts.merge(cs.getClassName(), 1, Integer::sum);
                }
            } else {
                checkAttributable(id);
            }
        }

        @Override
        public void executionFinished(TestIdentifier id, TestExecutionResult result) {
            if (id.isContainer()) {
                if (id.getSource().orElse(null) instanceof org.junit.platform.engine.support.descriptor.ClassSource cs) {
                    finishedContainers.add(cs.getClassName());
                }
                return;
            }
            checkAttributable(id);
            finishedTests.put(id.getUniqueId(), result.getStatus());
        }

        private void checkAttributable(TestIdentifier id) {
            String parent = id.getParentId().orElse(null);
            if (parent == null) {
                problems.add(id.getUniqueId() + " has no parent");
                return;
            }
            try {
                plan.getTestIdentifier(org.junit.platform.engine.UniqueId.parse(parent));
            } catch (RuntimeException e) {
                problems.add(id.getUniqueId() + " has a parent outside the test plan");
            }
            if (!startedContainers.contains(parent)) {
                problems.add(id.getUniqueId() + " reported before its container was started");
            }
        }
    }

    @Test
    void shouldFailRunAndWriteNothingWhenPartitionsProduceConflictingOutputs() throws Exception {
        String previousPolicy = System.getProperty(DistributionSettings.PARTITION_POLICY_PROPERTY);
        try (Cluster cluster = Cluster.start(tempDir)) {
            Path module = Files.createDirectories(tempDir.resolve("module-conflict"));
            System.setProperty(DistributionSettings.PARTITION_POLICY_PROPERTY, PartitionPolicy.LPT.name());
            System.setProperty(DistributionSettings.ENABLED_PROPERTY, "true");
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, cluster.coordinator.baseUrl());
            System.setProperty(DistributionSettings.BASEDIR_PROPERTY, module.toString());
            System.setProperty(DistributionSettings.OUTPUTS_PROPERTY, "target/citrus-docs");
            System.setProperty(DistributionSettings.MAX_PARTITION_SIZE_PROPERTY, "1");

            assertThatThrownBy(() -> run(ConflictingOutputFixtureA.class, ConflictingOutputFixtureB.class))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("target/citrus-docs/conflict.txt");
            assertThat(module.resolve("target/citrus-docs/conflict.txt")).doesNotExist();
            assertThat(cluster.coordinator.store().listSessions(1).getFirst().status())
                    .isEqualTo(org.citrusframework.distribution.model.SessionStatus.FAILED);
            assertThat(cluster.coordinator.store().listSessions(1).getFirst().failureReason())
                    .as("the launcher reports why its own session failed")
                    .contains("target/citrus-docs/conflict.txt");
        } finally {
            if (previousPolicy == null) {
                System.clearProperty(DistributionSettings.PARTITION_POLICY_PROPERTY);
            } else {
                System.setProperty(DistributionSettings.PARTITION_POLICY_PROPERTY, previousPolicy);
            }
        }
    }

    @Test
    void shouldFailBeforeSubmittingWhenRequiredInputIsMissing() throws Exception {
        try (Cluster cluster = Cluster.start(tempDir)) {
            Path module = Files.createDirectories(tempDir.resolve("module-missing"));
            System.setProperty(DistributionSettings.ENABLED_PROPERTY, "true");
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, cluster.coordinator.baseUrl());
            System.setProperty(DistributionSettings.BASEDIR_PROPERTY, module.toString());
            System.setProperty(DistributionSettings.INPUTS_PROPERTY, "src/test/resources,?optional/dir");

            assertThatThrownBy(() -> run(RemoteWorkspaceFixture.class))
                    .hasMessageContaining("src/test/resources");
            HttpResponse<String> sessions = HttpClient.newHttpClient().send(
                    AuthenticatedTestCluster.request(URI.create(cluster.coordinator.baseUrl() + "/api/v1/sessions")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(sessions.body()).as("nothing reached the coordinator").isEqualTo("[]");
        }
    }

    @Test
    void shouldTreatBlankAndPlaceholderSettingsAsUnsetAndNoneAsClear() {
        System.setProperty(DistributionSettings.INPUTS_PROPERTY, "");
        assertThat(DistributedLauncher.WorkspaceSettings.setting(DistributionSettings.INPUTS_PROPERTY, null))
                .as("the root POM passes undefined settings through as empty values").isNull();
        System.setProperty(DistributionSettings.INPUTS_PROPERTY, "${citrus.test.distribution.inputs}");
        assertThat(DistributedLauncher.WorkspaceSettings.setting(DistributionSettings.INPUTS_PROPERTY, null)).isNull();
        assertThat(DistributedLauncher.WorkspaceSettings.setting(DistributionSettings.INPUTS_PROPERTY, "PATH"))
                .as("a blank property falls back to the environment variable").isEqualTo(System.getenv("PATH"));
        System.setProperty(DistributionSettings.INPUTS_PROPERTY, "none");
        assertThat(DistributionSettings.parseDeclaredPaths(
                DistributedLauncher.WorkspaceSettings.setting(DistributionSettings.INPUTS_PROPERTY, null))).isEmpty();
    }

    @Test
    void shouldSendTheWorkingDirectoryRelativeToTheModule() {
        Path module = tempDir.resolve("mod");
        assertThat(DistributedLauncher.WorkspaceSettings.relativeWorkingDirectory(module, module.resolve("target")))
                .as("Surefire runs in target/ in this repository").isEqualTo("target");
        assertThat(DistributedLauncher.WorkspaceSettings.relativeWorkingDirectory(module, module)).as("Failsafe: module root").isEmpty();
        assertThat(DistributedLauncher.WorkspaceSettings.relativeWorkingDirectory(module, tempDir.resolve("elsewhere")))
                .as("outside the module: workspace root").isEmpty();
        assertThat(DistributedLauncher.WorkspaceSettings.relativeWorkingDirectory(module, module.resolve("target/sub")))
                .isEqualTo("target/sub");
    }

    @Test
    void shouldResolveTheWorkingDirectoryThroughSymlinks() throws Exception {
        Path real = Files.createDirectories(tempDir.resolve("real-module/target"));
        Path link = Files.createSymbolicLink(tempDir.resolve("linked-module"), real.getParent());
        assertThat(DistributedLauncher.WorkspaceSettings.relativeWorkingDirectory(link, real)).isEqualTo("target");
    }

    @Test
    void shouldMarkTheHostCacheAsLauncherOwnedWhenItIsUsed() throws Exception {
        Path module = tempDir.resolve("module-owner");
        Files.createDirectories(module.resolve("src/test/resources"));
        Files.writeString(module.resolve("src/test/resources/data.txt"), "data");
        System.setProperty(DistributionSettings.BASEDIR_PROPERTY, module.toString());
        System.setProperty(DistributionSettings.INPUTS_PROPERTY, "src/test/resources");

        DistributedLauncher.WorkspaceSettings settings = DistributedLauncher.WorkspaceSettings.resolve();

        assertThat(BlobCacheDirectory.readOwner(settings.cache().getRootDir()))
                .contains(BlobCacheDirectory.OWNER_LAUNCHER);
    }

    @Test
    void shouldForkWhenOnlyMissingOptionalInputsAreDeclared() {
        Path module = tempDir.resolve("module-optional");
        System.setProperty(DistributionSettings.BASEDIR_PROPERTY, module.toString());
        System.setProperty(DistributionSettings.INPUTS_PROPERTY, "?not/there");
        DistributedLauncher.WorkspaceSettings settings = DistributedLauncher.WorkspaceSettings.resolve();
        assertThat(settings.inputArtifacts()).isEmpty();
        assertThat(settings.cache().getRootDir()).doesNotExist();
        assertThat(settings.forkWorkspace()).as("declaring inputs implies a forked JVM").isTrue();
        assertThat(settings.requiresWorkerWorkspace()).isTrue();
    }

    record Outcome(int passed, int failed) {
    }

    @Test
    void failsInsteadOfRunningLocallyWhenTheCoordinatorSpeaksAnotherProtocol() throws Exception {
        HttpServer coordinator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        coordinator.createContext("/api/v1/sessions", exchange -> {
            try (exchange) {
                byte[] body = "{\"sessionId\":\"sess-old\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(201, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        coordinator.start();
        System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, "http://127.0.0.1:" + coordinator.getAddress().getPort());
        System.setProperty(DistributionSettings.FALLBACK_LOCAL_PROPERTY, "true");
        System.setProperty(DistributionSettings.BASEDIR_PROPERTY, tempDir.toString());
        RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.set(false);
        try {
            assertThatThrownBy(() -> run(RemoteSampleFixture.class))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Protocol mismatch");
            assertThat(RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.get()).isFalse();
        } finally {
            coordinator.stop(0);
        }
    }

    static Outcome run(Class<?>... fixtures) {
        AtomicInteger passed = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        DistributedLauncher distributed = new DistributedLauncher(LauncherFactory.create());
        LauncherDiscoveryRequest request = LauncherDiscoveryRequestBuilder.request()
                .selectors(java.util.Arrays.stream(fixtures).map(DiscoverySelectors::selectClass).toList())
                .build();
        distributed.execute(request, new TestExecutionListener() {
            @Override
            public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                if (id.isTest()) {
                    (result.getStatus() == TestExecutionResult.Status.SUCCESSFUL ? passed : failed).incrementAndGet();
                }
            }
        });
        return new Outcome(passed.get(), failed.get());
    }

    private static WorkUnitSpec unit(Class<?> fixture) {
        return new WorkUnitSpec(fixture.getName(), fixture.getName(), null, null, Map.of(), 0L);
    }

    /** An embedded coordinator with two workers. */
    record Cluster(DistributionCoordinatorServer coordinator, List<DistributionWorkerClient> workers, CoordinatorHttpClient client)
            implements AutoCloseable {

        static Cluster start(Path tempDir) throws Exception {
            DistributionCoordinatorServer coordinator = new DistributionCoordinatorServer(AuthenticatedTestCluster.configuration()
                    .port(0)
                    .cacheDir(tempDir.resolve("coordinator-cache"))
                    .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                    .jdbcUsername(PostgresTestDatabase.username())
                    .jdbcPassword(PostgresTestDatabase.password())
                    .build());
            var identity = AuthenticatedTestCluster.start(coordinator);
            System.setProperty(DistributionSettings.CI_CLIENT_ID_PROPERTY,identity.clientId);
            System.setProperty(DistributionSettings.CI_CLIENT_SECRET_PROPERTY,identity.clientSecret);
            List<DistributionWorkerClient> workers = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                DistributionWorkerClient worker = new DistributionWorkerClient(DistributionWorkerConfig.builder()
                        .workerId("ws-worker-" + i)
                        .coordinatorUrl(coordinator.baseUrl())
                    .poolId(AuthenticatedTestCluster.pool(coordinator).pool().poolId())
                    .registrationKeyId(AuthenticatedTestCluster.pool(coordinator).generatedKey().metadata().keyId())
                    .registrationKey(AuthenticatedTestCluster.pool(coordinator).generatedKey().secretKey())
                        .cacheDir(tempDir.resolve("worker-cache-" + i))
                        .forkJvmArgs(List.of("-Xmx384m"))
                        .build());
                worker.start();
                assertThat(worker.awaitRegistration(5, TimeUnit.SECONDS)).isTrue();
                workers.add(worker);
            }
            return new Cluster(coordinator, workers, new CoordinatorHttpClient(coordinator.baseUrl(), identity.clientId, identity.clientSecret, 3_000L));
        }

        /**
         * A sibling submission running {@code fixture} in a forked JVM from this test JVM's classpath, uploaded first.
         */
        SubmitWorkRequest siblingWithOutputs(String sessionId, Class<?> fixture) throws Exception {
            List<ArtifactRef> classpath = new ArrayList<>();
            for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
                Path path = Path.of(entry);
                if (!Files.exists(path)) {
                    continue;
                }
                ClasspathPackager.PackagedArtifact packaged =
                        ClasspathPackager.packagePath(path);
                if (!client.findMissingDigests(sessionId, List.of(packaged.ref().sha256())).isEmpty()) {
                    client.uploadArtifact(sessionId, packaged);
                }
                classpath.add(packaged.ref());
            }
            return new SubmitWorkRequest("sibling-3", "sibling", classpath, Map.of(), List.of(unit(fixture)), 0, 0,
                    List.of(), List.of("target/citrus-docs"), true, PartitionPolicy.LPT, "", null, 0,
                    uploadRunner(client, sessionId));
        }

        String createSession() throws Exception {
            return client.createSession(new CreateSessionRequest("citrus", "main", "abc", List.of(), 5, 0)).sessionId();
        }

        @Override
        public void close() {
            workers.forEach(DistributionWorkerClient::close);
            coordinator.close();
        }
    }

    /** The test runner of a build whose module has no libraries of its own. */
    private static RunnerBundle uploadRunner(CoordinatorHttpClient client, String sessionId) throws Exception {
        RunnerPackage runner = RunnerPackage.resolve(List.of(), DistributedLauncherTest.class.getClassLoader());
        List<List<ArtifactRef>> uploaded = new ArrayList<>();
        for (List<Path> files : List.of(runner.artifacts(), runner.libraries())) {
            List<ArtifactRef> refs = new ArrayList<>();
            for (Path file : files) {
                ClasspathPackager.PackagedArtifact packaged = ClasspathPackager.packagePath(file);
                if (!client.findMissingDigests(sessionId, List.of(packaged.ref().sha256())).isEmpty()) {
                    client.uploadArtifact(sessionId, packaged);
                }
                refs.add(packaged.ref());
            }
            uploaded.add(refs);
        }
        return new RunnerBundle(RunnerContract.CURRENT, uploaded.getFirst(), uploaded.getLast());
    }

    @Test
    void shouldDistributeRemoteTestsPinLocalOnlyAndWriteSurefireXml() throws Exception {
        LocalPinnedFixture.EXECUTED_ON_LAUNCHER_HOST.set(false);
        RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.set(false);

        DistributionCoordinatorConfig coordinatorCfg = AuthenticatedTestCluster.configuration()
                .port(0)
                .cacheDir(tempDir.resolve("coordinator-cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build();

        try (DistributionCoordinatorServer coordinator = new DistributionCoordinatorServer(coordinatorCfg)) {
            var identity = AuthenticatedTestCluster.start(coordinator);
            System.setProperty(DistributionSettings.CI_CLIENT_ID_PROPERTY,identity.clientId);
            System.setProperty(DistributionSettings.CI_CLIENT_SECRET_PROPERTY,identity.clientSecret);

            DistributionWorkerConfig workerCfg = DistributionWorkerConfig.builder()
                    .workerId("worker-1")
                    .coordinatorUrl(coordinator.baseUrl())
                    .poolId(AuthenticatedTestCluster.pool(coordinator).pool().poolId())
                    .registrationKeyId(AuthenticatedTestCluster.pool(coordinator).generatedKey().metadata().keyId())
                    .registrationKey(AuthenticatedTestCluster.pool(coordinator).generatedKey().secretKey())
                    .cacheDir(tempDir.resolve("worker-cache"))
                    .capabilities(Map.of("os", "linux"))
                    .build();

            try (DistributionWorkerClient worker = new DistributionWorkerClient(workerCfg)) {
                worker.start();
                assertThat(worker.awaitRegistration(5, TimeUnit.SECONDS)).isTrue();

                Path reportDir = tempDir.resolve("surefire-reports");
                System.setProperty(DistributionSettings.ENABLED_PROPERTY, "true");
                System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, coordinator.baseUrl());
                System.setProperty(DistributionSettings.REPORT_DIR_PROPERTY, reportDir.toString());

                Launcher rawLauncher = LauncherFactory.create();
                DistributedLauncher distributed = new DistributedLauncher(rawLauncher);

                AtomicInteger passedCount = new AtomicInteger();
                Map<String, TestExecutionResult> notPassed = new ConcurrentHashMap<>();
                LauncherDiscoveryRequest request = LauncherDiscoveryRequestBuilder.request()
                        .selectors(
                                DiscoverySelectors.selectClass(RemoteSampleFixture.class),
                                DiscoverySelectors.selectClass(LocalPinnedFixture.class))
                        .build();

                LocalPinnedFixture.workerFinished = () -> coordinator.store().listSessions(1).stream()
                        .flatMap(session -> coordinator.store().listTestExecutions(session.sessionId()).stream())
                        .anyMatch(event -> event.className().equals(RemoteSampleFixture.class.getName())
                                && event.status() == TestOutcomeStatus.PASSED);
                try {
                    distributed.execute(request, new TestExecutionListener() {
                        @Override
                        public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                            if (id.isTest() && result.getStatus() == TestExecutionResult.Status.SUCCESSFUL) {
                                passedCount.incrementAndGet();
                            } else if (result.getStatus() != TestExecutionResult.Status.SUCCESSFUL) {
                                notPassed.put(id.getDisplayName(), result);
                            }
                        }
                    });
                } finally {
                    LocalPinnedFixture.workerFinished = null;
                }

                assertThat(notPassed).as("tests that did not pass, with their exceptions").isEmpty();
                assertThat(passedCount.get()).isEqualTo(2);
                assertThat(LocalPinnedFixture.EXECUTED_ON_LAUNCHER_HOST.get()).isTrue();
                // RemoteSampleFixture ran in the partition's own process, so this process never set the flag.
                assertThat(RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.get()).isFalse();

                Path xmlReport = reportDir.resolve("TEST-" + RemoteSampleFixture.class.getName() + ".xml");
                assertThat(Files.exists(xmlReport)).isTrue();
                assertThat(Files.readString(xmlReport)).contains("shouldRunOnRemoteWorker");

                String sid = coordinator.store().listSessions(1).getFirst().sessionId();
                assertThat(coordinator.store().listTestExecutions(sid))
                        .extracting(e -> e.className() + "#" + e.testName() + "@" + e.partitionId())
                        .anyMatch(s -> s.startsWith(RemoteSampleFixture.class.getName() + "#shouldRunOnRemoteWorker"))
                        .anyMatch(s -> s.startsWith(LocalPinnedFixture.class.getName() + "#shouldStayOnLauncherHost") && s.endsWith("@local"));
            }
        }
    }

    @Test
    void shouldRunSmallModuleLocallyOnWarmHistorySkipRemoteDispatchAndReportLocalTests() throws Exception {
        try (Cluster cluster = Cluster.start(tempDir)) {
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, cluster.coordinator.baseUrl());
            System.setProperty(DistributionSettings.MIN_REMOTE_DURATION_MS_PROPERTY, "2000");
            System.setProperty(DistributionSettings.BASEDIR_PROPERTY, tempDir.toString());
            RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.set(false);

            assertThat(run(RemoteSampleFixture.class)).isEqualTo(new Outcome(1, 0));
            assertThat(RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.get()).isFalse();
            String key = RemoteSampleFixture.class.getName();
            assertThat(cluster.coordinator.store().findHistoricalDurationsMs(List.of(key), 10).get(key))
                    .isNotNull().isLessThan(2_000L);

            String sessionId = cluster.createSession();
            System.setProperty(DistributionSettings.SESSION_ID_PROPERTY, sessionId);
            Path reportDir = tempDir.resolve("warm-reports");
            System.setProperty(DistributionSettings.REPORT_DIR_PROPERTY, reportDir.toString());
            RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.set(false);

            assertThat(run(RemoteSampleFixture.class)).isEqualTo(new Outcome(1, 0));
            assertThat(RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.get()).isTrue();
            assertThat(cluster.coordinator.store().listPartitions(sessionId)).isEmpty();
            assertThat(cluster.coordinator.store().listTestExecutions(sessionId)).singleElement().satisfies(execution -> {
                assertThat(execution.partitionId()).isEqualTo("local");
                assertThat(execution.workUnitKey()).isEqualTo(key);
            });
            assertThat(Files.readString(reportDir.resolve("TEST-" + key + ".xml")))
                    .contains("shouldRunOnRemoteWorker");
        }
    }

    @Test
    void repeatedLaunchRunsTheTestsAgainAndAResumedBuildReusesBothRuns() throws Exception {
        try (Cluster cluster = Cluster.start(tempDir)) {
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, cluster.coordinator.baseUrl());
            System.setProperty(DistributionSettings.MAVEN_TEST_EXECUTION_PROPERTY, "module/surefire");
            String session = cluster.createSession();
            System.setProperty(DistributionSettings.SESSION_ID_PROPERTY, session);

            assertThat(run(SiblingFailingFixture.class)).isEqualTo(new Outcome(0, 1));
            assertThat(run(SiblingFailingFixture.class)).isEqualTo(new Outcome(0, 1));
            assertThat(cluster.coordinator.store().listPartitions(session)).hasSize(2);
            assertThat(cluster.coordinator.store().listTestExecutions(session))
                    .extracting(result -> result.rerun()).containsExactly(0, 1);

            // A resumed build starts a new test JVM.
            TestLaunches.reset();
            assertThat(run(SiblingFailingFixture.class)).isEqualTo(new Outcome(0, 1));
            assertThat(run(SiblingFailingFixture.class)).isEqualTo(new Outcome(0, 1));
            assertThat(cluster.coordinator.store().listPartitions(session)).hasSize(2);
        } finally {
            System.clearProperty(DistributionSettings.MAVEN_TEST_EXECUTION_PROPERTY);
        }
    }

    static void seedDuration(CoordinatorHttpClient client, String session, Class<?> fixture, long duration) throws Exception {
        String key = fixture.getName();
        client.reportLocalTests(session, new ReportLocalTestsRequest("local-host", List.of(
                new WorkerTestEventPayload("local", session, 1, key, key, "previousRun",
                        TestOutcomeStatus.PASSED, duration, null, null, List.of(), key))));
    }

    @Test
    void placesWarmClassesIndependentlyInOneForkedModuleSubmission() throws Exception {
        String mavenClasspath = System.getProperty("surefire.real.class.path");
        try (Cluster cluster = Cluster.start(tempDir)) {
            System.setProperty(DistributionSettings.PROJECT_NAME_PROPERTY, "citrus");
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, cluster.coordinator.baseUrl());
            System.setProperty(DistributionSettings.MIN_REMOTE_DURATION_MS_PROPERTY, "5000");
            System.setProperty(DistributionSettings.FORK_PROPERTY, "true");
            // Only Maven's test JVM has this property. A worker that runs this test does not.
            System.setProperty("surefire.real.class.path", System.getProperty("java.class.path"));
            String prior = cluster.createSession();
            seedDuration(cluster.client, prior, RemoteSampleFixture.class, 4999);
            seedDuration(cluster.client, prior, AtThresholdFixture.class, 5000);
            seedDuration(cluster.client, prior, CapabilityFixture.class, 1);
            String session = cluster.createSession();
            System.setProperty(DistributionSettings.SESSION_ID_PROPERTY, session);
            assertThat(run(RemoteSampleFixture.class, AtThresholdFixture.class, UnknownDurationFixture.class,
                    CapabilityFixture.class, StrictRemoteOnlyFixture.class))
                    .isEqualTo(new Outcome(5, 0));
            assertThat(cluster.coordinator.store().listTestExecutions(session))
                    .extracting(e -> e.className() + ":" + "local".equals(e.partitionId()))
                    .containsExactlyInAnyOrder(RemoteSampleFixture.class.getName() + ":true",
                            AtThresholdFixture.class.getName() + ":false", UnknownDurationFixture.class.getName() + ":false",
                            CapabilityFixture.class.getName() + ":false", StrictRemoteOnlyFixture.class.getName() + ":false");
        } finally {
            System.clearProperty(DistributionSettings.PROJECT_NAME_PROPERTY);
            System.clearProperty(DistributionSettings.FORK_PROPERTY);
            if (mavenClasspath == null) {
                System.clearProperty("surefire.real.class.path");
            } else {
                System.setProperty("surefire.real.class.path", mavenClasspath);
            }
        }
    }

    @Test
    void sendsTheJUnitLauncherThatSurefireKeepsOffTheTestClasspath() throws Exception {
        ClassLoader own = Thread.currentThread().getContextClassLoader();
        String launcher = ClasspathPackager.sha256Hex(locationOf(Launcher.class));
        try (Cluster cluster = Cluster.start(tempDir)) {
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, cluster.coordinator.baseUrl());
            String session = cluster.createSession();
            System.setProperty(DistributionSettings.SESSION_ID_PROPERTY, session);
            // A module on a JUnit Platform before 6, which has no CancellationToken.
            Thread.currentThread().setContextClassLoader(new ClassLoader(own) {
                @Override
                public java.net.URL getResource(String name) {
                    return name.endsWith("/CancellationToken.class") ? null : super.getResource(name);
                }
            });

            Outcome outcome = withTestClasspath(entry -> !entry.contains("junit-platform-launcher"),
                    () -> run(RemoteSampleFixture.class));

            assertThat(outcome).isEqualTo(new Outcome(1, 0));
            assertThat(cluster.client.findMissingDigests(session, List.of(launcher))).as("launcher not sent").isEmpty();
            assertThat(cluster.coordinator.store().listPartitions(session)).singleElement()
                    .satisfies(partition -> assertThat(partition.forkWorkspace())
                            .as("the JUnit version alone asks for no workspace").isFalse());
        } finally {
            Thread.currentThread().setContextClassLoader(own);
        }
    }

    @Test
    void sendsTheRunnerWithTheBuild() throws Exception {
        try (LogStubCoordinator coordinator = LogStubCoordinator.start(false, null)) {
            coordinator.configure(tempDir);
            coordinator.cacheEmpty = true;

            withTestClasspath(entry -> !entry.contains("junit-platform-launcher"), () -> run(RemoteSampleFixture.class));

            SubmitWorkRequest submission = coordinator.submission.get();
            RunnerBundle runner = submission.runner();
            assertThat(runner.contract()).isEqualTo(1);
            assertThat(runner.artifacts()).extracting(ArtifactRef::sha256).containsExactly(
                    ClasspathPackager.packagePath(locationOf(TestRunnerMain.class)).ref().sha256(),
                    ClasspathPackager.packagePath(locationOf(ProtocolVersion.class)).ref().sha256());
            assertThat(runner.libraries()).extracting(ArtifactRef::sha256)
                    .containsExactly(ClasspathPackager.sha256Hex(locationOf(Launcher.class)));
            assertThat(coordinator.offeredDigests).containsAll(runner.all().stream().map(ArtifactRef::sha256).toList());
            assertThat(coordinator.requests).containsAll(runner.all().stream()
                    .map(file -> "PUT /api/v1/sessions/" + LogStubCoordinator.SESSION_ID + "/cache/blobs/" + file.sha256()).toList());
            // The runner is on the test classpath too, but each file is offered and counted once.
            assertThat(coordinator.offeredDigests).doesNotHaveDuplicates().hasSize(submission.uploadedBlobs());
            assertThat(submission.cachedBlobs()).isZero();
        }
    }

    @Test
    void sendsTheRunnerWithoutTheMavenExtension() throws Exception {
        try (LogStubCoordinator coordinator = LogStubCoordinator.start(false, null)) {
            coordinator.configure(tempDir);
            // The extension opens the session. Without it, the launcher opens its own.
            System.clearProperty(DistributionSettings.SESSION_ID_PROPERTY);

            run(RemoteSampleFixture.class);

            assertThat(coordinator.requests).contains("POST /api/v1/sessions");
            RunnerBundle runner = coordinator.submission.get().runner();
            assertThat(runner.contract()).isEqualTo(1);
            assertThat(runner.artifacts()).hasSize(2);
            assertThat(coordinator.submission.get().classpathArtifacts())
                    .as("the runner came as a dependency").containsAll(runner.artifacts());
            assertThat(runner.libraries()).isEmpty();
        }
    }

    @Test
    void runnerClassesCountTowardsTheRequiredJavaVersion() throws Exception {
        Path runner = tempDir.resolve("runner/target/classes");
        String mainClass = TestRunnerMain.class.getName().replace('.', '/') + ".class";
        Files.createDirectories(runner.resolve(mainClass).getParent());
        byte[] bytecode;
        try (var in = TestRunnerMain.class.getResourceAsStream("TestRunnerMain.class")) {
            bytecode = in.readAllBytes();
        }
        Files.write(runner.resolve(mainClass), bytecode);
        byte[] newer = bytecode.clone();
        newer[7] = (byte) (44 + 99);
        Files.write(runner.resolve(mainClass).resolveSibling("Newer.class"), newer);
        ClassLoader own = Thread.currentThread().getContextClassLoader();
        try (LogStubCoordinator coordinator = LogStubCoordinator.start(false, null);
             var tests = new java.net.URLClassLoader(new java.net.URL[] {runner.toUri().toURL()}, own) {
                 @Override
                 public Class<?> loadClass(String name) throws ClassNotFoundException {
                     return name.equals(TestRunnerMain.class.getName()) ? findClass(name) : super.loadClass(name);
                 }
             }) {
            coordinator.configure(tempDir);
            Thread.currentThread().setContextClassLoader(tests);

            run(RemoteSampleFixture.class);

            assertThat(coordinator.submission.get().workUnits()).isNotEmpty()
                    .allSatisfy(unit -> assertThat(unit.requiredCapabilities()).containsEntry("jdk", ">=99"));
        } finally {
            Thread.currentThread().setContextClassLoader(own);
        }
    }

    private static Path locationOf(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    /** Runs {@code action} with the matching entries of this JVM's test classpath, as Surefire passes them. */
    private static <T> T withTestClasspath(Predicate<String> entries, java.util.concurrent.Callable<T> action) throws Exception {
        String surefireClasspath = System.getProperty("surefire.test.class.path");
        String classpath = surefireClasspath != null ? surefireClasspath : System.getProperty("java.class.path");
        System.setProperty("surefire.test.class.path", java.util.Arrays.stream(classpath.split(File.pathSeparator))
                .filter(entries).collect(java.util.stream.Collectors.joining(File.pathSeparator)));
        try {
            return action.call();
        } finally {
            if (surefireClasspath != null) {
                System.setProperty("surefire.test.class.path", surefireClasspath);
            } else {
                System.clearProperty("surefire.test.class.path");
            }
        }
    }

    @Test
    void knownMethodStaysRemoteWhenColdPlacementIsEnabled() throws Exception {
        try (Cluster cluster = Cluster.start(tempDir)) {
            System.setProperty(DistributionSettings.PROJECT_NAME_PROPERTY, "citrus");
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, cluster.coordinator.baseUrl());
            System.setProperty(DistributionSettings.MIN_REMOTE_DURATION_MS_PROPERTY, "5000");
            System.setProperty(DistributionSettings.MIN_REMOTE_COLD_UNITS_PROPERTY, "1");
            String previous = cluster.createSession();
            String fixture = SplitFixture.class.getName();
            String key = fixture + "#onWorker";
            cluster.client.reportLocalTests(previous, new ReportLocalTestsRequest("local-host", List.of(
                    new WorkerTestEventPayload("local", previous, 1, key, fixture, "onWorker",
                            TestOutcomeStatus.PASSED, 6000, null, null, List.of(), key))));
            String session = cluster.createSession();
            System.setProperty(DistributionSettings.SESSION_ID_PROPERTY, session);
            assertThat(run(SplitFixture.class)).isEqualTo(new Outcome(2, 0));
            assertThat(cluster.coordinator.store().listTestExecutions(session))
                    .filteredOn(e -> key.equals(e.workUnitKey())).singleElement()
                    .satisfies(e -> assertThat(e.partitionId()).isNotEqualTo("local"));
        } finally {
            System.clearProperty(DistributionSettings.PROJECT_NAME_PROPERTY);
        }
    }

    public static class AtThresholdFixture {
        @Test
        void runs() {}
    }

    @AgentRequirement(key = "citrus.workspace.v1")
    public static class CapabilityFixture {
        @Test
        void runs() {}
    }

    public static class UnknownDurationFixture {
        @Test
        void runs() {}
    }

    @Test
    void shouldKeepDistributingWhenRemoteOnlyPresentOrHistoryEndpointUnavailable() throws Exception {
        try (Cluster cluster = Cluster.start(tempDir)) {
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, cluster.coordinator.baseUrl());
            System.setProperty(DistributionSettings.MIN_REMOTE_DURATION_MS_PROPERTY, "2000");
            System.setProperty(DistributionSettings.BASEDIR_PROPERTY, tempDir.toString());
            assertThat(run(StrictRemoteOnlyFixture.class)).isEqualTo(new Outcome(1, 0));

            String seededSession = cluster.coordinator.store().listSessions(1).getFirst().sessionId();
            String key = cluster.coordinator.store().listPartitions(seededSession).getFirst().workUnits().getFirst().key();
            assertThat(cluster.coordinator.store().findHistoricalDurationsMs(List.of(key), 10).get(key))
                    .isNotNull().isLessThan(2_000L);
            String sessionId = cluster.createSession();
            System.setProperty(DistributionSettings.SESSION_ID_PROPERTY, sessionId);
            assertThat(run(StrictRemoteOnlyFixture.class)).isEqualTo(new Outcome(1, 0));
            assertThat(cluster.coordinator.store().listPartitions(sessionId)).hasSize(1);

            AtomicInteger historyRequests = new AtomicInteger();
            AtomicReference<SubmitWorkRequest> submission = new AtomicReference<>();
            HttpServer oldCoordinator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            oldCoordinator.createContext("/api/v1/history/durations", exchange -> {
                try (exchange) {
                    historyRequests.incrementAndGet();
                    exchange.sendResponseHeaders(404, -1);
                }
            });
            oldCoordinator.createContext("/api/v1/sessions/" + sessionId + "/cache/missing", exchange -> {
                try (exchange) {
                    byte[] body = "{\"missing\":[]}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            oldCoordinator.createContext("/api/v1/sessions/" + sessionId + "/work", exchange -> {
                try (exchange) {
                    submission.set(DistributionJson.fromJson(
                            new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
                            SubmitWorkRequest.class));
                    byte[] body = "{\"partitionIds\":[]}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add(ProtocolVersion.PROTOCOL_HEADER, Integer.toString(ProtocolVersion.CURRENT));
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            oldCoordinator.start();
            try {
                String oldCoordinatorUrl = "http://127.0.0.1:" + oldCoordinator.getAddress().getPort();
                System.clearProperty(DistributionSettings.CI_CLIENT_ID_PROPERTY);
                System.clearProperty(DistributionSettings.CI_CLIENT_SECRET_PROPERTY);
                System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, oldCoordinatorUrl);
                assertThat(new CoordinatorHttpClient(oldCoordinatorUrl, "", 500).findHistoricalDurations(List.of(key), 10)).isEmpty();
                RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.set(false);
                run(RemoteSampleFixture.class);
                assertThat(RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.get()).isFalse();
                assertThat(historyRequests.get()).isEqualTo(2);
                assertThat(submission.get()).isNotNull();
                assertThat(submission.get().workUnits()).extracting(WorkUnitSpec::key)
                        .containsExactly(RemoteSampleFixture.class.getName());
            } finally {
                oldCoordinator.stop(0);
            }
        }
    }

    @Test
    void startsShortLocalClassWhilePreparingWorkerSubmission() throws Exception {
        try (LogStubCoordinator coordinator = LogStubCoordinator.start(true, null)) {
            coordinator.configure(tempDir);
            System.setProperty(DistributionSettings.MIN_REMOTE_DURATION_MS_PROPERTY, "5000");
            coordinator.history = Map.of(OverlappingLocalFixture.class.getName(), 4999L,
                    RemoteSampleFixture.class.getName(), 5000L);
            coordinator.beforeCacheResponse = () -> {
                OverlappingLocalFixture.CACHE_REQUESTED.countDown();
                await(OverlappingLocalFixture.LOCAL_STARTED);
            };
            coordinator.onSubmission = OverlappingLocalFixture.SUBMITTED::countDown;

            assertThat(run(OverlappingLocalFixture.class, RemoteSampleFixture.class)).isEqualTo(new Outcome(2, 0));
            assertThat(coordinator.submission.get().workUnits()).extracting(WorkUnitSpec::key)
                    .containsExactly(RemoteSampleFixture.class.getName());
        }
    }

    @Test
    void drainsOnlyItsAcceptedWorkWhenLocalLauncherThrowsBeforeReceivingReceipt() throws Exception {
        verifyDrainAfterLocalFailure(false);
    }

    @Test
    void finishesDrainingWhenSessionOwnerClosesTheAcceptedAttempt() throws Exception {
        verifyDrainAfterLocalFailure(true);
    }

    private void verifyDrainAfterLocalFailure(boolean sessionFinished) throws Exception {
        try (LogStubCoordinator coordinator = LogStubCoordinator.start(true, null)) {
            coordinator.configure(tempDir);
            var accepted = new CountDownLatch(1);
            var localFailed = new CountDownLatch(1);
            var siblingFinished = new CountDownLatch(1);
            var finishOwnPartition = new CountDownLatch(1);
            var submissionIds = new CopyOnWriteArrayList<String>();
            coordinator.onSubmission = () -> {
                submissionIds.add(coordinator.submission.get().submissionId());
                accepted.countDown();
                await(localFailed);
            };
            coordinator.endSessionBeforePartition = sessionFinished;
            System.setProperty(DistributionSettings.SESSION_TIMEOUT_MS_PROPERTY, "2000");
            coordinator.loseFirstReceipt.set(true);
            coordinator.beforeOwnEvents = () -> {
                siblingFinished.countDown();
                await(finishOwnPartition);
            };
            var failure = new IllegalStateException("local engine failed");
            var result = failDuringLocalExecution(() -> {
                await(accepted);
                localFailed.countDown();
            }, failure);
            try {
                assertThat(siblingFinished.await(10, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> result.get(250, TimeUnit.MILLISECONDS))
                        .as("the sibling completed while this fork still owns its unfinished partition")
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
            } finally {
                finishOwnPartition.countDown();
            }
            assertThat(result.get(10, TimeUnit.SECONDS)).isSameAs(failure);
            assertThat(failure.getSuppressed()).isEmpty();
            assertThat(submissionIds).hasSize(2).containsOnly(submissionIds.getFirst());
            assertThat(coordinator.eventQuery).contains("submissionId=" + submissionIds.getFirst());
            assertThat(coordinator.requests).noneMatch(path -> path.endsWith("/abort") || path.endsWith("/complete"));
        }
    }

    @Test
    void cancelsPreparationWhenLocalLauncherThrowsBeforeWorkIsPosted() throws Exception {
        try (LogStubCoordinator coordinator = LogStubCoordinator.start(true, null)) {
            coordinator.configure(tempDir);
            var preparing = new CountDownLatch(1);
            var releaseCache = new CountDownLatch(1);
            coordinator.beforeCacheResponse = () -> {
                preparing.countDown();
                await(releaseCache);
            };
            var failure = new IllegalStateException("local engine failed during preparation");
            try {
                var result = failDuringLocalExecution(() -> await(preparing), failure);
                await(preparing);
                assertThat(result.get(5, TimeUnit.SECONDS)).isSameAs(failure);
            } finally {
                releaseCache.countDown();
            }
            assertThat(coordinator.submission.get()).isNull();
        }
    }

    private static FutureTask<Throwable> failDuringLocalExecution(Runnable beforeFailure, RuntimeException failure) {
        Launcher delegate = org.mockito.Mockito.mock(Launcher.class,
                org.mockito.AdditionalAnswers.delegatesTo(LauncherFactory.create()));
        org.mockito.Mockito.doAnswer(call -> {
            beforeFailure.run();
            throw failure;
        }).when(delegate).execute(org.mockito.ArgumentMatchers.any(LauncherDiscoveryRequest.class),
                org.mockito.ArgumentMatchers.any(TestExecutionListener[].class));
        var result = new FutureTask<>(() -> org.assertj.core.api.Assertions.catchThrowable(() ->
                new DistributedLauncher(delegate).execute(LauncherDiscoveryRequestBuilder.request().selectors(
                        DiscoverySelectors.selectClass(LocalPinnedFixture.class),
                        DiscoverySelectors.selectClass(RemoteSampleFixture.class)).build())));
        Thread.startVirtualThread(result);
        return result;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    public static class OverlappingLocalFixture {
        static final CountDownLatch CACHE_REQUESTED = new CountDownLatch(1);
        static final CountDownLatch LOCAL_STARTED = new CountDownLatch(1);
        static final CountDownLatch SUBMITTED = new CountDownLatch(1);

        @Test
        void runsDuringRemotePreparationAndSubmission() {
            await(CACHE_REQUESTED);
            LOCAL_STARTED.countDown();
            await(SUBMITTED);
        }
    }

    @Test
    void reportsCoordinatorRejectionInForkFailureMessage() throws Exception {
        try (LogStubCoordinator coordinator = LogStubCoordinator.start(false, null)) {
            coordinator.configure(tempDir);
            coordinator.submissionError = "UNSATISFIABLE_POOL_CAPABILITIES: citrus.workspace.quarkus.v1";

            assertThatThrownBy(() -> run(RemoteSampleFixture.class))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Distributed test execution failed for session " + LogStubCoordinator.SESSION_ID)
                    .hasMessageContaining("Coordinator HTTP 400 during submitWork")
                    .hasMessageContaining(coordinator.submissionError)
                    .hasCauseInstanceOf(IOException.class);
        }
    }

    @Test
    void moduleRequirementIsAddedToEveryRemoteUnit() throws Exception {
        try (LogStubCoordinator coordinator = LogStubCoordinator.start(false, null)) {
            coordinator.configure(tempDir);
            System.setProperty(DistributionSettings.REQUIRES_PROPERTY, "docker");

            run(RemoteSampleFixture.class, CapabilityFixture.class);

            assertThat(coordinator.submission.get().workUnits()).isNotEmpty()
                    .allSatisfy(unit -> assertThat(unit.requiredCapabilities()).containsEntry("docker", "true"));
        }
    }

    @Test
    void everyRemoteUnitRequiresAWorkerThatCanStartTheRunner() throws Exception {
        try (LogStubCoordinator coordinator = LogStubCoordinator.start(false, null)) {
            coordinator.configure(tempDir);

            run(RemoteSampleFixture.class, CapabilityFixture.class);

            assertThat(coordinator.submission.get().workUnits()).hasSizeGreaterThan(1)
                    .allSatisfy(unit -> assertThat(unit.requiredCapabilities())
                            .containsEntry("citrus.workspace.runner.v1", "true"));
        }
    }

    @Test
    void moduleRequirementDisablesColdLocalPlacement() throws Exception {
        try (LogStubCoordinator coordinator = LogStubCoordinator.start(false, null)) {
            coordinator.configure(tempDir);
            System.setProperty(DistributionSettings.MIN_REMOTE_COLD_UNITS_PROPERTY, "2");
            RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.set(false);

            // Without a module requirement the lone unit has no history, so it runs on the launcher host.
            run(RemoteSampleFixture.class);
            assertThat(RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.get()).isTrue();
            assertThat(coordinator.submission.get()).isNull();

            // In another build with one, it needs a Docker worker, so it is submitted remotely.
            TestLaunches.reset();
            System.setProperty(DistributionSettings.REQUIRES_PROPERTY, "docker");
            run(RemoteSampleFixture.class);
            assertThat(coordinator.submission.get()).isNotNull();
            assertThat(coordinator.submission.get().workUnits())
                    .allSatisfy(unit -> assertThat(unit.requiredCapabilities()).containsEntry("docker", "true"));
        }
    }

    @Test
    void moduleRequirementDisablesWarmLocalPlacement() throws Exception {
        try (LogStubCoordinator coordinator = LogStubCoordinator.start(false, null)) {
            coordinator.configure(tempDir);
            System.setProperty(DistributionSettings.MIN_REMOTE_DURATION_MS_PROPERTY, "5000");
            coordinator.history = Map.of(RemoteSampleFixture.class.getName(), 1L);
            RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.set(false);

            // Without a module requirement the short recorded duration places the class on the launcher host.
            run(RemoteSampleFixture.class);
            assertThat(RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.get()).isTrue();
            assertThat(coordinator.submission.get()).isNull();

            // In another build with one, the same warm class needs a Docker worker, so it is submitted remotely.
            TestLaunches.reset();
            RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.set(false);
            System.setProperty(DistributionSettings.REQUIRES_PROPERTY, "docker");
            run(RemoteSampleFixture.class);
            assertThat(RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.get()).isFalse();
            assertThat(coordinator.submission.get()).isNotNull();
            assertThat(coordinator.submission.get().workUnits()).extracting(WorkUnitSpec::key)
                    .containsExactly(RemoteSampleFixture.class.getName());
            assertThat(coordinator.submission.get().workUnits())
                    .allSatisfy(unit -> assertThat(unit.requiredCapabilities()).containsEntry("docker", "true"));
        }
    }

    @Test
    void unsatisfiableModuleRequirementFailsTheBuildWithTheCoordinatorMessage() throws Exception {
        try (LogStubCoordinator coordinator = LogStubCoordinator.start(false, null)) {
            coordinator.configure(tempDir);
            System.setProperty(DistributionSettings.REQUIRES_PROPERTY, "docker");
            coordinator.submissionError = "UNSATISFIABLE_POOL_CAPABILITIES: pool revision 3 cannot satisfy docker=true (missing)";

            assertThatThrownBy(() -> run(RemoteSampleFixture.class))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("docker=true (missing)");
        }
    }

    @Test
    void submitsOutputCaptureModeToWorkers() throws Exception {
        try (LogStubCoordinator coordinator = LogStubCoordinator.start(false, null)) {
            coordinator.configure(tempDir);
            System.setProperty(DistributionSettings.OUTPUT_CAPTURE_PROPERTY, "FAILED");

            run(RemoteSampleFixture.class);

            assertThat(coordinator.submission.get()).isNotNull();
            assertThat(coordinator.submission.get().systemProperties())
                    .containsEntry(DistributionSettings.OUTPUT_CAPTURE_PROPERTY, "FAILED");
        }
    }

    @Test
    void missingLogBlobReplaysWithoutOutput() throws Exception {
        try (LogStubCoordinator coordinator = LogStubCoordinator.start(true, null)) {
            coordinator.configure(tempDir);

            Outcome outcome = run(RemoteSampleFixture.class);

            assertThat(outcome).isEqualTo(new Outcome(1, 0));
            assertThat(coordinator.requests).contains("GET " + coordinator.logBlobPath());
        }
    }

    @Test
    void downloadsReplaysAndDeletesTheTestLogBlob() throws Exception {
        Path log = tempDir.resolve("batch.log.gz");
        try (org.citrusframework.distribution.logs.TestLogWriter writer =
                     new org.citrusframework.distribution.logs.TestLogWriter(log,
                             DistributionSettings.OutputCaptureMode.ALL,
                             org.citrusframework.distribution.logs.TestLogWriter.PER_ENTRY_CAP,
                             org.citrusframework.distribution.logs.TestLogWriter.BATCH_CAP)) {
            int id = writer.open(org.citrusframework.distribution.logs.TestLogFormat.EntryKind.TEST,
                    LogStubCoordinator.TEST_ID, RemoteSampleFixture.class.getName(), "shouldRunOnRemoteWorker()");
            byte[] text = "printed on the worker\n".getBytes(StandardCharsets.UTF_8);
            writer.write(id, false, text, 0, text.length);
            writer.finish(id, false);
        }
        try (LogStubCoordinator coordinator = LogStubCoordinator.start(true, Files.readAllBytes(log))) {
            coordinator.configure(tempDir);
            java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();
            java.io.PrintStream original = System.out;
            System.setOut(new java.io.PrintStream(captured, true, StandardCharsets.UTF_8));
            try {
                new DistributedLauncher(LauncherFactory.create()).execute(LauncherDiscoveryRequestBuilder.request()
                        .selectors(DiscoverySelectors.selectClass(RemoteSampleFixture.class)).build(),
                        new TestExecutionListener() {
                            @Override
                            public void executionStarted(TestIdentifier id) {
                                if (id.isTest()) {
                                    System.out.print("<start>");
                                }
                            }

                            @Override
                            public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                                if (id.isTest()) {
                                    System.out.print("<finish " + result.getStatus() + ">");
                                }
                            }
                        });
            } finally {
                System.setOut(original);
            }

            assertThat(captured.toString(StandardCharsets.UTF_8))
                    .contains("<start>printed on the worker\n<finish SUCCESSFUL>");
            assertThat(coordinator.requests).containsSubsequence(
                    "GET " + coordinator.logBlobPath(), "DELETE " + coordinator.logBlobPath());
        }
    }

    /**
     * A coordinator that accepts one submission of {@link RemoteSampleFixture} and reports it passed in partition
     * {@code p1} with a test log blob, which it serves from memory or answers 404 for.
     */
    private static final class LogStubCoordinator implements AutoCloseable {
        static final String SESSION_ID = "logs-session";
        static final String LOG_SHA = "ab".repeat(32);
        static final String TEST_ID = "[engine:junit-jupiter]/[class:" + RemoteSampleFixture.class.getName()
                + "]/[method:shouldRunOnRemoteWorker()]";

        final AtomicReference<SubmitWorkRequest> submission = new AtomicReference<>();
        final List<String> requests = new CopyOnWriteArrayList<>();
        final List<String> offeredDigests = new CopyOnWriteArrayList<>();
        /** Asks for every offered file instead of having them all. */
        volatile boolean cacheEmpty;
        volatile Map<String, Long> history = Map.of();
        volatile Runnable beforeCacheResponse = () -> {};
        volatile Runnable onSubmission = () -> {};
        final AtomicBoolean loseFirstReceipt = new AtomicBoolean();
        volatile Runnable beforeOwnEvents;
        volatile boolean endSessionBeforePartition;
        volatile String eventQuery;
        volatile String submissionError;
        private final HttpServer server;

        private LogStubCoordinator(HttpServer server) {
            this.server = server;
        }

        static LogStubCoordinator start(boolean createPartition, byte[] logBlob) throws IOException {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            LogStubCoordinator stub = new LogStubCoordinator(server);
            server.createContext("/api/v1/history/durations", exchange -> {
                try (exchange) {
                    if (stub.history.isEmpty()) {
                        exchange.sendResponseHeaders(404, -1);
                    } else {
                        respond(exchange, 200, DistributionJson.toJson(Map.of("durationsMs", stub.history)));
                    }
                }
            });
            server.createContext("/api/v1/sessions/" + SESSION_ID + "/cache/missing", exchange -> {
                try (exchange) {
                    stub.beforeCacheResponse.run();
                    List<String> offered = DistributionJson.fromJson(new String(exchange.getRequestBody().readAllBytes(),
                            StandardCharsets.UTF_8), MissingDigestsRequest.class).digests();
                    stub.offeredDigests.addAll(offered);
                    respond(exchange, 200, DistributionJson.toJson(
                            new MissingDigestsResponse(stub.cacheEmpty ? offered : List.of())));
                }
            });
            server.createContext("/api/v1/sessions", exchange -> {
                try (exchange) {
                    stub.requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
                    respond(exchange, 200, DistributionJson.toJson(Map.of("sessionId", SESSION_ID)));
                }
            });
            server.createContext("/api/v1/sessions/" + SESSION_ID + "/", exchange -> {
                try (exchange) {
                    String path = exchange.getRequestURI().getPath();
                    String method = exchange.getRequestMethod();
                    stub.requests.add(method + " " + path);
                    if (path.endsWith("/work")) {
                        stub.submission.set(DistributionJson.fromJson(
                                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
                                SubmitWorkRequest.class));
                        stub.onSubmission.run();
                        if (stub.loseFirstReceipt.compareAndSet(true, false)) {
                            // The coordinator accepted this ID but the response was lost in transit.
                            return;
                        } else if (stub.submissionError != null) {
                            respond(exchange, 400, DistributionJson.toJson(Map.of("error", stub.submissionError)));
                        } else {
                            respond(exchange, 200, DistributionJson.toJson(new SubmitWorkResponse(
                                    stub.submission.get().submissionId(), createPartition ? 1 : 0,
                                    createPartition ? List.of("p1") : List.of(), 0, 0)));
                        }
                    } else if (path.contains("/cache/blobs/")) {
                        exchange.getRequestBody().readAllBytes();
                        respond(exchange, 200, "{}");
                    } else if (path.endsWith("/complete")) {
                        respond(exchange, 200, "{}");
                    } else if (path.endsWith("/local-tests")) {
                        exchange.sendResponseHeaders(204, -1);
                    } else if (path.endsWith("/events")) {
                        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                        exchange.sendResponseHeaders(200, 0);
                        StringBuilder sse = new StringBuilder();
                        long seq = 1;
                        if (stub.beforeOwnEvents != null) {
                            stub.eventQuery = exchange.getRequestURI().getQuery();
                            var sibling = new org.citrusframework.distribution.model.CoordinatorEvent(seq++,
                                    "partition.completed", SESSION_ID, "sibling", "w2", 0, Map.of());
                            exchange.getResponseBody().write(sseFrame(sibling).getBytes(StandardCharsets.UTF_8));
                            exchange.getResponseBody().flush();
                            stub.beforeOwnEvents.run();
                            if (stub.endSessionBeforePartition) {
                                var terminal = new org.citrusframework.distribution.model.CoordinatorEvent(seq,
                                        "session.completed", SESSION_ID, null, null, 0, Map.of("status", "FAILED"));
                                exchange.getResponseBody().write(sseFrame(terminal).getBytes(StandardCharsets.UTF_8));
                                return;
                            }
                        }
                        for (TestOutcomeStatus status : List.of(TestOutcomeStatus.STARTED, TestOutcomeStatus.PASSED)) {
                            WorkerTestEventPayload payload = new WorkerTestEventPayload("p1", SESSION_ID, 1,
                                    RemoteSampleFixture.class.getName(), RemoteSampleFixture.class.getName(),
                                    "shouldRunOnRemoteWorker()", status, 1L, null, null, List.of(), TEST_ID);
                            sse.append(sseFrame(new org.citrusframework.distribution.model.CoordinatorEvent(seq++,
                                    "test.event", SESSION_ID, "p1", "w1", 0L,
                                    DistributionJson.mapper().convertValue(payload,
                                            new tools.jackson.core.type.TypeReference<Map<String, Object>>() { }))));
                        }
                        Map<String, Object> completed = new java.util.HashMap<>();
                        completed.put("state", "COMPLETED");
                        completed.put("attempt", 1);
                        completed.put("workUnits", List.of(RemoteSampleFixture.class.getName()));
                        completed.put("testLogs", Map.of("name", "test-logs.gz", "sha256", LOG_SHA,
                                "kind", "REGULAR_FILE", "sizeBytes", 1));
                        completed.put("outputCapture", "CAPTURED");
                        sse.append(sseFrame(new org.citrusframework.distribution.model.CoordinatorEvent(seq,
                                "partition.completed", SESSION_ID, "p1", "w1", 0L, completed)));
                        exchange.getResponseBody().write(sse.toString().getBytes(StandardCharsets.UTF_8));
                    } else if (path.endsWith("/test-log-blobs/" + LOG_SHA)) {
                        if ("DELETE".equals(method)) {
                            exchange.sendResponseHeaders(204, -1);
                        } else if (logBlob == null) {
                            exchange.sendResponseHeaders(404, -1);
                        } else {
                            exchange.sendResponseHeaders(200, logBlob.length);
                            exchange.getResponseBody().write(logBlob);
                        }
                    } else {
                        exchange.sendResponseHeaders(404, -1);
                    }
                }
            });
            server.start();
            return stub;
        }

        void configure(Path baseDir) {
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY,
                    "http://127.0.0.1:" + server.getAddress().getPort());
            System.setProperty(DistributionSettings.SESSION_ID_PROPERTY, SESSION_ID);
            System.setProperty(DistributionSettings.BASEDIR_PROPERTY, baseDir.toString());
        }

        String logBlobPath() {
            return "/api/v1/sessions/" + SESSION_ID + "/test-log-blobs/" + LOG_SHA;
        }

        private static String sseFrame(org.citrusframework.distribution.model.CoordinatorEvent event) {
            return "id: " + event.sequence() + "\ndata: " + DistributionJson.toJson(event) + "\n\n";
        }

        private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
                throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add(ProtocolVersion.PROTOCOL_HEADER, Integer.toString(ProtocolVersion.CURRENT));
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    @Test
    void shouldBypassOnColdHistoryWhenMinRemoteColdUnitsThresholdMatches() throws Exception {
        try (Cluster cluster = Cluster.start(tempDir)) {
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, cluster.coordinator.baseUrl());
            System.setProperty(DistributionSettings.MIN_REMOTE_COLD_UNITS_PROPERTY, "2");
            System.setProperty(DistributionSettings.BASEDIR_PROPERTY, tempDir.toString());
            RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.set(false);

            assertThat(run(RemoteSampleFixture.class)).isEqualTo(new Outcome(1, 0));
            assertThat(RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.get()).isTrue();
            assertThat(cluster.coordinator.store().listSessions(10)).isEmpty();
            assertThat(tempDir.resolve("target/.citrus-dist")).doesNotExist();
        }
    }

    @Test
    void retriesBusyTokenExchangeBeforePostingSessionOnce() throws Exception {
        var tokenAttempts = new CopyOnWriteArrayList<Long>();
        var sessionPosts = new AtomicInteger();
        var server = io.vertx.core.Vertx.vertx();
        try {
            var http = server.createHttpServer().requestHandler(req -> {
                if (req.path().equals("/token")) {
                    tokenAttempts.add(System.nanoTime());
                    if (tokenAttempts.size() == 1) {
                        req.response().setStatusCode(503).putHeader("Retry-After", "1").end();
                    } else {
                        req.response().end("{\"access_token\":\"fixture\",\"expires_in\":3600}");
                    }
                } else if (req.path().equals("/api/v1/sessions") && "Bearer fixture".equals(req.getHeader("Authorization"))) {
                    sessionPosts.incrementAndGet();
                    req.response().putHeader(ProtocolVersion.PROTOCOL_HEADER, Integer.toString(ProtocolVersion.CURRENT))
                            .end("{\"sessionId\":\"sess-test\"}");
                } else {
                    req.response().setStatusCode(400).end();
                }
            }).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            String url = "http://127.0.0.1:" + http.actualPort();
            var request = new CreateSessionRequest("citrus", "main", "abc", List.of(), 5, 0);
            var client = new CoordinatorHttpClient(url, "fixture", "fixture", 3000, true);
            assertThat(client.createSession(request).sessionId()).isEqualTo("sess-test");
            assertThat(tokenAttempts).hasSize(2);
            assertThat(tokenAttempts.get(1) - tokenAttempts.get(0)).isGreaterThanOrEqualTo(TimeUnit.SECONDS.toNanos(1));
            assertThat(sessionPosts.get()).isOne();

            tokenAttempts.clear();
            var shortDeadline = new CoordinatorHttpClient(url, "fixture", "fixture", 500, true);
            assertThatThrownBy(() -> shortDeadline.createSession(request)).isInstanceOf(IOException.class)
                    .hasMessageContaining("503");
            assertThat(tokenAttempts).hasSize(1);
            assertThat(sessionPosts.get()).isOne();
        } finally {
            server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void recoversCommittedResultBeforeTheReplayResponseEnds() throws Exception {
        var vertx = io.vertx.core.Vertx.vertx();
        try {
            var server = vertx.createHttpServer().requestHandler(req -> {
                req.response().setChunked(true);
                String after = req.getParam("afterSeq");
                if (!req.getHeader("Last-Event-ID").equals(after) || !"module one".equals(req.getParam("submissionId"))) {
                    req.response().setStatusCode(400).end();
                } else if ("true".equals(req.getParam("replayOnly")) && "41".equals(after)) {
                    req.response().end("data: {\"sequence\":42,\"type\":\"test.event\",\"data\":{}}\n\n");
                } else if ("true".equals(req.getParam("replayOnly")) && "42".equals(after)) {
                    // A proxy or a busy coordinator may leave the response open after these events arrive.
                    req.response().write("data: {\"sequence\":43,\"type\":\"partition.completed\",\"data\":{}}\n\n");
                } else {
                    req.response().write(": connected\n\n");
                }
            }).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            var client = new CoordinatorHttpClient("http://127.0.0.1:" + server.actualPort(), null, null, 500, true);
            client.owner("owner", 1);
            var receipt = new SubmitWorkResponse("module one", 1, List.of("partition"), 0, 0, 41L);
            List<String> received = new ArrayList<>();
            assertThat(client.streamSubmissionEvents("session", receipt, 250, event -> {
                received.add(event.type());
                return event.type().equals("partition.completed");
            })).isEqualTo(43);
            assertThat(received).containsExactly("test.event", "partition.completed");
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void boundsCredentialExchangeAndRetriesOnlyTransientStreamFailures() throws Exception {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var mode = new java.util.concurrent.atomic.AtomicReference<>("stalled");
        var vertx = io.vertx.core.Vertx.vertx();
        try {
            var server = vertx.createHttpServer(AuthenticatedTestCluster.serverTls()).requestHandler(req -> {
                var reply = req.response();
                if (req.path().equals("/token")) {
                    int attempt = attempts.incrementAndGet();
                    if (mode.get().equals("stalled")) reply.setChunked(true).write("{");
                    else if (mode.get().equals("invalid")) reply.setStatusCode(401).end();
                    else if (attempt == 1) reply.setStatusCode(503).end();
                    else reply.end("{\"access_token\":\"fixture\",\"expires_in\":3600}");
                } else {
                    reply.end("data: {\"sequence\":1,\"type\":\"done\",\"data\":{}}\n\n");
                }
            }).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            String url = "https://127.0.0.1:" + server.actualPort();
            var client = new CoordinatorHttpClient(url, "fixture", "fixture", 1000);
            long start = System.nanoTime();
            assertThat(client.findHistoricalDurations(List.of("test"), 10)).isEmpty();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
            assertThat(attempts.get()).isOne();
            attempts.set(0);
            mode.set("retry");
            assertThat(client.streamSessionEvents("session", 0, 4000, event -> true)).isOne();
            assertThat(attempts.get()).isEqualTo(2);
            attempts.set(0);
            mode.set("invalid");
            var invalid = new CoordinatorHttpClient(url, "fixture", "invalid", 1000);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> invalid.streamSessionEvents("session", 0, 4000, event -> true))
                    .isInstanceOf(java.io.IOException.class).hasMessageContaining("401");
            assertThat(attempts.get()).isOne();
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void shouldIgnoreMalformedHistoryAndTimeOutEvenAfterResponseHeadersArrive() throws Exception {
        AtomicBoolean stall = new AtomicBoolean();
        CountDownLatch releaseBody = new CountDownLatch(1);
        HttpServer coordinator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        coordinator.createContext("/api/v1/history/durations", exchange -> {
            try (exchange) {
                if (stall.get()) {
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write('{');
                    exchange.getResponseBody().flush();
                    releaseBody.await(5, TimeUnit.SECONDS);
                    exchange.getResponseBody().write('}');
                } else {
                    byte[] body = "invalid JSON".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        coordinator.start();
        try {
            CoordinatorHttpClient client = new CoordinatorHttpClient("http://127.0.0.1:" + coordinator.getAddress().getPort(), "", 500);
            assertThat(client.findHistoricalDurations(List.of("test"), 10)).isEmpty();
            stall.set(true);
            long start = System.nanoTime();
            assertThat(client.findHistoricalDurations(List.of("test"), 10)).isEmpty();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
        } finally {
            releaseBody.countDown();
            coordinator.stop(0);
        }
    }

    @Test
    void shouldFinishWarmLocalRunWhenSharedReportResponseBodyStalls() throws Exception {
        String key = RemoteSampleFixture.class.getName();
        CountDownLatch reportStarted = new CountDownLatch(1);
        CountDownLatch releaseBody = new CountDownLatch(1);
        HttpServer coordinator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        coordinator.createContext("/api/v1/history/durations", exchange -> {
            try (exchange) {
                byte[] body = DistributionJson.toJson(Map.of("durationsMs", Map.of(key, 1L)))
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        coordinator.createContext("/api/v1/sessions/reactor/local-tests", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                reportStarted.countDown();
                releaseBody.await(10, TimeUnit.SECONDS);
                exchange.getResponseBody().write('}');
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        coordinator.start();
        System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, "http://127.0.0.1:" + coordinator.getAddress().getPort());
        System.setProperty(DistributionSettings.CONNECT_TIMEOUT_MS_PROPERTY, "500");
        System.setProperty(DistributionSettings.SESSION_ID_PROPERTY, "reactor");
        System.setProperty(DistributionSettings.BASEDIR_PROPERTY, tempDir.toString());
        RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.set(false);
        var execution = new FutureTask<>(() -> run(RemoteSampleFixture.class));
        Thread launch = Thread.ofVirtual().start(execution);
        try {
            assertThat(reportStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(execution.get(4, TimeUnit.SECONDS)).isEqualTo(new Outcome(1, 0));
            assertThat(RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.get()).isTrue();
        } finally {
            releaseBody.countDown();
            coordinator.stop(0);
            launch.join(Duration.ofSeconds(5));
        }
    }

    @Test
    void shouldAbortBeforeDispatchWhenHistoryLookupIsInterrupted() throws Exception {
        assertAbortsWhenHistoryLookupIsInterrupted(0);
    }

    @Test
    void shouldAbortBeforeColdBypassWhenHistoryLookupIsInterrupted() throws Exception {
        assertAbortsWhenHistoryLookupIsInterrupted(1);
    }

    private void assertAbortsWhenHistoryLookupIsInterrupted(int coldThreshold) throws Exception {
        CountDownLatch historyStarted = new CountDownLatch(1);
        CountDownLatch releaseHistory = new CountDownLatch(1);
        AtomicInteger sessionRequests = new AtomicInteger();
        HttpServer coordinator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        coordinator.createContext("/api/v1/history/durations", exchange -> {
            try (exchange) {
                historyStarted.countDown();
                releaseHistory.await(10, TimeUnit.SECONDS);
                exchange.sendResponseHeaders(503, -1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        coordinator.createContext("/api/v1/sessions", exchange -> {
            try (exchange) {
                sessionRequests.incrementAndGet();
                exchange.sendResponseHeaders(503, -1);
            }
        });
        coordinator.start();
        System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, "http://127.0.0.1:" + coordinator.getAddress().getPort());
        System.setProperty(DistributionSettings.CONNECT_TIMEOUT_MS_PROPERTY, "10000");
        System.setProperty(DistributionSettings.MIN_REMOTE_COLD_UNITS_PROPERTY, Integer.toString(coldThreshold));
        System.setProperty(DistributionSettings.BASEDIR_PROPERTY, tempDir.toString());
        RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.set(false);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean interruptPreserved = new AtomicBoolean();
        Thread launch = Thread.ofVirtual().start(() -> {
            try {
                run(RemoteSampleFixture.class);
            } catch (Throwable e) {
                failure.set(e);
            } finally {
                interruptPreserved.set(Thread.currentThread().isInterrupted());
            }
        });
        try {
            assertThat(historyStarted.await(5, TimeUnit.SECONDS)).isTrue();
            launch.interrupt();
            assertThat(launch.join(Duration.ofSeconds(4))).isTrue();
            assertThat(failure.get()).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("interrupted before test execution");
            assertThat(interruptPreserved.get()).isTrue();
            assertThat(RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.get()).isFalse();
            assertThat(sessionRequests.get()).isZero();
        } finally {
            releaseHistory.countDown();
            coordinator.stop(0);
            launch.join(Duration.ofSeconds(5));
        }
    }

    @Test
    void shouldResolveTestPlanWorkUnitsFromFactoryAndNestedClassAncestry() {
        Launcher launcher = LauncherFactory.create();
        TestPlan plan = launcher.discover(LauncherDiscoveryRequestBuilder.request().selectors(
                DiscoverySelectors.selectClass(PlanMappingFixture.class),
                DiscoverySelectors.selectClass(FirstDerivedPlanFixture.class),
                DiscoverySelectors.selectClass(SecondDerivedPlanFixture.class),
                DiscoverySelectors.selectClass(LocalPinnedFixture.class)).build());
        Class<?> factory = PlanMappingFixture.class;
        Class<?> nested = BasePlanFixture.NestedPlanFixture.class;
        List<WorkUnitSpec> units = List.of(
                new WorkUnitSpec("first-factory", factory.getName(), "firstFactory", null, Map.of(), 0L),
                new WorkUnitSpec("second-factory", factory.getName(), "secondFactory", null, Map.of(), 0L),
                new WorkUnitSpec("first-nested", nested.getName(), null, null, Map.of(), 0L,
                        List.of(FirstDerivedPlanFixture.class.getName())),
                new WorkUnitSpec("second-nested", nested.getName(), null, null, Map.of(), 0L,
                        List.of(SecondDerivedPlanFixture.class.getName())));
        List<TestPlan> runningPlans = new ArrayList<>();
        var stats = LocalFallbackExecutor.executeTestPlanLocally(launcher, plan, units, new TestExecutionListener[] {
                new TestExecutionListener() {
                    @Override
                    public void testPlanExecutionStarted(TestPlan runningPlan) {
                        runningPlans.add(runningPlan);
                    }
                }
        });

        var selectedNested = LocalFallbackExecutor.executeLocally(launcher, units.subList(2, 4), new TestExecutionListener[0]);
        assertThat(selectedNested.executions()).extracting(WorkerTestEventPayload::workUnitKey)
                .containsExactlyInAnyOrder("first-nested", "second-nested");

        assertThat(runningPlans).singleElement().satisfies(running -> assertThat(running.getRoots()).isEqualTo(plan.getRoots()));
        assertThat(stats.passed()).isEqualTo(10);
        assertThat(stats.executions()).extracting(WorkerTestEventPayload::workUnitKey)
                .contains("first-factory", "second-factory", "first-nested", "second-nested");
        assertThat(stats.executions())
                .filteredOn(execution -> execution.testName().startsWith("test-")
                        || execution.className().equals(LocalPinnedFixture.class.getName()))
                .hasSize(5).allSatisfy(execution -> assertThat(execution.workUnitKey()).isNull());
        assertThat(stats.executions()).filteredOn(execution -> execution.testName().startsWith("source"))
                .hasSize(3).noneSatisfy(execution -> assertThat(execution.workUnitKey()).isNull());
    }

    @Test
    void shouldRunEveryTestOfAFactoryInExactlyOneLocalShare() {
        Class<?> factory = PlanMappingFixture.class;
        List<WorkUnitSpec> shares = List.of(
                new WorkUnitSpec("share-1", factory.getName(), "manyFactory", "1/2", Map.of(), 0L),
                new WorkUnitSpec("share-2", factory.getName(), "manyFactory", "2/2", Map.of(), 0L));

        var stats = LocalFallbackExecutor.executeLocally(LauncherFactory.create(), shares, new TestExecutionListener[0]);

        assertThat(stats.executions()).extracting(WorkerTestEventPayload::testName)
                .containsExactlyInAnyOrder("test-0", "test-1", "test-2", "test-3");
        assertThat(stats.executions()).extracting(WorkerTestEventPayload::uniqueId).doesNotHaveDuplicates();
        assertThat(stats.executions()).extracting(WorkerTestEventPayload::workUnitKey).contains("share-1", "share-2");
    }

    /** A build can run some tests on workers at first, and then repeat only those of this JVM. */
    @Test
    void shouldReportSharesTheSameWhetherOrNotOtherTestsRunOnWorkers() {
        Launcher launcher = LauncherFactory.create();
        TestPlan plan = launcher.discover(LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectMethod(PlanMappingFixture.class, "manyFactory")).build());
        String factory = PlanMappingFixture.class.getName();
        List<WorkUnitSpec> shares = List.of(
                new WorkUnitSpec("share-1", factory, "manyFactory", "1/2", Map.of(), 0L),
                new WorkUnitSpec("share-2", factory, "manyFactory", "2/2", Map.of(), 0L));
        Map<String, String> besideWorkers = new HashMap<>();
        var replayer = new RemoteResultReplayer(plan, List.of(reportedNames(besideWorkers, new ArrayList<>())), shares);
        var mixed = LocalFallbackExecutor.executeLocally(launcher, shares, new TestExecutionListener[] {replayer.liveListener()});

        Map<String, String> alone = new HashMap<>();
        List<String> plans = new ArrayList<>();
        var local = LocalFallbackExecutor.executeTestPlanLocally(launcher, plan, shares,
                new TestExecutionListener[] {reportedNames(alone, plans)});

        assertThat(alone).as("names for the build").hasSize(4).isEqualTo(besideWorkers);
        assertThat(plans).as("the build sees one run").containsExactly("started", "finished");
        assertThat(ids(local)).as("ids for the coordinator").hasSize(4).isEqualTo(ids(mixed));
    }

    private static Map<String, String> ids(LocalFallbackExecutor.LocalExecutionStats stats) {
        return stats.executions().stream().collect(java.util.stream.Collectors.toMap(
                WorkerTestEventPayload::testName, WorkerTestEventPayload::uniqueId));
    }

    private static TestExecutionListener reportedNames(Map<String, String> names, List<String> plans) {
        return new TestExecutionListener() {
            @Override
            public void testPlanExecutionStarted(TestPlan testPlan) {
                plans.add("started");
            }

            @Override
            public void testPlanExecutionFinished(TestPlan testPlan) {
                plans.add("finished");
            }

            @Override
            public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                if (id.isTest()) {
                    names.put(id.getDisplayName(), id.getLegacyReportingName());
                }
            }
        };
    }

    @Test
    void shouldReportSharesRunInThisJvmToTheBuildAsSeparateTests() {
        Launcher launcher = LauncherFactory.create();
        TestPlan plan = launcher.discover(LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(PlanMappingFixture.class)).build());
        String factory = PlanMappingFixture.class.getName();
        List<WorkUnitSpec> units = List.of(
                new WorkUnitSpec("share-1", factory, "manyFactory", "1/2", Map.of(), 0L),
                new WorkUnitSpec("share-2", factory, "manyFactory", "2/2", Map.of(), 0L),
                new WorkUnitSpec("group", factory, "firstFactory", null, Map.of(), 0L));
        List<TestIdentifier> finished = new ArrayList<>();
        var replayer = new RemoteResultReplayer(plan, List.of(new TestExecutionListener() {
            @Override
            public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                if (id.isTest()) {
                    finished.add(id);
                }
            }
        }), units);

        LocalFallbackExecutor.executeLocally(launcher, units, new TestExecutionListener[] {replayer.liveListener()});

        assertThat(finished).extracting(TestIdentifier::getDisplayName).as("a group of tests is no test")
                .containsExactlyInAnyOrder("test-0", "test-1", "test-2", "test-3", "source", "source-more");
        // Surefire joins tests of the same method and index, and needs this form to see the index.
        assertThat(finished).extracting(TestIdentifier::getLegacyReportingName).doesNotHaveDuplicates()
                .allMatch(name -> name.matches("^.*\\[\\d+]$"));
        assertThat(finished).allSatisfy(id -> assertThat(id.getSource().orElseThrow())
                .isInstanceOf(org.junit.platform.engine.support.descriptor.MethodSource.class));
    }

    @Test
    void shouldReportLocalOnlyModuleExecutionsInSharedReactorSession() throws Exception {
        try (Cluster cluster = Cluster.start(tempDir)) {
            String sessionId = cluster.createSession();
            System.setProperty(DistributionSettings.ENABLED_PROPERTY, "true");
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, cluster.coordinator.baseUrl());
            System.setProperty(DistributionSettings.SESSION_ID_PROPERTY, sessionId);

            Outcome outcome = run(LocalPinnedFixture.class);
            assertThat(outcome.passed()).isEqualTo(1);

            cluster.client.completeSession(sessionId,
                    new org.citrusframework.distribution.model.CompleteSessionRequest(0, 0, 0, 0L));

            var session = cluster.coordinator.store().findSession(sessionId).orElseThrow();
            assertThat(session.status()).isEqualTo(org.citrusframework.distribution.model.SessionStatus.PASSED);
            assertThat(session.totalTests()).isEqualTo(1);
            assertThat(session.passedTests()).isEqualTo(1);
            assertThat(cluster.coordinator.store().listTestExecutions(sessionId))
                    .singleElement()
                    .satisfies(exec -> {
                        assertThat(exec.className()).isEqualTo(LocalPinnedFixture.class.getName());
                        assertThat(exec.testName()).isEqualTo("shouldStayOnLauncherHost()");
                        assertThat(exec.partitionId()).isEqualTo("local");
                    });
        }
    }

    @Test
    void shouldCaptureBeforeAllFailureDisabledClassAndOverloadedMethodKeysInLocalFallback() {
        Launcher launcher = LauncherFactory.create();
        WorkUnitSpec disabledUnit = new WorkUnitSpec(
                DisabledLocalClassFixture.class.getName(), DisabledLocalClassFixture.class.getName(), null, null, Map.of(), 0L);
        WorkUnitSpec beforeAllUnit = new WorkUnitSpec(
                BeforeAllFailingLocalFixture.class.getName(), BeforeAllFailingLocalFixture.class.getName(), null, null, Map.of(), 0L);
        WorkUnitSpec noArgUnit = new WorkUnitSpec(
                "key-no-arg", OverloadedLocalFixture.class.getName(), "verify()", null, Map.of(), 0L);
        WorkUnitSpec parameterizedUnit = new WorkUnitSpec(
                "key-with-info", OverloadedLocalFixture.class.getName(),
                "verify(org.junit.jupiter.api.TestInfo)", null, Map.of(), 0L);

        LocalFallbackExecutor.LocalExecutionStats stats = LocalFallbackExecutor.executeLocally(
                launcher,
                List.of(disabledUnit, beforeAllUnit, noArgUnit, parameterizedUnit),
                new TestExecutionListener[0]);

        assertThat(stats.passed()).isEqualTo(2);
        assertThat(stats.failed()).isEqualTo(1);
        assertThat(stats.skipped()).isEqualTo(1);
        assertThat(stats.executions())
                .extracting(e -> e.workUnitKey() + ":" + e.status())
                .containsExactlyInAnyOrder(
                        DisabledLocalClassFixture.class.getName() + ":SKIPPED",
                        BeforeAllFailingLocalFixture.class.getName() + ":FAILED",
                        "key-no-arg:PASSED",
                        "key-with-info:PASSED");
    }

    @Test
    void shouldFallbackLocallyWhenCoordinatorUnreachableAndFailFastOnRemoteOnly() {
        RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.set(false);
        System.setProperty(DistributionSettings.ENABLED_PROPERTY, "true");
        System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, "http://127.0.0.1:1");
        System.setProperty(DistributionSettings.CONNECT_TIMEOUT_MS_PROPERTY, "500");
        System.setProperty(DistributionSettings.FALLBACK_LOCAL_PROPERTY, "true");

        DistributedLauncher distributed = new DistributedLauncher(LauncherFactory.create());
        LauncherDiscoveryRequest fallbackReq = LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(RemoteSampleFixture.class))
                .build();
        distributed.execute(fallbackReq);
        assertThat(RemoteSampleFixture.EXECUTED_ON_LAUNCHER_HOST.get()).isTrue();

        LauncherDiscoveryRequest remoteOnlyReq = LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(StrictRemoteOnlyFixture.class))
                .build();
        assertThatThrownBy(() -> distributed.execute(remoteOnlyReq))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("coordinator unreachable");
    }

    @Test
    void shouldForwardCustomSurefireSystemPropertiesWhileExcludingHostAndDistributionInternals() {
        java.util.Properties source = new java.util.Properties();
        source.setProperty("citrus.default.timeout", "15000");
        source.setProperty("spring.profiles.active", "integration");
        source.setProperty("custom.service.port", "19090");
        source.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, "http://127.0.0.1:18080");
        source.setProperty("junit.platform.launcher.interceptors.enabled", "true");
        source.setProperty("java.home", "/host/jdk-21");
        source.setProperty("user.dir", "/host/workspace");
        source.setProperty("os.name", "Mac OS X");
        source.setProperty("surefire.real.class.path", "/host/target/surefirebooter.jar");
        source.setProperty("maven.multiModuleProjectDirectory", "/host/workspace");
        source.setProperty("basedir", "/host/workspace/module");
        source.setProperty(WorkspaceLease.ENABLED_PROPERTY, "true");
        source.setProperty(WorkspaceLease.TICKET_PROPERTY, "/host/local-ticket");
        source.setProperty("localRepository", "/host/.m2/repository");

        java.util.Map<String, String> forwarded = DistributedLauncher.collectPropagatedProperties(source);

        assertThat(forwarded)
                .containsEntry("citrus.default.timeout", "15000")
                .containsEntry("spring.profiles.active", "integration")
                .containsEntry("custom.service.port", "19090")
                .containsEntry(WorkspaceLease.ENABLED_PROPERTY, "true")
                .doesNotContainKeys(
                        WorkspaceLease.TICKET_PROPERTY,
                        DistributionSettings.COORDINATOR_URL_PROPERTY,
                        "junit.platform.launcher.interceptors.enabled",
                        "java.home",
                        "user.dir",
                        "os.name",
                        "surefire.real.class.path",
                        "maven.multiModuleProjectDirectory",
                        "basedir",
                        "localRepository");
    }

    @Test
    void shouldReuseWorkerLocalFileCacheAcrossSessionsAndPersistAfterWorkerRestart() throws Exception {
        Path coordinatorCacheDir = tempDir.resolve("coordinator-cache");
        Path workerCacheDir = tempDir.resolve("worker-file-cache");
        Path module = Files.createDirectories(tempDir.resolve("module-warm"));
        Files.createDirectories(module.resolve("src/test/resources"));
        Files.writeString(module.resolve("src/test/resources/data.txt"), WarmCacheFixture.EXPECTED_DATA);

        DistributionCoordinatorServer coordinator = new DistributionCoordinatorServer(AuthenticatedTestCluster.configuration()
                .port(0)
                .cacheDir(coordinatorCacheDir)
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build());
        var identity = AuthenticatedTestCluster.start(coordinator);
            System.setProperty(DistributionSettings.CI_CLIENT_ID_PROPERTY,identity.clientId);
            System.setProperty(DistributionSettings.CI_CLIENT_SECRET_PROPERTY,identity.clientSecret);
        try {
            CoordinatorHttpClient client = new CoordinatorHttpClient(coordinator.baseUrl(), identity.clientId, identity.clientSecret, 3_000L);
            System.setProperty(DistributionSettings.ENABLED_PROPERTY, "true");
            System.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, coordinator.baseUrl());
            System.setProperty(DistributionSettings.BASEDIR_PROPERTY, module.toString());
            System.setProperty(DistributionSettings.INPUTS_PROPERTY, "src/test/resources");

            // Session 1: a cold worker cache, filled from the coordinator.
            try (DistributionWorkerClient worker = startCachingWorker(coordinator, "warm-worker-1", workerCacheDir)) {
                Outcome outcome = run(WarmCacheFixture.class);
                assertThat(outcome.failed()).isZero();
                assertThat(outcome.passed()).isEqualTo(1);

                assertThat(workerCacheDir.resolve("blobs")).isDirectory();
                assertThat(workerCacheDir.resolve(".lock")).isRegularFile();
                assertThat(filesUnder(workerCacheDir.resolve("tmp"))).as("no download leftovers").isEmpty();

                WorkerCacheStats stats = awaitCacheStats(coordinator.baseUrl(), "warm-worker-1", s -> s.blobCount() > 0);
                assertThat(stats.cleanupEnabled()).isTrue();
                assertThat(stats.freeSpaceBufferBytes()).isZero();
                assertThat(stats.blobCount()).isPositive();
                assertThat(stats.cachedBytes()).isPositive();
                assertThat(stats.usableDiskBytes()).isPositive();
                assertThat(stats.lowDiskSpace()).isFalse();
            }

            // Simulate coordinator cache loss while the worker keeps its verified local inputs.
            DistributedLauncher.WorkspaceSettings workspace = DistributedLauncher.WorkspaceSettings.resolve();
            assertThat(workspace.inputArtifacts()).hasSize(1);
            Path coordinatorInputBlob = new BlobCacheDirectory(coordinatorCacheDir)
                    .resolveBlobPath(workspace.inputArtifacts().get(0).artifact().sha256());
            assertThat(coordinatorInputBlob).isRegularFile();
            deleteRecursively(coordinatorCacheDir.resolve("blobs"));
            assertThat(coordinatorInputBlob).doesNotExist();

            // Session 2: a restarted worker on the same cache directory. Stage the new manifest before submitting it.
            try (DistributionWorkerClient worker = startCachingWorker(coordinator, "warm-worker-2", workerCacheDir)) {
                WorkerCacheStats restarted = awaitCacheStats(coordinator.baseUrl(), "warm-worker-2", s -> s.blobCount() > 0);
                assertThat(restarted.cachedBytes()).as("cache survives the worker restart").isPositive();

                String sessionId = client.createSession(
                        new CreateSessionRequest("citrus", "main", "abc", List.of(), 5, 0)).sessionId();
                List<ArtifactRef> classpath = new ArrayList<>();
                for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
                    Path path = Path.of(entry);
                    if (!entry.isBlank() && Files.exists(path)) {
                        var artifact = ClasspathPackager.packagePath(path);
                        if (!client.findMissingDigests(sessionId,List.of(artifact.ref().sha256())).isEmpty()) {
                            client.uploadArtifact(sessionId,artifact);
                        }
                        classpath.add(artifact.ref());
                    }
                }
                for (var input : workspace.inputArtifacts()) {
                    var ref = input.artifact();
                    if (!client.findMissingDigests(sessionId,List.of(ref.sha256())).isEmpty()) {
                        client.uploadArtifact(sessionId,new ClasspathPackager.PackagedArtifact(ref, workspace.cache().getVerifiedPath(ref.sha256()), null));
                    }
                }
                Set<String> partitions = Set.copyOf(client.submitWork(sessionId, new SubmitWorkRequest(
                        "warm-2", "default", classpath, Map.of(), List.of(unit(WarmCacheFixture.class)),
                        classpath.size() + 1, 0, workspace.inputArtifacts(), List.of(), true, PartitionPolicy.LPT,
                        workspace.workingDirectory(), null, 0, uploadRunner(client, sessionId))).partitionIds());

                List<String> testStatuses = new CopyOnWriteArrayList<>();
                List<String> partitionStates = new CopyOnWriteArrayList<>();
                Set<String> pending = new HashSet<>(partitions);
                client.streamSessionEvents(sessionId, 0L, 60_000L, event -> {
                    if (event.partitionId() == null || !partitions.contains(event.partitionId())) {
                        return false;
                    }
                    switch (event.type()) {
                        case "test.event" -> {
                            WorkerTestEventPayload payload = DistributionJson.convert(event.data(),
                                    WorkerTestEventPayload.class);
                            if (payload.status() != TestOutcomeStatus.STARTED) {
                                testStatuses.add(payload.testName() + ":" + payload.status()
                                        + (payload.errorMessage() != null ? " " + payload.errorMessage() : ""));
                            }
                        }
                        case "partition.completed", "partition.lost" -> {
                            partitionStates.add(event.type() + ":" + event.data().get("state")
                                    + (event.data().get("errorMessage") != null
                                    ? " " + event.data().get("errorMessage") : ""));
                            pending.remove(event.partitionId());
                        }
                        default -> {
                            // other events are irrelevant here
                        }
                    }
                    return pending.isEmpty();
                });

                assertThat(partitionStates).containsExactly("partition.completed:COMPLETED");
                assertThat(testStatuses).containsExactly("readInputFromWarmCache():PASSED");
                assertThat(coordinatorInputBlob).as("verified input restored for the new run").isRegularFile();
            }
        } finally {
            coordinator.close();
        }
    }

    @Test
    void shouldNotCreateDefaultWorkerCacheWhenDistributionDisabled() throws Exception {
        Path isolatedUserHome = Files.createDirectories(tempDir.resolve("isolated-user-home"));
        String originalUserHome = System.getProperty("user.home");
        LocalDisabledFixture.EXECUTED.set(false);
        try {
            System.setProperty("user.home", isolatedUserHome.toString());
            System.setProperty(DistributionSettings.ENABLED_PROPERTY, "false");
            System.setProperty("junit.platform.launcher.interceptors.enabled", "true");

            Launcher launcher = LauncherFactory.create();
            launcher.execute(LauncherDiscoveryRequestBuilder.request()
                    .selectors(DiscoverySelectors.selectClass(LocalDisabledFixture.class))
                    .build());

            assertThat(LocalDisabledFixture.EXECUTED.get()).isTrue();
            assertThat(isolatedUserHome.resolve(".citrus-test-distribution-agent")).doesNotExist();
        } finally {
            System.clearProperty("junit.platform.launcher.interceptors.enabled");
            System.setProperty("user.home", originalUserHome);
        }
    }

    private static DistributionWorkerClient startCachingWorker(DistributionCoordinatorServer coordinator, String workerId,
                                                               Path cacheDir) throws Exception {
        DistributionWorkerClient worker = new DistributionWorkerClient(DistributionWorkerConfig.builder()
                .workerId(workerId)
                .coordinatorUrl(coordinator.baseUrl())
                    .poolId(AuthenticatedTestCluster.pool(coordinator).pool().poolId())
                    .registrationKeyId(AuthenticatedTestCluster.pool(coordinator).generatedKey().metadata().keyId())
                    .registrationKey(AuthenticatedTestCluster.pool(coordinator).generatedKey().secretKey())
                .cacheDir(cacheDir)
                .cacheCleanup(true)
                .cacheFreeSpaceBufferBytes(0L)
                .forkJvmArgs(List.of("-Xmx384m"))
                .build());
        try {
            worker.start();
            assertThat(worker.awaitRegistration(5, TimeUnit.SECONDS)).isTrue();
            return worker;
        } catch (Exception | Error failure) {
            try {
                worker.close();
            } catch (RuntimeException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    /** Polls {@code GET /api/v1/workers} until the worker reports cache statistics matching {@code condition}. */
    private static WorkerCacheStats awaitCacheStats(String coordinatorUrl, String workerId,
                                                    Predicate<WorkerCacheStats> condition)
            throws Exception {
        HttpRequest request = AuthenticatedTestCluster.request(URI.create(coordinatorUrl + "/api/v1/workers")).GET().build();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        WorkerCacheStats last = null;
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            for (long remaining = deadline - System.nanoTime(); remaining > 0; remaining = deadline - System.nanoTime()) {
                var requestResult = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
                HttpResponse<String> response;
                try {
                    response = requestResult.get(remaining, TimeUnit.NANOSECONDS);
                } finally {
                    requestResult.cancel(true);
                }
                assertThat(response.statusCode()).isEqualTo(200);
                for (WorkerRecord worker : DistributionJson.fromJson(response.body(), WorkerRecord[].class)) {
                    if (workerId.equals(worker.workerId())) {
                        last = worker.cacheStats();
                    }
                }
                if (last != null && condition.test(last)) {
                    return last;
                }
                TimeUnit.NANOSECONDS.sleep(Math.min(TimeUnit.MILLISECONDS.toNanos(100),
                        Math.max(0, deadline - System.nanoTime())));
            }
        }
        throw new AssertionError("Worker " + workerId + " did not report matching cache statistics; last: " + last);
    }

    private static List<Path> filesUnder(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile).toList();
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        try (Stream<Path> paths = Files.walk(dir)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    /** Runs in a forked worker JVM; its only input comes from the declared {@code src/test/resources}. */
    public static class WarmCacheFixture {
        static final String EXPECTED_DATA = "warm-cache-data";

        @Test
        void readInputFromWarmCache() throws Exception {
            if (!DistributionSettings.isWorkerRole()) {
                throw new AssertionError("must run on a worker");
            }
            String data = Files.readString(Path.of("src/test/resources/data.txt"));
            if (!EXPECTED_DATA.equals(data)) {
                throw new AssertionError("unexpected input content: " + data);
            }
        }
    }

    public static class LocalDisabledFixture {
        static final AtomicBoolean EXECUTED = new AtomicBoolean(false);

        @Test
        void runsLocally() {
            EXECUTED.set(true);
        }
    }

    /** Runs in a forked worker JVM with the module workspace as working directory. */
    public static class RemoteWorkspaceFixture {
        @Test
        void readInputWriteOutput() throws Exception {
            if (!DistributionSettings.isWorkerRole()) {
                throw new AssertionError("must run on a worker");
            }
            String data = Files.readString(Path.of("src/test/resources/data.txt"));
            String rewritten = System.getProperty("custom.data.dir");
            if (!Path.of(rewritten).toRealPath().equals(Path.of("src/test/resources").toRealPath())) {
                throw new AssertionError("host path not rewritten to the workspace: " + rewritten);
            }
            Files.createDirectories(Path.of("target/citrus-docs"));
            Files.writeString(Path.of("target/citrus-docs/snippet.adoc"), "snippet from " + data);
        }
    }

    public static class SiblingFailingFixture {
        @Test
        void failsInAnotherModule() {
            throw new AssertionError("sibling failure must not leak");
        }
    }

    public static class RemoteCrashingFixture {
        @Test
        void crash() {
            // Only ever exit inside a forked partition JVM (its working directory is the partition workspace).
            if (!"workspace".equals(Path.of("").toAbsolutePath().getFileName().toString())) {
                throw new AssertionError("expected to run in a forked partition JVM");
            }
            System.exit(7);
        }
    }

    public static class SiblingOutputFixture {
        @Test
        void writeSiblingOutput() throws Exception {
            Files.createDirectories(Path.of("target/citrus-docs"));
            Files.writeString(Path.of("target/citrus-docs/sibling.txt"), "from another module");
        }
    }

    public static class ConflictingOutputFixtureA {
        @Test
        void write() throws Exception {
            Files.createDirectories(Path.of("target/citrus-docs"));
            Files.writeString(Path.of("target/citrus-docs/conflict.txt"), "A");
        }
    }

    public static class ConflictingOutputFixtureB {
        @Test
        void write() throws Exception {
            Files.createDirectories(Path.of("target/citrus-docs"));
            Files.writeString(Path.of("target/citrus-docs/conflict.txt"), "B");
        }
    }

    public static class LocalTimingFixture {
        @Test
        @LocalOnly
        void slow() throws InterruptedException {
            Thread.sleep(300);
        }

        @Test
        @LocalOnly
        void assumed() {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "not on this host");
        }

        @Test
        void remote() {
        }
    }

    public static class SplitFixture {
        @Test
        @LocalOnly
        void onHost() {
        }

        @Test
        void onWorker() {
        }
    }

    public static class RemoteMixedFixture {
        @Test
        void passes() {
        }

        @Test
        void fails() {
            throw new AssertionError("expected remote failure");
        }
    }

    public static class PlanMappingFixture {
        @TestFactory
        DynamicContainer firstFactory() {
            return DynamicContainer.dynamicContainer("factory group", List.of(
                    DynamicTest.dynamicTest("source", () -> {}),
                    DynamicTest.dynamicTest("source-more", () -> {})));
        }

        @TestFactory
        Stream<DynamicTest> manyFactory() {
            return java.util.stream.IntStream.range(0, 4).mapToObj(i -> DynamicTest.dynamicTest("test-" + i, () -> {}));
        }

        @TestFactory
        DynamicTest secondFactory() {
            return DynamicTest.dynamicTest("source", () -> {});
        }
    }

    abstract static class BasePlanFixture {
        @Nested
        class NestedPlanFixture {
            @Test
            void runsInEachSubclass() {
            }
        }
    }

    static class FirstDerivedPlanFixture extends BasePlanFixture {
    }

    static class SecondDerivedPlanFixture extends BasePlanFixture {
    }

    public static class RemoteSampleFixture {
        static final AtomicBoolean EXECUTED_ON_LAUNCHER_HOST = new AtomicBoolean(false);

        @Test
        void shouldRunOnRemoteWorker() {
            if (!DistributionSettings.isWorkerRole()) {
                EXECUTED_ON_LAUNCHER_HOST.set(true);
            }
        }
    }

    @LocalOnly
    public static class LocalPinnedFixture {
        static final AtomicBoolean EXECUTED_ON_LAUNCHER_HOST = new AtomicBoolean(false);

        static java.util.function.BooleanSupplier workerFinished;

        @Test
        void shouldStayOnLauncherHost() throws InterruptedException {
            if (workerFinished != null) {
                // Only guards against a hang; a busy machine may need much of it to start the remote test's process.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (!workerFinished.getAsBoolean() && System.nanoTime() < deadline) {
                    Thread.sleep(50);
                }
                assertThat(workerFinished.getAsBoolean()).as("worker finished while the local test was running").isTrue();
            }
            if (!DistributionSettings.isWorkerRole()) {
                EXECUTED_ON_LAUNCHER_HOST.set(true);
            }
        }
    }

    @RemoteOnly
    public static class StrictRemoteOnlyFixture {
        @Test
        void mustRunRemotely() {
        }
    }

    @LocalOnly
    @org.junit.jupiter.api.Disabled("class-level disabled")
    public static class DisabledLocalClassFixture {
        @Test
        void neverRuns() {
        }
    }

    @LocalOnly
    public static class BeforeAllFailingLocalFixture {
        @org.junit.jupiter.api.BeforeAll
        static void failBeforeAll() {
            if ("true".equals(System.getProperty("citrus.test.local.beforeall.arm", "true"))) {
                throw new IllegalStateException("beforeAll failure");
            }
        }

        @Test
        void neverReached() {
        }
    }

    @LocalOnly
    public static class OverloadedLocalFixture {
        @Test
        void verify() {
        }

        @Test
        void verify(org.junit.jupiter.api.TestInfo info) {
            assertThat(info.getDisplayName()).isNotBlank();
        }
    }
}
