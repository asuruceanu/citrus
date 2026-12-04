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

ALTER TABLE dist_agent_pools ADD COLUMN provisioning_revision BIGINT;
ALTER TABLE dist_agent_pools ADD COLUMN max_concurrent_workers INTEGER CHECK (max_concurrent_workers > 0);
ALTER TABLE dist_sessions ADD COLUMN submission_origin VARCHAR(128);
ALTER TABLE dist_workers ADD COLUMN worker_origin VARCHAR(128);
ALTER TABLE dist_partitions ADD COLUMN worker_origin VARCHAR(128);

CREATE TABLE dist_worker_pool_revisions (
    pool_id VARCHAR(64) NOT NULL REFERENCES dist_agent_pools(pool_id),
    revision BIGINT NOT NULL,
    provider_id VARCHAR(128) NOT NULL,
    configuration_json ${longTextType} NOT NULL,
    suspended BOOLEAN DEFAULT FALSE NOT NULL,
    PRIMARY KEY (pool_id, revision)
);

CREATE TABLE dist_session_placement (
    session_id VARCHAR(64) PRIMARY KEY REFERENCES dist_sessions(session_id) ON DELETE CASCADE,
    pool_id VARCHAR(64) NOT NULL,
    configuration_revision BIGINT NOT NULL,
    launcher_id VARCHAR(128) NOT NULL,
    ownership_verifier VARCHAR(128) NOT NULL,
    ownership_generation BIGINT NOT NULL,
    lease_until BIGINT NOT NULL,
    admission_closed BOOLEAN DEFAULT FALSE NOT NULL,
    prewarm_reservation_id VARCHAR(64),
    startup_state VARCHAR(32) NOT NULL,
    startup_changed_at BIGINT NOT NULL,
    first_submission_at BIGINT,
    registration_deadline BIGINT,
    failure_reason VARCHAR(128),
    FOREIGN KEY (pool_id, configuration_revision) REFERENCES dist_worker_pool_revisions(pool_id, revision)
);

CREATE TABLE dist_worker_demand (
    session_id VARCHAR(64) NOT NULL REFERENCES dist_session_placement(session_id) ON DELETE CASCADE,
    submission_id VARCHAR(128) NOT NULL,
    state VARCHAR(32) NOT NULL,
    groups_json ${longTextType} NOT NULL,
    created_at BIGINT NOT NULL,
    renewed_at BIGINT NOT NULL,
    accepted_at BIGINT,
    PRIMARY KEY (session_id, submission_id)
);

CREATE TABLE dist_worker_reservations (
    reservation_id VARCHAR(64) PRIMARY KEY,
    pool_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    configuration_revision BIGINT NOT NULL,
    provider_id VARCHAR(128) NOT NULL,
    provider_handle VARCHAR(512),
    requirements_json ${longTextType} NOT NULL,
    demand_tier VARCHAR(32) NOT NULL,
    created_at BIGINT NOT NULL,
    dispatch_claimed_at BIGINT,
    cancel_requested_at BIGINT,
    provider_state VARCHAR(32) NOT NULL,
    last_observed_at BIGINT,
    first_inconclusive_at BIGINT,
    next_retry_at BIGINT,
    terminated_at BIGINT,
    previous_reservation_id VARCHAR(64) REFERENCES dist_worker_reservations(reservation_id),
    registration_verifier VARCHAR(128),
    registration_expires_at BIGINT,
    registered_at BIGINT,
    reconnect_verifier VARCHAR(128),
    worker_id VARCHAR(128),
    provider_attempt VARCHAR(128),
    connection_generation BIGINT DEFAULT 0 NOT NULL,
    FOREIGN KEY (pool_id, configuration_revision) REFERENCES dist_worker_pool_revisions(pool_id, revision)
);
CREATE INDEX idx_dist_worker_capacity ON dist_worker_reservations(pool_id, terminated_at);
CREATE INDEX idx_dist_worker_session ON dist_worker_reservations(session_id, terminated_at);
CREATE INDEX idx_dist_worker_external ON dist_worker_reservations(provider_id, provider_handle);
