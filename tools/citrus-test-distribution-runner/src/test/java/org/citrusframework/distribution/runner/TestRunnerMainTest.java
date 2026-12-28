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
package org.citrusframework.distribution.runner;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.assertj.core.api.InstanceOfAssertFactories;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.RunnerContract;
import org.citrusframework.distribution.logs.TestLogReader;
import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.TestOutputState;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class TestRunnerMainTest {

    @TempDir
    Path tempDir;

    public static class JupiterFixture {
        @Test
        void runs() {
        }
    }

    public static class JUnit4Fixture {
        @org.junit.Test
        public void runs() {
        }
    }

    public static class TestNgFixture {
        @org.testng.annotations.Test
        public void runs() {
        }
    }

    @Test
    void runsTheTestsOfEveryEngineAndReportsThemToTheWorker() throws Exception {
        List<WorkUnitSpec> units = List.of(unit(JupiterFixture.class), unit(JUnit4Fixture.class), unit(TestNgFixture.class));
        Path request = Files.writeString(tempDir.resolve("request.json"), DistributionJson.toJson(new RunRequest(
                "partition", "session", 3, "secret", Map.of(), units, tempDir.resolve("test-output.gz").toString())));

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(30_000);
            Path console = tempDir.resolve("console.txt");
            Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), RunnerContract.MAIN_CLASS, request.toString(),
                    String.valueOf(server.getLocalPort()))
                    .directory(tempDir.toFile()).redirectErrorStream(true).redirectOutput(console.toFile()).start();
            try (Socket socket = server.accept();
                 var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                socket.setSoTimeout(30_000);
                assertThat(in.readLine()).isEqualTo(RunnerContract.HELLO + "secret");
                socket.getOutputStream().write(RunnerContract.LAUNCH_ACK);

                List<WorkerTestEventPayload> events = new ArrayList<>();
                String line;
                while ((line = in.readLine()) != null && line.startsWith(RunnerContract.EVENT)) {
                    events.add(DistributionJson.fromJson(line.substring(RunnerContract.EVENT.length()),
                            WorkerTestEventPayload.class));
                }

                assertThat(events).filteredOn(event -> event.status() != TestOutcomeStatus.STARTED)
                        .allSatisfy(event -> {
                            assertThat(event.status()).as(event.errorMessage()).isEqualTo(TestOutcomeStatus.PASSED);
                            assertThat(event.attempt()).isEqualTo(3);
                        })
                        .extracting(WorkerTestEventPayload::workUnitKey)
                        .containsExactlyInAnyOrderElementsOf(units.stream().map(WorkUnitSpec::key).toList());
                assertThat(line).startsWith(RunnerContract.RESULT);
                var result = DistributionJson.fromJson(line.substring(RunnerContract.RESULT.length()),
                        TestRunnerMain.RunSummary.class);
                assertThat(result.success()).as(result.errorMessage()).isTrue();
                assertThat(result.eventCount()).isEqualTo(events.size());
                assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
                assertThat(process.exitValue()).as(Files.readString(console)).isZero();
            } finally {
                process.destroyForcibly().waitFor();
            }
        }
    }

    @Test
    void withoutALogFileFailedTestsReportNoOutputAndTheReasonIsPrinted() {
        PrintStream originalErr = System.err;
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        for (String logFile : Arrays.asList(null, " ")) {
            stderr.reset();
            System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8));
            TestRunnerMain.ChildCapture capture;
            try {
                capture = TestRunnerMain.ChildCapture.start(
                        new RunRequest("p", "s", 1, "token", Map.of(), List.of(), logFile));
            } finally {
                System.setErr(originalErr);
            }
            try {
                // capture was asked for (mode ALL): DISABLED is only for mode NONE
                assertThat(capture.hooks().testFinished("[test:x]", true)).isEqualTo(FailureOutput.of(TestOutputState.EMPTY));
                assertThat(capture.hooks().testFinished("[test:x]", false)).isNull();
            } finally {
                capture.close();
            }
            assertThat(stderr.toString(StandardCharsets.UTF_8).lines())
                    .singleElement(InstanceOfAssertFactories.STRING)
                    .startsWith("Citrus test distribution: test output is not captured");
        }
    }

    @Test
    void captureKeepsTheLogWhenClosedByAnInterruptedThread() throws Exception {
        Path log = tempDir.resolve("logs/test-output.gz");
        Files.createDirectories(log.getParent());
        TestRunnerMain.ChildCapture capture = TestRunnerMain.ChildCapture.start(
                new RunRequest("p", "s", 1, "token", Map.of(), List.of(), log.toString()));
        try {
            capture.hooks().testStarted("[test:interrupted]", "C", "t()");
            System.out.println("captured-while-interrupted");
            Thread.currentThread().interrupt();
            capture.hooks().testFinished("[test:interrupted]", false);
        } finally {
            capture.close();
            assertThat(Thread.interrupted()).as("interrupt flag kept").isTrue();
        }
        try (TestLogReader reader = TestLogReader.index(log, Files.createDirectories(tempDir.resolve("spool")))) {
            assertThat(reader.test("[test:interrupted]").orElseThrow().text(false)).contains("captured-while-interrupted");
        }
    }

    private static WorkUnitSpec unit(Class<?> fixture) {
        return new WorkUnitSpec(fixture.getName(), fixture.getName(), null, null, Map.of(), 0L);
    }
}
