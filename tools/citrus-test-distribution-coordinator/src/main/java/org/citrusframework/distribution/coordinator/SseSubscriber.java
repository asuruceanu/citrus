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

import java.util.ArrayDeque;
import java.util.Deque;

import io.vertx.core.http.HttpServerResponse;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.CoordinatorEvent;

/**
 * One SSE stream that first catches up from the store and then follows live events.
 * <p>
 * While catching up, live events are buffered. {@link #goLive()} writes the buffered events the replay did not cover
 * and switches to writing live events directly. Every write skips events at or below the last written sequence, so
 * the stream never repeats an event or goes back in sequence. All methods synchronize on this subscriber only.
 */
final class SseSubscriber {

    private final HttpServerResponse response;
    private final boolean endsWithSession;
    private final Deque<Frame> buffer = new ArrayDeque<>();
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
        this.response = response;
        this.lastSent = afterSequence;
        this.endsWithSession = endsWithSession;
    }

    void offer(CoordinatorEvent event) {
        offer(event, format(event));
    }

    synchronized void offer(CoordinatorEvent event, String frame) {
        if (live) {
            write(event.sequence(), event.type(), frame);
        } else if (!closed) {
            buffer.addLast(new Frame(event.sequence(), event.type(), frame));
        }
    }

    synchronized void replayed(CoordinatorEvent event) {
        // Every event at or after the first buffered one is in the buffer, in order. Leave those to goLive.
        if (!buffer.isEmpty() && event.sequence() >= buffer.peekFirst().sequence()) {
            return;
        }
        write(event.sequence(), event.type(), format(event));
    }

    synchronized void goLive() {
        while (!buffer.isEmpty()) {
            Frame frame = buffer.pollFirst();
            write(frame.sequence(), frame.type(), frame.text());
        }
        live = true;
    }

    boolean closed() {
        return closed || response.closed() || response.ended();
    }

    /**
     * Ends the stream. Later events are dropped.
     */
    synchronized void close() {
        closed = true;
        buffer.clear();
        try {
            if (!response.ended() && !response.closed()) {
                response.end();
            }
        } catch (Exception ignored) {
            // The client is already gone.
        }
    }

    private void write(long sequence, String type, String frame) {
        if (sequence <= lastSent || closed()) {
            return;
        }
        lastSent = sequence;
        response.write(frame).onFailure(err -> closed = true);
        if (endsWithSession && ("session.completed".equals(type) || "session.aborted".equals(type))) {
            close();
        }
    }

    static String format(CoordinatorEvent event) {
        return "id: " + event.sequence() + "\n"
                + "event: " + event.type() + "\n"
                + "data: " + DistributionJson.toJson(event) + "\n\n";
    }

    private record Frame(long sequence, String type, String text) {
    }
}
