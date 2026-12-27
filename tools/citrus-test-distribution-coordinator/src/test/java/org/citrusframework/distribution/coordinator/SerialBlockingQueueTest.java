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

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SerialBlockingQueueTest {

    private Vertx vertx;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
    }

    @AfterEach
    void tearDown() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void runsTasksOfOneQueueInSubmissionOrder() throws Exception {
        var queue = new SerialBlockingQueue(vertx);
        List<Integer> seen = Collections.synchronizedList(new ArrayList<>());
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            int n = i;
            futures.add(queue.submit(() -> seen.add(n)));
        }
        Future.all(futures).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);

        assertThat(seen).hasSize(1000);
        for (int i = 0; i < 1000; i++) {
            assertThat(seen.get(i)).isEqualTo(i);
        }
    }

    @Test
    void runsTwoQueuesInParallel() throws Exception {
        var queueA = new SerialBlockingQueue(vertx);
        var queueB = new SerialBlockingQueue(vertx);
        var latch = new CountDownLatch(1);

        Future<Boolean> a = queueA.submit(() -> latch.await(5, TimeUnit.SECONDS));
        Future<Void> b = queueB.submit(() -> {
            latch.countDown();
            return null;
        });

        b.toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        assertThat(a.toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void continuesAfterAFailedTask() throws Exception {
        var queue = new SerialBlockingQueue(vertx);

        Future<Void> first = queue.submit(() -> {
            throw new IllegalStateException("boom");
        });
        Future<String> second = queue.submit(() -> "ok");

        assertThat(second.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS)).isEqualTo("ok");
        assertThat(first.failed()).isTrue();
    }

    @Test
    void finishesALongQueueWhoseTasksEndAtOnce() throws Exception {
        var release = new CountDownLatch(1);
        var queue = new SerialBlockingQueue(finishingEachTaskAtOnce(release));
        List<Future<?>> futures = new ArrayList<>();
        futures.add(queue.submit(() -> release.await(10, TimeUnit.SECONDS)));
        for (int i = 0; i < 10_000; i++) {
            futures.add(queue.submit(() -> null));
        }

        release.countDown();

        Future.all(futures).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void failsATaskSubmittedAfterVertxHasClosed() throws Exception {
        var queue = new SerialBlockingQueue(vertx);
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);

        Future<String> late = queue.submit(() -> "late");

        assertThat(late.toCompletionStage().toCompletableFuture()).failsWithin(5, TimeUnit.SECONDS);
    }

    /** Once released, every task has ended before its caller can listen for the result, as can happen on a busy machine. */
    private Vertx finishingEachTaskAtOnce(CountDownLatch released) {
        return (Vertx) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Vertx.class}, (proxy, method, args) -> {
            Object result;
            try {
                result = method.invoke(vertx, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
            if (method.getName().equals("executeBlocking") && released.getCount() == 0) {
                while (!((Future<?>) result).isComplete()) {
                    Thread.onSpinWait();
                }
            }
            return result;
        });
    }
}
