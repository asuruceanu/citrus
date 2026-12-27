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

import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/** One test never passes, the tests beside it do. */
class BrokenFactoryTest {
    @TestFactory
    Stream<DynamicTest> tests() {
        return Stream.of("made-a", "made-b", "made-broken", "made-c", "made-d").map(name -> DynamicTest.dynamicTest(name,
                () -> Runs.failFirst(name.equals("made-broken") ? Integer.MAX_VALUE : 0, name)));
    }
}
