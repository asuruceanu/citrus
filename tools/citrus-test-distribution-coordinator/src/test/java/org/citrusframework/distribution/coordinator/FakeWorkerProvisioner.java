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

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.citrusframework.distribution.provisioning.ProviderDescriptor;
import org.citrusframework.distribution.provisioning.WorkerProvisioner;
import org.citrusframework.distribution.provisioning.WorkerReservation;

/** External state survives a simulated coordinator restart. The test controls cancellation confirmation. */
public class FakeWorkerProvisioner implements WorkerProvisioner {
    final Map<String, WorkerReservation.State> jobs = new HashMap<>();
    int dispatches;
    int releases;
    long now;
    boolean loseNextReply;
    boolean retryCredentials;

    @Override
    public ProviderDescriptor descriptor() {
        return new ProviderDescriptor("fake", "Fake", 1, null, List.of(),
                Map.of("small", new ProviderDescriptor.RunnerProfile(1, Map.of("os", "linux"))));
    }

    @Override
    public List<ProviderDescriptor.ValidationError> validate(Map<String, String> settings) {
        return List.of();
    }

    @Override
    public WorkerReservation.Result request(WorkerReservation reservation) {
        if (retryCredentials) {
            retryCredentials = false;
            return new WorkerReservation.Result(WorkerReservation.State.UNKNOWN, null, "", Instant.ofEpochMilli(now),
                    WorkerReservation.Diagnostic.RETRY_BEFORE_DISPATCH);
        }
        dispatches++;
        jobs.put(reservation.reservationId(), WorkerReservation.State.QUEUED);
        if (loseNextReply) {
            loseNextReply = false;
            return new WorkerReservation.Result(WorkerReservation.State.UNKNOWN, null, "No reply", Instant.ofEpochMilli(now));
        }
        return lookup(new WorkerReservation.Lookup(reservation, null));
    }

    @Override
    public WorkerReservation.Result lookup(WorkerReservation.Lookup lookup) {
        String id = lookup.reservation().reservationId();
        var state = jobs.getOrDefault(id, WorkerReservation.State.UNKNOWN);
        return new WorkerReservation.Result(state, jobs.containsKey(id) ? "run-" + id : null, "", Instant.ofEpochMilli(now));
    }

    @Override
    public java.util.Optional<Identity> verifyIdentity(WorkerReservation.Lookup lookup, String assertion) {
        return lookup.handle() != null && ("test-identity-" + lookup.handle()).equals(assertion)
                ? java.util.Optional.of(new Identity(lookup.handle(), "1", Instant.ofEpochMilli(Long.MAX_VALUE)))
                : java.util.Optional.empty();
    }

    @Override
    public WorkerReservation.Result release(WorkerReservation.Lookup lookup) {
        releases++;
        return lookup(lookup);
    }
}
