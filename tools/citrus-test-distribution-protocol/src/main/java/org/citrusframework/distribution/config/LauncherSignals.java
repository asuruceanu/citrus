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

package org.citrusframework.distribution.config;

import java.util.concurrent.atomic.AtomicBoolean;

import sun.misc.Signal;
import sun.misc.SignalHandler;

/**
 * Lets the Test Distribution launchers stop gracefully on {@code SIGTERM}/{@code SIGINT} and still exit with their own
 * exit code.
 * <p>
 * By default the JVM answers these signals by starting shutdown, and once shutdown has started the exit status is
 * {@code 128 + signal} no matter what the launcher later passes to {@link System#exit(int)}. With the handlers
 * installed here the JVM does not start shutdown on the first signal; the launcher stops, returns from its run method
 * and {@code main} exits with the real code (e.g. {@code 0} after a drain).
 */
public final class LauncherSignals {

    private static final String[] SIGNALS = {"TERM", "INT"};

    private LauncherSignals() {
    }

    /**
     * Installs {@code TERM} and {@code INT} handlers. The first signal runs {@code action} and nothing else. A repeated
     * signal (e.g. a second Ctrl+C while the launcher is draining) falls back to the JVM default behaviour by calling
     * {@code System.exit(128 + signal number)}, which runs the registered shutdown hooks. The handlers stay installed
     * until replaced.
     *
     * @return {@code true} when both handlers are installed; {@code false} (and nothing installed) when a signal is not
     * supported on this platform or JVM
     */
    public static boolean onTermination(Runnable action) {
        AtomicBoolean signalled = new AtomicBoolean();
        SignalHandler handler = signal -> {
            if (signalled.compareAndSet(false, true)) {
                action.run();
            } else {
                System.exit(128 + signal.getNumber());
            }
        };

        SignalHandler[] previous = new SignalHandler[SIGNALS.length];
        int installed = 0;
        try {
            for (; installed < SIGNALS.length; installed++) {
                previous[installed] = Signal.handle(new Signal(SIGNALS[installed]), handler);
            }
            return true;
        } catch (IllegalArgumentException | UnsupportedOperationException | LinkageError e) {
            for (int i = 0; i < installed; i++) {
                restore(SIGNALS[i], previous[i]);
            }
            return false;
        }
    }

    private static void restore(String name, SignalHandler previous) {
        try {
            Signal.handle(new Signal(name), previous);
        } catch (IllegalArgumentException | UnsupportedOperationException | LinkageError ignored) {
            // nothing more to undo
        }
    }
}
