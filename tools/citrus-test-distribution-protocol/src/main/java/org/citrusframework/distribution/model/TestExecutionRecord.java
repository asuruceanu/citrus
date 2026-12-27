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

import java.util.List;

public record TestExecutionRecord(
        String id,
        String sessionId,
        String partitionId,
        String workerId,
        String workUnitKey,
        String className,
        String testName,
        TestOutcomeStatus status,
        long durationMs,
        int attempt,
        boolean flaky,
        String errorMessage,
        String stackTrace,
        List<String> endpoints,
        long recordedAt,
        String uniqueId,
        int rerun
) {

    /** Execution in the first run of a test. {@code rerun} counts how often the build has repeated it after a failure. */
    public TestExecutionRecord(String id, String sessionId, String partitionId, String workerId, String workUnitKey,
                               String className, String testName, TestOutcomeStatus status, long durationMs,
                               int attempt, boolean flaky, String errorMessage, String stackTrace,
                               List<String> endpoints, long recordedAt, String uniqueId) {
        this(id, sessionId, partitionId, workerId, workUnitKey, className, testName, status, durationMs, attempt, flaky,
                errorMessage, stackTrace, endpoints, recordedAt, uniqueId, 0);
    }

    /** Execution without a JUnit unique id (reported by older workers and launchers). */
    public TestExecutionRecord(String id, String sessionId, String partitionId, String workerId, String workUnitKey,
                               String className, String testName, TestOutcomeStatus status, long durationMs,
                               int attempt, boolean flaky, String errorMessage, String stackTrace,
                               List<String> endpoints, long recordedAt) {
        this(id, sessionId, partitionId, workerId, workUnitKey, className, testName, status, durationMs, attempt, flaky,
                errorMessage, stackTrace, endpoints, recordedAt, null);
    }
}
