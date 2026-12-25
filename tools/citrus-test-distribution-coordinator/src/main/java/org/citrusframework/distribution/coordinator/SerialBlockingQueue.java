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

import java.util.concurrent.Callable;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;

/**
 * Runs blocking tasks one at a time, in submission order, on Vert.x worker threads.
 * Separate queues run independently of each other.
 */
final class SerialBlockingQueue {

    private final Vertx vertx;
    private Future<?> tail = Future.succeededFuture();

    SerialBlockingQueue(Vertx vertx) {
        this.vertx = vertx;
    }

    /** Runs task on a worker thread after every earlier task of this queue has finished, whether it succeeded or failed. */
    synchronized <T> Future<T> submit(Callable<T> task) {
        Future<T> next = tail.transform(ignored -> freshStack()).compose(ignored -> vertx.executeBlocking(task, false));
        tail = next;
        return next;
    }

    /**
     * Completes in a new event loop turn. A task that ends before its result is listened for would otherwise start the
     * next one inside its own callback, and a long queue of those overflows the stack and never finishes.
     */
    private Future<Void> freshStack() {
        Promise<Void> turn = Promise.promise();
        vertx.runOnContext(turn::complete);
        return turn.future();
    }
}
