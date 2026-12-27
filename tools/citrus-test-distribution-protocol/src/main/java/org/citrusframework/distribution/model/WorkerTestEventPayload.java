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

import com.fasterxml.jackson.annotation.JsonInclude;

public record WorkerTestEventPayload(
        String partitionId,
        String sessionId,
        int attempt,
        String workUnitKey,
        String className,
        String testName,
        TestOutcomeStatus status,
        long durationMs,
        String errorMessage,
        String stackTrace,
        List<String> endpoints,
        String uniqueId,
        @JsonInclude(JsonInclude.Include.NON_NULL) TestFailureKind failureKind,
        @JsonInclude(JsonInclude.Include.NON_NULL) FailureOutput output,
        @JsonInclude(JsonInclude.Include.NON_DEFAULT) int rerun
) {

    /** Event of a test's first run. {@code rerun} counts how often the build has repeated the test after a failure. */
    public WorkerTestEventPayload(
            String partitionId,
            String sessionId,
            int attempt,
            String workUnitKey,
            String className,
            String testName,
            TestOutcomeStatus status,
            long durationMs,
            String errorMessage,
            String stackTrace,
            List<String> endpoints,
            String uniqueId,
            TestFailureKind failureKind,
            FailureOutput output) {
        this(partitionId, sessionId, attempt, workUnitKey, className, testName, status, durationMs, errorMessage,
                stackTrace, endpoints, uniqueId, failureKind, output, 0);
    }

    /** Event that carries no failure kind or captured output. */
    public WorkerTestEventPayload(
            String partitionId,
            String sessionId,
            int attempt,
            String workUnitKey,
            String className,
            String testName,
            TestOutcomeStatus status,
            long durationMs,
            String errorMessage,
            String stackTrace,
            List<String> endpoints,
            String uniqueId) {
        this(partitionId, sessionId, attempt, workUnitKey, className, testName, status, durationMs, errorMessage,
                stackTrace, endpoints, uniqueId, null, null);
    }

    /** Copy of this event without the captured output; every other component is unchanged. */
    public WorkerTestEventPayload withoutOutput() {
        return new WorkerTestEventPayload(partitionId, sessionId, attempt, workUnitKey, className, testName, status,
                durationMs, errorMessage, stackTrace, endpoints, uniqueId, failureKind, null, rerun);
    }

    /** Copy of this event for the given rerun; every other component is unchanged. */
    public WorkerTestEventPayload withRerun(int rerun) {
        return new WorkerTestEventPayload(partitionId, sessionId, attempt, workUnitKey, className, testName, status,
                durationMs, errorMessage, stackTrace, endpoints, uniqueId, failureKind, output, rerun);
    }

    /** Event from a worker that does not report the JUnit unique id. */
    public WorkerTestEventPayload(
            String partitionId,
            String sessionId,
            int attempt,
            String workUnitKey,
            String className,
            String testName,
            TestOutcomeStatus status,
            long durationMs,
            String errorMessage,
            String stackTrace,
            List<String> endpoints) {
        this(partitionId, sessionId, attempt, workUnitKey, className, testName, status, durationMs, errorMessage,
                stackTrace, endpoints, null);
    }
}
