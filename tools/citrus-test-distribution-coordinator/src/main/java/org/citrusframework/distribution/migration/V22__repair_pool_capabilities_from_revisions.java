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

package org.citrusframework.distribution.migration;

import java.util.LinkedHashMap;
import java.util.Map;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.scheduler.CapabilityMatcher;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

/**
 * Recomputes each on-demand pool's capabilities from its current revision with a JSON parser. On HSQLDB, V21 cut the
 * revision's capabilities at the first closing brace, so a legacy runner-profile value containing one (for example
 * {@code pay}ments}) became invalid JSON the coordinator cannot load. On-demand pool capabilities change only together
 * with a new revision, so the current revision without the built-in keys (jdk, citrus.workspace.*) is always the
 * right value; pools that already hold it are left untouched.
 */
public class V22__repair_pool_capabilities_from_revisions extends BaseJavaMigration {

    private static final TypeReference<LinkedHashMap<String, String>> CAPABILITIES = new TypeReference<>() {};

    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        try (var query = connection.prepareStatement("""
                SELECT p.pool_id, p.capabilities_json, c.configuration_json FROM dist_agent_pools p
                JOIN dist_worker_pool_revisions c ON c.pool_id=p.pool_id AND c.revision=p.provisioning_revision
                ORDER BY p.pool_id
                """);
             var update = connection.prepareStatement("UPDATE dist_agent_pools SET capabilities_json=? WHERE pool_id=?")) {
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    String poolId = rows.getString(1);
                    var expected = declared(poolId, rows.getString(3));
                    if (!expected.equals(stored(rows.getString(2)))) {
                        update.setString(1, DistributionJson.toJson(expected));
                        update.setString(2, poolId);
                        update.executeUpdate();
                    }
                }
            }
        }
    }

    /** The revision's capabilities without the ones workers report about themselves. */
    static Map<String, String> declared(String poolId, String configuration) {
        JsonNode capabilities;
        try {
            capabilities = DistributionJson.mapper().readTree(configuration).path("capabilities");
        } catch (JacksonException e) {
            throw new IllegalStateException("Unreadable configuration of the current revision of worker pool " + poolId, e);
        }
        var declared = new LinkedHashMap<String, String>();
        for (var entry : capabilities.properties()) {
            JsonNode value = entry.getValue();
            if (!value.isValueNode() || value.isNull()) {
                throw new IllegalStateException("Capability " + entry.getKey() + " of worker pool " + poolId
                        + " is not a single value");
            }
            if (!CapabilityMatcher.isWorkerReported(entry.getKey())) {
                declared.put(entry.getKey(), value.asString());
            }
        }
        return declared;
    }

    /** The pool's saved capabilities, or {@code null} when they are not a readable JSON object. */
    private static Map<String, String> stored(String json) {
        if (json == null) {
            return null;
        }
        try {
            return DistributionJson.mapper().readValue(json, CAPABILITIES);
        } catch (JacksonException e) {
            return null;
        }
    }
}
