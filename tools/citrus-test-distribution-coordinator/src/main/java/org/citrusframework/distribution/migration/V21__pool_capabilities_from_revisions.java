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
import tools.jackson.core.type.TypeReference;

/**
 * Give each on-demand pool the capabilities its current revision declares, without the built-in ones that registered
 * workers now report. The revision itself is left as saved, so it schedules and registers exactly as before.
 */
public class V21__pool_capabilities_from_revisions extends BaseJavaMigration {
    private static final TypeReference<Map<String, Object>> CONFIGURATION = new TypeReference<>() {};

    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        try (var query = connection.prepareStatement("""
                SELECT p.pool_id, c.configuration_json FROM dist_agent_pools p
                JOIN dist_worker_pool_revisions c ON c.pool_id=p.pool_id AND c.revision=p.provisioning_revision
                WHERE p.provisioning_revision IS NOT NULL
                ORDER BY p.pool_id
                """);
             var update = connection.prepareStatement("UPDATE dist_agent_pools SET capabilities_json=? WHERE pool_id=?")) {
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    var configuration = DistributionJson.fromJson(rows.getString(2), CONFIGURATION);
                    var declared = new LinkedHashMap<String, String>();
                    if (configuration.get("capabilities") instanceof Map<?, ?> capabilities) {
                        capabilities.forEach((key, value) -> {
                            if (key != null && value != null && !CapabilityMatcher.isWorkerReported(key.toString())) {
                                declared.put(key.toString(), value.toString());
                            }
                        });
                    }
                    update.setString(1, DistributionJson.toJson(declared));
                    update.setString(2, rows.getString(1));
                    update.executeUpdate();
                }
            }
        }
    }
}
