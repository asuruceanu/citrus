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

/** Input measurements owned by the thread preparing a single partition attempt. */
final class WorkerInputMetrics {
    private boolean started;
    private long preparationStart;
    private Long localNanos;
    private long excludedNanos;
    private long transferStart;
    private boolean transferring;
    private long transferNanos;
    private long bytes;
    private long requests;
    private long hits;

    void beginPreparation() {
        started = true;
        preparationStart = System.nanoTime();
    }

    void finishPreparation() {
        localNanos = System.nanoTime() - preparationStart - transferNanos - excludedNanos;
    }

    void excludeSince(long startNanos) {
        excludedNanos += System.nanoTime() - startNanos;
    }

    void beginDownload() {
        requests++;
        transferring = true;
        transferStart = System.nanoTime();
    }

    void received(int count) {
        bytes += count;
    }

    // EOF ends a successful transfer before digest verification and promotion. Errors end it in finally.
    void finishDownload() {
        if (transferring) {
            transferNanos += System.nanoTime() - transferStart;
            transferring = false;
        }
    }

    void cacheHits(int count) {
        hits += count;
    }

    Long downloadMs() {
        return started ? TimeUnit.NANOSECONDS.toMillis(transferNanos) : null;
    }

    Long downloadedBytes() {
        return started ? bytes : null;
    }

    Long downloads() {
        return started ? requests : null;
    }

    Long cacheHits() {
        return started ? hits : null;
    }

    Long preparationMs() {
        return localNanos == null ? null : TimeUnit.NANOSECONDS.toMillis(localNanos);
    }

    Long overlapMs() {
        // The input phase runs on one thread. Its local and transfer intervals are disjoint.
        return localNanos == null ? null : 0L;
    }
}
