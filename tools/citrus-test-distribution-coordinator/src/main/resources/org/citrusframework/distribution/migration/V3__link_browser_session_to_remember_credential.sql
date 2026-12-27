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


ALTER TABLE dist_browser_sessions ADD COLUMN remember_hash VARCHAR(128)
    REFERENCES dist_remember_credentials(token_hash) ON DELETE SET NULL;
CREATE INDEX idx_dist_browser_remember ON dist_browser_sessions(remember_hash);
