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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.citrusframework.distribution.annotations.LocalOnly;
import org.citrusframework.distribution.cache.ClasspathPackager;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.coordinator.AuthenticatedTestCluster;
import org.citrusframework.distribution.coordinator.DistributionCoordinatorServer;
import org.citrusframework.distribution.model.ArtifactRef;
import org.citrusframework.distribution.model.BuildSessionRecord;
import org.citrusframework.distribution.model.PartitionAssignPayload;
import org.citrusframework.distribution.model.PartitionRecord;
import org.citrusframework.distribution.model.PartitionTiming;
import org.citrusframework.distribution.model.TestExecutionRecord;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.WorkerRecord;
import org.citrusframework.distribution.model.WorkerWsMessage;
import org.citrusframework.distribution.runner.TestRunnerMain;
import org.citrusframework.distribution.testsupport.PostgresTestDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.AfterTestExecutionCallback;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/** One packaged worker, started once, serves Maven builds that bring different versions of the test runner. */
@LocalOnly(reason = "Needs the packaged worker and the runner's sources, which are in other modules")
class TwoRunnerVersionsIT {

    private static final String WORKER_ID = "two-runners-worker";
    private static final Path WORKER_JAR = Path.of(System.getProperty("basedir", "."))
            .resolve("../../citrus-test-distribution-worker/target/citrus-test-distribution-worker.jar")
            .toAbsolutePath().normalize();

    @TempDir
    Path directory;
    private DistributionCoordinatorServer coordinator;
    private AuthenticatedTestCluster identity;
    private RecordingProxy proxy;
    private Process worker;
    private Path trustStore;
    private Path project;

    /** The folder with the log is deleted after the test, so a failed test shows it. */
    @RegisterExtension
    final AfterTestExecutionCallback showWorkerLog = context -> {
        if (context.getExecutionException().isPresent() && Files.exists(workerLog())) {
            System.out.println("Log of the worker:\n" + Files.readString(workerLog()));
        }
    };

    /**
     * @param runner    the runner jar of the build, as the coordinator assigned it to the worker
     * @param events    the test events of the build as they arrived at the coordinator
     * @param downloads the digests of the files that the worker downloaded for the build
     */
    private record Build(int exitCode, String log, BuildSessionRecord session, List<TestExecutionRecord> tests,
                         PartitionRecord partition, ArtifactRef runner, List<Map<?, ?>> events, List<String> downloads) {
    }

    @BeforeEach
    void startCluster() throws Exception {
        AuthenticatedTestCluster.trustTestCoordinator();
        coordinator = new DistributionCoordinatorServer(AuthenticatedTestCluster.configuration().port(0)
                .cacheDir(directory.resolve("coordinator-cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build());
        identity = AuthenticatedTestCluster.start(coordinator);
        proxy = new RecordingProxy(coordinator.port());
        trustStore = SampleMavenBuild.trustCoordinatorAndPublicCas(directory.resolve("trust.p12"));
        project = SampleMavenBuild.copyProject("rerun-project", directory.resolve("project"));
        startPackagedWorker();
    }

    @AfterEach
    void stopCluster() throws Exception {
        // Closed in reverse order, each one also when closing another fails.
        try (var openCoordinator = coordinator; var openProxy = proxy) {
            stopWorker();
        } finally {
            AuthenticatedTestCluster.restoreTrust();
        }
    }

    private void stopWorker() throws InterruptedException {
        if (worker == null) {
            return;
        }
        try {
            worker.destroy();
            worker.waitFor(30, TimeUnit.SECONDS);
        } finally {
            // Also when the wait was interrupted: the worker must not outlive the test.
            worker.descendants().forEach(ProcessHandle::destroyForcibly);
            worker.destroyForcibly();
        }
        worker.waitFor();
    }

    @Test
    void oneWorkerRunsBuildsWithDifferentRunners() throws Exception {
        Path firstRunner = SampleMavenBuild.locate(TestRunnerMain.class);
        Path secondRunner = SecondRunnerJar.create(Files.createDirectory(directory.resolve("second-runner")));

        Build first = build("first", firstRunner);
        Build second = build("second", secondRunner);

        assertThat(second.runner().sha256()).as("the builds brought different runners").isNotEqualTo(first.runner().sha256());
        assertRanWith(first, firstRunner);
        assertRanWith(second, secondRunner);
        assertThat(first.events()).as("events of the first runner").noneMatch(event -> event.containsKey(SecondRunnerJar.FIELD));
        assertThat(second.events()).as("events of the second runner")
                .allMatch(event -> SecondRunnerJar.FIELD_VALUE.equals(event.get(SecondRunnerJar.FIELD)));
        assertThat(first.log()).doesNotContain(SecondRunnerJar.LOG_PREFIX);
        assertThat(second.log()).contains(SecondRunnerJar.LOG_PREFIX + cachedJar(second.runner()));
        assertThat(first.downloads()).as("the cache was empty").contains(first.runner().sha256());
        assertThat(second.downloads()).as("only the runner differs").containsExactly(second.runner().sha256());
        assertThat(second.partition().timing()).extracting(PartitionTiming::downloads, PartitionTiming::downloadBytes)
                .containsExactly(1L, Files.size(secondRunner));

        Build third = build("third", firstRunner);

        assertThat(third.runner()).isEqualTo(first.runner());
        assertRanWith(third, firstRunner);
        assertThat(third.events()).noneMatch(event -> event.containsKey(SecondRunnerJar.FIELD));
        assertThat(third.downloads()).as("everything is cached").isEmpty();
        assertThat(third.partition().timing().downloads()).isZero();
    }

    /** The build got correct results from the one worker process, and its own runner produced them. */
    private void assertRanWith(Build build, Path runner) throws Exception {
        assertThat(build.runner().sha256()).isEqualTo(ClasspathPackager.sha256Hex(Files.readAllBytes(runner)));
        assertThat(build.log()).contains("Test runner: " + cachedJar(build.runner()))
                .contains("Tests run: 3, Failures: 1, Errors: 0, Skipped: 1");
        assertThat(build.exitCode()).as("a test failed").isNotZero();
        assertThat(build.tests()).extracting(TestExecutionRecord::testName, TestExecutionRecord::status)
                .containsExactlyInAnyOrder(tuple("passes()", TestOutcomeStatus.PASSED),
                        tuple("fails()", TestOutcomeStatus.FAILED), tuple("skipped()", TestOutcomeStatus.SKIPPED));
        assertThat(build.session()).extracting(BuildSessionRecord::passedTests, BuildSessionRecord::failedTests,
                BuildSessionRecord::skippedTests).containsExactly(1, 1, 1);
        assertThat(build.events()).extracting(event -> (Object) event.get("testName"))
                .contains("passes()", "fails()", "skipped()");
        assertThat(build.partition().workerId()).isEqualTo(WORKER_ID);
        assertThat(worker.isAlive()).isTrue();
        assertThat(build.log()).as("the worker started the test process")
                .containsPattern("Parent process: " + worker.pid() + "\\R");
    }

    /** Where the worker keeps a jar. The folder has the name of the content hash. */
    private Path cachedJar(ArtifactRef jar) throws Exception {
        return directory.resolve("worker-cache").toRealPath().resolve("classpath").resolve(jar.sha256()).resolve(jar.name());
    }

    private Build build(String name, Path runner) throws Exception {
        int assignments = proxy.toWorker().size();
        int downloads = proxy.downloads().size();
        // Another installed version of the extension brings its own runner jar in the same way.
        List<Path> extension = SampleMavenBuild.extensionClasspath().stream()
                .map(jar -> jar.equals(SampleMavenBuild.locate(TestRunnerMain.class)) ? runner : jar).toList();
        // Its own project key keeps the build from running tests locally that an earlier build found to be short.
        var result = new SampleMavenBuild(coordinator.baseUrl(), identity, trustStore, extension)
                .run(project, "two-runners-" + name, List.of("test", "-Dtest=OutcomesTest"));

        BuildSessionRecord session = coordinator.store().listSessions(1).getFirst();
        List<PartitionRecord> partitions = coordinator.store().listPartitions(session.sessionId());
        assertThat(partitions).as(result.log()).hasSize(1);
        List<PartitionAssignPayload> assigned = messages(proxy.toWorker().stream().skip(assignments))
                .filter(message -> WorkerWsMessage.PARTITION_ASSIGN.equals(message.type()))
                .map(message -> DistributionJson.convert(message.payload(), PartitionAssignPayload.class)).toList();
        assertThat(assigned).as(result.log()).hasSize(1);
        Build build = new Build(result.exitCode(), result.log(), session,
                coordinator.store().listTestExecutions(session.sessionId()), partitions.getFirst(),
                assigned.getFirst().runner().artifacts().getFirst(), eventsOf(session.sessionId()),
                proxy.downloads().stream().skip(downloads).toList());
        System.out.println("Timing of the " + name + " build: " + build.partition().timing());
        return build;
    }

    private List<Map<?, ?>> eventsOf(String sessionId) {
        return messages(proxy.toCoordinator().stream()).<Map<?, ?>>mapMulti((message, events) -> {
            if (WorkerWsMessage.TEST_EVENT.equals(message.type())) {
                events.accept(message.payload());
            } else if (WorkerWsMessage.TEST_EVENTS.equals(message.type())) {
                ((List<?>) message.payload().get("events")).forEach(event -> events.accept((Map<?, ?>) event));
            }
        }).filter(event -> sessionId.equals(event.get("sessionId"))).toList();
    }

    private static Stream<WorkerWsMessage> messages(Stream<String> texts) {
        return texts.map(text -> DistributionJson.fromJson(text, WorkerWsMessage.class));
    }

    /** An old package would test old code, or fail in a way that says nothing about the cause. */
    private static void requireCurrentPackage() throws IOException {
        assertThat(WORKER_JAR).as("the packaged worker; build this module with -am").exists();
        Path packaged = WORKER_JAR.resolveSibling("lib").resolve(WORKER_JAR.getFileName());
        FileTime packagedAt = Files.getLastModifiedTime(packaged);
        try (Stream<Path> files = Files.walk(WORKER_JAR.resolveSibling("classes"))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                assertThat(Files.getLastModifiedTime(file)).as("%s is older than %s. Package the worker again: build this "
                        + "module with -am", packaged, file).isLessThanOrEqualTo(packagedAt);
            }
        }
    }

    private void startPackagedWorker() throws Exception {
        requireCurrentPackage();
        var pool = AuthenticatedTestCluster.pool(coordinator);
        Path log = workerLog();
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djavax.net.ssl.trustStore=" + trustStore, "-Djavax.net.ssl.trustStorePassword=changeit",
                "-jar", WORKER_JAR.toString(), "--worker-id=" + WORKER_ID, "--cache-dir=" + directory.resolve("worker-cache"))
                .directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().keySet().removeIf(name -> name.startsWith("CITRUS_DIST_"));
        builder.environment().put("CITRUS_DIST_COORDINATOR_URL", proxy.baseUrl());
        builder.environment().put("CITRUS_DIST_WORKER_POOL", pool.pool().poolId());
        builder.environment().put("CITRUS_DIST_WORKER_REGISTRATION_KEY_ID", pool.generatedKey().metadata().keyId());
        builder.environment().put("CITRUS_DIST_WORKER_REGISTRATION_KEY", pool.generatedKey().secretKey());
        // Kept at once, so that it is also stopped when it does not register.
        worker = builder.start();
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
        while (coordinator.store().listWorkers().stream().map(WorkerRecord::workerId).noneMatch(WORKER_ID::equals)) {
            if (!worker.isAlive() || System.nanoTime() > deadline) {
                throw new AssertionError("The worker did not register:\n" + Files.readString(log));
            }
            Thread.sleep(50);
        }
    }

    private Path workerLog() {
        return directory.resolve("worker.log");
    }
}
