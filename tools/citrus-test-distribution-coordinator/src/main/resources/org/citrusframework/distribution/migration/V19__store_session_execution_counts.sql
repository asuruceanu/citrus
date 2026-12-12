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

-- Distinct tests per location of a finished session, so listing sessions does not count every result again.
-- NULL while the session runs or after a late result; the list then counts the session's results itself.
ALTER TABLE dist_sessions ADD COLUMN local_count BIGINT;
ALTER TABLE dist_sessions ADD COLUMN worker_count BIGINT;

UPDATE dist_sessions SET
    local_count = (SELECT COUNT(DISTINCT CASE WHEN e.partition_id='local' THEN
            COALESCE(e.work_unit_key, e.class_name, '') || '#' || COALESCE(e.class_name, '') || '#' || COALESCE(e.test_name, '')
        END) FROM dist_test_executions e WHERE e.session_id = dist_sessions.session_id),
    worker_count = (SELECT COUNT(DISTINCT CASE WHEN COALESCE(e.partition_id, '')<>'local' THEN
            COALESCE(e.work_unit_key, e.class_name, '') || '#' || COALESCE(e.class_name, '') || '#' || COALESCE(e.test_name, '')
        END) FROM dist_test_executions e WHERE e.session_id = dist_sessions.session_id)
WHERE status<>'RUNNING';
