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

import java.util.List;
import java.util.Map;

/**
 * Coordinator-side extension for provisioning one worker per reservation. Install an implementation
 * with a public no-argument constructor using {@link java.util.ServiceLoader}. The coordinator
 * can share an instance across concurrent reservations. Calls that perform I/O may block.
 */
public interface WorkerProvisioner {

    /** Stable catalogue metadata. Discovery must work without credentials or network access. */
    ProviderDescriptor descriptor();

    /**
     * Checks proposed settings, including server-side credential references, without saving them
     * or requesting capacity. An empty list means validation succeeded.
     */
    List<ProviderDescriptor.ValidationError> validate(Map<String, String> settings);

    /**
     * Requests capacity correlated to the stable reservation ID. An ambiguous send yields
     * UNKNOWN, even if the handle was lost. The caller must reconcile it before another dispatch.
     */
    WorkerReservation.Result request(WorkerReservation reservation);

    enum CheckStage { CREDENTIAL_REFERENCE, AUTHENTICATION, DESTINATION, EXECUTION_PERMISSION, EXECUTION_DEFINITION }
    enum CheckOutcome { PASSED, FAILED, UNVERIFIED, SKIPPED }
    record Check(CheckStage stage, CheckOutcome outcome) {}
    record ValidationReport(List<ProviderDescriptor.ValidationError> errors, List<Check> checks) {
        public ValidationReport {
            errors = List.copyOf(errors);
            checks = List.copyOf(checks);
        }
    }

    /** Optional evidence for a read-only check. Stages carry no credential values or provider response bodies. */
    default ValidationReport checkConfiguration(Map<String, String> settings) {
        return new ValidationReport(validate(settings), List.of());
    }

    /** Whether dispatch requires an active registration key bound to the reservation's pool. */
    default boolean requiresPoolRegistrationKey() {
        return false;
    }

    /** Captures resolved, nonsecret identities in the immutable configuration revision. */
    default Map<String, String> snapshot(Map<String, String> settings) {
        return Map.copyOf(settings);
    }

    /** Checks a short-lived workload assertion against the original reservation and positively correlated run. */
    default java.util.Optional<Identity> verifyIdentity(WorkerReservation.Lookup lookup, String assertion) {
        return java.util.Optional.empty();
    }

    record Identity(String handle, String attempt, java.time.Instant expiresAt) {}

    /** Observes the original reservation and returns its recovered handle when known. */
    WorkerReservation.Result lookup(WorkerReservation.Lookup lookup);

    /**
     * Idempotently requests release of the correlated worker, queued or running. Report the last
     * observed state until termination is confirmed. Acceptance of cancellation alone is insufficient.
     */
    WorkerReservation.Result release(WorkerReservation.Lookup lookup);
}
