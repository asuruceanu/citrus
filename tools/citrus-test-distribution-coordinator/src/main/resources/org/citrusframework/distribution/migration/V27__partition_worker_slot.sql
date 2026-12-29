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

-- The execution slot of the worker, 1 or 2. NULL for attempts from before this column existed.
ALTER TABLE dist_partitions ADD COLUMN worker_slot INT;

-- A session page also shows the partitions of the other shards in its run group.
CREATE INDEX idx_dist_sessions_run_group ON dist_sessions (run_group);
