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

import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.coordinator.AuthenticatedTestCluster;
import org.citrusframework.distribution.coordinator.DistributionCoordinatorServer;
import org.citrusframework.distribution.model.BuildSessionRecord;
import org.citrusframework.distribution.model.SessionStatus;
import org.citrusframework.distribution.model.TestExecutionRecord;
import org.citrusframework.distribution.model.TestHistorySummary;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.worker.DistributionWorkerClient;
import org.citrusframework.distribution.worker.DistributionWorkerConfig;
import org.citrusframework.distribution.testsupport.PostgresTestDatabase;
import org.jacoco.core.data.ExecutionData;
import org.jacoco.core.tools.ExecFileLoader;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/** Runs real Maven builds with {@code rerunFailingTestsCount} against a coordinator and a worker. */
class MavenRerunFailingTestsIT {

    private static final String LOCAL_PLACEMENT = "-D" + DistributionSettings.MIN_REMOTE_COLD_UNITS_PROPERTY + "=100";

    @TempDir
    static Path cluster;
    private static DistributionCoordinatorServer coordinator;
    private static AuthenticatedTestCluster identity;
    private static DistributionWorkerClient worker;
    private static Path trustStore;

    @TempDir
    Path directory;
    private Path project;
    private Path runs;

    private record Build(int exitCode, String log, BuildSessionRecord session, List<TestExecutionRecord> executions,
                         List<TestHistorySummary> history) {

        List<TestExecutionRecord> of(String testName) {
            return executions.stream().filter(e -> e.testName().startsWith(testName)).toList();
        }
    }

    @BeforeAll
    static void startCluster() throws Exception {
        AuthenticatedTestCluster.trustTestCoordinator();
        coordinator = new DistributionCoordinatorServer(AuthenticatedTestCluster.configuration().port(0)
                .cacheDir(cluster.resolve("coordinator-cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build());
        identity = AuthenticatedTestCluster.start(coordinator);
        var pool = AuthenticatedTestCluster.pool(coordinator);
        worker = new DistributionWorkerClient(DistributionWorkerConfig.builder()
                .workerId("rerun-worker")
                .coordinatorUrl(coordinator.baseUrl())
                .poolId(pool.pool().poolId())
                .registrationKeyId(pool.generatedKey().metadata().keyId())
                .registrationKey(pool.generatedKey().secretKey())
                .cacheDir(cluster.resolve("worker-cache"))
                .build());
        worker.start();
        assertThat(worker.awaitRegistration(10, TimeUnit.SECONDS)).isTrue();
        trustStore = trustCoordinatorAndPublicCas(cluster.resolve("trust.p12"));
    }

    @AfterAll
    static void stopCluster() {
        try {
            if (worker != null) {
                worker.close();
            }
            if (coordinator != null) {
                coordinator.close();
            }
        } finally {
            AuthenticatedTestCluster.restoreTrust();
        }
    }

    @BeforeEach
    void copyProject() throws Exception {
        project = Files.createDirectory(directory.resolve("project"));
        runs = Files.createDirectory(directory.resolve("runs"));
        Path source = Path.of(MavenRerunFailingTestsIT.class.getResource("/rerun-project/pom.xml").toURI()).getParent();
        try (Stream<Path> files = Files.walk(source)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                Path target = project.resolve(source.relativize(file).toString());
                Files.createDirectories(target.getParent());
                Files.copy(file, target);
            }
        }
        // Maven takes the directory that holds .mvn as the project root.
        Files.createDirectory(project.resolve(".mvn"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void everyRerunRunsTheTestAgain(boolean remote) throws Exception {
        Build build = build("test", "-Dtest=SingleTest", "-Dsurefire.rerunFailingTestsCount=2", remote ? "" : LOCAL_PLACEMENT);

        assertThat(runsOf("single")).as(build.log()).hasSize(3).containsOnly(remote ? "worker" : "build");
        assertThat(build.exitCode()).as(build.log()).isZero();
        assertThat(build.log()).contains("Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Flakes: 1");
        assertThat(build.of("passesOnTheThirdRun"))
                .extracting(TestExecutionRecord::status, TestExecutionRecord::flaky)
                .containsExactly(tuple(TestOutcomeStatus.FAILED, false), tuple(TestOutcomeStatus.FAILED, false),
                        tuple(TestOutcomeStatus.PASSED, true));
        assertPassed(build, 1);
        assertThat(build.history()).singleElement().satisfies(test -> {
            assertThat(test.totalRuns()).isEqualTo(3);
            assertThat(test.flakyRuns()).isEqualTo(1);
            assertThat(test.lastStatus()).isEqualTo(TestOutcomeStatus.PASSED);
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rerunOfSomeTestsOfAClassCountsThemAsFlaky(boolean remote) throws Exception {
        Build build = build("test", "-Dtest=MixedTest", "-Dsurefire.rerunFailingTestsCount=1", remote ? "" : LOCAL_PLACEMENT);

        assertThat(runsOf("stable")).as(build.log()).hasSize(1);
        assertThat(runsOf("flaky")).hasSize(2).containsOnly(remote ? "worker" : "build");
        assertThat(runsOf("nested")).hasSize(2).containsOnly(remote ? "worker" : "build");
        assertThat(build.exitCode()).as(build.log()).isZero();
        assertThat(build.log()).contains("Flakes: 3");
        assertThat(build.executions()).filteredOn(TestExecutionRecord::flaky)
                .extracting(TestExecutionRecord::testName).containsExactlyInAnyOrder("flaky()", "nested()", "[2] 1");
        assertPassed(build, 5);
        assertThat(build.history()).as("a rerun belongs to the test it repeats").hasSize(5)
                .filteredOn(test -> test.testName().equals("flaky()")).singleElement()
                .satisfies(test -> assertThat(test.flakyRuns()).isEqualTo(1));
    }

    @ParameterizedTest
    @CsvSource({"true,1", "false,1", "true,4", "false,4"})
    void rerunOfFactoryTestsCountsThemAsFlaky(boolean remote, int shards) throws Exception {
        Build build = build("test", "-Dtest=FactoryTest", "-Dsurefire.rerunFailingTestsCount=1",
                "-D" + DistributionSettings.TEST_FACTORY_SHARDS_PROPERTY + "=" + shards, remote ? "" : LOCAL_PLACEMENT);

        assertThat(runsOf("made-flaky")).as(build.log()).hasSize(2).containsOnly(remote ? "worker" : "build");
        assertThat(runsOf("group-flaky")).hasSize(2);
        assertThat(build.exitCode()).as(build.log()).isZero();
        assertThat(build.log()).contains("Flakes: 2");
        assertThat(build.executions()).filteredOn(TestExecutionRecord::flaky)
                .extracting(TestExecutionRecord::testName).containsExactlyInAnyOrder("made-flaky", "group-flaky");
        assertPassed(build, 11);
        assertThat(build.history()).hasSize(11);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sharesOfAFactoryRunEveryTestOnce(boolean remote) throws Exception {
        Build build = build("test", "-Dtest=FactoryTest", "-Dmaven.test.failure.ignore=true",
                "-D" + DistributionSettings.TEST_FACTORY_SHARDS_PROPERTY + "=4", remote ? "" : LOCAL_PLACEMENT);

        try (Stream<Path> tests = Files.list(runs)) {
            for (Path test : tests.toList()) {
                assertThat(test).as(build.log()).hasContent(remote ? "worker" : "build");
            }
        }
        assertThat(build.log()).contains("Tests run: 11, Failures: 2, Errors: 0, Skipped: 0");
        assertThat(build.executions()).hasSize(11);
        assertThat(build.executions()).extracting(TestExecutionRecord::workUnitKey).as("spread over the shares")
                .allMatch(key -> key.matches("sample\\.FactoryTest#tests\\[[1-4]/4]")).doesNotContainNull();
        assertThat(build.executions().stream().map(TestExecutionRecord::workUnitKey).distinct().count()).isGreaterThan(1);
    }

    @ParameterizedTest
    @CsvSource({"true,1", "false,1", "true,4", "false,4"})
    void factoryTestThatFailsEveryRerunFailsTheBuild(boolean remote, int shards) throws Exception {
        Build build = build("test", "-Dtest=BrokenFactoryTest", "-Dsurefire.rerunFailingTestsCount=1",
                "-D" + DistributionSettings.TEST_FACTORY_SHARDS_PROPERTY + "=" + shards, remote ? "" : LOCAL_PLACEMENT);

        assertThat(runsOf("made-broken")).as(build.log()).hasSize(2);
        assertThat(build.exitCode()).as(build.log()).isNotZero();
        assertThat(build.log()).contains("Tests run: 5, Failures: 1, Errors: 0, Skipped: 0");
        assertThat(build.session().status()).isEqualTo(SessionStatus.FAILED);
        assertThat(build.session().failedTests()).isEqualTo(1);
        assertThat(build.session().passedTests()).isEqualTo(4);
    }

    @Test
    void testThatFailsEveryRerunFailsTheBuild() throws Exception {
        Build build = build("test", "-Dtest=BrokenTest", "-Dsurefire.rerunFailingTestsCount=2");

        assertThat(runsOf("broken")).as(build.log()).hasSize(3);
        assertThat(runsOf("beside-broken")).hasSize(1);
        assertThat(build.exitCode()).isNotZero();
        assertThat(build.executions()).noneMatch(TestExecutionRecord::flaky);
        assertThat(build.session().status()).isEqualTo(SessionStatus.FAILED);
        assertThat(build.session().failedTests()).isEqualTo(1);
        assertThat(build.session().passedTests()).isEqualTo(1);
    }

    @Test
    void failedTestIsNotRepeatedWithoutTheSetting() throws Exception {
        Build build = build("test", "-Dtest=SingleTest");

        assertThat(runsOf("single")).as(build.log()).hasSize(1);
        assertThat(build.exitCode()).isNotZero();
        assertThat(build.session().status()).isEqualTo(SessionStatus.FAILED);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rerunRecoversAFailedClassSetup(boolean remote) throws Exception {
        Build build = build("test", "-Dtest=SetupTest", "-Dsurefire.rerunFailingTestsCount=1", remote ? "" : LOCAL_PLACEMENT);

        assertThat(runsOf("setup")).as(build.log()).hasSize(2);
        assertThat(runsOf("after-setup")).hasSize(1);
        assertThat(build.of("afterSetup")).singleElement().satisfies(e -> assertThat(e.flaky()).isTrue());
        assertThat(build.exitCode()).as(build.log()).isZero();
        assertPassed(build, 1);
    }

    @Test
    void failsafeRerunsWorkToo() throws Exception {
        Build build = build("test-compile", "failsafe:integration-test", "failsafe:verify", "-Dit.test=MixedTest",
                "-Dfailsafe.rerunFailingTestsCount=1");

        assertThat(build.exitCode()).as(build.log()).isZero();
        assertThat(runsOf("flaky")).hasSize(2);
        assertThat(build.executions()).filteredOn(TestExecutionRecord::flaky).hasSize(3);
        assertPassed(build, 5);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void coverageOfSharesAndRerunsReachesTheBuild(boolean remote) throws Exception {
        Path agent = toPath(org.jacoco.agent.rt.RT.class.getProtectionDomain().getCodeSource().getLocation());
        Path data = directory.resolve("jacoco.exec");
        Build build = build("test", "-Dtest=FactoryTest", "-Dsurefire.rerunFailingTestsCount=1",
                "-DargLine=-javaagent:" + agent + "=destfile=" + data + ",includes=sample.*",
                "-D" + DistributionSettings.COVERAGE_REQUIRED_PROPERTY + "=true",
                "-D" + DistributionSettings.TEST_FACTORY_SHARDS_PROPERTY + "=4", remote ? "" : LOCAL_PLACEMENT);

        assertThat(build.exitCode()).as(build.log()).isZero();
        assertThat(runsOf("made-flaky")).hasSize(2).containsOnly(remote ? "worker" : "build");
        assertPassed(build, 11);
        ExecFileLoader execution = new ExecFileLoader();
        execution.load(data.toFile());
        assertThat(missedProbes(execution, "sample/FactoryTest")).isZero();
        assertThat(missedProbes(execution, "sample/Runs")).as("only the constructor, which nothing calls").isEqualTo(1);
    }

    private static long missedProbes(ExecFileLoader execution, String className) {
        ExecutionData recorded = execution.getExecutionDataStore().getContents().stream()
                .filter(data -> data.getName().equals(className)).findFirst().orElseThrow();
        boolean[] probes = recorded.getProbes();
        return IntStream.range(0, probes.length).filter(i -> !probes[i]).count();
    }

    private static void assertPassed(Build build, int tests) {
        assertThat(build.session().status()).isEqualTo(SessionStatus.PASSED);
        assertThat(build.session().totalTests()).isEqualTo(tests);
        assertThat(build.session().passedTests()).isEqualTo(tests);
    }

    private List<String> runsOf(String test) throws IOException {
        Path log = runs.resolve(test);
        return Files.exists(log) ? Files.readAllLines(log) : List.of();
    }

    private Build build(String... arguments) throws Exception {
        String projectKey = directory.getFileName().toString();
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("ctd.it.maven.home"), "bin", windows ? "mvn.cmd" : "mvn").toString(), "-B", "-ntp",
                "-Dmaven.ext.class.path=" + extensionClasspath(),
                "-Djavax.net.ssl.trustStore=" + trustStore, "-Djavax.net.ssl.trustStorePassword=changeit",
                "-Dsample.runs=" + runs,
                "-D" + DistributionSettings.ENABLED_PROPERTY + "=true",
                "-D" + DistributionSettings.COORDINATOR_URL_PROPERTY + "=" + coordinator.baseUrl(),
                "-D" + DistributionSettings.FALLBACK_LOCAL_PROPERTY + "=false",
                "-D" + DistributionSettings.PROJECT_KEY_PROPERTY + "=" + projectKey));
        String localRepository = System.getProperty("localRepository");
        if (localRepository != null) {
            command.add("-Dmaven.repo.local=" + localRepository);
        }
        Stream.of(arguments).filter(argument -> !argument.isEmpty()).forEach(command::add);

        Path log = directory.resolve("build.log");
        ProcessBuilder builder = new ProcessBuilder(command).directory(project.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().keySet().removeIf(name -> name.startsWith("MAVEN_") || name.startsWith("CITRUS_DIST_"));
        builder.environment().put("JAVA_HOME", System.getProperty("java.home"));
        builder.environment().put("CITRUS_DIST_CI_CLIENT_ID", identity.clientId);
        builder.environment().put("CITRUS_DIST_CI_CLIENT_SECRET", identity.clientSecret);
        Process process = builder.start();
        try {
            assertThat(process.waitFor(3, TimeUnit.MINUTES)).as("Maven build ended").isTrue();
        } finally {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
        String output = Files.readString(log);
        var session = coordinator.store().listSessions(1).getFirst();
        return new Build(process.exitValue(), output, session, coordinator.store().listTestExecutions(session.sessionId()),
                coordinator.store().listTestHistory(1000).stream()
                        .filter(test -> ("key:" + projectKey).equals(test.projectScope())).toList());
    }

    /** The extension as this build compiled it, with the libraries Maven would resolve for it. */
    private static String extensionClasspath() {
        return Stream.concat(
                        Stream.of(TestDistributionLifecycleParticipant.class, org.junit.platform.launcher.Launcher.class,
                                org.junit.platform.engine.TestEngine.class, org.junit.platform.commons.JUnitException.class,
                                org.opentest4j.TestAbortedException.class)
                                .map(type -> type.getProtectionDomain().getCodeSource().getLocation())
                                .map(MavenRerunFailingTestsIT::toPath),
                        TestDistributionLifecycleParticipant.resolveInterceptorClasspathJars().stream())
                .distinct().map(Path::toString).collect(Collectors.joining(java.io.File.pathSeparator));
    }

    private static Path toPath(URL location) {
        try {
            return Path.of(location.toURI());
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Maven uses the trust store for its repositories too, so it keeps the public CAs. */
    private static Path trustCoordinatorAndPublicCas(Path target) throws Exception {
        AuthenticatedTestCluster.writeTrustStore(target);
        char[] password = "changeit".toCharArray();
        KeyStore trust = KeyStore.getInstance(target.toFile(), password);
        KeyStore publicCas = KeyStore.getInstance(
                Path.of(System.getProperty("java.home"), "lib", "security", "cacerts").toFile(), password);
        for (String alias : java.util.Collections.list(publicCas.aliases())) {
            trust.setCertificateEntry(alias, publicCas.getCertificate(alias));
        }
        try (var out = Files.newOutputStream(target)) {
            trust.store(out, password);
        }
        return target;
    }
}
