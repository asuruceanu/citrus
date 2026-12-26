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
 * One recorded attempt of a test, with the build session that produced it. {@code rerun} counts how often that build had
 * repeated the test after a failure.
 */
public record TestHistoryRun(
        String sessionId,
        String gitBranch,
        String gitCommit,
        String moduleName,
        String workerId,
        TestOutcomeStatus status,
        long durationMs,
        int attempt,
        boolean flaky,
        long recordedAt,
        int rerun
) {
}
