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

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisabledOnOs(OS.WINDOWS)
class LauncherSignalsTest {

    @Test
    void shouldDrainOnInterruptAndExitOnTermination() throws Exception {
        assertSignalSequence("INT", "TERM", 143);
    }

    @Test
    void shouldDrainOnTerminationAndExitOnInterrupt() throws Exception {
        assertSignalSequence("TERM", "INT", 130);
    }

    private static void assertSignalSequence(String first, String second, int exitCode) throws Exception {
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Probe.class.getName()).start();
        try {
            var output = child.inputReader();
            assertTimeoutPreemptively(Duration.ofSeconds(15), () -> {
                assertEquals("ready", output.readLine());
                sendSignal(child, first);
                assertEquals("draining", output.readLine());
                sendSignal(child, second);
                assertTrue(child.waitFor(5, TimeUnit.SECONDS));
                assertEquals(exitCode, child.exitValue());
            });
        } finally {
            child.destroyForcibly();
        }
    }

    private static void sendSignal(Process child, String signal) throws Exception {
        assertEquals(0, new ProcessBuilder("kill", "-" + signal, Long.toString(child.pid())).start().waitFor());
    }

    public static class Probe {
        public static void main(String[] args) throws InterruptedException {
            if (!LauncherSignals.onTermination(() -> System.out.println("draining"))) {
                throw new IllegalStateException("Could not install signal handlers");
            }
            System.out.println("ready");
            new CountDownLatch(1).await();
        }
    }
}
