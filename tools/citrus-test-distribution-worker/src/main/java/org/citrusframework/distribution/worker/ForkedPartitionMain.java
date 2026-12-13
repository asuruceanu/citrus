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

package org.citrusframework.distribution.worker;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.Writer;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.citrusframework.distribution.config.DistributionSettings.OutputCaptureMode;
import org.citrusframework.distribution.config.ForkedJvmOptions;
import org.citrusframework.distribution.logs.TestLogWriter;
import org.citrusframework.distribution.logs.TestOutputCapture;
import org.citrusframework.distribution.logs.TestOutputHooks;
import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.TestOutputState;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.workspace.WorkspaceLease;
import org.junit.platform.engine.CancellationToken;

/**
 * Entry point of a forked partition JVM started by {@link ForkedPartitionRunner}.
 * <p>
 * Usage: {@code ForkedPartitionMain <assignment.bin> <port>}. Connects to the worker on the loopback port,
 * prepares its capture and system properties, authenticates with {@code HELLO <token>}, then runs the work units with
 * {@link PartitionJUnitLauncher} streaming {@code EVENT <json>} lines, sends {@code RESULT <json>} and exits.
 * The working directory is the partition workspace, set by the parent.
 * <p>
 * Unless output capture is {@code NONE}, {@code System.out} and {@code System.err} are captured per test into the
 * gzip log {@link ForkRequest#testLogFile()} (stderr is still copied to the real stderr, so the parent's crash
 * diagnostics keep seeing it). The log is flushed after every finished test and once a second, so a JVM that dies
 * leaves a readable partial log, and closed before the result is sent.
 */
public final class ForkedPartitionMain {

    /** What the parent asks the child to run. */
    public record ForkRequest(String partitionId, String sessionId, int attempt, String authToken,
                              Map<String, String> systemProperties, List<WorkUnitSpec> workUnits,
                              String testLogFile, String outputCapture) {

        public ForkRequest(String partitionId, String sessionId, int attempt, String authToken,
                           Map<String, String> systemProperties, List<WorkUnitSpec> workUnits) {
            this(partitionId, sessionId, attempt, authToken, systemProperties, workUnits, null, null);
        }
    }

    /** Final line sent by the child. */
    public record ForkedExecutionSummary(boolean success, String errorMessage, int eventCount,
                                         PartitionJUnitLauncher.JUnitMeasurements timing) {
    }

    static final int LAUNCH_ACK = 1;
    static final String HELLO = "HELLO ";
    static final String EVENT = "EVENT ";
    static final String RESULT = "RESULT ";

    private static final long LOG_FLUSH_INTERVAL_MS = 1_000L;

    /** Set before this JVM closes the socket itself, so the parent watch does not mistake that for a lost parent. */
    private static volatile boolean finishing;

    private ForkedPartitionMain() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 2) {
            System.err.println("Usage: ForkedPartitionMain <assignment.bin> <port>");
            System.exit(2);
        }
        // Runs on every exit, including System.exit from a test: processes started by tests must not outlive us.
        Runtime.getRuntime().addShutdownHook(new Thread(ForkedPartitionMain::destroyDescendants, "citrus-dist-child-cleanup"));
        ForkRequest request = ForkAssignmentFile.read(Path.of(args[0]));
        int exitCode = 0;
        ChildCapture capture = null;
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), Integer.parseInt(args[1]));
             Writer out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {
            try {
                applySystemProperties(request.systemProperties());
                capture = ChildCapture.start(request);

                send(out, HELLO + request.authToken());
                if (socket.getInputStream().read() != LAUNCH_ACK) {
                    throw new IOException("Worker disconnected before starting JUnit");
                }
                haltWhenParentDisappears(socket);
                AtomicInteger events = new AtomicInteger();
                PartitionJUnitLauncher.ExecutionSummary summary = PartitionJUnitLauncher.executeWorkUnits(
                        request.partitionId(), request.sessionId(), request.attempt(), request.workUnits(),
                        ClassLoader.getSystemClassLoader(), CancellationToken.create(), event -> {
                            events.incrementAndGet();
                            sendQuietly(out, EVENT + ForkEventJson.event(event));
                        }, capture.hooks());
                long cleanupStart = System.nanoTime();
                // Complete the log before the result: the parent reads it once this JVM has exited.
                capture.close();
                // The parent may close its end as soon as it reads the result.
                finishing = true;
                var timing = summary.timing();
                if (timing.reportingMs() != null) {
                    timing = new PartitionJUnitLauncher.JUnitMeasurements(timing.startupMs(), timing.executionMs(),
                            timing.testSumMs(), timing.reportingMs() + TimeUnit.NANOSECONDS
                                    .toMillis(System.nanoTime() - cleanupStart));
                }
                send(out, RESULT + ForkEventJson.result(
                        new ForkedExecutionSummary(summary.success(), summary.errorMessage(), events.get(), timing)));
            } finally {
                // Before the socket closes on either path: from here on, System.exit and its hooks do the cleanup.
                finishing = true;
            }
        } catch (Throwable t) {
            if (capture != null) {
                capture.close();
            }
            t.printStackTrace();
            exitCode = 1;
        }
        // Exit explicitly: threads left behind by tests must not keep the partition JVM alive.
        System.exit(exitCode);
    }

    /**
     * After its startup acknowledgment the parent never writes to the socket. End of stream means the worker
     * went away, so the child stops execution.
     */
    private static void haltWhenParentDisappears(Socket socket) {
        Thread watcher = new Thread(() -> {
            try {
                while (socket.getInputStream().read() != -1) {
                    // Only end of stream signals worker loss.
                }
            } catch (IOException ignored) {
                // Closed or reset: treat like end of stream.
            }
            if (finishing) {
                return;
            }
            destroyDescendants();
            Runtime.getRuntime().halt(3);
        }, "citrus-dist-child-parent-watch");
        watcher.setDaemon(true);
        watcher.start();
    }

    /**
     * Terminates every process this JVM started, directly or indirectly: gracefully first, then forcibly.
     */
    static void destroyDescendants() {
        List<ProcessHandle> descendants = ProcessHandle.current().descendants().toList();
        descendants.forEach(ProcessHandle::destroy);
        long deadline = System.currentTimeMillis() + 2_000L;
        for (ProcessHandle handle : descendants) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining > 0) {
                try {
                    handle.onExit().get(remaining, TimeUnit.MILLISECONDS);
                } catch (Exception ignored) {
                    // Escalate below.
                }
            }
        }
        descendants.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
    }

    /**
     * Applies the partition's (already expanded) system properties, leaving JVM-owned {@code java.*}, {@code os.*}
     * and {@code user.dir*} properties alone.
     */
    static void applySystemProperties(Map<String, String> properties) {
        System.clearProperty(WorkspaceLease.TICKET_PROPERTY);
        if (properties == null) {
            return;
        }
        properties.forEach((key, value) -> {
            if (key == null || key.startsWith("java.") || key.startsWith("os.") || key.startsWith("user.dir")) {
                return;
            }
            if (ForkedJvmOptions.ASSERTIONS_PROPERTY.equals(key)) {
                ClassLoader.getSystemClassLoader().setDefaultAssertionStatus(Boolean.parseBoolean(value));
            } else if (value == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, value);
            }
        });
    }

    /**
     * Output capture of this JVM: the hooks the launcher reports tests to, and the capture (if any) behind them.
     * Nothing here ever fails the partition: a log that cannot be written is reported on stderr and dropped.
     */
    static final class ChildCapture {
        private final TestOutputHooks hooks;
        private final TestOutputCapture capture;
        private final LogFlusher flusher;

        private ChildCapture(TestOutputHooks hooks, TestOutputCapture capture, LogFlusher flusher) {
            this.hooks = hooks;
            this.capture = capture;
            this.flusher = flusher;
        }

        static ChildCapture start(ForkRequest request) {
            // Nothing before TestOutputCapture.install may start a logging framework: its console appender would
            // keep the original System.out and every logged line would bypass the capture. So no DistributionSettings
            // here, whose static logger starts SLF4J.
            OutputCaptureMode mode = OutputCaptureMode.ALL;
            try {
                mode = OutputCaptureMode.parse(request.outputCapture());
            } catch (IllegalArgumentException e) {
                System.err.println("Citrus test distribution: " + e.getMessage() + "; capturing all test output");
            }
            if (mode == OutputCaptureMode.NONE) {
                return new ChildCapture(PartitionJUnitLauncher.uncapturedOutput(TestOutputState.DISABLED), null, null);
            }
            if (request.testLogFile() == null || request.testLogFile().isBlank()) {
                System.err.println("Citrus test distribution: test output is not captured: the worker gave no log file");
                return notCaptured();
            }
            PrintStream stderr = System.err;
            try {
                TestLogWriter writer = new TestLogWriter(Path.of(request.testLogFile()), mode,
                        TestLogWriter.PER_ENTRY_CAP, TestLogWriter.BATCH_CAP);
                TestOutputCapture capture = TestOutputCapture.install(writer, mode, stderr);
                LogFlusher flusher = new LogFlusher(writer);
                flusher.start();
                ChildCapture child = new ChildCapture(flushing(capture, writer), capture, flusher);
                // A test calling System.exit still leaves a complete log.
                Runtime.getRuntime().addShutdownHook(new Thread(child::close, "citrus-dist-child-log-close"));
                return child;
            } catch (IOException | RuntimeException e) {
                stderr.println("Citrus test distribution: test output is not captured: " + e);
                return notCaptured();
            }
        }

        /**
         * No capture although one was asked for (the log cannot be opened): failed tests report no output. DISABLED
         * stays reserved for capture mode NONE, which the build chose.
         */
        private static ChildCapture notCaptured() {
            return new ChildCapture(PartitionJUnitLauncher.uncapturedOutput(TestOutputState.EMPTY), null, null);
        }

        /** Flushes the log after every finished test or class, so a crash keeps every completed entry. */
        private static TestOutputHooks flushing(TestOutputCapture capture, TestLogWriter writer) {
            return new TestOutputHooks() {
                @Override
                public void testStarted(String uniqueId, String className, String displayName) {
                    capture.testStarted(uniqueId, className, displayName);
                }

                @Override
                public void classStarted(String className) {
                    capture.classStarted(className);
                }

                @Override
                public FailureOutput testFinished(String uniqueId, boolean failed) {
                    try {
                        return capture.testFinished(uniqueId, failed);
                    } finally {
                        writer.flush();
                    }
                }

                @Override
                public FailureOutput classFinished(String className, boolean failed) {
                    try {
                        return capture.classFinished(className, failed);
                    } finally {
                        writer.flush();
                    }
                }
            };
        }

        TestOutputHooks hooks() {
            return hooks;
        }

        /**
         * Stops the flusher, then restores {@code System.out}/{@code System.err} and completes the log. Idempotent.
         * The flusher is never interrupted: an interrupt during a file write could close the log's channel.
         */
        void close() {
            if (flusher != null) {
                flusher.shutdown();
            }
            if (capture == null) {
                return;
            }
            try {
                capture.close();
            } catch (IOException | RuntimeException e) {
                System.err.println("Citrus test distribution: test output log dropped: " + e);
            }
        }
    }

    /** Flushes the log once a second until {@link #shutdown()}; stopped by a flag and unpark, never by interrupt. */
    private static final class LogFlusher extends Thread {
        private final TestLogWriter writer;
        private volatile boolean stopped;

        private LogFlusher(TestLogWriter writer) {
            super("citrus-dist-child-log-flush");
            this.writer = writer;
            setDaemon(true);
        }

        @Override
        public void run() {
            while (!stopped) {
                // Someone else's interrupt must not turn the park into a busy loop.
                Thread.interrupted();
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(LOG_FLUSH_INTERVAL_MS));
                if (!stopped) {
                    writer.flush();
                }
            }
        }

        void shutdown() {
            stopped = true;
            LockSupport.unpark(this);
            if (this == Thread.currentThread()) {
                return;
            }
            try {
                join(5_000L);
            } catch (InterruptedException e) {
                // Closing goes on: writes after close are no-ops, and the log's files ignore interrupts.
                Thread.currentThread().interrupt();
            }
        }
    }

    private static synchronized void send(Writer out, String line) throws IOException {
        out.write(line);
        out.write('\n');
        out.flush();
    }

    private static void sendQuietly(Writer out, String line) {
        try {
            send(out, line);
        } catch (IOException e) {
            throw new IllegalStateException("Lost connection to the worker", e);
        }
    }
}
