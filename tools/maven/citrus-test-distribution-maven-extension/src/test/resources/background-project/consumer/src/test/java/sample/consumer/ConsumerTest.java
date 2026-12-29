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

package sample.consumer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Fails with {@code -Dsample.fail=both}, like the unit test of library. With {@code sample.runs} it leaves a marker
 * file in that folder.
 */
class ConsumerTest {

    @Test
    void greetsTwice() throws IOException {
        System.out.println("The unit test of consumer runs");
        leaveMarker();
        assertNotEquals("both", System.getProperty("sample.fail"));
        assertEquals("Hello, you! Hello, you!", Consumer.greetTwice("you"));
    }

    /** Says where this run happens: the role, which is only set on workers, and the test JVM. */
    private static void leaveMarker() throws IOException {
        String runs = System.getProperty("sample.runs");
        if (runs != null) {
            Files.writeString(Path.of(runs, "ConsumerTest"), System.getProperty("citrus.test.distribution.role", "build")
                    + "\n" + ProcessHandle.current().pid() + "\n");
        }
    }
}
