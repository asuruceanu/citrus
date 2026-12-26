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

import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicContainer;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/** Tests that only exist once the factory runs, single ones and a group. */
class FactoryTest {
    @TestFactory
    Stream<DynamicNode> tests() {
        return Stream.concat(
                IntStream.range(0, 8).mapToObj(i -> test("made-" + i, 0)),
                Stream.of(test("made-flaky", 1),
                        DynamicContainer.dynamicContainer("group", Stream.of(test("group-a", 0), test("group-flaky", 1)))));
    }

    private static DynamicTest test(String name, int failures) {
        return DynamicTest.dynamicTest(name, () -> Runs.failFirst(failures, name));
    }
}
