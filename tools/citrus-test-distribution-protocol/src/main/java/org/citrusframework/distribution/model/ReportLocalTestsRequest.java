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

package org.citrusframework.distribution.model;

import java.util.List;

public record ReportLocalTestsRequest(
        String workerId,
        List<WorkerTestEventPayload> executions,
        String deliveryId,
        List<Delivery> deliveries
) {

    public static final String BATCH_MARKER = "local-result-batch-v1";
    public static final String BATCH_ACCEPTED = "batchAccepted";
    public static final int MAX_BATCH_EVENTS = 64;
    public static final int MAX_BATCH_BYTES = 1024 * 1024;

    public ReportLocalTestsRequest(String workerId, List<WorkerTestEventPayload> executions) {
        this(workerId, executions, null);
    }

    public ReportLocalTestsRequest(String workerId, List<WorkerTestEventPayload> executions, String deliveryId) {
        this(workerId, executions, deliveryId, List.of());
    }

    public static ReportLocalTestsRequest batch(String workerId, List<Delivery> deliveries) {
        // Older coordinators ignore deliveries and see an empty executions list, so probing cannot record any tests.
        return new ReportLocalTestsRequest(workerId, List.of(), BATCH_MARKER, deliveries);
    }

    public boolean batch() {
        return BATCH_MARKER.equals(deliveryId);
    }

    public ReportLocalTestsRequest {
        workerId = workerId == null || workerId.isBlank() ? "local-maven" : workerId;
        executions = executions == null ? List.of() : List.copyOf(executions);
        deliveries = deliveries == null ? List.of() : List.copyOf(deliveries);
    }

    public record Delivery(String id, WorkerTestEventPayload execution) {
    }
}
