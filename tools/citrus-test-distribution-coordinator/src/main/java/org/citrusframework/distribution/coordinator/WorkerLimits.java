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

package org.citrusframework.distribution.coordinator;

/**
 * Smallest and largest worker count an independently managed pool declares. Both are set or neither is. The limits
 * describe how far the pool may be scaled; they never stop a worker from joining.
 */
record WorkerLimits(Integer minWorkers, Integer maxWorkers) {
    static final int MAX_WORKERS = 1000;
    static final WorkerLimits NONE = new WorkerLimits(null, null);
    static final String RANGE_MESSAGE = "Worker limits must satisfy 0 <= minWorkers <= maxWorkers and "
            + "1 <= maxWorkers <= " + MAX_WORKERS;

    WorkerLimits {
        if ((minWorkers == null) != (maxWorkers == null)) {
            throw new IllegalArgumentException("Set both minWorkers and maxWorkers, or neither");
        }
        if (minWorkers != null && (minWorkers < 0 || minWorkers > maxWorkers
                || maxWorkers < 1 || maxWorkers > MAX_WORKERS)) {
            throw new IllegalArgumentException(RANGE_MESSAGE);
        }
    }

    /** On-demand pools are sized by their provisioning settings and refuse these limits. */
    void requireNoneForOnDemandPool() {
        if (!equals(NONE)) {
            throw new IllegalArgumentException("Worker limits apply to independently managed pools; "
                    + "set maxConcurrentWorkers in the provisioning settings");
        }
    }
}
