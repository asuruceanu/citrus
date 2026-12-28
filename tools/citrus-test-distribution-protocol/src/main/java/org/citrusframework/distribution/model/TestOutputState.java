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


package org.citrusframework.distribution.model;

/**
 * Whether, and why not, a test's output was captured and saved.
 */
public enum TestOutputState {
    /** The output was captured; a failed test's trimmed copy is saved. */
    CAPTURED,
    /** The test printed nothing. */
    EMPTY,
    /** The batch's failure-output budget was used up; the output is only in the Surefire report. */
    BUDGET_EXCEEDED,
    /**
     * The test ran inside the worker's own process, where output was not captured. Workers no longer do that, so only
     * results recorded by an earlier version have this state.
     */
    NOT_CAPTURED_IN_WORKER,
    /** Output capture is turned off for the build. */
    DISABLED
}
