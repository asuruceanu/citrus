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

import java.nio.file.Path;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.fail;

/** One test for each outcome. The log tells which test runner and which worker process ran it. */
class OutcomesTest {
    @Test
    void passes() throws Exception {
        Class<?> runner = Class.forName("org.citrusframework.distribution.runner.TestRunnerMain");
        System.out.println("Test runner: "
                + Path.of(runner.getProtectionDomain().getCodeSource().getLocation().toURI()));
        System.out.println("Parent process: " + ProcessHandle.current().parent().orElseThrow().pid());
    }

    @Test
    void fails() {
        fail("fails on purpose");
    }

    @Test
    @Disabled("skipped on purpose")
    void skipped() {
    }
}
