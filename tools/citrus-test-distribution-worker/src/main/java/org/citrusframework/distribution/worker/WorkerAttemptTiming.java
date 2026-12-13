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

/** Measurements owned by a single assignment on the worker's partition executor thread. */
final class WorkerAttemptTiming {
    final WorkerInputMetrics inputs = new WorkerInputMetrics();
    private Boolean reusedJvm;
    private long launchStart;
    private Long startupMs;
    private PartitionJUnitLauncher.JUnitMeasurements junit;
    private long reportingStart;
    private boolean hosted;
    private PartitionTiming child;

    void reuseJvm() {
        reusedJvm = true;
        startupMs = 0L;
    }

    void launching() {
        reusedJvm = false;
        launchStart = System.nanoTime();
    }

    void ready() {
        startupMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - launchStart);
    }

    void junitFinished(PartitionJUnitLauncher.JUnitMeasurements measurements) {
        reportingStart = System.nanoTime();
        junit = measurements;
    }

    void hostedReady(long launchStartNanos) {
        hosted = true;
        reusedJvm = false;
        startupMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - launchStartNanos);
    }

    void hostedFinished(PartitionTiming inner) {
        hosted = true;
        reusedJvm = false;
        child = inner;
        reportingStart = System.nanoTime();
    }

    private static Long sum(Long host, Long inner) {
        return host == null || inner == null ? null : host + inner;
    }

    PartitionTiming snapshot() {
        if (hosted) {
            // Only the host talks to the coordinator. The container copies its inputs off a local mount.
            return new PartitionTiming(inputs.downloadMs(), inputs.downloadedBytes(), inputs.downloads(), inputs.cacheHits(),
                    child == null ? null : sum(inputs.preparationMs(), child.preparationMs()),
                    child == null ? null : sum(startupMs, child.executorStartupMs()),
                    child == null ? null : child.junitStartupMs(), child == null ? null : child.executionMs(),
                    child == null ? null : child.testSumMs(), child == null ? null : sum(
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - reportingStart), child.reportingMs()),
                    child == null ? null : sum(inputs.overlapMs(), child.overlapMs()), reusedJvm);
        }
        Long reportingMs = null;
        if (junit != null && junit.reportingMs() != null) {
            reportingMs = junit.reportingMs() + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - reportingStart);
        }
        return new PartitionTiming(inputs.downloadMs(), inputs.downloadedBytes(), inputs.downloads(), inputs.cacheHits(),
                inputs.preparationMs(), startupMs, junit == null ? null : junit.startupMs(),
                junit == null ? null : junit.executionMs(), junit == null ? null : junit.testSumMs(),
                reportingMs, inputs.overlapMs(), reusedJvm);
    }
}
