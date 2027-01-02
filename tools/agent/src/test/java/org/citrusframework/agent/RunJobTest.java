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

package org.citrusframework.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.citrusframework.Citrus;
import org.citrusframework.CitrusContext;
import org.citrusframework.CitrusInstanceManager;
import org.citrusframework.TestResult;
import org.citrusframework.agent.listener.AgentTestListener;
import org.citrusframework.api.main.TestRunConfiguration;
import org.citrusframework.base.DefaultTestCase;
import org.citrusframework.base.report.TestFlowReporter;
import org.citrusframework.context.TestContext;
import org.citrusframework.exceptions.CitrusRuntimeException;
import org.citrusframework.exceptions.TestCaseFailedException;
import org.citrusframework.report.TestResults;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class RunJobTest {

    private static final String REPORT_DIRECTORY_PROPERTY = "citrus.report.directory";

    @TempDir
    private Path reportDirectory;

    private final AgentTestListener listener = new AgentTestListener();
    private int runs;
    private String previousReportDirectory;

    @BeforeEach
    public void setUp() {
        previousReportDirectory = System.getProperty(REPORT_DIRECTORY_PROPERTY);
        System.setProperty(REPORT_DIRECTORY_PROPERTY, reportDirectory.resolve("default").toString());
    }

    @AfterEach
    public void tearDown() {
        if (previousReportDirectory == null) {
            System.clearProperty(REPORT_DIRECTORY_PROPERTY);
        } else {
            System.setProperty(REPORT_DIRECTORY_PROPERTY, previousReportDirectory);
        }
    }

    @Test
    public void writesReportOfLatestRunWhenCitrusIsReset() throws IOException {
        listener.getTestFlowReporter().setReportDirectory(reportDirectory.toString());
        RunJob job = new RunJob(new FailingRunService(), new TestRunConfiguration(), listener);

        job.get();
        job.get();

        try (Stream<Path> files = Files.list(reportDirectory)) {
            List<String> reports = files.map(file -> file.getFileName().toString()).filter(file -> file.endsWith("-flow.json")).toList();
            Assertions.assertEquals(List.of("same-flow.json"), reports);
        }
        String report = Files.readString(reportDirectory.resolve("same-flow.json"));
        Assertions.assertTrue(report.contains("failure of run 2"), report);
    }

    @Test
    public void keepsReportsOfEarlierRunsWhenCitrusIsNotReset() throws IOException {
        listener.getTestFlowReporter().setReportDirectory(reportDirectory.toString());
        TestRunConfiguration configuration = new TestRunConfiguration();
        configuration.setReset(false);
        RunJob job = new RunJob(new FailingRunService(), configuration, listener);

        job.get();
        job.get();

        String report = Files.readString(reportDirectory.resolve("same-flow.json"));
        Assertions.assertTrue(report.contains("failure of run 1"), report);
        Assertions.assertTrue(listener.getJsonReport().contains("failure of run 2"));
    }

    @Test
    public void clearsFlowReportsOfCitrusContextOnReset() throws IOException {
        Path agentDirectory = reportDirectory.resolve("agent");
        Path citrusDirectory = reportDirectory.resolve("citrus");
        listener.getTestFlowReporter().setReportDirectory(agentDirectory.toString());

        CitrusContext citrusContext = CitrusContext.create();
        TestFlowReporter citrusReporter = citrusContext.getTestListeners().getTestListeners().stream()
                .filter(TestFlowReporter.class::isInstance)
                .map(TestFlowReporter.class::cast)
                .findFirst()
                .orElseThrow();
        citrusReporter.setReportDirectory(citrusDirectory.toString());
        Citrus.newInstance(() -> citrusContext);

        try {
            RunJob job = new RunJob(new ContextFailingRunService(citrusContext, citrusReporter),
                    new TestRunConfiguration(), listener);

            job.get();
            job.get();

            Assertions.assertEquals(List.of("same-flow.json"), flowReports(agentDirectory));
            Assertions.assertTrue(Files.readString(agentDirectory.resolve("same-flow.json")).contains("failure of run 2"));
            Assertions.assertEquals(List.of("same-flow.json"), flowReports(citrusDirectory));
            Assertions.assertTrue(Files.readString(citrusDirectory.resolve("same-flow.json")).contains("failure of run 2"));
        } finally {
            CitrusInstanceManager.reset();
        }
    }

    @Test
    public void runsJobsOneAtATime() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        AtomicInteger runs = new AtomicInteger();
        RunService service = new RunService() {
            @Override
            public void run(TestRunConfiguration configuration) {
                int run = runs.incrementAndGet();
                maxActive.accumulateAndGet(active.incrementAndGet(), Math::max);
                try {
                    if (run == 1) {
                        firstStarted.countDown();
                        releaseFirst.await(500, TimeUnit.MILLISECONDS);
                    } else {
                        releaseFirst.countDown();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    active.decrementAndGet();
                }
            }
        };
        RunJob job = new RunJob(service, new TestRunConfiguration(), listener);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<TestResults> first = executor.submit(job::get);
            Assertions.assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
            Future<TestResults> second = executor.submit(job::get);
            second.get(5, TimeUnit.SECONDS);
            first.get(5, TimeUnit.SECONDS);
            Assertions.assertEquals(1, maxActive.get());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void resetConfigurationControlsLogs() {
        TestRunConfiguration noReset = new TestRunConfiguration();
        noReset.setReset(false);
        RunJob noResetJob = new RunJob(new FailingRunService(), noReset, listener);
        noResetJob.get();
        noResetJob.get();
        Assertions.assertEquals(2, occurrences(listener.getLogs(), "CITRUS TEST RESULTS"));

        RunJob resetJob = new RunJob(new FailingRunService(), new TestRunConfiguration(), listener);
        resetJob.get();
        Assertions.assertEquals(1, occurrences(listener.getLogs(), "CITRUS TEST RESULTS"));
    }

    private static List<String> flowReports(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(file -> file.getFileName().toString())
                    .filter(file -> file.endsWith("-flow.json"))
                    .sorted()
                    .toList();
        }
    }

    private static int occurrences(String value, String search) {
        return value.split(java.util.regex.Pattern.quote(search), -1).length - 1;
    }

    /** Runs a test that fails, always with the same name. */
    private class FailingRunService extends RunService {
        @Override
        public void run(TestRunConfiguration configuration) {
            String message = "failure of run " + ++runs;
            TestContext context = CitrusContext.create().createTestContext();
            context.getTestListeners().addTestListener(listener);
            context.getTestActionListeners().addTestActionListener(listener);
            DefaultTestCase test = new DefaultTestCase();
            test.setName("same");
            test.addTestAction(actionContext -> {
                throw new CitrusRuntimeException(message);
            });
            try {
                test.execute(context);
            } catch (TestCaseFailedException e) {
                // fails on purpose
            }
            test.finish(context);

            TestResult result = test.getTestResult();
            TestResults results = new TestResults();
            results.addResult(result);
            listener.generate(results);
        }
    }

    /** Runs a failing test in an existing Citrus context and generates both flow reports. */
    private class ContextFailingRunService extends RunService {
        private final CitrusContext context;
        private final TestFlowReporter contextReporter;

        private ContextFailingRunService(CitrusContext context, TestFlowReporter contextReporter) {
            this.context = context;
            this.contextReporter = contextReporter;
        }

        @Override
        public void run(TestRunConfiguration configuration) {
            String message = "failure of run " + ++runs;
            context.getTestListeners().addTestListener(listener);
            context.getTestActionListeners().addTestActionListener(listener);
            TestContext testContext = context.createTestContext();
            DefaultTestCase test = new DefaultTestCase();
            test.setName("same");
            test.addTestAction(actionContext -> {
                throw new CitrusRuntimeException(message);
            });
            try {
                test.execute(testContext);
            } catch (TestCaseFailedException e) {
                // fails on purpose
            }
            test.finish(testContext);

            TestResult result = test.getTestResult();
            TestResults results = new TestResults();
            results.addResult(result);
            contextReporter.generateReport(results);
            listener.generate(results);
        }
    }
}
