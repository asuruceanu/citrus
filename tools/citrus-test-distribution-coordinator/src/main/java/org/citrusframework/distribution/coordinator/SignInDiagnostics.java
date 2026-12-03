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

import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Aggregates sign-in failures without collecting submitted identities, request data or secret values. */
final class SignInDiagnostics {
    private static final Logger LOG = LoggerFactory.getLogger(SignInDiagnostics.class);
    private final AtomicLong nextReport = new AtomicLong(Long.MIN_VALUE);

    boolean shouldReport(long now) {
        long next = nextReport.get();
        return now >= next && nextReport.compareAndSet(next, now + 60_000);
    }

    void failed() {
        if (shouldReport(System.currentTimeMillis())) LOG.info("An authentication attempt was unsuccessful");
    }
}
