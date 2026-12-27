-- Copyright the original author or authors.
--
-- Licensed under the Apache License, Version 2.0 (the "License");
-- you may not use this file except in compliance with the License.
-- You may obtain a copy of the License at
--
--     http://www.apache.org/licenses/LICENSE-2.0
--
-- Unless required by applicable law or agreed to in writing, software
-- distributed under the License is distributed on an "AS IS" BASIS,
-- WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
-- See the License for the specific language governing permissions and
-- limitations under the License.

-- Give each on-demand pool the capabilities its current revision declares, without the built-in ones (jdk and
-- citrus.workspace.*) that registered workers now report. The revision itself is left as saved, so it schedules and
-- registers exactly as before. A revision without capabilities gives the pool none.

-- PostgreSQL reads the revision's JSON.
${postgresOnly}UPDATE dist_agent_pools p SET capabilities_json = COALESCE((
${postgresOnly}        SELECT jsonb_object_agg(e.key, e.value)::text
${postgresOnly}        FROM dist_worker_pool_revisions c,
${postgresOnly}             jsonb_each_text(COALESCE(c.configuration_json::jsonb -> 'capabilities', '{}'::jsonb)) e
${postgresOnly}        WHERE c.pool_id = p.pool_id AND c.revision = p.provisioning_revision
${postgresOnly}          AND e.key <> 'jdk' AND e.key NOT LIKE 'citrus.workspace.%'), '{}')
${postgresOnly}WHERE p.provisioning_revision IS NOT NULL
${postgresOnly}  AND EXISTS (SELECT 1 FROM dist_worker_pool_revisions c
${postgresOnly}              WHERE c.pool_id = p.pool_id AND c.revision = p.provisioning_revision);

-- HSQLDB cannot read JSON, so it edits the text. This is safe because capabilities are a flat object whose keys and
-- values are tokens of letters, digits, '.', '_' and '-' (CapabilityMatcher.validateCapabilities), written compactly.
-- Take the "capabilities" object, drop the built-in entries, then drop a comma left before the closing brace.
${hsqldbOnly}UPDATE dist_agent_pools p SET capabilities_json = COALESCE((
${hsqldbOnly}        SELECT REGEXP_REPLACE(REGEXP_REPLACE(
${hsqldbOnly}                   SUBSTRING(REGEXP_SUBSTRING(CAST(c.configuration_json AS VARCHAR(1048576)),
${hsqldbOnly}                                              '"capabilities":\{[^}]*\}') FROM 16),
${hsqldbOnly}                   '"(jdk|citrus\.workspace\.[^"]*)":"[^"]*",?', ''),
${hsqldbOnly}               ',\}', '}')
${hsqldbOnly}        FROM dist_worker_pool_revisions c
${hsqldbOnly}        WHERE c.pool_id = p.pool_id AND c.revision = p.provisioning_revision), '{}')
${hsqldbOnly}WHERE p.provisioning_revision IS NOT NULL
${hsqldbOnly}  AND EXISTS (SELECT 1 FROM dist_worker_pool_revisions c
${hsqldbOnly}              WHERE c.pool_id = p.pool_id AND c.revision = p.provisioning_revision);
