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

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import io.vertx.core.http.HttpServerResponse;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.CoordinatorEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One SSE stream that first catches up from the store and then follows live events.
 * <p>
 * While catching up, live events are buffered. {@link #goLive()} writes the buffered events the replay did not cover
 * and switches to writing live events directly. Every write skips events at or below the last written sequence, so
 * the stream never repeats an event or goes back in sequence. All methods synchronize on this subscriber only.
 * <p>
 * A client may fall behind by at most {@link #MAX_UNSENT_BYTES}: bytes handed to the response whose write has not
 * completed yet, or bytes waiting in the catch-up buffer. A live event or a buffered event past that limit ends the
 * stream; the client reconnects with {@code Last-Event-ID} and resumes after the last event written. Replay runs on
 * a worker thread, inside the store's replay transaction, and instead waits for the client to drain. All of its waits
 * share one deadline, the replay wait after replay starts, so a slow client cannot hold the worker thread or the
 * store connection for longer; past it the stream ends the same way.
 * A single frame larger than the limit is still written when nothing else is pending.
 */
final class SseSubscriber {

    static final long MAX_UNSENT_BYTES = 1024 * 1024;
    static final Duration DEFAULT_REPLAY_WAIT = Duration.ofSeconds(10);

    private static final Logger LOG = LoggerFactory.getLogger(SseSubscriber.class);
    private static final long WAIT_SLICE_MILLIS = 100;

    private final HttpServerResponse response;
    private final boolean endsWithSession;
    private final Set<String> partitions;
    private final String kind;
    private final Runnable onSlowDisconnect;
    private final long replayWaitNanos;
    // Set by the first replay or goLive call; only the replaying thread reads or writes it.
    private long replayDeadline;
    private boolean replayStarted;
    private final Deque<Frame> buffer = new ArrayDeque<>();
    // Written but not yet completed. Decremented from write completions, which may run on the event loop: they
    // never take this subscriber's monitor, only drainSignal's, so they cannot deadlock with a writer.
    private final AtomicLong unsent = new AtomicLong();
    private final Object drainSignal = new Object();
    private long bufferedBytes;
    private long lastSent;
    private boolean live;
    private volatile boolean closed;

    /**
     * A subscriber whose stream stays open across session completions, as the global stream does.
     */
    SseSubscriber(HttpServerResponse response, long afterSequence) {
        this(response, afterSequence, false);
    }

    /**
     * @param endsWithSession whether a {@code session.completed} or {@code session.aborted} event ends the stream
     */
    SseSubscriber(HttpServerResponse response, long afterSequence, boolean endsWithSession) {
        this(response, afterSequence, endsWithSession, endsWithSession ? "session" : "global", () -> { },
                DEFAULT_REPLAY_WAIT, null);
    }

    /**
     * @param kind             names the stream in the slow-client log message
     * @param onSlowDisconnect runs once when this stream is ended because the client fell too far behind
     * @param replayWait       the total time replay and goLive may wait for the client to drain before the stream
     *                         ends
     */
    SseSubscriber(HttpServerResponse response, long afterSequence, boolean endsWithSession, String kind,
                  Runnable onSlowDisconnect, Duration replayWait, Set<String> partitions) {
        this.response = response;
        this.partitions = partitions;
        this.lastSent = afterSequence;
        this.endsWithSession = endsWithSession;
        this.kind = kind;
        this.onSlowDisconnect = onSlowDisconnect;
        this.replayWaitNanos = replayWait.toNanos();
    }

    private boolean accepts(CoordinatorEvent event) {
        return partitions == null || (event.partitionId() != null && partitions.contains(event.partitionId()))
                || "session.completed".equals(event.type()) || "session.aborted".equals(event.type());
    }

    void offer(CoordinatorEvent event) {
        offer(event, format(event));
    }

    void offer(CoordinatorEvent event, String frame) {
        offer(event, frame, utf8Length(frame));
    }

    /**
     * Writes or buffers a live event of {@code bytes} UTF-8 bytes. Called under the hub lock, so it never waits: a
     * client too far behind is disconnected instead.
     */
    synchronized void offer(CoordinatorEvent event, String frame, long bytes) {
        if (closed() || event.sequence() <= lastSent || !accepts(event)) {
            return;
        }
        if (live) {
            if (!hasRoom(unsent.get(), bytes)) {
                disconnectSlowClient();
                return;
            }
            write(event.sequence(), event.type(), frame, bytes);
        } else {
            if (!hasRoom(bufferedBytes, bytes)) {
                disconnectSlowClient();
                return;
            }
            buffer.addLast(new Frame(event.sequence(), event.type(), frame, bytes));
            bufferedBytes += bytes;
        }
    }

    /**
     * Writes one replayed event. Called on a worker thread, so it waits (without this subscriber's monitor, so live
     * events keep flowing into the buffer) for the client to drain before writing.
     */
    void replayed(CoordinatorEvent event) {
        startReplay();
        synchronized (this) {
            if (closed() || event.sequence() <= lastSent || !accepts(event) || coveredByBuffer(event.sequence())) {
                return;
            }
        }
        String frame = format(event);
        long bytes = utf8Length(frame);
        if (!awaitRoom(bytes)) {
            return;
        }
        synchronized (this) {
            // Live events may have reached the buffer meanwhile. Leave those to goLive.
            if (!coveredByBuffer(event.sequence())) {
                write(event.sequence(), event.type(), frame, bytes);
            }
        }
    }

    /**
     * Writes the buffered events, waiting for the client to drain like {@link #replayed}, then switches to live.
     */
    void goLive() {
        startReplay();
        while (true) {
            Frame next;
            synchronized (this) {
                if (closed()) {
                    return;
                }
                next = buffer.peekFirst();
                if (next == null) {
                    live = true;
                    return;
                }
                if (next.sequence() <= lastSent) {
                    pollBuffer();
                    continue;
                }
            }
            if (!awaitRoom(next.bytes())) {
                return;
            }
            synchronized (this) {
                // Only goLive takes from the buffer; close clears it.
                if (buffer.peekFirst() == next) {
                    pollBuffer();
                    write(next.sequence(), next.type(), next.text(), next.bytes());
                }
            }
        }
    }

    private java.util.function.BooleanSupplier allowed = () -> true;

    void guard(java.util.function.BooleanSupplier access) {
        allowed = access;
    }

    boolean closed() {
        if (!closed && !allowed.getAsBoolean()) close();
        return closed || response.closed() || response.ended();
    }

    /**
     * Ends the stream. Later events are dropped.
     */
    synchronized void close() {
        closed = true;
        buffer.clear();
        bufferedBytes = 0;
        try {
            if (!response.ended() && !response.closed()) {
                response.end();
            }
        } catch (Exception ignored) {
            // The client is already gone.
        }
        signalDrain();
    }

    private boolean coveredByBuffer(long sequence) {
        // Every event at or after the first buffered one is in the buffer, in order.
        return !buffer.isEmpty() && sequence >= buffer.peekFirst().sequence();
    }

    private void pollBuffer() {
        bufferedBytes -= buffer.pollFirst().bytes();
    }

    private static boolean hasRoom(long pending, long bytes) {
        return pending == 0 || pending + bytes <= MAX_UNSENT_BYTES;
    }

    /**
     * Waits until {@code bytes} more fit under the limit, at most until the stream's replay deadline. Returns false,
     * having ended the stream, when the client did not drain in time, or when the stream ended meanwhile.
     */
    private void startReplay() {
        if (!replayStarted) {
            replayStarted = true;
            replayDeadline = System.nanoTime() + replayWaitNanos;
        }
    }

    private boolean awaitRoom(long bytes) {
        long deadline = replayDeadline;
        boolean interrupted = false;
        while (!hasRoom(unsent.get(), bytes)) {
            long remaining = deadline - System.nanoTime();
            if (closed() || remaining <= 0) {
                break;
            }
            // Holding drainSignal, touch nothing but the counter and the flag: write completions take drainSignal
            // on the event loop, and this must never wait for the subscriber's monitor or the response.
            synchronized (drainSignal) {
                if (!hasRoom(unsent.get(), bytes) && !closed) {
                    try {
                        // Sliced so a client that went away without a completion is noticed.
                        drainSignal.wait(Math.max(1, Math.min(WAIT_SLICE_MILLIS,
                                TimeUnit.NANOSECONDS.toMillis(remaining))));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        interrupted = true;
                    }
                }
            }
            if (interrupted) {
                close();
                return false;
            }
        }
        if (closed()) {
            return false;
        }
        if (hasRoom(unsent.get(), bytes)) {
            return true;
        }
        synchronized (this) {
            disconnectSlowClient();
        }
        return false;
    }

    // Caller holds this subscriber's monitor, so a stream is counted at most once.
    private void disconnectSlowClient() {
        if (closed()) {
            return;
        }
        close();
        onSlowDisconnect.run();
        LOG.warn("Disconnected a slow {} event stream client that fell more than {} bytes behind after event {}; "
                + "it can resume with Last-Event-ID", kind, MAX_UNSENT_BYTES, lastSent);
    }

    private void write(long sequence, String type, String frame, long bytes) {
        if (sequence <= lastSent || closed()) {
            return;
        }
        unsent.addAndGet(bytes);
        try {
            response.write(frame).onComplete(result -> {
                if (result.failed()) {
                    closed = true;
                }
                unsent.addAndGet(-bytes);
                signalDrain();
            });
        } catch (RuntimeException e) {
            unsent.addAndGet(-bytes);
            throw e;
        }
        // Only a frame handed to the response counts as sent, so a reconnect resumes right after it.
        lastSent = sequence;
        if (endsWithSession && ("session.completed".equals(type) || "session.aborted".equals(type))) {
            close();
        }
    }

    private void signalDrain() {
        synchronized (drainSignal) {
            drainSignal.notifyAll();
        }
    }

    static long utf8Length(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    static String format(CoordinatorEvent event) {
        return "id: " + event.sequence() + "\n"
                + "event: " + event.type() + "\n"
                + "data: " + DistributionJson.toJson(event) + "\n\n";
    }

    private record Frame(long sequence, String type, String text, long bytes) {
    }
}
