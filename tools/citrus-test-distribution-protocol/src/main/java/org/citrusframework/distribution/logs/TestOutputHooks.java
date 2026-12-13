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

package org.citrusframework.distribution.logs;

import org.citrusframework.distribution.model.FailureOutput;

/**
 * Lifecycle callbacks that let output capture attribute what a test JVM prints to the running test or class.
 * Implementations must be thread-safe: tests may run in parallel.
 */
public interface TestOutputHooks {

    /** Hooks that capture nothing; both finish methods return {@code null}. */
    TestOutputHooks NONE = new TestOutputHooks() {
        @Override
        public void testStarted(String uniqueId, String className, String displayName) {
            // nothing to capture
        }

        @Override
        public void classStarted(String className) {
            // nothing to capture
        }

        @Override
        public FailureOutput testFinished(String uniqueId, boolean failed) {
            return null;
        }

        @Override
        public FailureOutput classFinished(String className, boolean failed) {
            return null;
        }
    };

    /** A test starts on the current thread; the thread and the threads it starts are bound to it. */
    void testStarted(String uniqueId, String className, String displayName);

    /** A test class starts on the current thread; the thread and the threads it starts are bound to it. */
    void classStarted(String className);

    /**
     * A test finished. Returns {@code null} when it passed, otherwise the trimmed copy of its output.
     */
    FailureOutput testFinished(String uniqueId, boolean failed);

    /**
     * A test class finished. Returns {@code null} when it passed, otherwise the trimmed copy of the output
     * printed outside its tests (for example in {@code @BeforeAll}).
     */
    FailureOutput classFinished(String className, boolean failed);
}
