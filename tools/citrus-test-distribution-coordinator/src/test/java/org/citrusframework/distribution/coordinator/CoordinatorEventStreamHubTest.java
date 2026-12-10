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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.http.HttpServerResponse;
import org.citrusframework.distribution.annotations.AgentRequirement;
import org.citrusframework.testsupport.PostgresTestDatabase;
import org.citrusframework.distribution.model.CoordinatorEvent;
import org.citrusframework.distribution.model.BuildSessionRecord;
import org.citrusframework.distribution.model.SessionStatus;
import org.citrusframework.distribution.model.SessionSummary;
import org.citrusframework.distribution.model.SubmitWorkResponse;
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

@AgentRequirement(key = "docker")
class CoordinatorEventStreamHubTest {

    private static final String SESSION = "session-1";

    private JdbcDistributionStore store;

    @BeforeEach
    void setUp() {
        store = new JdbcDistributionStore(PostgresTestDatabase.newDatabaseUrl(), PostgresTestDatabase.username(), PostgresTestDatabase.password());
        store.initialize();
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    @Test
    void reconnectsOnlyTheAffectedSubscribersAfterAMissedTerminalBroadcast() {
        var hub = new CoordinatorEventStreamHub(store);
        var running = new BuildSessionRecord(SESSION, "test", "main", "abc",
                SessionStatus.RUNNING, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        store.saveSession(running);
        var subscribed = new RecordingResponse();
        var other = new RecordingResponse();
        long cursor = hub.publish("test.progress", SESSION, null, null, Map.of()).sequence();
        hub.subscribeSession(SESSION, cursor, subscribed.mock);
        hub.subscribeSession("other", cursor, other.mock);
        var summary = new SessionSummary(0, 0, 0, 0, 0, 0, 0, 1);
        long original = store.finishSession(new CoordinatorEvent(0, "session.aborted", SESSION, null, null, 10, Map.of()),
                SessionStatus.ABORTED, summary, "original");
        hub.finishSession("session.completed", SESSION, 20, SessionStatus.PASSED,
                summary, null, Map.of(), List.of());

        assertThat(subscribed.ended()).isTrue();
        assertThat(other.ended()).isFalse();
        var reconnected = new RecordingResponse();
        hub.subscribeSession(SESSION, cursor, reconnected.mock);
        assertThat(reconnected.sequences()).containsExactly(original);
        assertThat(reconnected.ended()).isTrue();
    }

    @Test
    void replaysAndFollowsOnlyAcceptedPartitionsInTheirOriginalOrder() {
        var hub = new CoordinatorEventStreamHub(store);
        long accepted = hub.publish("work.submitted", SESSION, null, null, Map.of()).sequence();
        store.saveWorkSubmission(SESSION, new SubmitWorkResponse(
                "module-1", 2, List.of("p1", "p2"), 0, 0, accepted));
        // These events share the reactor and were committed after this module submitted.
        var localHistory = new ArrayList<DistributionStore.TestEventWrite>();
        for (int i = 0; i < 1_333; i++) {
            localHistory.add(new DistributionStore.TestEventWrite(
                    new CoordinatorEvent(0, "test.event", SESSION, "local", "local-host", i, Map.of("test", i)), null));
        }
        store.appendTestEvents(null, localHistory);
        hub.publish("partition.completed", SESSION, "sibling", "worker", Map.of());
        long first = hub.publish("test.event", SESSION, "p2", "worker", Map.of("attempt", 1)).sequence();
        long retry = hub.publish("partition.requeued", SESSION, "p2", "worker", Map.of("attempt", 1)).sequence();
        var response = new RecordingResponse();
        hub.subscribeSession(SESSION, accepted, response.mock, false, "module-1");
        assertThat(response.sequences()).containsExactly(first, retry);
        hub.publish("test.event", SESSION, "local", "local-host", Map.of());
        hub.publish("work.submitted", SESSION, null, null, Map.of());
        long second = hub.publish("test.event", SESSION, "p2", "worker", Map.of("attempt", 2)).sequence();
        long done = hub.publish("partition.completed", SESSION, "p2", "worker", Map.of("attempt", 2)).sequence();
        long lost = hub.publish("partition.lost", SESSION, "p1", "worker", Map.of()).sequence();
        long aborted = hub.publish("session.aborted", SESSION, null, null, Map.of()).sequence();
        assertThat(response.sequences()).containsExactly(first, retry, second, done, lost, aborted);
        assertThat(response.ended()).isTrue();

        var resumed = new RecordingResponse();
        hub.subscribeSession(SESSION, retry, resumed.mock, true, "module-1");
        assertThat(resumed.sequences()).containsExactly(second, done, lost, aborted);
        assertThat(resumed.ended()).isTrue();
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

    @Test
    void liveClientBeyondOneMiBIsDisconnected() {
        var hub = new CoordinatorEventStreamHub(store);
        var response = new PendingResponse();
        hub.subscribeGlobal(0, response.mock);

        for (int i = 0; i < 200; i++) {
            publishLarge(hub);
        }

        assertThat(response.ended()).isTrue();
        assertThat(hub.slowClientDisconnects()).isEqualTo(1);
        assertThat(response.eventBytes()).isPositive().isLessThanOrEqualTo(SseSubscriber.MAX_UNSENT_BYTES);
        // Later events neither reach the closed stream nor count it again.
        int written = response.sequences().size();
        publishLarge(hub);
        assertThat(response.sequences()).hasSize(written);
        assertThat(hub.slowClientDisconnects()).isEqualTo(1);
    }

    @Test
    void catchUpBufferBeyondOneMiBDisconnects() throws Exception {
        var replayStarted = new CountDownLatch(1);
        var releaseReplay = new CountDownLatch(1);
        var hub = new CoordinatorEventStreamHub(blockingReplayStore(replayStarted, releaseReplay, false));
        hub.publish("test.progress", SESSION, null, null, Map.of());

        var response = new RecordingResponse();
        var subscriber = CompletableFuture.runAsync(() -> hub.subscribeSession(SESSION, 0, response.mock));
        try {
            assertThat(replayStarted.await(10, TimeUnit.SECONDS)).isTrue();
            var publishing = CompletableFuture.runAsync(() -> {
                for (int i = 0; i < 200; i++) {
                    publishLarge(hub);
                }
            });
            publishing.get(30, TimeUnit.SECONDS);
            assertThat(response.ended()).isTrue();
            assertThat(hub.slowClientDisconnects()).isEqualTo(1);
        } finally {
            releaseReplay.countDown();
        }
        subscriber.get(10, TimeUnit.SECONDS);
        assertThat(response.sequences()).hasSize(1);
        assertThat(hub.slowClientDisconnects()).isEqualTo(1);
    }

    @Test
    void drainingClientStaysConnected() {
        var hub = new CoordinatorEventStreamHub(store);
        var response = new RecordingResponse();
        hub.subscribeGlobal(0, response.mock);

        List<Long> published = new ArrayList<>();
        for (int i = 0; i < 520; i++) {
            published.add(publishLarge(hub));
        }

        assertThat(response.ended()).isFalse();
        assertThat(hub.slowClientDisconnects()).isZero();
        assertThat(response.sequences()).containsExactlyElementsOf(published);
        assertThat(response.frames.stream().mapToLong(SseSubscriber::utf8Length).sum()).isGreaterThan(5L * 1024 * 1024);
    }

    @Test
    void reconnectResumesAfterLastEvent() {
        var hub = new CoordinatorEventStreamHub(store);
        List<Long> published = new ArrayList<>();
        var stalled = new PendingResponse();
        hub.subscribeGlobal(0, stalled.mock);
        for (int i = 0; i < 200; i++) {
            published.add(publishLarge(hub));
        }
        assertThat(stalled.ended()).isTrue();
        List<Long> first = stalled.sequences();
        long lastEventId = first.getLast();

        // More events while the client is away, then it reconnects with Last-Event-ID.
        for (int i = 0; i < 10; i++) {
            published.add(publishLarge(hub));
        }
        var resumed = new RecordingResponse();
        hub.subscribeGlobal(lastEventId, resumed.mock);
        for (int i = 0; i < 10; i++) {
            published.add(publishLarge(hub));
        }

        List<Long> seen = new ArrayList<>(first);
        seen.addAll(resumed.sequences());
        assertThat(seen).containsExactlyElementsOf(published);
        assertThat(resumed.ended()).isFalse();
        assertThat(hub.slowClientDisconnects()).isEqualTo(1);
    }

    @Test
    void replayWaitsForADrainingClient() throws Exception {
        var hub = new CoordinatorEventStreamHub(store);
        List<Long> published = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            published.add(publishLarge(hub));
        }
        var response = new PendingResponse();
        var drainer = CompletableFuture.runAsync(() -> {
            while (!response.ended() && response.sequences().size() < published.size()) {
                response.completeAll();
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(2));
            }
            response.completeAll();
        });

        hub.subscribeGlobal(0, response.mock);
        drainer.get(30, TimeUnit.SECONDS);

        assertThat(response.ended()).isFalse();
        assertThat(hub.slowClientDisconnects()).isZero();
        assertThat(response.sequences()).containsExactlyElementsOf(published);
    }

    @Test
    void replayDisconnectsAStalledClient() {
        var hub = new CoordinatorEventStreamHub(store, Duration.ofMillis(200));
        for (int i = 0; i < 200; i++) {
            publishLarge(hub);
        }
        var response = new PendingResponse();

        long started = System.nanoTime();
        hub.subscribeGlobal(0, response.mock);

        assertThat(System.nanoTime() - started).isLessThan(TimeUnit.SECONDS.toNanos(5));
        assertThat(response.ended()).isTrue();
        assertThat(hub.slowClientDisconnects()).isEqualTo(1);
        assertThat(response.eventBytes()).isPositive().isLessThanOrEqualTo(SseSubscriber.MAX_UNSENT_BYTES);
    }

    @Test
    void replayDisconnectsAClientDrainingSlowerThanTheTotalBudget() throws Exception {
        var hub = new CoordinatorEventStreamHub(store, Duration.ofMillis(300));
        for (int i = 0; i < 300; i++) {
            publishLarge(hub);
        }
        var response = new PendingResponse();
        // Each write completes well within the replay wait, but the whole replay would take about 6 s.
        var drainer = CompletableFuture.runAsync(() -> {
            while (!response.ended()) {
                response.completeOne();
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
            }
        });

        long started = System.nanoTime();
        hub.subscribeGlobal(0, response.mock);
        long elapsed = System.nanoTime() - started;
        drainer.get(10, TimeUnit.SECONDS);

        assertThat(elapsed).isLessThan(TimeUnit.SECONDS.toNanos(3));
        assertThat(response.ended()).isTrue();
        assertThat(hub.slowClientDisconnects()).isEqualTo(1);
        assertThat(response.sequences()).isNotEmpty().hasSizeLessThan(300);
    }

    private static long publishLarge(CoordinatorEventStreamHub hub) {
        return hub.publish("test.progress", SESSION, null, null, Map.of("pad", "x".repeat(10 * 1024))).sequence();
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

    /** A response whose writes stay pending until {@link #completeAll()}, like a client that stopped reading. */
    private static final class PendingResponse {

        private final List<String> frames = new ArrayList<>();
        private final List<Promise<Void>> pending = new ArrayList<>();
        private final AtomicBoolean ended = new AtomicBoolean();
        private final HttpServerResponse mock = mock(HttpServerResponse.class, RETURNS_SELF);

        PendingResponse() {
            when(mock.write(anyString())).thenAnswer(invocation -> {
                synchronized (frames) {
                    if (ended.get()) {
                        return Future.failedFuture("Response has already been ended");
                    }
                    frames.add(invocation.getArgument(0));
                    Promise<Void> promise = Promise.promise();
                    pending.add(promise);
                    return promise.future();
                }
            });
            when(mock.end()).thenAnswer(invocation -> {
                ended.set(true);
                return Future.succeededFuture();
            });
            when(mock.ended()).thenAnswer(invocation -> ended.get());
            when(mock.closed()).thenReturn(false);
        }

        void completeAll() {
            List<Promise<Void>> toComplete;
            synchronized (frames) {
                toComplete = List.copyOf(pending);
                pending.clear();
            }
            toComplete.forEach(Promise::tryComplete);
        }

        void completeOne() {
            Promise<Void> next;
            synchronized (frames) {
                next = pending.isEmpty() ? null : pending.removeFirst();
            }
            if (next != null) {
                next.tryComplete();
            }
        }

        boolean ended() {
            return ended.get();
        }

        long eventBytes() {
            synchronized (frames) {
                return frames.stream().filter(frame -> frame.startsWith("id: ")).mapToLong(SseSubscriber::utf8Length).sum();
            }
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
