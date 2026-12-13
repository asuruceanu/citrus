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

package org.citrusframework.distribution.provisioning;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable dispatch input, also used for recovery. Settings are the snapshot for this pool
 * configuration revision and may contain credential references. Requirements use the
 * coordinator's capability keys and values.
 */
public record WorkerReservation(String reservationId, String sessionId, String poolId, long configurationRevision,
                                Map<String, String> settings, Map<String, String> requirements) {
    public WorkerReservation {
        ProviderDescriptor.requireText(reservationId, "reservation ID");
        ProviderDescriptor.requireText(sessionId, "session ID");
        ProviderDescriptor.requireText(poolId, "pool ID");
        if (configurationRevision < 1) {
            throw new IllegalArgumentException("Pool configuration revision must be positive");
        }
        settings = Map.copyOf(settings);
        requirements = Map.copyOf(requirements);
    }

    /** Execution slots authorized for each runner in this immutable pool revision. */
    public static int maxSlotsPerWorker(Map<String, String> settings) {
        return switch (settings.getOrDefault("maxSlotsPerWorker", "1")) {
            case "1" -> 1;
            case "2" -> 2;
            default -> throw new IllegalArgumentException("maxSlotsPerWorker must be 1 or 2");
        };
    }

    /** Lookup and release use the same identity and original settings. The handle may still be unknown. */
    public record Lookup(WorkerReservation reservation, String handle, Instant dispatchClaimedAt) {
        public Lookup(WorkerReservation reservation, String handle) {
            this(reservation, handle, null);
        }

        public Lookup {
            Objects.requireNonNull(reservation, "reservation");
        }
    }

    /**
     * A provider observation. The opaque handle may be null. A diagnostic is safe for the
     * audit log and must omit credentials, raw responses and sensitive settings.
     */
    public record Result(State state, String handle, String diagnostic, Instant lastObservedAt, Diagnostic reason) {
        public Result(State state, String handle, String diagnostic, Instant lastObservedAt) {
            this(state, handle, diagnostic, lastObservedAt, null);
        }

        public Result {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(lastObservedAt, "lastObservedAt");
        }
    }

    /** Stable, nonsecret evidence codes for audit and recovery. */
    public enum Diagnostic { RETRY_BEFORE_DISPATCH, ACCESS_DENIED, IDENTITY_UNVERIFIED, DISPATCH_REJECTED, CANCELLATION_ACCEPTED }

    public enum State {
        QUEUED,
        /** The external job is running. CTD separately authenticates and admits the worker. */
        ACTIVE,
        /** A positively correlated job has finished. */
        TERMINAL,
        /** Definitive evidence establishes that this reservation never created capacity. */
        ABSENT,
        /** Inconclusive evidence, including an ambiguous dispatch, denied lookup or empty listing. */
        UNKNOWN
    }
}
