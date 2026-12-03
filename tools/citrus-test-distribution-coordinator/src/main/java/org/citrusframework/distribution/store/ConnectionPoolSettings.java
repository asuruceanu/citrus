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
package org.citrusframework.distribution.store;

import java.time.Duration;

import org.citrusframework.distribution.config.DistributionSettings;

/**
 * Size and connection wait of the {@link JdbcDistributionStore}'s connection pool.
 *
 * @param maxTotal most connections open at once. Idle connections are kept up to this number too, so a returned
 *                 connection keeps its prepared statement cache.
 * @param minIdle  idle connections the pool keeps open
 * @param maxWait  how long a store call waits for a free connection before it fails with
 *                 {@link StoreUnavailableException}. Must be positive: a pool that waits forever can stall the
 *                 coordinator without any signal.
 */
public record ConnectionPoolSettings(int maxTotal, int minIdle, Duration maxWait) {

    /**
     * Vert.x runs every blocking coordinator call on its worker pool (20 threads by default): REST calls, worker
     * messages, SSE replays and maintenance. The two background status writers add two more threads. A pool of 24
     * gives each of those threads a connection with headroom, so the event hub's commit always finds one.
     */
    public static final int DEFAULT_MAX_TOTAL = DistributionSettings.DEFAULT_COORDINATOR_JDBC_POOL_MAX_TOTAL;
    public static final int DEFAULT_MIN_IDLE = DistributionSettings.DEFAULT_COORDINATOR_JDBC_POOL_MIN_IDLE;
    /** Far above the slowest legitimate query, and short enough that clients see an error, not a hang. */
    public static final Duration DEFAULT_MAX_WAIT =
            Duration.ofMillis(DistributionSettings.DEFAULT_COORDINATOR_JDBC_POOL_MAX_WAIT_MS);
    public static final ConnectionPoolSettings DEFAULT =
            new ConnectionPoolSettings(DEFAULT_MAX_TOTAL, DEFAULT_MIN_IDLE, DEFAULT_MAX_WAIT);

    public ConnectionPoolSettings {
        if (maxTotal < 1) {
            throw new IllegalArgumentException("Connection pool maxTotal must be at least 1, was " + maxTotal);
        }
        if (minIdle < 0 || minIdle > maxTotal) {
            throw new IllegalArgumentException("Connection pool minIdle must be between 0 and maxTotal (" + maxTotal
                    + "), was " + minIdle);
        }
        if (maxWait == null || maxWait.isNegative() || maxWait.isZero()) {
            throw new IllegalArgumentException("Connection pool maxWait must be positive, was " + maxWait);
        }
    }
}
