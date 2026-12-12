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
 * Durations in milliseconds measured within a worker process or its executor. A null value means that
 * the corresponding boundary was unavailable. Transfer counts describe coordinator blob requests by this
 * attempt, including retries. The first-start to last-finish span and the sum of individual test durations
 * are independent measurements. Only the span contributes to elapsed time.
 */
public record PartitionTiming(
        Long downloadMs,
        Long downloadBytes,
        Long downloads,
        Long cacheHits,
        Long preparationMs,
        Long executorStartupMs,
        Long junitStartupMs,
        Long executionMs,
        Long testSumMs,
        Long reportingMs,
        Long overlapMs,
        Boolean reusedJvm
) {
}
