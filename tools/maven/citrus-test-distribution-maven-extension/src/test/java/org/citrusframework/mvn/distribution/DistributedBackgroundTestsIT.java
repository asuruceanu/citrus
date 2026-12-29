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
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.citrusframework.distribution.annotations.LocalOnly;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.model.BuildSessionRecord;
import org.citrusframework.distribution.model.PartitionRecord;
import org.citrusframework.distribution.model.SessionStatus;
import org.citrusframework.distribution.model.TestExecutionRecord;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

/** Runs real Maven builds with background tests against a coordinator and two workers, and stops one halfway. */
@LocalOnly(reason = "Runs the Maven installation of the build host")
class DistributedBackgroundTestsIT {

    private static final String ON = "-D" + DistributionSettings.BACKGROUND_TESTS_PROPERTY + "=true";
    /** An empty argument is left out: the build does not have the setting at all. */
    private static final String OFF = "";
    private static final String LOCAL_PLACEMENT = "-D" + DistributionSettings.MIN_REMOTE_COLD_UNITS_PROPERTY + "=100";
    private static final List<String> WORKERS = List.of("worker-a", "worker-b");
    private static final Pattern SESSION = Pattern.compile("reactor session (\\S+) on coordinator");

    @TempDir
    static Path clusterDirectory;
    private static SampleCluster cluster;

    @TempDir
    Path directory;

    /**
     * @param executions what the coordinator stored for the session of this build
     * @param markers the role and the process id that each marked test wrote while it ran
     */
    private record Build(int exitCode, String log, BuildReports reports, BuildSessionRecord session,
                         List<TestExecutionRecord> executions, List<PartitionRecord> partitions,
                         Map<String, List<String>> markers) {

        /**
         * Each stored result with its module. The coordinator knows the module of a test on a worker only; for a test
         * on the build host the report files say it.
         */
        List<String> results() {
            Map<String, String> modules = partitions.stream()
                    .collect(Collectors.toMap(PartitionRecord::partitionId, PartitionRecord::moduleName));
            return executions.stream()
                    .map(e -> modules.getOrDefault(e.partitionId(), "build host") + " " + e.className() + " "
                            + e.testName() + " " + e.status())
                    .sorted().toList();
        }
    }

    @BeforeAll
    static void startCluster() throws Exception {
        cluster = SampleCluster.start(clusterDirectory, WORKERS.toArray(String[]::new));
    }

    @AfterAll
    static void stopCluster() {
        if (cluster != null) {
            cluster.close();
        }
    }

    @Test
    void testsOfTwoModulesRunOnWorkersAtTheSameTime() throws Exception {
        Build build = verify(ON, "-Dsample.handshake=runs");

        assertThat(build.exitCode()).as(build.log()).isZero();
        assertThat(build.session().status()).isEqualTo(SessionStatus.PASSED);
        assertRanOn(build, true);
        assertThat(build.executions()).filteredOn(e -> e.className().matches("sample\\.\\w+\\.(Library|Consumer)Test"))
                .extracting(TestExecutionRecord::workerId).containsExactlyInAnyOrderElementsOf(WORKERS);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void everyResultArrivesOnceUnderItsModule(boolean onWorkers) throws Exception {
        String placement = onWorkers ? "" : LOCAL_PLACEMENT;

        Build off = verify(OFF, placement);
        // The handshake keeps two test JVMs busy at the same time, so their results arrive together.
        Build on = verify(ON, placement, "-Dsample.handshake=runs");

        assertThat(off.log()).doesNotContain("ackground tests");
        assertThat(on.log())
                .contains("Background tests are on, up to 4 at a time", "Tests of library continue in the background");
        for (Build build : List.of(off, on)) {
            assertThat(build.exitCode()).as(build.log()).isZero();
            assertRanOn(build, onWorkers);
            assertThat(build.results()).hasSize(6).doesNotHaveDuplicates();
        }
        assertThat(on.results()).isEqualTo(off.results());
        assertThat(on.session().modules()).containsExactlyInAnyOrderElementsOf(off.session().modules());
        assertThat(on.session().totalTests()).isEqualTo(off.session().totalTests()).isEqualTo(6);
        assertThat(on.reports()).isEqualTo(off.reports());
        if (onWorkers) {
            assertThat(off.results()).allMatch(result -> result.matches("(library|consumer|report-packer|late-consumer) .*"));
            assertThat(off.session().modules())
                    .containsExactlyInAnyOrder("library", "consumer", "report-packer", "late-consumer");
        }
    }

    @Test
    void failedRemoteTestGivesTheSameSessionResult() throws Exception {
        Build off = verify(OFF, "-Dsample.fail=unit");
        Build on = verify(ON, "-Dsample.fail=unit");

        assertThat(on.log()).contains("Tests of library continue in the background");
        for (Build build : List.of(off, on)) {
            assertThat(build.exitCode()).as(build.log()).isNotZero();
            assertRanOn(build, true);
            assertThat(build.executions()).filteredOn(e -> e.status() == TestOutcomeStatus.FAILED).singleElement()
                    .satisfies(e -> assertThat(e.className()).isEqualTo("sample.library.LibraryTest"));
        }
        assertThat(off.session().status()).isEqualTo(SessionStatus.FAILED);
        assertThat(off.session().passedTests()).isEqualTo(5);
        assertThat(off.session().failedTests()).isEqualTo(1);
        assertThat(on.session().status()).isEqualTo(off.session().status());
        assertThat(on.session().passedTests()).isEqualTo(off.session().passedTests());
        assertThat(on.session().failedTests()).isEqualTo(off.session().failedTests());
        assertThat(on.results()).isEqualTo(off.results());
        assertThat(on.reports()).isEqualTo(off.reports());
    }

    /** Stops the build as a CI server does, while the unit test of library hangs on a worker or on the build host. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisabledOnOs(OS.WINDOWS)
    void stoppedBuildLeavesNothingBehind(boolean onWorkers) throws Exception {
        Path project = copyProject();
        Path runs = Files.createDirectory(project.resolveSibling("runs"));
        Path marker = runs.resolve("LibraryTest");
        List<ProcessHandle> started = new ArrayList<>();
        try (var build = cluster.maven().start(project, "stopped-" + onWorkers, arguments(runs,
                ON, "-Dsample.fail=hang", onWorkers ? "" : LOCAL_PLACEMENT))) {
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
            while (!Files.exists(marker) || Files.readAllLines(marker).size() < 2) {
                assertThat(build.process().isAlive() && System.nanoTime() < deadline)
                        .as("the test of library runs: %s", Files.readString(build.log())).isTrue();
                Thread.sleep(100);
            }
            // Before the stop: a process whose parent has ended is no longer a descendant.
            build.process().descendants().forEach(started::add);
            List<String> run = Files.readAllLines(marker);
            assertThat(run.get(0)).isEqualTo(onWorkers ? "worker" : "build");
            ProcessHandle testJvm = ProcessHandle.of(Long.parseLong(run.get(1))).orElseThrow();
            // A test on a worker does not run in a process of Maven.
            assertThat(started).isNotEmpty();
            assertThat(started.contains(testJvm)).isEqualTo(!onWorkers);
            started.add(testJvm);

            long stopped = System.nanoTime();
            build.process().destroy();

            assertThat(build.process().waitFor(30, TimeUnit.SECONDS)).as("Maven ended").isTrue();
            for (ProcessHandle process : started) {
                long left = stopped + TimeUnit.SECONDS.toNanos(30) - System.nanoTime();
                assertThat(process.onExit()).as("process %s, test JVM %s", process.pid(), testJvm.pid())
                        .succeedsWithin(Math.max(left, 0), TimeUnit.NANOSECONDS);
            }
            assertThat(session(Files.readString(build.log())).status()).isEqualTo(SessionStatus.ABORTED);
        } finally {
            started.forEach(ProcessHandle::destroyForcibly);
        }
    }

    /** The marked tests and all stored results come from the same place: the two workers, or the build host. */
    private static void assertRanOn(Build build, boolean onWorkers) {
        String role = onWorkers ? "worker" : "build";
        assertThat(build.markers()).containsOnlyKeys("ConsumerTest", "LibraryTest")
                .allSatisfy((test, marker) -> assertThat(marker.getFirst()).as(test).isEqualTo(role));
        assertThat(build.executions()).isNotEmpty().allSatisfy(execution -> {
            if (onWorkers) {
                assertThat(execution.workerId()).isIn(WORKERS);
                assertThat(execution.partitionId()).isNotEqualTo("local");
            } else {
                assertThat(execution.partitionId()).isEqualTo("local");
            }
        });
    }

    private Path copyProject() throws Exception {
        return SampleMavenBuild.copyProject("background-project",
                Files.createTempDirectory(directory, "build").resolve("project"));
    }

    private static List<String> arguments(Path runs, String... arguments) {
        return Stream.concat(Stream.of("--fail-at-end", "verify", "-Dsample.runs=" + runs), Stream.of(arguments)).toList();
    }

    /** Builds a fresh copy of the project under its own project key, so that no earlier run changes the placement. */
    private Build verify(String... arguments) throws Exception {
        Path project = copyProject();
        Path runs = Files.createDirectory(project.resolveSibling("runs"));
        var result = cluster.maven().run(project, project.getParent().getFileName().toString(), arguments(runs, arguments));
        var store = cluster.coordinator().store();
        BuildSessionRecord session = session(result.log());
        Map<String, List<String>> markers;
        try (Stream<Path> files = Files.list(runs)) {
            markers = files.collect(Collectors.toMap(file -> file.getFileName().toString(), DistributedBackgroundTestsIT::lines));
        }
        return new Build(result.exitCode(), result.log(), BuildReports.of(project), session,
                store.listTestExecutions(session.sessionId()), store.listPartitions(session.sessionId()), markers);
    }

    /** The session that the build says it opened. */
    private static BuildSessionRecord session(String log) {
        Matcher opened = SESSION.matcher(log);
        assertThat(opened.find()).as(log).isTrue();
        return cluster.coordinator().store().findSession(opened.group(1)).orElseThrow();
    }

    private static List<String> lines(Path file) {
        try {
            return Files.readAllLines(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
