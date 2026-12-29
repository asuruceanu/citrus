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

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(30)
class BackgroundTestLanesTest {

    @RepeatedTest(20)
    void runsAtMostMaxLanesAtOnce() throws Exception {
        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        List<String> threads = new CopyOnWriteArrayList<>();
        BackgroundTestLanes.Work work = () -> {
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            threads.add(Thread.currentThread().getName() + " " + Thread.currentThread().isDaemon());
            bothStarted.countDown();
            release.await();
            running.decrementAndGet();
        };
        try (BackgroundTestLanes lanes = new BackgroundTestLanes(2)) {
            for (int i = 0; i < 4; i++) {
                lanes.submit(new MavenProject(), work);
            }
            bothStarted.await();
            release.countDown();

            assertThat(lanes.finish()).hasSize(4).allSatisfy(outcome -> assertThat(outcome.failure()).isNull());
            assertThat(most).hasValue(2);
            assertThat(threads).containsOnly("ctd-background-tests-1 true", "ctd-background-tests-2 true");
            assertThat(lanes.statistics().modules()).isEqualTo(4);
            assertThat(lanes.statistics().mostRunning()).isEqualTo(2);
            assertThat(lanes.statistics().mostWaiting()).isEqualTo(2);
        }
    }

    @RepeatedTest(20)
    void submitWaitsWhileTheQueueIsFull() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean firstEnded = new AtomicBoolean();
        try (BackgroundTestLanes lanes = new BackgroundTestLanes(1)) {
            lanes.submit(new MavenProject(), () -> {
                release.await();
                firstEnded.set(true);
            });
            lanes.submit(new MavenProject(), () -> { });
            Caller third = new Caller(() -> lanes.submit(new MavenProject(), () -> { }));

            third.awaitWaiting();
            assertThat(lanes.statistics().modules()).isEqualTo(2);
            letTheClockRun();
            release.countDown();
            third.join();

            assertThat(third.failure()).isNull();
            assertThat(firstEnded).isTrue();
            assertThat(lanes.finish()).hasSize(3);
            assertThat(lanes.statistics().mostWaiting()).isEqualTo(1);
            assertThat(lanes.statistics().waitedForPlaceMs()).isPositive();
        }
    }

    @RepeatedTest(20)
    void waitingSubmitCanBeInterrupted() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean ran = new AtomicBoolean();
        try (BackgroundTestLanes lanes = new BackgroundTestLanes(1)) {
            lanes.submit(new MavenProject(), release::await);
            lanes.submit(new MavenProject(), () -> { });
            Caller third = new Caller(() -> lanes.submit(new MavenProject(), () -> ran.set(true)));
            third.awaitWaiting();

            third.interrupt();
            third.join();
            release.countDown();

            assertThat(third.failure()).isInstanceOf(InterruptedException.class);
            assertThat(lanes.finish()).hasSize(2);
            assertThat(ran).isFalse();
        }
    }

    @RepeatedTest(20)
    void drainWaitsForRunningAndWaitingWork() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger ended = new AtomicInteger();
        BackgroundTestLanes.Work work = () -> {
            release.await();
            ended.incrementAndGet();
        };
        try (BackgroundTestLanes lanes = new BackgroundTestLanes(1)) {
            lanes.submit(new MavenProject(), work);
            lanes.submit(new MavenProject(), work);
            AtomicInteger endedAfterDrain = new AtomicInteger();
            Caller drain = new Caller(() -> {
                lanes.drain();
                endedAfterDrain.set(ended.get());
            });
            drain.awaitWaiting();
            letTheClockRun();
            release.countDown();
            drain.join();

            assertThat(drain.failure()).isNull();
            assertThat(endedAfterDrain).hasValue(2);
            assertThat(lanes.statistics().waitedForUsualOrderMs()).isPositive();
            // New work is still welcome after a drain.
            lanes.submit(new MavenProject(), work);
            assertThat(lanes.finish()).hasSize(3);
        }
    }

    @Test
    void finishReturnsOutcomesInSubmitOrder() throws Exception {
        List<MavenProject> modules = List.of(new MavenProject(), new MavenProject(), new MavenProject());
        AssertionError error = new AssertionError("failed");
        try (BackgroundTestLanes lanes = new BackgroundTestLanes(1)) {
            lanes.submit(modules.get(0), () -> { });
            lanes.submit(modules.get(1), () -> {
                throw error;
            });
            // Needs the place and the lane of the failed work.
            lanes.submit(modules.get(2), () -> { });

            List<BackgroundTestLanes.Outcome> outcomes = lanes.finish();

            assertThat(outcomes).extracting(BackgroundTestLanes.Outcome::module).containsExactlyElementsOf(modules);
            assertThat(outcomes).extracting(BackgroundTestLanes.Outcome::failure).containsExactly(null, error, null);
            assertThatThrownBy(() -> lanes.submit(new MavenProject(), () -> { }))
                    .isInstanceOf(RejectedExecutionException.class);
        }
    }

    @Test
    void cancelInterruptsRunningAndDropsWaitingWork() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean ran = new AtomicBoolean();
        try (BackgroundTestLanes lanes = new BackgroundTestLanes(1)) {
            lanes.submit(new MavenProject(), () -> {
                started.countDown();
                new CountDownLatch(1).await();
            });
            lanes.submit(new MavenProject(), () -> ran.set(true));
            started.await();

            lanes.cancel();
            List<BackgroundTestLanes.Outcome> outcomes = lanes.finish();

            assertThat(outcomes.get(0).failure()).isInstanceOf(InterruptedException.class);
            assertThat(outcomes.get(1).failure()).isInstanceOf(CancellationException.class);
            assertThat(outcomes.get(1).elapsedMs()).isZero();
            assertThat(ran).isFalse();
        }
    }

    @Test
    void cancelEndsAWaitingSubmitAndAWaitingDrain() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        try (BackgroundTestLanes lanes = new BackgroundTestLanes(1)) {
            lanes.submit(new MavenProject(), () -> awaitDespiteInterrupts(release));
            lanes.submit(new MavenProject(), () -> { });
            Caller submit = new Caller(() -> lanes.submit(new MavenProject(), () -> { }));
            submit.awaitWaiting();

            lanes.cancel();
            submit.join();
            assertThat(submit.failure()).isInstanceOf(RejectedExecutionException.class);

            // The running work has not ended yet, so there is still something to wait for.
            Caller drain = new Caller(lanes::drain);
            drain.awaitWaiting();
            release.countDown();
            drain.join();

            assertThat(drain.failure()).isNull();
            assertThat(lanes.finish()).hasSize(2);
        }
    }

    @Test
    void finishCanBeRepeatedAfterAnInterrupt() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        try (BackgroundTestLanes lanes = new BackgroundTestLanes(1)) {
            lanes.submit(new MavenProject(), release::await);
            Caller finish = new Caller(lanes::finish);
            finish.awaitWaiting();

            finish.interrupt();
            finish.join();
            assertThat(finish.failure()).isInstanceOf(InterruptedException.class);
            lanes.cancel();

            assertThat(lanes.finish()).hasSize(1);
        }
    }

    @Test
    void refusesWorkAfterCancel() {
        try (BackgroundTestLanes lanes = new BackgroundTestLanes(1)) {
            lanes.cancel();

            assertThatThrownBy(() -> lanes.submit(new MavenProject(), () -> { }))
                    .isInstanceOf(RejectedExecutionException.class);
            assertThat(lanes.statistics().modules()).isZero();
        }
    }

    private static void awaitDespiteInterrupts(CountDownLatch latch) {
        boolean ended = false;
        while (!ended) {
            try {
                latch.await();
                ended = true;
            } catch (InterruptedException ignored) {
                // Stands for work that does not stop when asked to.
            }
        }
    }

    /** Lets a measured waiting time grow past the millisecond it is reported in. */
    private static void letTheClockRun() {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2);
        while (System.nanoTime() < end) {
            Thread.onSpinWait();
        }
    }

    /** A thread of its own for a call that is expected to wait. */
    private static final class Caller {

        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final Thread thread;

        Caller(BackgroundTestLanes.Work call) {
            thread = new Thread(() -> {
                try {
                    call.run();
                } catch (Throwable problem) {
                    failure.set(problem);
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        void awaitWaiting() {
            while (thread.getState() != Thread.State.WAITING) {
                assertThat(thread.isAlive()).as("the call returned instead of waiting").isTrue();
                assertThat(Thread.currentThread().isInterrupted()).as("timed out").isFalse();
                Thread.onSpinWait();
            }
        }

        void interrupt() {
            thread.interrupt();
        }

        void join() throws InterruptedException {
            thread.join();
        }

        Throwable failure() {
            return failure.get();
        }
    }
}
