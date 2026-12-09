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

ALTER TABLE dist_partitions ADD COLUMN borrowed_overflow_slot BOOLEAN;
ALTER TABLE dist_partitions ADD COLUMN borrowed_recovery_until BIGINT;

-- V14 recorded the slot in the assignment event. Active attempts have the latest assignment for their partition.
UPDATE dist_partitions SET borrowed_overflow_slot=(
    SELECT CASE WHEN e.event_json LIKE '%"overflowSlot":true%' THEN TRUE ELSE FALSE END
    FROM dist_events e
    WHERE e.session_id=dist_partitions.session_id AND e.partition_id=dist_partitions.partition_id AND e.is_assignment
    ORDER BY e.sequence_id DESC FETCH FIRST 1 ROW ONLY
) WHERE borrowed_reservation_id IS NOT NULL AND state IN ('ASSIGNED','RUNNING');

-- A terminal partition can still be executing until its cancellation is acknowledged.
CREATE TABLE dist_borrowed_cancellations (
    reservation_id VARCHAR(64) NOT NULL REFERENCES dist_worker_reservations(reservation_id) ON DELETE CASCADE,
    overflow_slot BOOLEAN NOT NULL,
    partition_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    attempt INTEGER NOT NULL,
    PRIMARY KEY (reservation_id, overflow_slot)
);
