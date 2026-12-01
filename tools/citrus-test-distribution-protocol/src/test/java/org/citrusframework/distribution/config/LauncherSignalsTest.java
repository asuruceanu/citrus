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

package org.citrusframework.distribution.config;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.parallel.ResourceLock;
import sun.misc.Signal;
import sun.misc.SignalHandler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisabledOnOs(OS.WINDOWS)
@ResourceLock("citrus-dist-launcher-signals")
class LauncherSignalsTest {

    @Test
    void shouldRunActionOnceOnInterrupt() throws Exception {
        Signal term = new Signal("TERM");
        Signal interrupt = new Signal("INT");
        SignalHandler previousTerm = Signal.handle(term, SignalHandler.SIG_DFL);
        SignalHandler previousInt = Signal.handle(interrupt, SignalHandler.SIG_DFL);
        try {
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch ran = new CountDownLatch(1);

            assertTrue(LauncherSignals.onTermination(() -> {
                runs.incrementAndGet();
                ran.countDown();
            }));
            Signal.raise(interrupt);

            assertTrue(ran.await(5, TimeUnit.SECONDS), "action must run on INT");
            Thread.sleep(200);
            assertEquals(1, runs.get());
        } finally {
            Signal.handle(term, previousTerm);
            Signal.handle(interrupt, previousInt);
        }
    }
}
