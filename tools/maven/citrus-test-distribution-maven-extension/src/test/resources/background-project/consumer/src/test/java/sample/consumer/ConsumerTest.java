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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** Fails with {@code -Dsample.fail=both}, like the unit test of library. */
class ConsumerTest {

    @Test
    void greetsTwice() {
        System.out.println("The unit test of consumer runs");
        assertNotEquals("both", System.getProperty("sample.fail"));
        assertEquals("Hello, you! Hello, you!", Consumer.greetTwice("you"));
    }
}
