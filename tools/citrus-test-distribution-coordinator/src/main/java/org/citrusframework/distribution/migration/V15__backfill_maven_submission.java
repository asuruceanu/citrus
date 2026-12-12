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

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.MavenSubmission;
import org.citrusframework.distribution.model.SubmitWorkRequest;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Preserve the first available work properties for shards created before Maven snapshots were recorded. */
public class V15__backfill_maven_submission extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        try (var query = connection.prepareStatement("""
                SELECT w.session_id, w.submission_id, w.request_json FROM dist_work_submissions w
                JOIN dist_sessions s ON s.session_id=w.session_id
                WHERE s.maven_submission_json IS NULL AND w.request_json IS NOT NULL
                ORDER BY w.session_id, w.recorded_at, w.submission_id
                """);
             var update = connection.prepareStatement("""
                     UPDATE dist_sessions SET maven_submission_json=? WHERE session_id=? AND maven_submission_json IS NULL
                     """)) {
            query.setFetchSize(16);
            try (var rows = query.executeQuery()) {
                String recorded = null;
                while (rows.next()) {
                    String session = rows.getString(1);
                    if (session.equals(recorded)) continue;
                    var work = DistributionJson.fromJson(rows.getString(3), SubmitWorkRequest.class);
                    if (work.systemProperties() == null || work.systemProperties().isEmpty()) continue;
                    var snapshot = new MavenSubmission(work.systemProperties(), null, false, false, rows.getString(2));
                    update.setString(1, DistributionJson.toJson(snapshot));
                    update.setString(2, session);
                    update.executeUpdate();
                    recorded = session;
                }
            }
        }
    }
}
