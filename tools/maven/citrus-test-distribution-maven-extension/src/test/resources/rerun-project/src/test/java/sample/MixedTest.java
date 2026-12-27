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

package sample;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The rerun asks for some tests of the class only. */
class MixedTest {
    @Test
    void stable() throws Exception {
        Runs.failFirst(0, "stable");
    }

    @Test
    void flaky() throws Exception {
        Runs.failFirst(1, "flaky");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void parameterized(int failures) throws Exception {
        Runs.failFirst(failures, "parameterized-" + failures);
    }

    @Nested
    class Inner {
        @Test
        void nested() throws Exception {
            Runs.failFirst(1, "nested");
        }
    }
}
