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


CREATE TABLE dist_auth_setup (
    singleton_id INTEGER PRIMARY KEY CHECK (singleton_id = 1),
    completed BOOLEAN NOT NULL
);
INSERT INTO dist_auth_setup VALUES (1, FALSE);

CREATE TABLE dist_accounts (
    account_id VARCHAR(64) PRIMARY KEY,
    email VARCHAR(320) NOT NULL UNIQUE CHECK (email = LOWER(TRIM(email)) AND CHAR_LENGTH(email) > 0),
    first_name VARCHAR(255) NOT NULL,
    last_name VARCHAR(255) NOT NULL,
    password_hash VARCHAR(255),
    active BOOLEAN NOT NULL,
    deleted BOOLEAN NOT NULL,
    CHECK (NOT (active AND deleted))
);
CREATE TABLE dist_account_roles (
    account_id VARCHAR(64) NOT NULL REFERENCES dist_accounts(account_id),
    role_name VARCHAR(16) NOT NULL CHECK (role_name IN ('ADMIN', 'MAINTAINER', 'MEMBER')),
    PRIMARY KEY (account_id, role_name)
);
CREATE TABLE dist_provider_identities (
    provider_name VARCHAR(32) NOT NULL,
    subject_id VARCHAR(255) NOT NULL,
    account_id VARCHAR(64) NOT NULL REFERENCES dist_accounts(account_id),
    PRIMARY KEY (provider_name, subject_id),
    UNIQUE (provider_name, account_id)
);
CREATE TABLE dist_auth_settings (
    singleton_id INTEGER PRIMARY KEY CHECK (singleton_id = 1),
    registration_enabled BOOLEAN NOT NULL,
    github_enabled BOOLEAN NOT NULL,
    github_generation BIGINT NOT NULL,
    github_client_id VARCHAR(255),
    github_encrypted_secret VARCHAR(4096),
    github_allowed_organizations ${longTextType}
);
INSERT INTO dist_auth_settings (singleton_id, registration_enabled, github_enabled, github_generation)
VALUES (1, TRUE, FALSE, 0);

CREATE TABLE dist_browser_sessions (
    session_hash VARCHAR(128) PRIMARY KEY,
    account_id VARCHAR(64) NOT NULL REFERENCES dist_accounts(account_id),
    csrf_hash VARCHAR(128) NOT NULL,
    idle_expires_at BIGINT NOT NULL
);
CREATE INDEX idx_dist_browser_expiry ON dist_browser_sessions(idle_expires_at);
CREATE TABLE dist_remember_credentials (
    token_hash VARCHAR(128) PRIMARY KEY,
    account_id VARCHAR(64) NOT NULL REFERENCES dist_accounts(account_id),
    expires_at BIGINT NOT NULL
);
CREATE INDEX idx_dist_remember_expiry ON dist_remember_credentials(expires_at);
CREATE TABLE dist_resume_challenges (
    challenge_hash VARCHAR(128) PRIMARY KEY,
    remember_hash VARCHAR(128) NOT NULL REFERENCES dist_remember_credentials(token_hash) ON DELETE CASCADE,
    expires_at BIGINT NOT NULL
);
CREATE INDEX idx_dist_resume_expiry ON dist_resume_challenges(expires_at);

CREATE TABLE dist_api_credentials (
    client_id VARCHAR(64) PRIMARY KEY,
    account_id VARCHAR(64) NOT NULL REFERENCES dist_accounts(account_id),
    name VARCHAR(255) NOT NULL,
    secret_hash VARCHAR(255) NOT NULL,
    active BOOLEAN NOT NULL,
    scope_mode VARCHAR(16) NOT NULL CHECK (scope_mode IN ('INHERIT_USER', 'RESTRICTED')),
    credential_kind VARCHAR(16) NOT NULL CHECK (credential_kind IN ('ACCOUNT', 'PROVISIONER')),
    issued_at BIGINT NOT NULL,
    expires_at BIGINT,
    revoked_at BIGINT
);
CREATE INDEX idx_dist_credentials_owner ON dist_api_credentials(account_id);
CREATE TABLE dist_credential_grants (
    client_id VARCHAR(64) NOT NULL REFERENCES dist_api_credentials(client_id) ON DELETE CASCADE,
    permission_name VARCHAR(128) NOT NULL,
    PRIMARY KEY (client_id, permission_name)
);
CREATE TABLE dist_provisioner_pools (
    client_id VARCHAR(64) NOT NULL REFERENCES dist_api_credentials(client_id) ON DELETE CASCADE,
    pool_id VARCHAR(64) NOT NULL REFERENCES dist_agent_pools(pool_id) ON DELETE CASCADE,
    PRIMARY KEY (client_id, pool_id)
);
CREATE TABLE dist_provisioner_reservations (
    pool_name VARCHAR(255) PRIMARY KEY,
    client_id VARCHAR(64) NOT NULL REFERENCES dist_api_credentials(client_id) ON DELETE CASCADE
);
CREATE TABLE dist_access_tokens (
    token_hash VARCHAR(128) PRIMARY KEY,
    client_id VARCHAR(64) NOT NULL REFERENCES dist_api_credentials(client_id) ON DELETE CASCADE,
    expires_at BIGINT NOT NULL
);
CREATE INDEX idx_dist_token_expiry ON dist_access_tokens(expires_at);

-- Retain attribution when credentials are revoked or deleted.
CREATE TABLE dist_run_owners (
    session_id VARCHAR(64) PRIMARY KEY REFERENCES dist_sessions(session_id) ON DELETE CASCADE,
    client_id VARCHAR(64) NOT NULL
);
CREATE TABLE dist_staged_inputs (
    session_id VARCHAR(64) NOT NULL REFERENCES dist_run_owners(session_id) ON DELETE CASCADE,
    digest VARCHAR(64) NOT NULL,
    ready BOOLEAN NOT NULL,
    PRIMARY KEY (session_id, digest)
);
CREATE TABLE dist_verified_inputs (
    client_id VARCHAR(64) NOT NULL REFERENCES dist_api_credentials(client_id) ON DELETE CASCADE,
    digest VARCHAR(64) NOT NULL,
    PRIMARY KEY (client_id, digest)
);

CREATE TABLE dist_auth_audit (
    audit_id BIGINT GENERATED BY DEFAULT AS IDENTITY (START WITH 1) PRIMARY KEY,
    recorded_at BIGINT NOT NULL,
    actor_id VARCHAR(64) NOT NULL,
    action_name VARCHAR(64) NOT NULL,
    target_id VARCHAR(128) NOT NULL,
    outcome VARCHAR(16) NOT NULL
);
CREATE INDEX idx_dist_auth_audit_time ON dist_auth_audit(recorded_at);
