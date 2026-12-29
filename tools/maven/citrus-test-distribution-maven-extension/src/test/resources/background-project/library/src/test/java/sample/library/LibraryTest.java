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

package sample.library;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The properties {@code sample.handshake} and {@code sample.fail} choose how this test behaves. With
 * {@code sample.runs} it leaves a marker file in that folder.
 */
class LibraryTest {

    @Test
    void greets() throws Exception {
        System.out.println("The unit test of library runs");
        leaveMarker();
        switch (System.getProperty("sample.handshake", "")) {
            case "true" -> await(consumerTarget("consumer-1.jar"));
            // The integration tests come after the unit tests.
            case "tests" -> await(consumerTarget("failsafe-reports/failsafe-summary.xml"));
            // The marker of ConsumerTest, which also a test on a worker can see.
            case "runs" -> await(Path.of(System.getProperty("sample.runs"), "ConsumerTest"));
            default -> { }
        }
        String fail = System.getProperty("sample.fail", "");
        if (fail.equals("crash")) {
            Runtime.getRuntime().halt(1);
        }
        if (fail.equals("hang")) {
            new CountDownLatch(1).await();
        }
        assertNotEquals("unit", fail);
        assertNotEquals("both", fail);
        assertEquals("Hello, unit test", Library.greet("unit test"));
    }

    /** Says where this run happens: the role, which is only set on workers, and the test JVM. */
    private static void leaveMarker() throws IOException {
        String runs = System.getProperty("sample.runs");
        if (runs != null) {
            Files.writeString(Path.of(runs, "LibraryTest"), System.getProperty("citrus.test.distribution.role", "build")
                    + "\n" + ProcessHandle.current().pid() + "\n");
        }
    }

    private static Path consumerTarget(String name) {
        return Path.of(System.getProperty("basedir")).resolveSibling("consumer").resolve("target").resolve(name);
    }

    /** Maven builds consumer after library, so the file appears only when Maven does not wait for this test. */
    private static void await(Path file) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!Files.exists(file) && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertTrue(Files.exists(file), "Maven built consumer while this test ran");
    }
}
