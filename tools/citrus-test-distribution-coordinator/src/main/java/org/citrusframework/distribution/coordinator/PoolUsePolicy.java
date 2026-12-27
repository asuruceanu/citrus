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

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.store.JdbcBrowserSessionStore;
import tools.jackson.core.type.TypeReference;

/** Operator-supplied stable pool IDs mapped to the launcher credential IDs allowed to request capacity. */
record PoolUsePolicy(Map<String, Set<String>> grants) {

    PoolUsePolicy {
        var copy = new HashMap<String, Set<String>>();
        grants.forEach((pool, callers) -> copy.put(pool, Set.copyOf(callers)));
        grants = Map.copyOf(copy);
    }

    static PoolUsePolicy configured() {
        String raw = System.getProperty("citrus.test.distribution.coordinator.poolUseGrants",
                System.getenv("CITRUS_DIST_POOL_USE_GRANTS"));
        return new PoolUsePolicy(raw == null || raw.isBlank() ? Map.of() :
                DistributionJson.fromJson(raw, new TypeReference<Map<String, Set<String>>>() {}));
    }

    boolean allows(String pool, String launcher) {
        return launcher != null && grants.getOrDefault(pool, Set.of()).contains(launcher);
    }

    void require(String pool, String launcher) {
        if (!allows(pool, launcher)) {
            throw new JdbcBrowserSessionStore.Forbidden();
        }
    }
}
