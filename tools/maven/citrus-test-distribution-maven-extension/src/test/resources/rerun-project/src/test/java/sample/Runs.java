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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Counts how often a test really ran, in a directory shared by the build and its workers. */
final class Runs {

    private Runs() {
    }

    /** Records one run of {@code test} and fails it unless it already ran {@code failures} times. */
    static void failFirst(int failures, String test) throws IOException {
        Path log = Path.of(System.getProperty("sample.runs")).resolve(test);
        Files.writeString(log, System.getProperty("citrus.test.distribution.role", "build") + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        int run = Files.readAllLines(log).size();
        if (run <= failures) {
            throw new AssertionError(test + " failed on run " + run);
        }
    }
}
