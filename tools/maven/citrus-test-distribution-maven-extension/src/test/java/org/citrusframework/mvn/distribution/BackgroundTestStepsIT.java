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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipFile;

import javax.xml.parsers.DocumentBuilderFactory;

import org.citrusframework.distribution.annotations.LocalOnly;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.model.BuildSessionRecord;
import org.citrusframework.distribution.model.SessionStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import static org.assertj.core.api.Assertions.assertThat;

/** Runs real Maven builds with and without background tests. The tests run locally, not on workers. */
@LocalOnly(reason = "Runs the Maven installation of the build host")
class BackgroundTestStepsIT {

    private static final String ON = "-D" + DistributionSettings.BACKGROUND_TESTS_PROPERTY + "=true";
    /** An empty argument is left out: the build does not have the setting at all. */
    private static final String OFF = "";

    @TempDir
    static Path clusterDirectory;
    private static SampleCluster cluster;

    @TempDir
    Path directory;

    private record Build(Path project, int exitCode, String log, Reports reports, SessionStatus session) {
    }

    /** What a build reports, without times: each test, the result of each module, and the failures with the resume hint. */
    private record Reports(List<TestResult> tests, List<String> modules, List<String> failures) {

        private static final Pattern MODULE_RESULT = Pattern.compile("\\[INFO] (.+?) \\.+ (SUCCESS|FAILURE|SKIPPED).*");

        static Reports of(Path project) throws Exception {
            List<TestResult> tests = new ArrayList<>();
            try (Stream<Path> files = Files.walk(project)) {
                for (Path file : files.filter(f -> f.getFileName().toString().matches("TEST-.*\\.xml")).toList()) {
                    String module = project.relativize(file).getName(0).toString();
                    NodeList cases = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file.toFile())
                            .getElementsByTagName("testcase");
                    for (int i = 0; i < cases.getLength(); i++) {
                        tests.add(TestResult.of(module, (Element) cases.item(i)));
                    }
                }
            }
            tests.sort(Comparator.comparing(TestResult::toString));

            String log = Files.readString(project.resolveSibling("build.log"));
            List<String> modules = log.substring(log.indexOf("Reactor Summary")).lines()
                    .map(MODULE_RESULT::matcher).filter(Matcher::matches)
                    .map(line -> line.group(1) + " " + line.group(2)).toList();
            List<String> failures = log.lines()
                    .filter(line -> line.contains("Failed to execute goal") || line.contains(" -rf :")).toList();
            return new Reports(tests, modules, failures);
        }

        List<String> testNames() {
            return tests.stream().map(TestResult::className).toList();
        }
    }

    private record TestResult(String module, String className, String name, String status, String failureType,
                              String failureMessage, String output) {

        static TestResult of(String module, Element test) {
            Element problem = null;
            for (String kind : List.of("failure", "error", "skipped")) {
                if (test.getElementsByTagName(kind).item(0) instanceof Element element) {
                    problem = element;
                }
            }
            return new TestResult(module, test.getAttribute("classname"), test.getAttribute("name"),
                    problem == null ? "passed" : problem.getTagName(),
                    problem == null ? null : problem.getAttribute("type"),
                    problem == null ? null : problem.getAttribute("message"),
                    text(test, "system-out") + text(test, "system-err"));
        }

        private static String text(Element test, String tag) {
            return test.getElementsByTagName(tag).item(0) instanceof Element output ? output.getTextContent() : "";
        }
    }

    @BeforeAll
    static void startCluster() throws Exception {
        cluster = SampleCluster.start(clusterDirectory);
    }

    @AfterAll
    static void stopCluster() {
        if (cluster != null) {
            cluster.close();
        }
    }

    @Test
    void dependantsAreBuiltWhileTestsRun() throws Exception {
        Build build = verify(ON, "-Dsample.handshake=true");

        assertThat(build.exitCode()).as(build.log()).isZero();
        assertThat(build.log())
                .contains("Background tests are on, up to 4 at a time")
                .contains("Tests of library continue in the background")
                .containsPattern("Background tests of library finished in \\d+\\.\\d s\\R")
                .containsPattern("Background tests: \\d+ modules in the background, 2 in the usual order, at most [2-4] at once "
                        + "and \\d+ waiting\\. Maven waited \\d+\\.\\d s for a free place and \\d+\\.\\d s before modules in "
                        + "the usual order\\.\\R");
        assertThat(build.log().indexOf("Background tests: ")).as("the wait comes before Maven's result")
                .isLessThan(build.log().indexOf("Reactor Summary"));
        assertThat(build.reports().testNames()).contains("sample.library.LibraryTest", "sample.library.LibraryIT",
                "sample.consumer.ConsumerTest", "sample.consumer.ConsumerIT");
    }

    @ParameterizedTest
    @CsvSource({"'', false", "'', true", "unit, false", "unit, true", "it, false", "it, true"})
    void resultIsTheSameAsWithoutTheFeature(String fail, boolean ignoreFailures) throws Exception {
        String[] arguments = {"-Dsample.fail=" + fail, "-Dmaven.test.failure.ignore=" + ignoreFailures};

        Build off = verify(OFF, arguments);
        Build on = verify(ON, arguments);

        assertThat(off.log()).doesNotContain("ackground tests");
        assertThat(on.log()).contains("Tests of library continue in the background");
        assertThat(off.reports().tests()).as(off.log()).hasSize(6)
                .filteredOn(test -> test.status().equals("failure")).hasSize(fail.isEmpty() ? 0 : 1);
        assertThat(off.reports().modules()).hasSize(7);
        assertThat(off.exitCode() != 0).isEqualTo(!fail.isEmpty() && !ignoreFailures);

        assertThat(on.exitCode()).as(on.log()).isEqualTo(off.exitCode());
        assertThat(on.reports()).isEqualTo(off.reports());
        assertThat(on.session()).isEqualTo(off.session());
    }

    @Test
    void failedTestsAreListedBeforeALaterCompileError() throws Exception {
        String[] arguments = {"-Dsample.fail=unit", "-Dsample.consumer.release=1"};

        Build off = verify(OFF, arguments);
        Build on = verify(ON, arguments);

        assertFailuresOfLibraryAndConsumer(off);
        assertThat(on.log()).contains("Tests of library continue in the background");
        assertThat(on.reports()).isEqualTo(off.reports());
    }

    @Test
    void failedTestsAreListedInModuleOrderWhenTheLaterModuleFailsFirst() throws Exception {
        Build off = verify(OFF, "-Dsample.fail=both");
        Build on = verify(ON, "-Dsample.fail=both", "-Dsample.handshake=tests");

        assertFailuresOfLibraryAndConsumer(off);
        assertThat(on.log()).containsSubsequence("Deferring test failure in consumer", "Deferring test failure in library");
        assertThat(on.reports()).isEqualTo(off.reports());
    }

    private static void assertFailuresOfLibraryAndConsumer(Build build) {
        assertThat(build.reports().failures()).as(build.log()).satisfiesExactly(
                first -> assertThat(first).contains("on project library: "),
                second -> assertThat(second).contains("on project consumer: "),
                hint -> assertThat(hint).endsWith(" -rf :library"));
    }

    @Test
    void crashedTestJvmFailsTheBuild() throws Exception {
        Build build = verify(ON, "-Dsample.fail=crash");

        assertThat(build.exitCode()).as(build.log()).isNotZero();
        assertThat(build.reports().modules()).contains("library FAILURE", "consumer SUCCESS");
        assertThat(build.log()).containsOnlyOnce("on project library: ");
        assertThat(build.session()).isEqualTo(SessionStatus.FAILED);
    }

    @Test
    void hangingTestJvmIsStillStopped() throws Exception {
        String[] arguments = {"-Dsample.fail=hang", "-Dsurefire.timeout=5"};

        Build off = verify(OFF, arguments);
        Build on = verify(ON, arguments);

        assertThat(off.exitCode()).as(off.log()).isNotZero();
        assertThat(on.log()).contains("Tests of library continue in the background")
                .contains("There was a timeout");
        assertThat(on.exitCode()).as(on.log()).isEqualTo(off.exitCode());
        assertThat(on.reports()).isEqualTo(off.reports());
    }

    @Test
    void compileErrorLaterDoesNotStopRunningTests() throws Exception {
        Build build = verify(ON, "-Dsample.consumer.release=1");

        assertThat(build.exitCode()).as(build.log()).isNotZero();
        assertThat(build.log()).contains("Tests of library continue in the background");
        assertThat(build.reports().modules()).contains("library SUCCESS", "consumer FAILURE");
        assertThat(build.reports().testNames()).contains("sample.library.LibraryTest", "sample.library.LibraryIT")
                .doesNotContain("sample.consumer.ConsumerTest");
    }

    @Test
    void skippedTestsAndModulesWithoutTests() throws Exception {
        Build off = verify(OFF, "-DskipTests");
        Build on = verify(ON, "-DskipTests");

        assertThat(on.exitCode()).as(on.log()).isZero();
        assertThat(on.log()).contains("Tests of library continue in the background",
                "Tests of untested continue in the background");
        assertThat(on.reports().tests()).isEmpty();
        assertThat(on.reports()).isEqualTo(off.reports());
    }

    @Test
    void modulesThatNeedTheUsualOrderKeepIt() throws Exception {
        Build build = verify(ON);

        assertThat(build.exitCode()).as(build.log()).isZero();
        assertThat(build.log())
                .containsPattern("report-packer runs in the usual order: "
                        + "maven-antrun-plugin:\\S+:run in package may need test results")
                .containsPattern("late-publisher runs in the usual order: "
                        + "maven-antrun-plugin:\\S+:run in verify may change files other modules use");
        try (ZipFile packed = new ZipFile(build.project().resolve("report-packer/target/by-test.zip").toFile())) {
            assertThat(packed.getEntry("by-test.txt")).isNotNull();
        }
        assertThat(build.reports().testNames()).contains("sample.late.LateJarTest");
    }

    @ParameterizedTest
    @CsvSource({
            "-T 2 --fail-at-end verify, Maven builds modules in parallel (-T)",
            "--fail-at-end package -pl consumer -am, it needs --fail-at-end and verify as the only goal",
            "--fail-at-end validate verify, it needs --fail-at-end and verify as the only goal",
            "verify, it needs --fail-at-end and verify as the only goal",
            "--fail-at-end verify -Dcitrus.test.distribution.enabled=false, Test Distribution is off"})
    void staysOffWhenTheBuildDoesNotQualify(String arguments, String reason) throws Exception {
        Build build = build(Stream.concat(Stream.of(ON), Stream.of(arguments.split(" "))));

        assertThat(build.exitCode()).as(build.log()).isZero();
        assertThat(build.log()).containsOnlyOnce("Background tests are off for this build: " + reason)
                .doesNotContain("Background tests are on", "in the background");
    }

    @ParameterizedTest
    @ValueSource(strings = {"-DforkCount=0", "-DforkCount=2", "-Ptwo-forks"})
    void otherForkCountsKeepTheUsualOrder(String argument) throws Exception {
        Build build = verify(ON, argument);

        assertThat(build.exitCode()).as(build.log()).isZero();
        assertThat(build.log())
                .containsPattern("library runs in the usual order: maven-surefire-plugin:\\S+:test uses forkCount [02]\\R");
    }

    private Build verify(String setting, String... arguments) throws Exception {
        return build(Stream.concat(Stream.of("--fail-at-end", "verify", setting), Stream.of(arguments)));
    }

    /** Builds a fresh copy of the project. */
    private Build build(Stream<String> arguments) throws Exception {
        Path project = SampleMavenBuild.copyProject("background-project",
                Files.createTempDirectory(directory, "build").resolve("project"));
        var result = cluster.maven().run(project, "background-tests",
                Stream.concat(Stream.of("-D" + DistributionSettings.SKIP_PROPERTY + "=true"), arguments).toList());
        return new Build(project, result.exitCode(), result.log(), Reports.of(project),
                cluster.coordinator().store().listSessions(1).stream().findFirst().map(BuildSessionRecord::status)
                        .orElse(null));
    }
}
