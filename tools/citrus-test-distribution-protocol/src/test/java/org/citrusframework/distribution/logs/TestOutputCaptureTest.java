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

package org.citrusframework.distribution.logs;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.citrusframework.distribution.config.DistributionSettings.OutputCaptureMode;
import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.OutputChunk;
import org.citrusframework.distribution.model.TestOutputState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class TestOutputCaptureTest {

    private static final String CLASS_A = "org.example.ATest";

    @TempDir
    Path tempDir;

    private Path log;

    private TestLogWriter newWriter() throws Exception {
        log = tempDir.resolve("batch.log.gz");
        return new TestLogWriter(log, OutputCaptureMode.ALL, TestLogWriter.PER_ENTRY_CAP, TestLogWriter.BATCH_CAP);
    }

    private static String id(String method) {
        return "[engine:junit-jupiter]/[class:" + CLASS_A + "]/[method:" + method + "()]";
    }

    @Test
    void capturesPrintlnPerTest() throws Exception {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream forwarded = new ByteArrayOutputStream();
        TestOutputCapture capture = TestOutputCapture.install(newWriter(), OutputCaptureMode.ALL,
                new PrintStream(forwarded, true, StandardCharsets.UTF_8));
        try {
            assertThat(System.out).isNotSameAs(originalOut);
            assertThat(System.err).isNotSameAs(originalErr);
            capture.classStarted(CLASS_A);
            capture.testStarted(id("one"), CLASS_A, "one()");
            System.out.println("hello from one");
            System.err.println("oops from one");
            assertThat(capture.testFinished(id("one"), false)).isNull();
            capture.testStarted(id("two"), CLASS_A, "two()");
            System.out.println("hello from two");
            assertThat(capture.testFinished(id("two"), false)).isNull();
            assertThat(capture.classFinished(CLASS_A, false)).isNull();
        } finally {
            capture.close();
        }
        assertThat(System.out).isSameAs(originalOut);
        assertThat(System.err).isSameAs(originalErr);
        assertThat(forwarded.toString(StandardCharsets.UTF_8)).isEqualTo("oops from one" + System.lineSeparator());

        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            TestLogReader.Entry one = reader.test(id("one")).orElseThrow();
            assertThat(one.text(false)).isEqualTo("hello from one" + System.lineSeparator());
            assertThat(one.text(true)).isEqualTo("oops from one" + System.lineSeparator());
            assertThat(one.className()).isEqualTo(CLASS_A);
            assertThat(one.name()).isEqualTo("one()");
            assertThat(reader.test(id("two")).orElseThrow().text(false))
                    .isEqualTo("hello from two" + System.lineSeparator());
            assertThat(reader.classEntry(CLASS_A)).isEmpty();
        }
    }

    @Test
    void stderrIsForwardedStdoutIsNot() throws Exception {
        ByteArrayOutputStream forwarded = new ByteArrayOutputStream();
        try (TestOutputCapture capture = TestOutputCapture.create(newWriter(), OutputCaptureMode.ALL,
                new PrintStream(forwarded, true, StandardCharsets.UTF_8))) {
            capture.testStarted(id("one"), CLASS_A, "one()");
            capture.out().println("only in the log");
            capture.err().println("err line");
            capture.testFinished(id("one"), false);
        }
        assertThat(forwarded.toString(StandardCharsets.UTF_8)).isEqualTo("err line" + System.lineSeparator());
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            TestLogReader.Entry one = reader.test(id("one")).orElseThrow();
            assertThat(one.text(false)).isEqualTo("only in the log" + System.lineSeparator());
            assertThat(one.text(true)).isEqualTo("err line" + System.lineSeparator());
        }
    }

    @Test
    void outputBetweenTestsGoesToClass() throws Exception {
        try (TestOutputCapture capture = TestOutputCapture.create(newWriter(), OutputCaptureMode.ALL, nullStream())) {
            capture.out().println("before class");
            capture.classStarted(CLASS_A);
            capture.out().println("before all");
            capture.testStarted(id("one"), CLASS_A, "one()");
            capture.out().println("in one");
            capture.testFinished(id("one"), false);
            capture.out().println("between");
            capture.testStarted(id("two"), CLASS_A, "two()");
            capture.out().println("in two");
            capture.testFinished(id("two"), false);
            capture.out().println("after all");
            capture.classFinished(CLASS_A, false);
            capture.out().println("after class");
        }
        String nl = System.lineSeparator();
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            assertThat(reader.classEntry(CLASS_A).orElseThrow().text(false))
                    .isEqualTo("before all" + nl + "between" + nl + "after all" + nl);
            assertThat(reader.test(id("one")).orElseThrow().text(false)).isEqualTo("in one" + nl);
            assertThat(reader.test(id("two")).orElseThrow().text(false)).isEqualTo("in two" + nl);
            assertThat(reader.partitionEntry().orElseThrow().text(false))
                    .isEqualTo("before class" + nl + "after class" + nl);
        }
    }

    @Test
    void backgroundThreadAfterTestEndsGoesToClass() throws Exception {
        try (TestOutputCapture capture = TestOutputCapture.create(newWriter(), OutputCaptureMode.ALL, nullStream())) {
            capture.classStarted(CLASS_A);
            capture.testStarted(id("one"), CLASS_A, "one()");
            CountDownLatch testEnded = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread background = new Thread(() -> {
                try {
                    capture.out().println("bg during test");
                    testEnded.await(10, TimeUnit.SECONDS);
                    capture.out().println("bg after test");
                } catch (Throwable t) {
                    error.set(t);
                }
            });
            background.start();
            // wait until the "during" line is written before finishing the test
            waitForOutput(capture, background);
            capture.testFinished(id("one"), false);
            testEnded.countDown();
            background.join(10_000);
            assertThat(error.get()).isNull();
            capture.classFinished(CLASS_A, false);
        }
        String nl = System.lineSeparator();
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            assertThat(reader.test(id("one")).orElseThrow().text(false)).isEqualTo("bg during test" + nl);
            assertThat(reader.classEntry(CLASS_A).orElseThrow().text(false)).isEqualTo("bg after test" + nl);
        }
    }

    /** Busy-waits until the background thread has passed its first println (it then blocks on the latch). */
    private static void waitForOutput(TestOutputCapture capture, Thread background) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (background.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertThat(background.getState()).isEqualTo(Thread.State.TIMED_WAITING);
    }

    @Test
    void parallelTestsDoNotMixOutput() throws Exception {
        int threads = 8;
        int lines = 1000;
        CyclicBarrier allStarted = new CyclicBarrier(threads);
        List<Thread> workers = new ArrayList<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        try (TestOutputCapture capture = TestOutputCapture.create(newWriter(), OutputCaptureMode.ALL, nullStream())) {
            capture.classStarted(CLASS_A);
            for (int t = 0; t < threads; t++) {
                String name = "t" + t;
                Thread worker = new Thread(() -> {
                    try {
                        capture.testStarted(id(name), CLASS_A, name + "()");
                        allStarted.await(10, TimeUnit.SECONDS);
                        for (int i = 0; i < lines; i++) {
                            if (i % 2 == 0) {
                                capture.out().println(name + " line " + i);
                            } else {
                                capture.out().print(name + " line ");
                                capture.out().print(i);
                                capture.out().println();
                            }
                        }
                        allStarted.await(10, TimeUnit.SECONDS);
                        capture.testFinished(id(name), false);
                    } catch (Throwable e) {
                        error.compareAndSet(null, e);
                    }
                });
                workers.add(worker);
                worker.start();
            }
            for (Thread worker : workers) {
                worker.join(30_000);
            }
            capture.classFinished(CLASS_A, false);
        }
        assertThat(error.get()).isNull();
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            for (int t = 0; t < threads; t++) {
                StringBuilder expected = new StringBuilder();
                for (int i = 0; i < lines; i++) {
                    expected.append('t').append(t).append(" line ").append(i).append(System.lineSeparator());
                }
                assertThat(reader.test(id("t" + t)).orElseThrow().text(false)).isEqualTo(expected.toString());
            }
            assertThat(reader.classEntry(CLASS_A)).isEmpty();
            assertThat(reader.partitionEntry()).isEmpty();
        }
    }

    @Test
    void failedTestReturnsTrimmedOutput() throws Exception {
        int kib = 1024;
        try (TestOutputCapture capture = TestOutputCapture.create(newWriter(), OutputCaptureMode.ALL, nullStream())) {
            capture.classStarted(CLASS_A);
            capture.testStarted(id("passes"), CLASS_A, "passes()");
            capture.out().println("fine");
            assertThat(capture.testFinished(id("passes"), false)).isNull();

            capture.testStarted(id("empty"), CLASS_A, "empty()");
            assertThat(capture.testFinished(id("empty"), true).state()).isEqualTo(TestOutputState.EMPTY);

            capture.testStarted(id("fails"), CLASS_A, "fails()");
            capture.out().print("HEAD");
            capture.out().print("x".repeat(100 * kib));
            capture.err().print("TAIL");
            FailureOutput output = capture.testFinished(id("fails"), true);
            assertThat(output.state()).isEqualTo(TestOutputState.CAPTURED);
            assertThat(output.truncated()).isTrue();
            assertThat(output.totalBytes()).isEqualTo(100L * kib + 8);
            assertThat(output.keptBytes()).isEqualTo(64L * kib);
            List<OutputChunk> chunks = output.chunks();
            assertThat(chunks.get(0).text()).startsWith("HEAD");
            assertThat(chunks.get(chunks.size() - 1).text()).isEqualTo("TAIL");

            capture.out().println("after all failed");
            FailureOutput classOutput = capture.classFinished(CLASS_A, true);
            assertThat(classOutput.state()).isEqualTo(TestOutputState.CAPTURED);
            assertThat(classOutput.chunks().get(0).text()).isEqualTo("after all failed" + System.lineSeparator());
        }
    }

    @Test
    void forwardingIntoCapturedStderrDoesNotRecurse() throws Exception {
        PrintStream originalErr = System.err;
        // a forward stream that writes into whatever System.err currently is, i.e. the capture itself
        PrintStream loop = new PrintStream(new OutputStream() {
            @Override
            public void write(int b) {
                System.err.write(b);
            }
        }, true, StandardCharsets.UTF_8);
        try (TestOutputCapture capture = TestOutputCapture.install(newWriter(), OutputCaptureMode.ALL, loop)) {
            capture.testStarted(id("one"), CLASS_A, "one()");
            System.err.println("once");
            capture.testFinished(id("one"), false);
        } finally {
            assertThat(System.err).isSameAs(originalErr);
        }
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            assertThat(reader.test(id("one")).orElseThrow().text(true)).isEqualTo("once" + System.lineSeparator());
        }
    }

    @Test
    void inheritedTestBindingDoesNotLeakIntoClassSetup() throws Exception {
        String classB = "org.example.BTest";
        try (TestOutputCapture capture = TestOutputCapture.create(newWriter(), OutputCaptureMode.ALL, nullStream())) {
            runOnNewThread(() -> {
                capture.classStarted(CLASS_A);
                capture.testStarted(id("x"), CLASS_A, "x()");
                // created while bound to the running test x, like a ForkJoinPool worker
                runOnNewThread(() -> {
                    capture.classStarted(classB);
                    capture.out().println("B setup");
                    capture.classFinished(classB, false);
                });
                capture.out().println("in x");
                capture.testFinished(id("x"), false);
                capture.classFinished(CLASS_A, false);
            });
        }
        String nl = System.lineSeparator();
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            assertThat(reader.classEntry(classB).orElseThrow().text(false)).isEqualTo("B setup" + nl);
            assertThat(reader.test(id("x")).orElseThrow().text(false)).isEqualTo("in x" + nl);
        }
    }

    @Test
    void testStartedReplacesInheritedClassBinding() throws Exception {
        try (TestOutputCapture capture = TestOutputCapture.create(newWriter(), OutputCaptureMode.ALL, nullStream())) {
            capture.classStarted(CLASS_A);
            runOnNewThread(() -> {
                // inherits class A; starts a test of a class that has no class entry
                capture.testStarted(id("y"), "org.example.Other", "y()");
                capture.testFinished(id("y"), false);
                capture.out().println("after y");
            });
            capture.classFinished(CLASS_A, false);
        }
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            assertThat(reader.classEntry(CLASS_A)).isEmpty();
            assertThat(reader.partitionEntry().orElseThrow().text(false))
                    .isEqualTo("after y" + System.lineSeparator());
        }
    }

    @Test
    void unboundThreadGoesToSingleRunningTestElsePartition() throws Exception {
        try (TestOutputCapture capture = TestOutputCapture.create(newWriter(), OutputCaptureMode.ALL, nullStream())) {
            runOnNewThread(() -> capture.testStarted(id("one"), CLASS_A, "one()"));
            capture.out().println("while one runs");
            runOnNewThread(() -> capture.testStarted(id("two"), CLASS_A, "two()"));
            capture.out().println("while two run");
            capture.testFinished(id("one"), false);
            capture.testFinished(id("two"), false);
        }
        String nl = System.lineSeparator();
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            assertThat(reader.test(id("one")).orElseThrow().text(false)).isEqualTo("while one runs" + nl);
            assertThat(reader.test(id("two"))).isEmpty();
            assertThat(reader.partitionEntry().orElseThrow().text(false)).isEqualTo("while two run" + nl);
        }
    }

    @Test
    void threadBoundToClassWinsOverSingleRunningTest() throws Exception {
        String classB = "org.example.BTest";
        try (TestOutputCapture capture = TestOutputCapture.create(newWriter(), OutputCaptureMode.ALL, nullStream())) {
            runOnNewThread(() -> {
                capture.classStarted(CLASS_A);
                capture.testStarted(id("one"), CLASS_A, "one()");
            });
            capture.classStarted(classB);
            capture.out().println("B setup");
            capture.classFinished(classB, false);
            capture.testFinished(id("one"), false);
            capture.classFinished(CLASS_A, false);
        }
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            assertThat(reader.classEntry(classB).orElseThrow().text(false))
                    .isEqualTo("B setup" + System.lineSeparator());
            assertThat(reader.test(id("one"))).isEmpty();
        }
    }

    @Test
    void threadStartedInClassSetupPrintsIntoTheRunningTestOfItsClass() throws Exception {
        try (TestOutputCapture capture = TestOutputCapture.create(newWriter(), OutputCaptureMode.ALL, nullStream())) {
            capture.classStarted(CLASS_A);
            // started in @BeforeAll, like a container log follower or an endpoint thread: bound to class A only
            CountDownLatch setupPrinted = new CountDownLatch(1);
            CountDownLatch secondStarted = new CountDownLatch(1);
            CountDownLatch printed = new CountDownLatch(1);
            CountDownLatch secondFinished = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread classThread = new Thread(() -> {
                try {
                    capture.out().println("setup thread before tests");
                    setupPrinted.countDown();
                    secondStarted.await(10, TimeUnit.SECONDS);
                    capture.out().println("setup thread during two");
                    printed.countDown();
                    secondFinished.await(10, TimeUnit.SECONDS);
                    capture.out().println("setup thread after two");
                } catch (Throwable t) {
                    error.set(t);
                }
            });
            classThread.start();
            assertThat(setupPrinted.await(10, TimeUnit.SECONDS)).isTrue();
            capture.testStarted(id("one"), CLASS_A, "one()");
            capture.testFinished(id("one"), false);
            capture.testStarted(id("two"), CLASS_A, "two()");
            secondStarted.countDown();
            assertThat(printed.await(10, TimeUnit.SECONDS)).isTrue();
            capture.testFinished(id("two"), false);
            secondFinished.countDown();
            classThread.join(10_000);
            assertThat(error.get()).isNull();
            capture.classFinished(CLASS_A, false);
        }
        String nl = System.lineSeparator();
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            assertThat(reader.test(id("two")).orElseThrow().text(false)).isEqualTo("setup thread during two" + nl);
            assertThat(reader.test(id("one"))).isEmpty();
            assertThat(reader.classEntry(CLASS_A).orElseThrow().text(false))
                    .isEqualTo("setup thread before tests" + nl + "setup thread after two" + nl);
        }
    }

    @Test
    void outerClassThreadPrintsIntoTheRunningTestOfANestedClass() throws Exception {
        String nested = CLASS_A + "$Inner";
        String nestedTest = "[engine:junit-jupiter]/[class:" + CLASS_A + "]/[nested-class:Inner]/[method:n()]";
        try (TestOutputCapture capture = TestOutputCapture.create(newWriter(), OutputCaptureMode.ALL, nullStream())) {
            capture.classStarted(CLASS_A);
            runOnNewThread(() -> {
                capture.classStarted(nested);
                capture.testStarted(nestedTest, nested, "n()");
            });
            // this thread is bound to class A only
            capture.out().println("outer thread during nested test");
            capture.testFinished(nestedTest, false);
            capture.classFinished(nested, false);
            capture.classFinished(CLASS_A, false);
        }
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            assertThat(reader.test(nestedTest).orElseThrow().text(false))
                    .isEqualTo("outer thread during nested test" + System.lineSeparator());
        }
    }

    @Test
    void finishingANestedClassRestoresTheOuterClassBinding() throws Exception {
        String nested = CLASS_A + "$Inner";
        try (TestOutputCapture capture = TestOutputCapture.create(newWriter(), OutputCaptureMode.ALL, nullStream())) {
            capture.classStarted(CLASS_A);
            capture.classStarted(nested);
            capture.out().println("nested setup");
            capture.classFinished(nested, false);
            capture.out().println("outer teardown");
            capture.classFinished(CLASS_A, false);
        }
        String nl = System.lineSeparator();
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            assertThat(reader.classEntry(nested).orElseThrow().text(false)).isEqualTo("nested setup" + nl);
            assertThat(reader.classEntry(CLASS_A).orElseThrow().text(false)).isEqualTo("outer teardown" + nl);
            assertThat(reader.partitionEntry()).isEmpty();
        }
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    /** Runs the action on a new thread (which inherits the current thread's bindings) and waits for it. */
    private static void runOnNewThread(ThrowingRunnable action) throws Exception {
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                action.run();
            } catch (Throwable t) {
                error.set(t);
            }
        });
        thread.start();
        thread.join(10_000);
        assertThat(thread.isAlive()).isFalse();
        if (error.get() instanceof Exception e) {
            throw e;
        } else if (error.get() instanceof Error e) {
            throw e;
        }
    }

    private static PrintStream nullStream() {
        return new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8);
    }
}
