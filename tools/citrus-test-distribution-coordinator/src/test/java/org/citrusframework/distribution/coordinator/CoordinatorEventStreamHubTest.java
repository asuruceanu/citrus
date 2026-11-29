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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.vertx.core.Future;
import io.vertx.core.http.HttpServerResponse;
import org.citrusframework.distribution.store.DistributionStore;
import org.citrusframework.distribution.store.JdbcDistributionStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CoordinatorEventStreamHubTest {

    private static final String SESSION = "session-1";

    private JdbcDistributionStore store;

    @BeforeEach
    void setUp() {
        store = new JdbcDistributionStore("jdbc:hsqldb:mem:event_hub_" + System.nanoTime(), "SA", "");
        store.initialize();
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    @Test
    void shouldStreamEveryEventOnceWhileSubscribingDuringPublishing() throws Exception {
        var hub = new CoordinatorEventStreamHub(store);
        List<Long> published = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            published.add(hub.publish("test.progress", SESSION, null, null, Map.of("i", i)).sequence());
        }
        long afterSequence = published.get(99);

        var halfway = new CountDownLatch(1);
        var publisher = CompletableFuture.runAsync(() -> {
            for (int i = 100; i < 5_000; i++) {
                published.add(hub.publish("test.progress", SESSION, null, null, Map.of("i", i)).sequence());
                if (i == 1_000) {
                    halfway.countDown();
                }
            }
        });
        var response = new RecordingResponse();
        assertThat(halfway.await(30, TimeUnit.SECONDS)).isTrue();
        var subscriber = CompletableFuture.runAsync(() -> hub.subscribeSession(SESSION, afterSequence, response.mock));

        publisher.get(60, TimeUnit.SECONDS);
        subscriber.get(60, TimeUnit.SECONDS);

        assertThat(response.sequences()).containsExactlyElementsOf(published.subList(100, 5_000));
        assertThat(response.ended()).isFalse();
    }

    @Test
    void shouldStreamEveryGlobalEventOnceWhileSubscribingDuringPublishing() throws Exception {
        var hub = new CoordinatorEventStreamHub(store);
        List<Long> published = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            published.add(hub.publish("test.progress", "session-" + (i % 3), null, null, Map.of("i", i)).sequence());
        }
        long afterSequence = published.get(99);

        var started = new CountDownLatch(1);
        var publisher = CompletableFuture.runAsync(() -> {
            for (int i = 100; i < 1_500; i++) {
                published.add(hub.publish("session.completed", "session-" + i, null, null, Map.of()).sequence());
                if (i == 300) {
                    started.countDown();
                }
            }
        });
        var response = new RecordingResponse();
        assertThat(started.await(30, TimeUnit.SECONDS)).isTrue();
        var subscriber = CompletableFuture.runAsync(() -> hub.subscribeGlobal(afterSequence, response.mock));

        publisher.get(60, TimeUnit.SECONDS);
        subscriber.get(60, TimeUnit.SECONDS);

        // Completion events do not end the global stream.
        assertThat(response.sequences()).containsExactlyElementsOf(published.subList(100, 1_500));
        assertThat(response.ended()).isFalse();
    }

    @Test
    void shouldNotHoldTheHubLockWhileReplaying() throws Exception {
        var replayStarted = new CountDownLatch(1);
        var releaseReplay = new CountDownLatch(1);
        var hub = new CoordinatorEventStreamHub(blockingReplayStore(replayStarted, releaseReplay, false));
        hub.publish("test.progress", SESSION, null, null, Map.of());

        var response = new RecordingResponse();
        var subscriber = CompletableFuture.runAsync(() -> hub.subscribeSession(SESSION, 0, response.mock));
        try {
            assertThat(replayStarted.await(10, TimeUnit.SECONDS)).isTrue();

            var publish = CompletableFuture.supplyAsync(
                    () -> hub.publish("test.progress", SESSION, null, null, Map.of()).sequence());
            assertThat(publish.get(1, TimeUnit.SECONDS)).isPositive();
        } finally {
            releaseReplay.countDown();
        }
        subscriber.get(10, TimeUnit.SECONDS);
        assertThat(response.sequences()).hasSize(2).isSorted();
    }

    @Test
    void shouldWriteEventsSeenByBothReplayAndLiveBufferOnce() throws Exception {
        var replayStarted = new CountDownLatch(1);
        var releaseReplay = new CountDownLatch(1);
        var hub = new CoordinatorEventStreamHub(blockingReplayStore(replayStarted, releaseReplay, true));
        List<Long> published = new ArrayList<>();
        published.add(hub.publish("test.progress", SESSION, null, null, Map.of()).sequence());

        var response = new RecordingResponse();
        var subscriber = CompletableFuture.runAsync(() -> hub.subscribeSession(SESSION, 0, response.mock));
        try {
            assertThat(replayStarted.await(10, TimeUnit.SECONDS)).isTrue();
            // Committed after registration and before the replay query: in the buffer and in the replay.
            var publishing = CompletableFuture.supplyAsync(() -> List.of(
                    hub.publish("test.progress", SESSION, null, null, Map.of()).sequence(),
                    hub.publish("test.progress", SESSION, null, null, Map.of()).sequence()));
            published.addAll(publishing.get(1, TimeUnit.SECONDS));
        } finally {
            releaseReplay.countDown();
        }
        subscriber.get(10, TimeUnit.SECONDS);
        published.add(hub.publish("test.progress", SESSION, null, null, Map.of()).sequence());

        assertThat(response.sequences()).containsExactlyElementsOf(published);
    }

    @Test
    void shouldEndTheStreamAfterABufferedCompletion() throws Exception {
        var replayStarted = new CountDownLatch(1);
        var releaseReplay = new CountDownLatch(1);
        var hub = new CoordinatorEventStreamHub(blockingReplayStore(replayStarted, releaseReplay, false));
        long first = hub.publish("test.progress", SESSION, null, null, Map.of()).sequence();

        var response = new RecordingResponse();
        var subscriber = CompletableFuture.runAsync(() -> hub.subscribeSession(SESSION, 0, response.mock));
        long progress;
        long completed;
        try {
            assertThat(replayStarted.await(10, TimeUnit.SECONDS)).isTrue();
            var publishing = CompletableFuture.supplyAsync(() -> List.of(
                    hub.publish("test.progress", SESSION, null, null, Map.of()).sequence(),
                    hub.publish("session.completed", SESSION, null, null, Map.of()).sequence()));
            List<Long> sequences = publishing.get(1, TimeUnit.SECONDS);
            progress = sequences.get(0);
            completed = sequences.get(1);
            assertThat(response.ended()).isFalse();
        } finally {
            releaseReplay.countDown();
        }
        subscriber.get(10, TimeUnit.SECONDS);

        assertThat(response.sequences()).containsExactly(first, progress, completed);
        assertThat(response.frames.getLast()).contains("event: session.completed");
        assertThat(response.ended()).isTrue();
    }

    @Test
    void shouldReturnCommittedSequencesWhenASubscriberWriteFails() {
        var hub = new CoordinatorEventStreamHub(store);
        var healthy = new RecordingResponse();
        var failing = new RecordingResponse();
        hub.subscribeGlobal(0, failing.mock);
        hub.subscribeGlobal(0, healthy.mock);
        when(failing.mock.write(anyString())).thenThrow(new IllegalStateException("Response has already been ended"));

        var writes = List.of(
                new DistributionStore.TestEventWrite(
                        new org.citrusframework.distribution.model.CoordinatorEvent(0, "test.progress", SESSION, null, null, 1L, Map.of()),
                        null),
                new DistributionStore.TestEventWrite(
                        new org.citrusframework.distribution.model.CoordinatorEvent(0, "test.progress", SESSION, null, null, 2L, Map.of()),
                        null));
        hub.publishTestEvents("delivery-1", writes);
        long next = hub.publish("test.progress", SESSION, null, null, Map.of()).sequence();

        assertThat(store.hasDelivery("delivery-1")).isTrue();
        assertThat(healthy.sequences()).hasSize(3).endsWith(next);
        assertThat(failing.ended()).isTrue();
    }

    /**
     * Blocks {@code replayEvents} until released, either before the real replay (events published meanwhile are seen
     * by both the replay and the live buffer) or after it (they reach only the live buffer).
     */
    private DistributionStore blockingReplayStore(CountDownLatch replayStarted, CountDownLatch releaseReplay,
                                                  boolean blockBeforeReplay) {
        return (DistributionStore) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] { DistributionStore.class }, (proxy, method, args) -> {
                    boolean replay = "replayEvents".equals(method.getName()) && args.length == 4;
                    try {
                        if (replay && blockBeforeReplay) {
                            awaitRelease(replayStarted, releaseReplay);
                        }
                        Object result = method.invoke(store, args);
                        if (replay && !blockBeforeReplay) {
                            awaitRelease(replayStarted, releaseReplay);
                        }
                        return result;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static void awaitRelease(CountDownLatch replayStarted, CountDownLatch releaseReplay)
            throws InterruptedException {
        replayStarted.countDown();
        if (!releaseReplay.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Replay was never released");
        }
    }

    private static final class RecordingResponse {

        private final List<String> frames = new ArrayList<>();
        private final AtomicBoolean ended = new AtomicBoolean();
        private final HttpServerResponse mock = mock(HttpServerResponse.class, RETURNS_SELF);

        RecordingResponse() {
            when(mock.write(anyString())).thenAnswer(invocation -> {
                synchronized (frames) {
                    if (ended.get()) {
                        return Future.failedFuture("Response has already been ended");
                    }
                    frames.add(invocation.getArgument(0));
                }
                return Future.succeededFuture();
            });
            when(mock.end()).thenAnswer(invocation -> {
                ended.set(true);
                return Future.succeededFuture();
            });
            when(mock.ended()).thenAnswer(invocation -> ended.get());
            when(mock.closed()).thenReturn(false);
        }

        boolean ended() {
            return ended.get();
        }

        List<Long> sequences() {
            synchronized (frames) {
                return frames.stream()
                        .filter(frame -> frame.startsWith("id: "))
                        .map(frame -> Long.parseLong(frame.substring(4, frame.indexOf('\n'))))
                        .toList();
            }
        }
    }
}
