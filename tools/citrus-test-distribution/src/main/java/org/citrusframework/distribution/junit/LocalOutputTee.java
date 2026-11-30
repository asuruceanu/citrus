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

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.citrusframework.distribution.config.DistributionSettings.OutputCaptureMode;
import org.citrusframework.distribution.logs.FailureOutputBudget;
import org.citrusframework.distribution.logs.FailureOutputCollector;
import org.citrusframework.distribution.logs.TestOutputCapture;
import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.TestOutputState;

/**
 * Tees {@code System.out}/{@code System.err} while tests run on the build machine, so failed tests can carry their
 * trimmed output (first and last 32 KiB) in the result sent to the coordinator.
 *
 * <p>Everything written still reaches the streams that were installed when the tee was created (Surefire's capture
 * streams), unchanged and in order. Attribution is simplified compared to the remote capture: each thread that starts
 * a test is bound to it through an {@link InheritableThreadLocal} (so threads it spawns inherit the binding); a write
 * on a thread without a live binding goes to the one running test if exactly one is running, otherwise nowhere.
 * Capture errors are swallowed. Memory per running test is bounded by the collector (64 KiB plus bookkeeping).
 * Failed containers (for example a failing {@code @BeforeAll}) are not attributed; callers report an empty output.
 */
final class LocalOutputTee implements AutoCloseable {

    private final boolean enabled;
    private final PrintStream originalOut;
    private final PrintStream originalErr;
    private final PrintStream teeOut;
    private final PrintStream teeErr;
    private final Map<String, FailureOutputCollector> running = new ConcurrentHashMap<>();
    private final FailureOutputBudget budget = new FailureOutputBudget(TestOutputCapture.FAILURE_BUDGET_BYTES);
    private final InheritableThreadLocal<String> binding = new InheritableThreadLocal<>();

    private LocalOutputTee(boolean enabled) {
        this.enabled = enabled;
        this.originalOut = System.out;
        this.originalErr = System.err;
        if (enabled) {
            // Same charset as the replaced streams: their bytes are forwarded unchanged and decoded with it.
            this.teeOut = new PrintStream(new TeeStream(originalOut, false), true, originalOut.charset());
            this.teeErr = new PrintStream(new TeeStream(originalErr, true), true, originalErr.charset());
            System.setOut(teeOut);
            System.setErr(teeErr);
        } else {
            this.teeOut = null;
            this.teeErr = null;
        }
    }

    static LocalOutputTee install(OutputCaptureMode mode) {
        return new LocalOutputTee(mode != OutputCaptureMode.NONE);
    }

    /** Binds the calling thread to the test and starts collecting its output. */
    void testStarted(String uniqueId) {
        if (!enabled) {
            return;
        }
        running.put(uniqueId, new FailureOutputCollector(TestOutputCapture.FAILURE_HEAD_BYTES,
                TestOutputCapture.FAILURE_TAIL_BYTES, originalOut.charset(), originalErr.charset()));
        binding.set(uniqueId);
    }

    /**
     * Stops collecting. Returns the output of a failed test (charged to the run's budget), {@code DISABLED} for a
     * failed test when capture is off, and {@code null} for tests that did not fail.
     */
    FailureOutput testFinished(String uniqueId, boolean failed) {
        if (!enabled) {
            return failed ? FailureOutput.of(TestOutputState.DISABLED) : null;
        }
        FailureOutputCollector collector = running.remove(uniqueId);
        if (uniqueId.equals(binding.get())) {
            binding.remove();
        }
        if (!failed) {
            return null;
        }
        try {
            return collector == null ? FailureOutput.of(TestOutputState.EMPTY)
                    : budget.claim(collector.toFailureOutput());
        } catch (RuntimeException e) {
            return FailureOutput.of(TestOutputState.EMPTY);
        }
    }

    @Override
    public void close() {
        if (!enabled) {
            return;
        }
        if (System.out == teeOut) {
            System.setOut(originalOut);
        }
        if (System.err == teeErr) {
            System.setErr(originalErr);
        }
        running.clear();
    }

    private FailureOutputCollector current() {
        String id = binding.get();
        if (id != null) {
            FailureOutputCollector bound = running.get(id);
            if (bound != null) {
                return bound;
            }
        }
        if (running.size() == 1) {
            for (FailureOutputCollector only : running.values()) {
                return only;
            }
        }
        return null;
    }

    private final class TeeStream extends OutputStream {
        private final PrintStream target;
        private final boolean stderr;

        TeeStream(PrintStream target, boolean stderr) {
            this.target = target;
            this.stderr = stderr;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            target.write(b, off, len);
            try {
                FailureOutputCollector collector = current();
                if (collector != null) {
                    collector.write(stderr, b, off, len);
                }
            } catch (RuntimeException e) {
                // capturing must never break the test's own output
            }
        }

        @Override
        public void flush() {
            target.flush();
        }
    }
}
