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

package org.citrusframework.mvn.distribution;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.maven.project.MavenProject;

/**
 * Runs work on a fixed number of background threads, the lanes. As many items may wait for a lane as there are
 * lanes; after that {@link #submit} waits for a place. {@link #cancel} may be called from any thread.
 */
final class BackgroundTestLanes implements AutoCloseable {

    private final int maxLanes;
    private final ThreadPoolExecutor executor;
    /** One place for each running or waiting item. */
    private final Semaphore places;

    // The fields below are guarded by this.
    private final List<Job> jobs = new ArrayList<>();
    private boolean closed;
    private int unfinished;
    private int running;
    private int mostRunning;
    private int mostWaiting;
    private long waitedForPlaceNanos;
    private long waitedForUsualOrderNanos;

    BackgroundTestLanes(int maxLanes) {
        this.maxLanes = maxLanes;
        this.places = new Semaphore(2 * maxLanes, true);
        AtomicInteger threads = new AtomicInteger();
        this.executor = new ThreadPoolExecutor(maxLanes, maxLanes, 0, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), task -> {
                    Thread thread = new Thread(task, "ctd-background-tests-" + threads.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                });
    }

    /** Hands over work, waiting for a place while all lanes are busy and the queue is full. */
    void submit(MavenProject module, Work work) throws InterruptedException {
        synchronized (this) {
            rejectWhenClosed();
        }
        long start = System.nanoTime();
        try {
            places.acquire();
        } finally {
            synchronized (this) {
                waitedForPlaceNanos += System.nanoTime() - start;
            }
        }
        boolean accepted = false;
        try {
            synchronized (this) {
                rejectWhenClosed();
                Job job = new Job(module, work);
                executor.execute(job);
                jobs.add(job);
                unfinished++;
                mostWaiting = Math.max(mostWaiting, unfinished - maxLanes);
                accepted = true;
            }
        } finally {
            if (!accepted) {
                places.release();
            }
        }
    }

    /** Waits until nothing runs or waits. */
    synchronized void drain() throws InterruptedException {
        long start = System.nanoTime();
        try {
            awaitAllEnded();
        } finally {
            waitedForUsualOrderNanos += System.nanoTime() - start;
        }
    }

    /** Takes no new work, waits for all of it and returns the outcomes in the order of submission. */
    synchronized List<Outcome> finish() throws InterruptedException {
        closed = true;
        awaitAllEnded();
        return jobs.stream().map(job -> job.outcome).toList();
    }

    /** The outcomes in the order of submission, without waiting. Work that has not ended yet counts as cut off. */
    synchronized List<Outcome> outcomes() {
        return jobs.stream().map(Job::outcomeSoFar).toList();
    }

    /** Takes no new work, drops the waiting work and interrupts the running work. */
    synchronized void cancel() {
        closed = true;
        for (Job job : jobs) {
            if (job.thread != null) {
                // Only once: a second interrupt could break the clean-up that follows the first.
                if (!job.interrupted) {
                    job.interrupted = true;
                    job.thread.interrupt();
                }
            } else if (job.outcome == null) {
                end(job, 0, new CancellationException("Dropped before it started"));
            }
        }
        // Wakes a submit that waits for a place, even when the running work does not stop.
        places.release();
    }

    synchronized Statistics statistics() {
        return new Statistics(jobs.size(), mostRunning, mostWaiting,
                TimeUnit.NANOSECONDS.toMillis(waitedForPlaceNanos),
                TimeUnit.NANOSECONDS.toMillis(waitedForUsualOrderNanos));
    }

    @Override
    public void close() {
        cancel();
        // Not shutdownNow(), which would interrupt the running work again.
        executor.shutdown();
    }

    private void rejectWhenClosed() {
        if (closed) {
            throw new RejectedExecutionException("No new background tests are accepted");
        }
    }

    private synchronized void awaitAllEnded() throws InterruptedException {
        while (unfinished > 0) {
            wait();
        }
    }

    private synchronized void end(Job job, long elapsedMs, Throwable failure) {
        job.outcome = new Outcome(job.module, elapsedMs, failure);
        unfinished--;
        places.release();
        notifyAll();
    }

    interface Work {
        void run() throws Exception;
    }

    /** How one item ended; the failure is null when it went well. */
    record Outcome(MavenProject module, long elapsedMs, Throwable failure) {
    }

    record Statistics(int modules, int mostRunning, int mostWaiting, long waitedForPlaceMs,
                      long waitedForUsualOrderMs) {
    }

    private final class Job implements Runnable {

        private final MavenProject module;
        private final Work work;
        // Guarded by the lanes: the thread is set while the work runs, the flag once it was
        // interrupted, the outcome once it ended.
        private Thread thread;
        private long startNanos;
        private boolean interrupted;
        private Outcome outcome;

        private Job(MavenProject module, Work work) {
            this.module = module;
            this.work = work;
        }

        @Override
        public void run() {
            synchronized (BackgroundTestLanes.this) {
                if (outcome != null) {
                    return;
                }
                thread = Thread.currentThread();
                startNanos = System.nanoTime();
                mostRunning = Math.max(mostRunning, ++running);
            }
            Throwable failure = null;
            try {
                work.run();
            } catch (Throwable problem) {
                // Also errors: the caller reports them, and the lane stays usable.
                failure = problem;
            }
            synchronized (BackgroundTestLanes.this) {
                // Work that ends quietly after an interrupt did not do all it should.
                end(this, elapsedMs(), failure == null && interrupted ? cutOff() : failure);
                thread = null;
                running--;
            }
        }

        private Outcome outcomeSoFar() {
            return outcome != null ? outcome : new Outcome(module, elapsedMs(), cutOff());
        }

        private long elapsedMs() {
            return thread == null ? 0 : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        }

        private static CancellationException cutOff() {
            return new CancellationException("The tests were cut off, because the build was stopped");
        }
    }
}
