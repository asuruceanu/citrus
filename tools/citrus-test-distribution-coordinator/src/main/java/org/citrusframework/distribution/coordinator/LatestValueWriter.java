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

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.BinaryOperator;
import java.util.function.Predicate;

import org.citrusframework.distribution.store.StoreUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes values on one daemon thread, keeping only the latest pending value per key. A newer value for a key replaces
 * (or, with a merge function, merges with) the value still waiting to be written, so a burst of updates costs at most
 * the write in progress plus one more.
 * <p>
 * A failed write is logged and its value is kept, unless a newer one replaced it meanwhile. It is retried after
 * {@value #RETRY_DELAY_MS} ms, or at once while a {@link #flush()} waits for it.
 * <p>
 * The write function runs without any lock of this writer, so it may take other locks. It must never wait for a
 * thread that is calling {@link #flush()} or {@link #close()}.
 */
final class LatestValueWriter<V> implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(LatestValueWriter.class);

    static final long RETRY_DELAY_MS = 1_000L;
    /** Failed attempts a {@link #flush()} tolerates for one value before it gives up. */
    static final int FLUSH_ATTEMPTS = 3;
    private static final long CLOSE_TIMEOUT_MS = 10_000L;
    private static final long FLUSH_POLL_MS = 100L;

    private final String name;
    private final BiConsumer<String, V> write;
    private final BinaryOperator<V> merge;
    private final Thread thread;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    /** Values not yet written, in the order their keys became pending. */
    private final LinkedHashMap<String, Entry<V>> pending = new LinkedHashMap<>();
    private int flushers;
    private boolean closed;

    private static final class Entry<V> {
        private final V value;
        private int failures;
        private long retryAt;

        private Entry(V value) {
            this.value = value;
        }
    }

    LatestValueWriter(String threadName, BiConsumer<String, V> write) {
        this(threadName, write, (older, newer) -> newer);
    }

    /** {@code merge} combines a pending value with a newer one for the same key. */
    LatestValueWriter(String threadName, BiConsumer<String, V> write, BinaryOperator<V> merge) {
        this.name = threadName;
        this.write = write;
        this.merge = merge;
        this.thread = Thread.ofPlatform().name(threadName).daemon(true).unstarted(this::run);
        this.thread.start();
    }

    /** Replaces (or merges with) any pending value for {@code key}. Ignored once the writer is closed. */
    void submit(String key, V value) {
        lock.lock();
        try {
            if (closed) {
                LOG.debug("Writer {} is closed, dropping the value for {}", name, key);
                return;
            }
            Entry<V> older = pending.get(key);
            pending.put(key, new Entry<>(older == null ? value : merge.apply(older.value, value)));
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** Snapshot of the values not yet written, including a value whose write is in progress. */
    Map<String, V> pending() {
        lock.lock();
        try {
            Map<String, V> snapshot = new LinkedHashMap<>();
            pending.forEach((key, entry) -> snapshot.put(key, entry.value));
            return snapshot;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns once every value submitted before the call is written or replaced by a newer submission. Throws if a
     * value fails {@value #FLUSH_ATTEMPTS} more times while this flush waits (the value stays pending), or if the
     * writer thread has stopped with values still pending.
     */
    void flush() {
        flush(key -> true);
    }

    /** Like {@link #flush()}, but waits only for the value pending for {@code key}; other keys may keep failing. */
    void flush(String key) {
        flush(key::equals);
    }

    private void flush(Predicate<String> keys) {
        lock.lock();
        try {
            Map<String, Entry<V>> awaited = new HashMap<>();
            pending.forEach((key, entry) -> {
                if (keys.test(key)) {
                    awaited.put(key, entry);
                }
            });
            Map<String, Integer> failuresAtStart = new HashMap<>();
            awaited.forEach((key, entry) -> failuresAtStart.put(key, entry.failures));
            flushers++;
            changed.signalAll();
            try {
                while (true) {
                    awaited.entrySet().removeIf(e -> pending.get(e.getKey()) != e.getValue());
                    if (awaited.isEmpty()) {
                        return;
                    }
                    for (var e : awaited.entrySet()) {
                        if (e.getValue().failures - failuresAtStart.get(e.getKey()) >= FLUSH_ATTEMPTS) {
                            throw new IllegalStateException("Writer " + name + " could not write the value for " + e.getKey());
                        }
                    }
                    if (!thread.isAlive()) {
                        throw new IllegalStateException("Writer " + name + " has stopped with values still pending");
                    }
                    // Bounded, so a writer thread that died without signalling cannot block this caller forever.
                    changed.awaitNanos(TimeUnit.MILLISECONDS.toNanos(FLUSH_POLL_MS));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while flushing writer " + name, e);
            } finally {
                flushers--;
            }
        } finally {
            lock.unlock();
        }
    }

    /** Drops the pending value for {@code key}. A write already in progress still completes. */
    void discard(String key) {
        lock.lock();
        try {
            if (pending.remove(key) != null) {
                changed.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Writes what is pending, then stops the thread. Later submissions are ignored. Values that could not be written
     * stay in {@link #pending()}, and a later flush reports them instead of waiting.
     */
    @Override
    public void close() {
        lock.lock();
        try {
            if (closed) {
                return;
            }
        } finally {
            lock.unlock();
        }
        try {
            flush();
        } catch (RuntimeException e) {
            LOG.warn("Writer {} closes with values that could not be written", name, e);
        }
        lock.lock();
        try {
            closed = true;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
        try {
            thread.join(CLOSE_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void run() {
        try {
            drain();
        } finally {
            lock.lock();
            try {
                // Wakes flushers so they notice the thread is gone.
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    private void drain() {
        while (true) {
            String key;
            Entry<V> entry;
            lock.lock();
            try {
                Map.Entry<String, Entry<V>> next;
                while (true) {
                    if (closed) {
                        return;
                    }
                    if ((next = nextDue()) != null) {
                        break;
                    }
                    long wait = nextRetryDelay();
                    if (wait < 0) {
                        changed.await();
                    } else {
                        changed.await(wait, TimeUnit.MILLISECONDS);
                    }
                }
                key = next.getKey();
                entry = next.getValue();
            } catch (InterruptedException e) {
                // Only close() stops this thread; re-check the closed flag and keep draining otherwise.
                continue;
            } finally {
                lock.unlock();
            }

            Throwable failure = null;
            try {
                write.accept(key, entry.value);
            } catch (Throwable e) {
                // Any failure, Errors included, counts as a failed attempt: the thread must survive to retry.
                failure = e;
            }

            lock.lock();
            try {
                if (pending.get(key) == entry) {
                    if (failure == null) {
                        pending.remove(key);
                    } else {
                        entry.failures++;
                        entry.retryAt = System.currentTimeMillis() + RETRY_DELAY_MS;
                        // Let other keys go first.
                        pending.remove(key);
                        pending.put(key, entry);
                        if (StoreUnavailableException.isCause(failure)) {
                            // The store logged the pool's state; a stack trace per retry would only add noise.
                            LOG.warn("Writer {} could not write the value for {}; retrying: {}", name, key,
                                    failure.getMessage());
                        } else {
                            LOG.warn("Writer {} could not write the value for {}; retrying", name, key, failure);
                        }
                    }
                } else {
                    // Replaced while being written: the newer value goes to the back of the queue.
                    Entry<V> newer = pending.remove(key);
                    if (newer != null) {
                        pending.put(key, newer);
                    }
                    if (failure != null) {
                        LOG.debug("Writer {} could not write a replaced value for {}", name, key, failure);
                    }
                }
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    /** First pending entry that may be written now. While a flush waits, failed entries are retried at once. */
    private Map.Entry<String, Entry<V>> nextDue() {
        long now = System.currentTimeMillis();
        for (var e : pending.entrySet()) {
            if (flushers > 0 || e.getValue().retryAt <= now) {
                return e;
            }
        }
        return null;
    }

    /** Milliseconds until the earliest retry, or -1 when nothing is pending. */
    private long nextRetryDelay() {
        long now = System.currentTimeMillis();
        return pending.values().stream().mapToLong(entry -> Math.max(1L, entry.retryAt - now)).min().orElse(-1L);
    }
}
