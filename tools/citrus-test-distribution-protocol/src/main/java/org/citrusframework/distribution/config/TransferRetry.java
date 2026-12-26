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

/** Repeats a small transfer to or from the coordinator, so that one network error does not lose the file. */
public final class TransferRetry {

    private static final int ATTEMPTS = 3;
    private static final Duration PAUSE = Duration.ofSeconds(1);

    private TransferRetry() {
    }

    /** A transfer that can start again from the beginning. */
    @FunctionalInterface
    public interface Transfer<T> {
        T run() throws IOException, InterruptedException;
    }

    /**
     * Runs the transfer up to three times, with a short pause after an {@link IOException}.
     *
     * @throws IOException the last failure
     */
    public static <T> T retry(Transfer<T> transfer) throws IOException, InterruptedException {
        return retry(transfer, PAUSE);
    }

    static <T> T retry(Transfer<T> transfer, Duration pause) throws IOException, InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                return transfer.run();
            } catch (IOException e) {
                if (attempt == ATTEMPTS) {
                    throw e;
                }
                Thread.sleep(pause);
            }
        }
    }
}
