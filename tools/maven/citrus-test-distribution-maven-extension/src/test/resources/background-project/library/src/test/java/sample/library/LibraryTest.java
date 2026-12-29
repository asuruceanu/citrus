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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The properties {@code sample.handshake} and {@code sample.fail} choose how this test behaves. */
class LibraryTest {

    @Test
    void greets() throws Exception {
        System.out.println("The unit test of library runs");
        switch (System.getProperty("sample.handshake", "")) {
            case "true" -> awaitFromConsumer("consumer-1.jar");
            // The integration tests come after the unit tests.
            case "tests" -> awaitFromConsumer("failsafe-reports/failsafe-summary.xml");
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

    /** Maven builds consumer after library, so its files appear only when Maven does not wait for this test. */
    private static void awaitFromConsumer(String name) throws InterruptedException {
        Path file = Path.of(System.getProperty("basedir")).resolveSibling("consumer").resolve("target").resolve(name);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!Files.exists(file) && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertTrue(Files.exists(file), "Maven built consumer while this test ran");
    }
}
