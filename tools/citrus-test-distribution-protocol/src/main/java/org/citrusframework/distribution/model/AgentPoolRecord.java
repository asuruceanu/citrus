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

import java.util.Map;

public record AgentPoolRecord(
        String poolId,
        String displayName,
        Map<String, String> capabilities,
        int priorityOrder,
        long createdAt,
        long updatedAt,
        int splitAheadWorkers,
        Long provisioningRevision,
        Integer maxConcurrentWorkers,
        String providerId,
        Integer maxSlotsPerWorker,
        Integer minWorkers,
        Integer maxWorkers
) {

    public AgentPoolRecord(
            String poolId,
            String displayName,
            Map<String, String> capabilities,
            int priorityOrder,
            long createdAt,
            long updatedAt,
            int splitAheadWorkers,
            Long provisioningRevision,
            Integer maxConcurrentWorkers, String providerId, Integer maxSlotsPerWorker) {
        this(poolId, displayName, capabilities, priorityOrder, createdAt, updatedAt, splitAheadWorkers,
                provisioningRevision, maxConcurrentWorkers, providerId, maxSlotsPerWorker, null, null);
    }

    public AgentPoolRecord(
            String poolId,
            String displayName,
            Map<String, String> capabilities,
            int priorityOrder,
            long createdAt,
            long updatedAt,
            int splitAheadWorkers,
            Long provisioningRevision,
            Integer maxConcurrentWorkers, String providerId) {
        this(poolId, displayName, capabilities, priorityOrder, createdAt,
                updatedAt, splitAheadWorkers, provisioningRevision, maxConcurrentWorkers, providerId, null);
    }

    public AgentPoolRecord(
            String poolId,
            String displayName,
            Map<String, String> capabilities,
            int priorityOrder,
            long createdAt,
            long updatedAt,
            int splitAheadWorkers,
            Long provisioningRevision,
            Integer maxConcurrentWorkers) {
        this(poolId, displayName, capabilities, priorityOrder, createdAt,
                updatedAt, splitAheadWorkers, provisioningRevision, maxConcurrentWorkers, null);
    }

    public AgentPoolRecord(String poolId, String displayName, Map<String, String> capabilities, int priorityOrder,
                           long createdAt, long updatedAt, int splitAheadWorkers) {
        this(poolId, displayName, capabilities, priorityOrder, createdAt, updatedAt, splitAheadWorkers, null, null);
    }

    public AgentPoolRecord(String poolId, String displayName, Map<String, String> capabilities, int priorityOrder,
                           long createdAt, long updatedAt) {
        this(poolId, displayName, capabilities, priorityOrder, createdAt, updatedAt, 0);
    }

    public AgentPoolRecord {
        if (maxSlotsPerWorker != null && (maxSlotsPerWorker < 1 || maxSlotsPerWorker > 2)) {
            throw new IllegalArgumentException("maxSlotsPerWorker must be 1 or 2");
        }
        capabilities = capabilities == null ? Map.of() : Map.copyOf(capabilities);
    }
}
