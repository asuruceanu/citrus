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

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.LongAdder;

import io.vertx.core.http.HttpServerResponse;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.CoordinatorEvent;
import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.PartitionRecord;
import org.citrusframework.distribution.model.SessionStatus;
import org.citrusframework.distribution.model.SessionSummary;
import org.citrusframework.distribution.model.TestExecutionRecord;
import org.citrusframework.distribution.store.DistributionStore;
import org.citrusframework.distribution.store.DistributionStore.RecoverableWork;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Publishes monotonically sequenced SSE events per session and globally, supporting Last-Event-ID replay.
 */
public final class CoordinatorEventStreamHub {

    private static final Logger LOG = LoggerFactory.getLogger(CoordinatorEventStreamHub.class);

    private static final int MAX_GLOBAL_HISTORY = 2_000;

    private final DistributionStore store;
    private final Duration replayWait;
    private final LongAdder slowClientDisconnects = new LongAdder();
    private final Map<String, Set<SseSubscriber>> sessionSubscribers = new ConcurrentHashMap<>();
    private final Set<SseSubscriber> globalSubscribers = new CopyOnWriteArraySet<>();

    private final Set<HttpServerResponse> dashboardSubscribers = new CopyOnWriteArraySet<>();
    private final Set<String> dashboardChanges = new HashSet<>();

    private final Map<HttpServerResponse, java.util.function.BooleanSupplier> guards = new ConcurrentHashMap<>();

    void guard(HttpServerResponse response, java.util.function.BooleanSupplier allowed) {
        guards.put(response, allowed);
    }

    void forget(HttpServerResponse response) { guards.remove(response); }

    // The dashboard reads snapshots. It only needs to know which kinds of data changed.
    void subscribeDashboard(HttpServerResponse response) {
        prepareSseHeaders(response);
        response.closeHandler(v -> dashboardSubscribers.remove(response));
        response.exceptionHandler(err -> dashboardSubscribers.remove(response));
        dashboardSubscribers.add(response);
    }

    void flushDashboardChanges() {
        Set<String> changes;
        synchronized (dashboardChanges) {
            if (dashboardChanges.isEmpty()) {
                return;
            }
            changes = Set.copyOf(dashboardChanges);
            dashboardChanges.clear();
        }
        String frame = "event: dashboard.updated\ndata: " + DistributionJson.toJson(changes) + "\n\n";
        for (HttpServerResponse response : dashboardSubscribers) {
            if (!guards.getOrDefault(response, () -> true).getAsBoolean() || response.writeQueueFull()) {
                // EventSource reconnects and the UI fetches a fresh snapshot.
                dashboardSubscribers.remove(response);
                closeQuietly(response);
            } else {
                response.write(frame).onFailure(err -> dashboardSubscribers.remove(response));
            }
        }
    }

    public CoordinatorEventStreamHub(DistributionStore store) {
        this(store, SseSubscriber.DEFAULT_REPLAY_WAIT);
    }

    /**
     * @param replayWait how long replay waits for a slow client to drain before disconnecting it
     */
    CoordinatorEventStreamHub(DistributionStore store, Duration replayWait) {
        this.store = store;
        if (store.workerReservations() != null) store.workerReservations().onStartupEvent(this, this::broadcastEvent);
        this.replayWait = replayWait;
    }

    /**
     * Event stream clients disconnected because they fell more than {@link SseSubscriber#MAX_UNSENT_BYTES} behind.
     */
    public long slowClientDisconnects() {
        return slowClientDisconnects.sum();
    }

    public CoordinatorEvent publish(String type, String sessionId, String partitionId, String workerId, Map<String, Object> data) {
        return publish(type, sessionId, partitionId, workerId, data, null, null, List.of());
    }

    synchronized CoordinatorEvent publish(String type, String sessionId, String partitionId, String workerId,
                                          Map<String, Object> data, String deliveryId, TestExecutionRecord result, List<PartitionRecord> partitions) {
        return publish(type, sessionId, partitionId, workerId, data, deliveryId, result, partitions, null);
    }

    /**
     * Commits the event, its result and a failed test's {@code output} (saved under the result's id, never broadcast)
     * in one transaction, then broadcasts the event.
     */
    synchronized CoordinatorEvent publish(String type, String sessionId, String partitionId, String workerId,
                                          Map<String, Object> data, String deliveryId, TestExecutionRecord result,
                                          List<PartitionRecord> partitions, FailureOutput output) {
        long timestamp = System.currentTimeMillis();
        Map<String, Object> eventData = data == null ? Map.of() : data;
        var stored = new CoordinatorEvent(0, type, sessionId, partitionId, workerId, timestamp, eventData);
        long sequence = output == null
                ? store.appendEvent(stored, deliveryId, result, partitions)
                : store.appendEvent(stored, deliveryId, result, partitions, output);
        CoordinatorEvent event = new CoordinatorEvent(sequence, type, sessionId, partitionId, workerId, timestamp, eventData);

        if (sequence > 0) broadcastEvent(event);
        return event;
    }

    /**
     * Commits a worker's test-event batch and broadcasts it. Called without the coordinator's monitor, and must never
     * take it: the lock order is coordinator, then hub. Throws
     * {@link org.citrusframework.distribution.store.DuplicateDeliveryException} when another delivery of the same
     * batch committed first; then nothing is stored or broadcast.
     */
    void publishTestEvents(String deliveryId, List<DistributionStore.TestEventWrite> writes) {
        var encoded = writes.stream().map(DistributionStore.TestEventWrite::encodeEvent).toList();
        commitAndBroadcastTestEvents(deliveryId, encoded, false);
    }

    void publishLocalTestEvents(List<DistributionStore.TestEventWrite> writes) {
        var encoded = writes.stream().map(DistributionStore.TestEventWrite::encodeEvent).toList();
        commitAndBroadcastTestEvents(null, encoded, true);
    }

    private synchronized void commitAndBroadcastTestEvents(
            String deliveryId, List<DistributionStore.TestEventWrite> writes, boolean local) {
        List<Long> sequences = local ? store.appendLocalTestEvents(writes) : store.appendTestEvents(deliveryId, writes);
        for (int i = 0; i < writes.size(); i++) {
            var event = writes.get(i).event();
            broadcastEvent(new CoordinatorEvent(sequences.get(i), event.type(), event.sessionId(), event.partitionId(),
                    event.workerId(), event.timestamp(), event.data()));
        }
    }

    synchronized long publishSubmission(RecoverableWork work, List<PartitionRecord> partitions, Map<String, Object> data) {
        return publishSubmission(work, partitions, List.of(), data);
    }

    synchronized long publishSubmission(RecoverableWork work, List<PartitionRecord> partitions,
                                        List<DistributionStore.LendingPreference> lendingPreferences,
                                        Map<String, Object> data) {
        long timestamp = work.response().acceptedAt() == null ? System.currentTimeMillis() : work.response().acceptedAt();
        var event = new CoordinatorEvent(0, "work.submitted", work.sessionId(), null, null, timestamp, data);
        long sequence = store.saveWorkSubmission(work, partitions, lendingPreferences, event);
        broadcastEvent(new CoordinatorEvent(sequence, event.type(), event.sessionId(), null, null, timestamp, data));
        return sequence;
    }

    synchronized void finishSession(String type, String sessionId, long finishedAt, SessionStatus status,
                                    SessionSummary summary, String reason, Map<String, Object> data, List<PartitionRecord> endedPartitions) {
        var event = new CoordinatorEvent(0, type, sessionId, null, null, finishedAt, data);
        long sequence = store.finishSession(event, status, summary, reason, endedPartitions);
        if (sequence > 0) {
            broadcastEvent(new CoordinatorEvent(sequence, type, sessionId, null, null, finishedAt, data));
        } else {
            closeSessionSubscribers(sessionId);
        }
    }

    synchronized void reconcileFinishedSession(String sessionId) {
        store.reconcileFinishedSession(sessionId);
        closeSessionSubscribers(sessionId);
    }

    // A previous terminal commit may never have been broadcast here. Reconnect from the last delivered
    // cursor to recover the original event, including any earlier events that the client has yet to see.
    private void closeSessionSubscribers(String sessionId) {
        var subscribers = sessionSubscribers.remove(sessionId);
        if (subscribers != null) subscribers.forEach(SseSubscriber::close);
    }

    // Runs under the hub lock, so subscribers see events in commit order, which is sequence order. The event is
    // already committed, so a broadcast failure must not reach the publisher: it would treat the commit as failed.
    private void broadcastEvent(CoordinatorEvent event) {
        try {
            deliverEvent(event);
        } catch (RuntimeException e) {
            LOG.warn("Failed to broadcast committed event {} ({}) to subscribers", event.sequence(), event.type(), e);
        }
    }

    private void deliverEvent(CoordinatorEvent event) {
        String sessionId = event.sessionId();
        String type = event.type();
        if (!dashboardSubscribers.isEmpty()) {
            synchronized (dashboardChanges) {
                dashboardChanges.add(type);
            }
        }
        if (globalSubscribers.isEmpty() && (sessionId == null || !sessionSubscribers.containsKey(sessionId))) {
            return;
        }
        String formatted = SseSubscriber.format(event);
        long bytes = SseSubscriber.utf8Length(formatted);
        broadcast(globalSubscribers, event, formatted, bytes);
        if (sessionId != null) {
            Set<SseSubscriber> subs = sessionSubscribers.get(sessionId);
            if (subs != null) {
                // A session subscriber ends its own stream once it has written the completion event.
                broadcast(subs, event, formatted, bytes);
                if ("session.completed".equals(type) || "session.aborted".equals(type)) {
                    sessionSubscribers.remove(sessionId);
                }
            }
        }
    }

    /**
     * Streams the session's events after {@code afterSequence}, then follows live events until the session ends.
     * Blocks while replaying from the store, so call it off the event loop. Publishers are not held up meanwhile.
     */
    public void subscribeSession(String sessionId, long afterSequence, HttpServerResponse response) {
        subscribeSession(sessionId, afterSequence, response, false, null);
    }

    void subscribeSession(String sessionId, long afterSequence, HttpServerResponse response, boolean replayOnly,
                          String submissionId) {
        Set<String> partitions = null;
        if (submissionId != null) {
            var receipt = store.findWorkSubmission(sessionId, submissionId);
            if (receipt.isEmpty()) {
                response.setStatusCode(404).end();
                return;
            }
            partitions = Set.copyOf(receipt.get().partitionIds());
        }
        prepareSseHeaders(response);
        var subscriber = new SseSubscriber(response, afterSequence, true, "session", slowClientDisconnects::increment,
                replayWait, partitions);
        subscriber.guard(guards.getOrDefault(response, () -> true));
        response.closeHandler(v -> removeSessionSubscriber(sessionId, subscriber));
        response.exceptionHandler(err -> removeSessionSubscriber(sessionId, subscriber));
        synchronized (this) {
            if (!replayOnly) sessionSubscribers.compute(sessionId, (id, subs) -> {
                Set<SseSubscriber> registered = subs == null ? new CopyOnWriteArraySet<>() : subs;
                registered.add(subscriber);
                return registered;
            });
        }
        try {
            if (partitions == null) {
                store.replayEvents(sessionId, afterSequence, 0, subscriber::replayed);
            } else {
                store.replaySubmissionEvents(sessionId, afterSequence, partitions, event -> {
                    subscriber.replayed(event);
                    return !subscriber.closed();
                });
            }
            subscriber.goLive();
            if (!subscriber.closed()
                    && (replayOnly || store.findSession(sessionId).map(record -> record.status() != SessionStatus.RUNNING).orElse(false))) {
                // The status and its completion event commit together, and the event is broadcast before the hub
                // lock is released. Taking the lock once makes sure that event has reached this subscriber.
                synchronized (this) {
                    subscriber.close();
                }
            }
        } catch (RuntimeException e) {
            subscriber.close();
            throw e;
        } finally {
            if (subscriber.closed()) {
                removeSessionSubscriber(sessionId, subscriber);
            }
        }
    }

    /**
     * Streams up to the most recent {@value #MAX_GLOBAL_HISTORY} events after {@code afterSequence}, then follows
     * live events. Blocks while replaying from the store, so call it off the event loop.
     */
    public void subscribeGlobal(long afterSequence, HttpServerResponse response) {
        prepareSseHeaders(response);
        var subscriber = new SseSubscriber(response, afterSequence, false, "global", slowClientDisconnects::increment,
                replayWait, null);
        subscriber.guard(guards.getOrDefault(response, () -> true));
        response.closeHandler(v -> globalSubscribers.remove(subscriber));
        response.exceptionHandler(err -> globalSubscribers.remove(subscriber));
        synchronized (this) {
            globalSubscribers.add(subscriber);
        }
        try {
            store.replayEvents(null, afterSequence, MAX_GLOBAL_HISTORY, subscriber::replayed);
            subscriber.goLive();
        } catch (RuntimeException e) {
            subscriber.close();
            globalSubscribers.remove(subscriber);
            throw e;
        }
    }

    private void removeSessionSubscriber(String sessionId, SseSubscriber subscriber) {
        sessionSubscribers.computeIfPresent(sessionId, (id, subs) -> {
            subs.remove(subscriber);
            return subs.isEmpty() ? null : subs;
        });
    }

    private void prepareSseHeaders(HttpServerResponse response) {
        response.setChunked(true);
        response.putHeader("Content-Type", "text/event-stream;charset=UTF-8");
        response.putHeader("Cache-Control", "no-cache");
        response.write(": connected\n\n");
    }

    private void broadcast(Set<SseSubscriber> subscribers, CoordinatorEvent event, String frame, long bytes) {
        for (SseSubscriber subscriber : subscribers) {
            if (!subscriber.closed()) {
                try {
                    subscriber.offer(event, frame, bytes);
                } catch (RuntimeException e) {
                    LOG.warn("Closing an event stream subscriber after a failed write of event {}", event.sequence(), e);
                    subscriber.close();
                }
            }
            // Drop subscribers whose response is gone, whose write failed, or which just ended their stream.
            if (subscriber.closed()) {
                subscribers.remove(subscriber);
            }
        }
    }

    private void closeQuietly(HttpServerResponse response) {
        try {
            if (!response.ended() && !response.closed()) {
                response.end();
            }
        } catch (Exception ignored) {
            // Ignored
        }
    }
}
