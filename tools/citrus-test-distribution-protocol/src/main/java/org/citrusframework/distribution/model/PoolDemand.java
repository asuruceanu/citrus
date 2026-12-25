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
 * How many workers an independently managed pool needs right now, for an autoscaler to read.
 *
 * @param waitingPartitions partitions waiting for a worker that count for this pool
 * @param runningPartitions partitions running on the pool's workers, including workers that are draining
 * @param connectedWorkers  connected workers that are not draining
 * @param busyWorkers       connected workers that run at least one partition and are not draining
 * @param slotsPerWorker    the pool's slot setting, or 1 when it leaves the number to the worker
 * @param wantedWorkers     the worker count to scale to, always between {@code minWorkers} and {@code maxWorkers}
 */
public record PoolDemand(
        String poolId,
        int waitingPartitions,
        int runningPartitions,
        int connectedWorkers,
        int busyWorkers,
        int slotsPerWorker,
        int wantedWorkers,
        int minWorkers,
        int maxWorkers
) {
}
