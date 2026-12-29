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
        if (Boolean.getBoolean("sample.handshake")) {
            awaitTheJarOfConsumer();
        }
        String fail = System.getProperty("sample.fail", "");
        if (fail.equals("crash")) {
            Runtime.getRuntime().halt(1);
        }
        if (fail.equals("hang")) {
            new CountDownLatch(1).await();
        }
        assertNotEquals("unit", fail);
        assertEquals("Hello, unit test", Library.greet("unit test"));
    }

    /** Maven builds that jar after library, so it appears only when Maven does not wait for this test. */
    private static void awaitTheJarOfConsumer() throws InterruptedException {
        Path jar = Path.of(System.getProperty("basedir")).resolveSibling("consumer").resolve("target/consumer-1.jar");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!Files.exists(jar) && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertTrue(Files.exists(jar), "Maven built consumer while this test ran");
    }
}
