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

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.citrusframework.distribution.config.ProtocolVersion;

public record WorkerRegisterPayload(
        String workerId,
        String host,
        String version,
        String poolId,
        String registrationKey,
        Map<String, String> capabilities,
        WorkerCacheStats cacheStats,
        boolean overflowSlot,
        String origin,
        String reservationId,
        String sessionId,
        String registrationCredential,
        String reconnectVerifier,
        Integer protocolVersion
) {

    public WorkerRegisterPayload(String workerId, String host, String version, String poolId, String registrationKey,
                                 Map<String, String> capabilities, WorkerCacheStats cacheStats, boolean overflowSlot) {
        this(workerId, host, version, poolId, registrationKey, capabilities, cacheStats, overflowSlot, null, null,
                null, null, null);
    }

    /** A payload speaking the worker protocol of this installation. */
    public WorkerRegisterPayload(String workerId, String host, String version, String poolId, String registrationKey,
                                 Map<String, String> capabilities, WorkerCacheStats cacheStats, boolean overflowSlot,
                                 String origin, String reservationId, String sessionId, String registrationCredential,
                                 String reconnectVerifier) {
        this(workerId, host, version, poolId, registrationKey, capabilities, cacheStats, overflowSlot, origin,
                reservationId, sessionId, registrationCredential, reconnectVerifier, ProtocolVersion.WORKER);
    }

    @Override
    public String toString() {
        return "WorkerRegisterPayload[workerId=" + workerId + ", poolId=" + poolId + ", reservationId=" + reservationId + "]";
    }

    public WorkerRegisterPayload {
        capabilities = capabilities == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(capabilities));
    }

    public WorkerRegisterPayload(String workerId, String host, String version, String poolId, String registrationKey,
                                 Map<String, String> capabilities, WorkerCacheStats cacheStats) {
        this(workerId, host, version, poolId, registrationKey, capabilities, cacheStats, false);
    }

    public WorkerRegisterPayload(String workerId, String host, Map<String, String> capabilities, WorkerCacheStats cacheStats) {
        this(workerId, host, null, null, null, capabilities, cacheStats);
    }

    public WorkerRegisterPayload(String workerId, String host, Map<String, String> capabilities) {
        this(workerId, host, capabilities, null);
    }
}
