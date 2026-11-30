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

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.citrusframework.distribution.config.DistributionSettings.OutputCaptureMode;
import org.citrusframework.distribution.logs.TestLogFormat.EntryKind;
import org.citrusframework.distribution.logs.TestLogReader;
import org.citrusframework.distribution.logs.TestLogWriter;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.TestOutputState;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

import static org.assertj.core.api.Assertions.assertThat;

class RemoteResultReplayerTest {

    @TempDir
    Path tempDir;

    @Test
    void shouldReportOnlyTheAttemptThatCompletedWhenAPartitionIsRetried() {
        TestPlan plan = discover(RetriedFixture.class);
        Recorder recorder = new Recorder();
        RemoteResultReplayer replayer = new RemoteResultReplayer(plan, List.of(recorder));
        String test = methodId(plan, "flaky");

        replayer.buffer(event("p1", 1, test, "flaky()", TestOutcomeStatus.STARTED));
        replayer.buffer(event("p1", 1, test, "flaky()", TestOutcomeStatus.FAILED));
        replayer.abandon("p1");
        replayer.buffer(event("p1", 2, test, "flaky()", TestOutcomeStatus.STARTED));
        replayer.buffer(event("p1", 2, test, "flaky()", TestOutcomeStatus.PASSED));
        List<WorkerTestEventPayload> replayed = replayer.complete("p1", 2);
        replayer.finishStartedContainers();

        assertThat(recorder.finishedTests).containsExactly(test + "=SUCCESSFUL");
        assertThat(replayed).extracting(WorkerTestEventPayload::attempt).containsOnly(2);
    }

    @Test
    void shouldNotReplayResultsOfALostPartition() {
        TestPlan plan = discover(RetriedFixture.class);
        Recorder recorder = new Recorder();
        RemoteResultReplayer replayer = new RemoteResultReplayer(plan, List.of(recorder));
        String test = methodId(plan, "flaky");

        replayer.buffer(event("p1", 1, test, "flaky()", TestOutcomeStatus.STARTED));
        replayer.buffer(event("p1", 1, test, "flaky()", TestOutcomeStatus.FAILED));
        replayer.abandon("p1");
        replayer.finishStartedContainers();

        assertThat(recorder.finishedTests).isEmpty();
        assertThat(recorder.started).isEmpty();
    }

    @Test
    void shouldReportEachRepetitionAsATestEvenWhenItsNameEqualsTheTemplate() {
        TestPlan plan = discover(RepeatedFixture.class);
        Recorder recorder = new Recorder();
        RemoteResultReplayer replayer = new RemoteResultReplayer(plan, List.of(recorder));
        String template = methodId(plan, "repeated");

        for (int i = 1; i <= 2; i++) {
            String invocation = template + "/[test-template-invocation:#" + i + "]";
            replayer.buffer(event("p1", 1, invocation, "repeated()", TestOutcomeStatus.STARTED));
            replayer.buffer(event("p1", 1, invocation, "repeated()",
                    i == 1 ? TestOutcomeStatus.FAILED : TestOutcomeStatus.PASSED));
        }
        replayer.complete("p1", 1);
        replayer.finishStartedContainers();

        assertThat(recorder.finishedTests).containsExactly(
                template + "/[test-template-invocation:#1]=FAILED",
                template + "/[test-template-invocation:#2]=SUCCESSFUL");
        assertThat(recorder.failedContainers).isEmpty();
    }

    @Test
    void shouldReplayAnAbortedTestAsAbortedRatherThanSkippedAfterStart() {
        TestPlan plan = discover(RetriedFixture.class);
        Recorder recorder = new Recorder();
        RemoteResultReplayer replayer = new RemoteResultReplayer(plan, List.of(recorder));
        String test = methodId(plan, "flaky");

        replayer.buffer(event("p1", 1, test, "flaky()", TestOutcomeStatus.STARTED));
        replayer.buffer(event("p1", 1, test, "flaky()", TestOutcomeStatus.SKIPPED));
        replayer.complete("p1", 1);

        assertThat(recorder.finishedTests).containsExactly(test + "=ABORTED");
        assertThat(recorder.skipped).isEmpty();
    }

    @Test
    void shouldCloseEachClassTestSetOnceAllItsWorkUnitsHaveReported() {
        TestPlan plan = discoverAll(RetriedFixture.class, OtherFixture.class);
        Recorder recorder = new Recorder();
        RemoteResultReplayer replayer = new RemoteResultReplayer(plan, List.of(recorder), List.of(
                unit(RetriedFixture.class), unit(OtherFixture.class)));

        replayer.buffer(event("p1", 1, methodId(plan, "flaky"), "flaky()", TestOutcomeStatus.PASSED));
        replayer.complete("p1", 1, List.of(RetriedFixture.class.getName()));
        recorder.log.add("-- p2 --");
        replayer.buffer(event("p2", 1, methodId(plan, "other"), "other()", TestOutcomeStatus.PASSED));
        replayer.complete("p2", 1, List.of(OtherFixture.class.getName()));

        assertThat(recorder.log).containsSubsequence(
                "finish " + RetriedFixture.class.getName(), "-- p2 --", "finish " + OtherFixture.class.getName());
    }

    @Test
    void shouldReplayLocallyExecutedResultsIntoTheSameClassTestSet() {
        TestPlan plan = discover(RetriedFixture.class);
        Recorder recorder = new Recorder();
        RemoteResultReplayer replayer = new RemoteResultReplayer(plan, List.of(recorder), List.of(
                unit(RetriedFixture.class)));
        String test = methodId(plan, "flaky");

        LauncherFactory.create().execute(LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(RetriedFixture.class)).build(), replayer.liveListener());
        replayer.localUnitsDone(List.of(RetriedFixture.class.getName()));

        assertThat(recorder.finishedTests).containsExactly(test + "=SUCCESSFUL");
        assertThat(recorder.log).containsOnlyOnce("start " + RetriedFixture.class.getName())
                .contains("finish " + RetriedFixture.class.getName());
    }

    @Test
    void launcherShouldDescribeCyclicCausesWithoutLooping() {
        RuntimeException first = new RuntimeException((String) null);
        IllegalStateException second = new IllegalStateException((String) null);
        first.initCause(second);
        second.initCause(first);

        assertThat(org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(2),
                () -> DistributedLauncher.describe(first))).isEqualTo(RuntimeException.class.getName());
    }

    @Test
    void shouldCloseThousandsOfClassTestSetsWithoutRescanningThePlan() {
        int classes = 3000;
        org.junit.platform.engine.support.descriptor.EngineDescriptor engine =
                new org.junit.platform.engine.support.descriptor.EngineDescriptor(
                        org.junit.platform.engine.UniqueId.forEngine("junit-jupiter"), "JUnit Jupiter");
        List<org.citrusframework.distribution.model.WorkUnitSpec> units = new ArrayList<>();
        for (int i = 0; i < classes; i++) {
            String className = "com.example.Generated" + i + "Test";
            Node type = new Node(engine.getUniqueId().append("class", className), className,
                    org.junit.platform.engine.support.descriptor.ClassSource.from(className),
                    org.junit.platform.engine.TestDescriptor.Type.CONTAINER);
            type.addChild(new Node(type.getUniqueId().append("method", "test()"), "test()",
                    org.junit.platform.engine.support.descriptor.MethodSource.from(className, "test"),
                    org.junit.platform.engine.TestDescriptor.Type.TEST));
            engine.addChild(type);
            units.add(new org.citrusframework.distribution.model.WorkUnitSpec(className, className, null, null,
                    java.util.Map.of(), 0L));
        }
        TestPlan plan = TestPlan.from(true, List.of(engine), new EmptyConfiguration(), null);
        Recorder recorder = new Recorder();
        RemoteResultReplayer replayer = new RemoteResultReplayer(plan, List.of(recorder), units);

        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> {
            for (org.citrusframework.distribution.model.WorkUnitSpec unit : units) {
                String uid = "[engine:junit-jupiter]/[class:" + unit.className() + "]/[method:test()]";
                replayer.buffer(new WorkerTestEventPayload("p-" + unit.key(), "s1", 1, unit.key(), unit.className(),
                        "test()", TestOutcomeStatus.PASSED, 1L, null, null, List.of(), uid));
                replayer.complete("p-" + unit.key(), 1, List.of(unit.key()));
            }
        });

        assertThat(recorder.finishedTests).hasSize(classes);
        assertThat(recorder.log.stream().filter(line -> line.startsWith("finish "))).hasSize(classes);
    }

    @Test
    void shouldCloseOuterClassesOnlyAfterEveryNestedLevelReported() {
        TestPlan plan = discover(Outer.class);
        Recorder recorder = new Recorder();
        RemoteResultReplayer replayer = new RemoteResultReplayer(plan, List.of(recorder), List.of(
                unit(Outer.class), unit(Outer.Middle.class), unit(Outer.Middle.Inner.class)));

        replayer.buffer(event("p1", 1, methodId(plan, "outer"), "outer()", TestOutcomeStatus.PASSED));
        replayer.complete("p1", 1, List.of(Outer.class.getName()));
        replayer.buffer(event("p2", 1, methodId(plan, "middle"), "middle()", TestOutcomeStatus.PASSED));
        replayer.complete("p2", 1, List.of(Outer.Middle.class.getName()));
        recorder.log.add("-- inner --");
        replayer.buffer(event("p3", 1, methodId(plan, "inner"), "inner()", TestOutcomeStatus.PASSED));
        replayer.complete("p3", 1, List.of(Outer.Middle.Inner.class.getName()));

        assertThat(recorder.log.subList(recorder.log.indexOf("-- inner --"), recorder.log.size())
                .stream().filter(line -> !line.startsWith("start ")).toList()).containsExactly(
                "-- inner --",
                "finish " + Outer.Middle.Inner.class.getName(),
                "finish " + Outer.Middle.class.getName(),
                "finish " + Outer.class.getName());
    }

    @Test
    void replaysTestOutputBetweenStartAndFinish() throws Exception {
        TestPlan plan = discover(RetriedFixture.class);
        Timeline timeline = new Timeline();
        RemoteResultReplayer replayer = new RemoteResultReplayer(plan, List.of(timeline));
        String test = methodId(plan, "flaky");
        Path log = writeLog(writer -> {
            int id = writer.open(EntryKind.TEST, test, RetriedFixture.class.getName(), "flaky()");
            write(writer, id, false, "remote out\n");
            write(writer, id, true, "remote err\n");
            writer.finish(id, false);
        });

        replayer.buffer(event("p1", 1, test, "flaky()", TestOutcomeStatus.STARTED));
        replayer.buffer(event("p1", 1, test, "flaky()", TestOutcomeStatus.PASSED));
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            timeline.capture(() -> replayer.complete("p1", 1, null,
                    new RemoteResultReplayer.PartitionLogs(reader, TestOutputState.CAPTURED)));
        }

        String text = timeline.text();
        assertThat(text).contains("<start " + test + ">");
        assertThat(text.substring(text.indexOf("<start " + test + ">"), text.indexOf("<finish " + test + "=")))
                .contains("remote out\n").contains("remote err\n");
        assertThat(text.indexOf("remote out")).isLessThan(text.indexOf("<finish " + test + "="));
    }

    @Test
    void printsClassOutputOncePerClass() throws Exception {
        TestPlan plan = discover(TwoTestFixture.class);
        Timeline timeline = new Timeline();
        RemoteResultReplayer replayer = new RemoteResultReplayer(plan, List.of(timeline));
        String first = methodId(plan, "first");
        String second = methodId(plan, "second");
        String className = TwoTestFixture.class.getName();
        Path log = writeLog(writer -> {
            int cls = writer.open(EntryKind.CLASS, className, className, className);
            write(writer, cls, false, "class setup\n");
            writer.finish(cls, false);
            for (String id : List.of(first, second)) {
                int entry = writer.open(EntryKind.TEST, id, className, id);
                write(writer, entry, false, "test " + id + "\n");
                writer.finish(entry, false);
            }
        });

        for (String id : List.of(first, second)) {
            replayer.buffer(event("p1", 1, id, id, TestOutcomeStatus.STARTED));
            replayer.buffer(event("p1", 1, id, id, TestOutcomeStatus.PASSED));
        }
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            timeline.capture(() -> replayer.complete("p1", 1, null,
                    new RemoteResultReplayer.PartitionLogs(reader, TestOutputState.CAPTURED)));
        }

        String text = timeline.text();
        assertThat(occurrences(text, "class setup")).isEqualTo(1);
        assertThat(text.indexOf("<start class " + className + ">")).isLessThan(text.indexOf("class setup"));
        assertThat(text.indexOf("class setup")).isLessThan(text.indexOf("<start " + first + ">"));
        assertThat(text).contains("test " + first).contains("test " + second);
    }

    @Test
    void replaysOnlyCompletingAttemptLogs() throws Exception {
        TestPlan plan = discover(RetriedFixture.class);
        Timeline timeline = new Timeline();
        RemoteResultReplayer replayer = new RemoteResultReplayer(plan, List.of(timeline));
        String test = methodId(plan, "flaky");
        Path log = writeLog(writer -> {
            int id = writer.open(EntryKind.TEST, test, RetriedFixture.class.getName(), "flaky()");
            write(writer, id, false, "attempt 2 output\n");
            writer.finish(id, false);
        });

        replayer.buffer(event("p1", 1, test, "flaky()", TestOutcomeStatus.STARTED));
        replayer.buffer(event("p1", 1, test, "flaky()", TestOutcomeStatus.FAILED));
        // Attempt 1 is abandoned: its log is never downloaded, so nothing of it can be printed.
        timeline.capture(() -> replayer.abandon("p1"));
        replayer.buffer(event("p1", 2, test, "flaky()", TestOutcomeStatus.STARTED));
        replayer.buffer(event("p1", 2, test, "flaky()", TestOutcomeStatus.PASSED));
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            timeline.capture(() -> replayer.complete("p1", 2, null,
                    new RemoteResultReplayer.PartitionLogs(reader, TestOutputState.CAPTURED)));
        }

        String text = timeline.text();
        assertThat(occurrences(text, "attempt 2 output")).isEqualTo(1);
        assertThat(occurrences(text, "<start " + test + ">")).isEqualTo(1);
        assertThat(text).contains("<finish " + test + "=SUCCESSFUL>").doesNotContain("=FAILED");
    }

    @Test
    void printsTheBatchLimitNoteOncePerPartitionBeforeTheFirstTest() throws Exception {
        TestPlan plan = discover(TwoTestFixture.class);
        Timeline timeline = new Timeline();
        RemoteResultReplayer replayer = new RemoteResultReplayer(plan, List.of(timeline));
        String first = methodId(plan, "first");
        String second = methodId(plan, "second");
        String className = TwoTestFixture.class.getName();
        Path log = cappedLog(className, first, second);

        for (String id : List.of(first, second)) {
            replayer.buffer(event("p1", 1, id, id, TestOutcomeStatus.STARTED));
            replayer.buffer(event("p1", 1, id, id, TestOutcomeStatus.PASSED));
        }
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            assertThat(reader.batchLimitReached()).isTrue();
            timeline.capture(() -> replayer.complete("p1", 1, null,
                    new RemoteResultReplayer.PartitionLogs(reader, TestOutputState.CAPTURED)));
        }

        String text = timeline.text();
        String note = "[output limit for this batch reached; later output was not kept]";
        assertThat(occurrences(text, note)).isEqualTo(1);
        assertThat(text.indexOf(note)).isLessThan(text.indexOf("<start " + first + ">"));
    }

    /** A log whose batch cap is reached by the second test's output. */
    private Path cappedLog(String className, String first, String second) throws Exception {
        Path log = Files.createTempFile(tempDir, "capped-", ".log.gz");
        byte[] noise = new byte[256 * 1024];
        new java.util.Random(7).nextBytes(noise);
        try (TestLogWriter writer = new TestLogWriter(log, OutputCaptureMode.ALL, TestLogWriter.PER_ENTRY_CAP,
                64 * 1024)) {
            int a = writer.open(EntryKind.TEST, first, className, first);
            write(writer, a, false, "first output\n");
            writer.finish(a, false);
            int b = writer.open(EntryKind.TEST, second, className, second);
            writer.write(b, false, noise, 0, noise.length);
            writer.finish(b, false);
        }
        return log;
    }

    @Test
    void printsAutoForkModeNote() {
        TestPlan plan = discover(TwoTestFixture.class);
        Timeline timeline = new Timeline();
        RemoteResultReplayer replayer = new RemoteResultReplayer(plan, List.of(timeline));
        String first = methodId(plan, "first");
        String second = methodId(plan, "second");
        String note = "output capture is not available for tests run inside the worker (forkMode=AUTO)"
                + System.lineSeparator();

        for (String id : List.of(first, second)) {
            replayer.buffer(event("p1", 1, id, id, TestOutcomeStatus.STARTED));
            replayer.buffer(event("p1", 1, id, id, TestOutcomeStatus.PASSED));
        }
        timeline.capture(() -> replayer.complete("p1", 1, null,
                new RemoteResultReplayer.PartitionLogs(null, TestOutputState.NOT_CAPTURED_IN_WORKER)));

        String text = timeline.text();
        for (String id : List.of(first, second)) {
            assertThat(text.substring(text.indexOf("<start " + id + ">"), text.indexOf("<finish " + id + "=")))
                    .isEqualTo("<start " + id + ">" + note);
        }
    }

    @Test
    void printsNothingWhenCaptureIsDisabledOrNoLogsArrived() {
        TestPlan plan = discover(RetriedFixture.class);
        Timeline timeline = new Timeline();
        RemoteResultReplayer replayer = new RemoteResultReplayer(plan, List.of(timeline));
        String test = methodId(plan, "flaky");

        replayer.buffer(event("p1", 1, test, "flaky()", TestOutcomeStatus.PASSED));
        timeline.capture(() -> replayer.complete("p1", 1, null,
                new RemoteResultReplayer.PartitionLogs(null, TestOutputState.DISABLED)));
        replayer.buffer(event("p2", 1, test, "flaky()", TestOutcomeStatus.PASSED));
        timeline.capture(() -> replayer.complete("p2", 1, null, RemoteResultReplayer.PartitionLogs.NONE));

        assertThat(timeline.printed).isEmpty();
    }

    private static int occurrences(String text, String part) {
        int count = 0;
        for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + part.length())) {
            count++;
        }
        return count;
    }

    private Path writeLog(LogContent content) throws Exception {
        Path log = Files.createTempFile(tempDir, "batch-", ".log.gz");
        try (TestLogWriter writer = new TestLogWriter(log, OutputCaptureMode.ALL, TestLogWriter.PER_ENTRY_CAP,
                TestLogWriter.BATCH_CAP)) {
            content.write(writer);
        }
        return log;
    }

    private static void write(TestLogWriter writer, int entry, boolean stderr, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        writer.write(entry, stderr, bytes, 0, bytes.length);
    }

    @FunctionalInterface
    private interface LogContent {
        void write(TestLogWriter writer) throws Exception;
    }

    /** Records listener calls and everything printed to System.out/System.err in one ordered text. */
    private static final class Timeline implements TestExecutionListener {
        private final StringBuffer text = new StringBuffer();
        private final StringBuffer printed = new StringBuffer();

        void capture(Runnable action) {
            PrintStream out = System.out;
            PrintStream err = System.err;
            OutputStream sink = new OutputStream() {
                @Override
                public void write(int b) {
                    write(new byte[] {(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    String s = new String(b, off, len, StandardCharsets.UTF_8);
                    text.append(s);
                    printed.append(s);
                }
            };
            System.setOut(new PrintStream(sink, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(sink, true, StandardCharsets.UTF_8));
            try {
                action.run();
            } finally {
                System.setOut(out);
                System.setErr(err);
            }
        }

        String text() {
            return text.toString();
        }

        @Override
        public void executionStarted(TestIdentifier id) {
            if (id.isTest()) {
                text.append("<start ").append(id.getUniqueId()).append('>');
            } else if (id.getSource().orElse(null) instanceof org.junit.platform.engine.support.descriptor.ClassSource cs) {
                text.append("<start class ").append(cs.getClassName()).append('>');
            }
        }

        @Override
        public void executionFinished(TestIdentifier id, TestExecutionResult result) {
            if (id.isTest()) {
                text.append("<finish ").append(id.getUniqueId()).append('=').append(result.getStatus()).append('>');
            }
        }
    }

    static class TwoTestFixture {
        @Test
        void first() {
        }

        @Test
        void second() {
        }
    }

    static class Outer {
        @Test
        void outer() {
        }

        @org.junit.jupiter.api.Nested
        class Middle {
            @Test
            void middle() {
            }

            @org.junit.jupiter.api.Nested
            class Inner {
                @Test
                void inner() {
                }
            }
        }
    }

    private static final class Node extends org.junit.platform.engine.support.descriptor.AbstractTestDescriptor {
        private final Type type;

        Node(org.junit.platform.engine.UniqueId id, String name, org.junit.platform.engine.TestSource source, Type type) {
            super(id, name, source);
            this.type = type;
        }

        @Override
        public Type getType() {
            return type;
        }
    }

    private static final class EmptyConfiguration implements org.junit.platform.engine.ConfigurationParameters {
        @Override
        public java.util.Optional<String> get(String key) {
            return java.util.Optional.empty();
        }

        @Override
        public java.util.Optional<Boolean> getBoolean(String key) {
            return java.util.Optional.empty();
        }

        @Override
        public java.util.Set<String> keySet() {
            return java.util.Set.of();
        }
    }

    private static org.citrusframework.distribution.model.WorkUnitSpec unit(Class<?> type) {
        return new org.citrusframework.distribution.model.WorkUnitSpec(type.getName(), type.getName(), null, null,
                java.util.Map.of(), 0L);
    }

    private static TestPlan discoverAll(Class<?>... fixtures) {
        return LauncherFactory.create().discover(LauncherDiscoveryRequestBuilder.request()
                .selectors(java.util.Arrays.stream(fixtures).map(DiscoverySelectors::selectClass).toList())
                .build());
    }

    private static WorkerTestEventPayload event(String partition, int attempt, String uniqueId, String name,
                                                TestOutcomeStatus status) {
        String className = uniqueId.replaceAll(".*\\[class:([^\\]]+)\\].*", "$1");
        return new WorkerTestEventPayload(partition, "s1", attempt, "unit", className, name,
                status, 1L, status == TestOutcomeStatus.FAILED ? "boom" : null, null, List.of(), uniqueId);
    }

    private static TestPlan discover(Class<?> fixture) {
        return LauncherFactory.create().discover(LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(fixture))
                .build());
    }

    private static String methodId(TestPlan plan, String method) {
        List<TestIdentifier> queue = new ArrayList<>(plan.getRoots());
        while (!queue.isEmpty()) {
            TestIdentifier id = queue.removeFirst();
            queue.addAll(plan.getChildren(id));
            if (id.getSource().orElse(null) instanceof org.junit.platform.engine.support.descriptor.MethodSource ms
                    && ms.getMethodName().equals(method)) {
                return id.getUniqueId();
            }
        }
        throw new AssertionError("no " + method + " in plan");
    }

    private static final class Recorder implements TestExecutionListener {
        final List<String> started = new ArrayList<>();
        final List<String> finishedTests = new ArrayList<>();
        final List<String> failedContainers = new ArrayList<>();
        final List<String> skipped = new ArrayList<>();
        final List<String> log = new ArrayList<>();

        @Override
        public void executionStarted(TestIdentifier id) {
            if (id.isTest()) {
                started.add(id.getUniqueId());
            } else if (id.getSource().orElse(null) instanceof org.junit.platform.engine.support.descriptor.ClassSource cs) {
                log.add("start " + cs.getClassName());
            }
        }

        @Override
        public void executionSkipped(TestIdentifier id, String reason) {
            skipped.add(id.getUniqueId());
        }

        @Override
        public void executionFinished(TestIdentifier id, TestExecutionResult result) {
            if (id.getSource().orElse(null) instanceof org.junit.platform.engine.support.descriptor.ClassSource cs) {
                log.add("finish " + cs.getClassName());
            }
            if (id.isTest()) {
                finishedTests.add(id.getUniqueId() + "=" + result.getStatus());
            } else if (result.getStatus() == TestExecutionResult.Status.FAILED) {
                failedContainers.add(id.getUniqueId());
            }
        }
    }

    static class RetriedFixture {
        @Test
        void flaky() {
        }
    }

    static class OtherFixture {
        @Test
        void other() {
        }
    }

    static class RepeatedFixture {
        @RepeatedTest(value = 2, name = "{displayName}")
        void repeated() {
        }
    }
}
