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

-- Worker limits of an independently managed pool; both are set or both are null.
ALTER TABLE dist_agent_pools ADD COLUMN min_workers INT;
ALTER TABLE dist_agent_pools ADD COLUMN max_workers INT;

CREATE TABLE dist_autoscaler_keys (
    key_id VARCHAR(64) PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    key_prefix VARCHAR(32) NOT NULL,
    key_hash VARCHAR(64) NOT NULL UNIQUE,
    issued_by VARCHAR(64) NOT NULL REFERENCES dist_accounts(account_id),
    issued_at BIGINT NOT NULL,
    revoked_at BIGINT
);
CREATE TABLE dist_autoscaler_key_pools (
    key_id VARCHAR(64) NOT NULL REFERENCES dist_autoscaler_keys(key_id) ON DELETE CASCADE,
    pool_id VARCHAR(64) NOT NULL REFERENCES dist_agent_pools(pool_id) ON DELETE CASCADE,
    PRIMARY KEY (key_id, pool_id)
);
