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

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Removes partition work folders in the background, one at a time, on a daemon thread. Untrusted code shares those
 * folders and can make a removal block, so no partition result or worker slot ever waits for one: a removal that has
 * not finished within its deadline is logged and abandoned, and a fresh thread takes the remaining folders.
 */
final class PartitionWorkCleanup implements AutoCloseable {
    static final Duration REMOVAL_DEADLINE = Duration.ofSeconds(60);
    /** How long closing waits for pending removals; daemon threads never keep the JVM alive beyond it. */
    static final Duration SHUTDOWN_GRACE = Duration.ofSeconds(5);
    static final String THREAD_NAME = "ctd-partition-work-cleanup";

    private static final System.Logger LOG = System.getLogger(PartitionWorkCleanup.class.getName());

    private final Consumer<Path> removal;
    private final Duration deadline;
    private final Object lock = new Object();
    /** Folders not yet taken by a removal thread. Guarded by {@link #lock}. */
    private final Queue<Path> pending = new ArrayDeque<>();
    /** The thread taking pending folders, {@code null} while idle. Guarded by {@link #lock}. */
    private Thread remover;
    /** Folders submitted whose removal has neither finished nor been abandoned. Guarded by {@link #lock}. */
    private int outstanding;

    /**
     * @param removal  removes one folder; it may block, and it reports what it leaves itself
     * @param deadline time after which a removal is abandoned
     */
    PartitionWorkCleanup(Consumer<Path> removal, Duration deadline) {
        this.removal = Objects.requireNonNull(removal, "removal");
        this.deadline = Objects.requireNonNull(deadline, "deadline");
    }

    /** Queues {@code folder} for removal and returns at once. */
    void submit(Path folder) {
        synchronized (lock) {
            pending.add(folder);
            outstanding++;
            if (remover == null) {
                remover = startRemover();
            }
        }
    }

    /** Waits up to {@link #SHUTDOWN_GRACE} for the queued removals; whatever is still running is left behind. */
    @Override
    public void close() {
        awaitIdle(SHUTDOWN_GRACE);
    }

    /** Waits up to {@code timeout} until every submitted removal finished or was abandoned. */
    boolean awaitIdle(Duration timeout) {
        long end = System.nanoTime() + timeout.toNanos();
        synchronized (lock) {
            while (outstanding > 0) {
                long left = end - System.nanoTime();
                if (left <= 0) {
                    return false;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(lock, left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    private Thread startRemover() {
        return Thread.ofPlatform().daemon().name(THREAD_NAME).start(this::removePending);
    }

    /** Body of a removal thread; it stops when the queue is empty or once it was abandoned. */
    private void removePending() {
        Thread self = Thread.currentThread();
        while (true) {
            Path folder;
            synchronized (lock) {
                if (remover != self) {
                    return;
                }
                folder = pending.poll();
                if (folder == null) {
                    remover = null;
                    return;
                }
            }
            CountDownLatch finished = new CountDownLatch(1);
            Thread.ofVirtual().start(() -> abandonIfLate(self, folder, finished));
            try {
                removal.accept(folder);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "Could not remove partition work folder " + folder + ": " + e);
            } finally {
                finished.countDown();
            }
        }
    }

    /** Settles one removal: on time it counts as finished; late, it is logged and its thread is replaced. */
    private void abandonIfLate(Thread thread, Path folder, CountDownLatch finished) {
        boolean onTime;
        try {
            onTime = finished.await(deadline.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            onTime = false;
        }
        if (!onTime) {
            LOG.log(System.Logger.Level.WARNING, "Could not remove partition work folder " + folder + " within "
                    + deadline.toSeconds() + " s; leaving it and going on with the other folders");
        }
        synchronized (lock) {
            if (!onTime && remover == thread) {
                remover = pending.isEmpty() ? null : startRemover();
            }
            outstanding--;
            lock.notifyAll();
        }
    }
}
