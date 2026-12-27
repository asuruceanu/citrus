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

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TransferRetryTest {

    private final AtomicInteger calls = new AtomicInteger();

    @Test
    void repeatsAFailedTransferUntilItSucceeds() throws Exception {
        assertThat(TransferRetry.retry(() -> failUntil(3), Duration.ofMillis(1))).isEqualTo("done");
        assertThat(calls).hasValue(3);
    }

    @Test
    void givesUpWithTheLastFailure() {
        assertThatThrownBy(() -> TransferRetry.retry(() -> failUntil(10), Duration.ofMillis(1)))
                .isInstanceOf(IOException.class).hasMessage("failure 3");
        assertThat(calls).hasValue(3);
    }

    @Test
    void stopsWhenInterrupted() {
        assertThatThrownBy(() -> TransferRetry.retry(() -> {
            Thread.currentThread().interrupt();
            return failUntil(10);
        }, Duration.ofMinutes(1))).isInstanceOf(InterruptedException.class);
        assertThat(calls).hasValue(1);
    }

    private String failUntil(int success) throws IOException {
        int call = calls.incrementAndGet();
        if (call < success) {
            throw new IOException("failure " + call);
        }
        return "done";
    }
}
