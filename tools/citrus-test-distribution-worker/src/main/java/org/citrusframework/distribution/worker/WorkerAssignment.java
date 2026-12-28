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

package org.citrusframework.distribution.worker;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.RunnerContract;
import org.citrusframework.distribution.model.PartitionAssignPayload;

import tools.jackson.core.type.TypeReference;

/**
 * A partition as the coordinator assigned it.
 *
 * @param payload   what the worker itself reads. It names no work units: only the test runner knows their format.
 * @param workUnits the build's work units, unchanged and with fields this worker does not know
 */
record WorkerAssignment(PartitionAssignPayload payload, List<Map<String, Object>> workUnits) {

    private static final String WORK_UNITS = "workUnits";

    static WorkerAssignment from(Map<String, Object> message) {
        List<Map<String, Object>> workUnits = DistributionJson.mapper().convertValue(message.get(WORK_UNITS),
                new TypeReference<List<Map<String, Object>>>() {});
        Map<String, Object> readByTheWorker = new LinkedHashMap<>(message);
        readByTheWorker.put(WORK_UNITS, List.of());
        return new WorkerAssignment(DistributionJson.convert(readByTheWorker, PartitionAssignPayload.class), workUnits);
    }

    /** Why this worker cannot start the assignment's test runner; empty when it can. */
    Optional<String> runnerProblem() {
        if (payload.runner() == null) {
            return Optional.of("The assignment names no test runner. Upgrade the coordinator.");
        }
        int contract = payload.runner().contract();
        return RunnerContract.SUPPORTED.contains(contract) ? Optional.empty()
                : Optional.of(RunnerContract.mismatch(contract, RunnerContract.SUPPORTED));
    }

    /** The message to give to another worker process of the same version. */
    Map<String, Object> toMessage() {
        @SuppressWarnings("unchecked")
        Map<String, Object> message = DistributionJson.convert(payload, Map.class);
        message.put(WORK_UNITS, workUnits);
        return message;
    }
}
