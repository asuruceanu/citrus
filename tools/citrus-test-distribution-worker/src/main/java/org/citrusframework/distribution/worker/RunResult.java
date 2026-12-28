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
package org.citrusframework.distribution.worker;

/**
 * The runner's result message. {@code success} is {@code false} only when the run itself failed; failing tests are
 * reported as events.
 */
record RunResult(boolean success, String errorMessage, int eventCount, Timing timing) {

    /** Durations only: the two processes never exchange absolute clock readings. */
    record Timing(Long startupMs, Long executionMs, Long testSumMs, Long reportingMs) {
    }
}
