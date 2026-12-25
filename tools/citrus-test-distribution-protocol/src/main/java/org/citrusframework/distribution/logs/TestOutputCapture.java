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

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import org.citrusframework.distribution.config.DistributionSettings.OutputCaptureMode;
import org.citrusframework.distribution.logs.TestLogFormat.EntryKind;
import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.TestOutputState;

/**
 * Captures what a test JVM prints and attributes every write to the test (or class) that printed it.
 * <p>
 * {@link #install} replaces {@code System.out} and {@code System.err}. Each write goes to one entry of the
 * {@link TestLogWriter}; stderr is additionally forwarded to {@code forwardStderr}, stdout is not forwarded.
 * A write on thread T is attributed to, in this order:
 * <ol>
 *     <li>the test bound to T, if it has not finished (threads started by a test inherit its binding);</li>
 *     <li>if the class bound to T has not finished and exactly one test of that class (or of a class nested in
 *     it) is running, that test: threads started in class setup, containers, endpoints or lazily loaded contexts
 *     inherit the class binding, and what they print while the class's tests run one after another belongs to
 *     the running test;</li>
 *     <li>the class bound to T, if it has not finished (inherited the same way), so class setup and
 *     teardown output, output of threads that outlive their test and output while none or several of the class's
 *     tests run go to the class; class setup of another class running at the same time stays out of a test;</li>
 *     <li>the single running test, if exactly one test is running;</li>
 *     <li>the partition entry.</li>
 * </ol>
 * {@link #classStarted} clears the thread's test binding and {@link #testStarted} replaces its class binding,
 * so bindings inherited by pooled threads (for example JUnit's ForkJoinPool workers) never leak to another
 * test or class. When a nested class finishes, a thread bound to it is bound to its enclosing class again, if
 * that is still running.
 * <p>
 * Test and class entries also feed a {@link FailureOutputCollector} so that a failed test (or class) returns
 * a trimmed copy of its output, claimed from a per-batch {@link FailureOutputBudget}.
 * <p>
 * Capture never throws into the printing code: a failing write is dropped. Writes that re-enter the capture
 * on the same thread (for example a forward stream that prints to {@code System.err}) are dropped.
 */
public final class TestOutputCapture implements TestOutputHooks, AutoCloseable {

    public static final int FAILURE_HEAD_BYTES = 32 * 1024;
    public static final int FAILURE_TAIL_BYTES = 32 * 1024;
    public static final long FAILURE_BUDGET_BYTES = 1024L * 1024L;

    private final TestLogWriter writer;
    private final PrintStream forwardStderr;
    private final FailureOutputBudget budget = new FailureOutputBudget(FAILURE_BUDGET_BYTES);

    private final PrintStream out;
    private final PrintStream err;
    private final PrintStream originalOut;
    private final PrintStream originalErr;

    /** Write lock: start/finish/close; read lock: resolving and writing one chunk. */
    private final ReadWriteLock lock = new ReentrantReadWriteLock();
    private final Map<String, Slot> tests = new HashMap<>();
    private final Map<String, Slot> classes = new HashMap<>();
    private final Slot partition;

    private final InheritableThreadLocal<Slot> boundTest = new InheritableThreadLocal<>();
    private final InheritableThreadLocal<Slot> boundClass = new InheritableThreadLocal<>();
    private final ThreadLocal<Boolean> inCapture = new ThreadLocal<>();

    private volatile boolean closed;

    private TestOutputCapture(TestLogWriter writer, OutputCaptureMode mode, PrintStream forwardStderr,
                              PrintStream originalOut, PrintStream originalErr) {
        this.writer = Objects.requireNonNull(writer, "writer");
        Objects.requireNonNull(mode, "mode");
        if (mode == OutputCaptureMode.NONE) {
            throw new IllegalArgumentException("Output capture mode NONE captures nothing; use TestOutputHooks.NONE");
        }
        this.forwardStderr = Objects.requireNonNull(forwardStderr, "forwardStderr");
        this.originalOut = originalOut;
        this.originalErr = originalErr;
        this.partition = new Slot(writer.open(EntryKind.PARTITION, "", "", ""), "", null);
        this.out = new PrintStream(new CaptureStream(false), true, StandardCharsets.UTF_8);
        this.err = new PrintStream(new CaptureStream(true), true, StandardCharsets.UTF_8);
    }

    /**
     * Replaces {@code System.out} and {@code System.err} with capturing streams; {@link #close()} restores them.
     *
     * @param forwardStderr receives a copy of everything written to stderr, usually the original
     *                      {@code System.err}
     */
    public static TestOutputCapture install(TestLogWriter writer, OutputCaptureMode mode, PrintStream forwardStderr) {
        TestOutputCapture capture = new TestOutputCapture(writer, mode, forwardStderr, System.out, System.err);
        System.setOut(capture.out);
        System.setErr(capture.err);
        return capture;
    }

    /** Creates a capture without touching {@code System.out}/{@code System.err}; print via {@link #out()}. */
    static TestOutputCapture create(TestLogWriter writer, OutputCaptureMode mode, PrintStream forwardStderr) {
        return new TestOutputCapture(writer, mode, forwardStderr, null, null);
    }

    /** The capturing stdout stream. */
    PrintStream out() {
        return out;
    }

    /** The capturing stderr stream. */
    PrintStream err() {
        return err;
    }

    @Override
    public void testStarted(String uniqueId, String className, String displayName) {
        Slot test;
        Slot classSlot;
        lock.writeLock().lock();
        try {
            if (closed) {
                return;
            }
            Slot previous = tests.remove(uniqueId);
            if (previous != null) {
                finishSlot(previous);
                writer.finish(previous.entry, false);
            }
            test = new Slot(writer.open(EntryKind.TEST, uniqueId, className, displayName), className, newCollector());
            tests.put(uniqueId, test);
            classSlot = classes.get(className);
        } finally {
            lock.writeLock().unlock();
        }
        boundTest.set(test);
        if (classSlot != null) {
            boundClass.set(classSlot);
        } else {
            boundClass.remove();
        }
    }

    @Override
    public void classStarted(String className) {
        Slot classSlot;
        lock.writeLock().lock();
        try {
            if (closed) {
                return;
            }
            Slot previous = classes.remove(className);
            if (previous != null) {
                finishSlot(previous);
                writer.finish(previous.entry, false);
            }
            classSlot = new Slot(writer.open(EntryKind.CLASS, className, className, className), className,
                    newCollector());
            classes.put(className, classSlot);
        } finally {
            lock.writeLock().unlock();
        }
        boundTest.remove();
        boundClass.set(classSlot);
    }

    @Override
    public FailureOutput testFinished(String uniqueId, boolean failed) {
        return finish(tests, boundTest, uniqueId, failed);
    }

    @Override
    public FailureOutput classFinished(String className, boolean failed) {
        return finish(classes, boundClass, className, failed);
    }

    private FailureOutput finish(Map<String, Slot> slots, ThreadLocal<Slot> binding, String key, boolean failed) {
        Slot slot;
        Slot enclosing = null;
        FailureOutputCollector collector;
        lock.writeLock().lock();
        try {
            slot = slots.remove(key);
            collector = slot != null ? finishSlot(slot) : null;
            if (slot != null && slots == classes) {
                enclosing = enclosingClass(key);
            }
        } finally {
            lock.writeLock().unlock();
        }
        if (slot != null) {
            if (binding.get() == slot) {
                if (enclosing != null) {
                    binding.set(enclosing);
                } else {
                    binding.remove();
                }
            }
            // outside the lock: in FAILED mode this replays the entry's spool
            writer.finish(slot.entry, failed);
        }
        if (!failed) {
            return null;
        }
        if (collector == null) {
            return FailureOutput.of(TestOutputState.EMPTY);
        }
        return budget.claim(collector.toFailureOutput());
    }

    /** The innermost running class that {@code className} is nested in, or {@code null}; must hold the lock. */
    private Slot enclosingClass(String className) {
        for (int end = className.lastIndexOf('$'); end > 0; end = className.lastIndexOf('$', end - 1)) {
            Slot outer = classes.get(className.substring(0, end));
            if (outer != null && !outer.finished) {
                return outer;
            }
        }
        return null;
    }

    /** Marks the slot finished so no further write resolves to it; must hold the write lock. */
    private static FailureOutputCollector finishSlot(Slot slot) {
        slot.finished = true;
        FailureOutputCollector collector = slot.collector;
        slot.collector = null;
        return collector;
    }

    private static FailureOutputCollector newCollector() {
        return new FailureOutputCollector(FAILURE_HEAD_BYTES, FAILURE_TAIL_BYTES);
    }

    /**
     * Restores the original {@code System.out}/{@code System.err} (when installed), finishes all open entries
     * as passed and closes the log writer. Later writes to the capturing streams are dropped (stdout) or only
     * forwarded (stderr).
     */
    @Override
    public void close() throws IOException {
        List<Slot> open = new ArrayList<>();
        lock.writeLock().lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            open.addAll(tests.values());
            open.addAll(classes.values());
            open.add(partition);
            tests.clear();
            classes.clear();
            open.forEach(TestOutputCapture::finishSlot);
        } finally {
            lock.writeLock().unlock();
        }
        restoreSystemStreams();
        boundTest.remove();
        boundClass.remove();
        try {
            for (Slot slot : open) {
                writer.finish(slot.entry, false);
            }
        } finally {
            writer.close();
        }
    }

    private void restoreSystemStreams() {
        if (originalOut != null) {
            System.setOut(originalOut);
        }
        if (originalErr != null) {
            System.setErr(originalErr);
        }
    }

    private void write(boolean stderr, byte[] b, int off, int len) {
        if (len == 0 || Boolean.TRUE.equals(inCapture.get())) {
            return;
        }
        inCapture.set(Boolean.TRUE);
        try {
            if (!closed) {
                capture(stderr, b, off, len);
            }
            if (stderr) {
                forward(b, off, len);
            }
        } finally {
            inCapture.remove();
        }
    }

    private void capture(boolean stderr, byte[] b, int off, int len) {
        lock.readLock().lock();
        try {
            if (closed) {
                return;
            }
            Slot slot = resolve();
            writer.write(slot.entry, stderr, b, off, len);
            FailureOutputCollector collector = slot.collector;
            if (collector != null) {
                collector.write(stderr, b, off, len);
            }
        } catch (RuntimeException ignored) {
            // never fail the printing code; this write is not captured
        } finally {
            lock.readLock().unlock();
        }
    }

    private void forward(byte[] b, int off, int len) {
        try {
            forwardStderr.write(b, off, len);
        } catch (RuntimeException ignored) {
            // never fail the printing code
        }
    }

    /** Must hold the read lock. */
    private Slot resolve() {
        Slot test = boundTest.get();
        if (test != null && !test.finished) {
            return test;
        }
        Slot classSlot = boundClass.get();
        if (classSlot != null && !classSlot.finished) {
            Slot onlyTest = onlyRunningTestOf(classSlot.className);
            return onlyTest != null ? onlyTest : classSlot;
        }
        if (tests.size() == 1) {
            return tests.values().iterator().next();
        }
        return partition;
    }

    /**
     * The only running test of {@code className} or of a class nested in it, or {@code null} if none or several run.
     * Must hold the read lock.
     */
    private Slot onlyRunningTestOf(String className) {
        Slot found = null;
        for (Slot test : tests.values()) {
            String testClass = test.className;
            if (testClass.equals(className) || testClass.length() > className.length()
                    && testClass.startsWith(className) && testClass.charAt(className.length()) == '$') {
                if (found != null) {
                    return null;
                }
                found = test;
            }
        }
        return found;
    }

    /** One log entry; {@code finished} and {@code collector} change only under the write lock. */
    private static final class Slot {
        private final int entry;
        /** Class of the test or class entry; empty for the partition. */
        private final String className;
        private FailureOutputCollector collector;
        private boolean finished;

        private Slot(int entry, String className, FailureOutputCollector collector) {
            this.entry = entry;
            this.className = className == null ? "" : className;
            this.collector = collector;
        }
    }

    private final class CaptureStream extends OutputStream {
        private final boolean stderr;

        private CaptureStream(boolean stderr) {
            this.stderr = stderr;
        }

        @Override
        public void write(int b) {
            TestOutputCapture.this.write(stderr, new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            Objects.checkFromIndexSize(off, len, b.length);
            TestOutputCapture.this.write(stderr, b, off, len);
        }
    }
}
