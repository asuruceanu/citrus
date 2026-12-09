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

import java.util.concurrent.TimeUnit;

import org.citrusframework.distribution.model.PartitionTiming;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WorkerAttemptTimingTest {

    @Test
    void combinesContainerAndChildDurationsWithoutCountingStagedFilesAsCoordinatorDownloads() {
        var timing = new WorkerAttemptTiming();
        timing.inputs.beginPreparation();
        timing.inputs.cacheHits(3);
        timing.inputs.finishPreparation();
        long prepMs = timing.inputs.preparationMs();
        timing.hostedReady(System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(20));
        timing.hostedFinished(new PartitionTiming(0L, 0L, 0L, 10L, 7L, 5L, 8L, 14L, 22L, 9L, 0L, false));

        var result = timing.snapshot();
        assertThat(result.preparationMs()).isEqualTo(prepMs + 7);
        assertThat(result.executorStartupMs()).isGreaterThanOrEqualTo(25);
        assertThat(result.reusedJvm()).isFalse();
        assertThat(result.cacheHits()).isEqualTo(3);
        assertThat(result.downloads()).isZero();
        assertThat(result.downloadBytes()).isZero();
        assertThat(result.junitStartupMs()).isEqualTo(8);
        assertThat(result.executionMs()).isEqualTo(14);
        assertThat(result.testSumMs()).isEqualTo(22);
        assertThat(result.reportingMs()).isGreaterThanOrEqualTo(9);
        assertThat(result.overlapMs()).isZero();
    }

    @Test
    void keepsMeasuredInputCountsWhenTheChildDoesNotSupplyTiming() {
        var timing = new WorkerAttemptTiming();
        timing.inputs.beginPreparation();
        timing.inputs.finishPreparation();
        timing.hostedFinished(null);

        var result = timing.snapshot();
        assertThat(result.cacheHits()).isZero();
        assertThat(result.downloadBytes()).isZero();
        assertThat(result.executorStartupMs()).isNull();
        assertThat(result.preparationMs()).isNull();
        assertThat(result.junitStartupMs()).isNull();
        assertThat(result.executionMs()).isNull();
        assertThat(result.testSumMs()).isNull();
        assertThat(result.reportingMs()).isNull();
        assertThat(result.overlapMs()).isNull();
    }
}
