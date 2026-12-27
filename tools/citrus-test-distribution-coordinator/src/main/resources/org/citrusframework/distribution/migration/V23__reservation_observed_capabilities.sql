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


-- Built-in capabilities (jdk, citrus.workspace.*) the worker bound to each reservation reported when it registered.
-- During a rolling worker-image update the workers of one revision report different values; placement accepts work
-- that any connected worker of the revision can run, not only work the most recently registered worker can run.
ALTER TABLE dist_worker_reservations ADD COLUMN observed_capabilities_json ${longTextType};
