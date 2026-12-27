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

package org.citrusframework.distribution.model;

import java.util.List;

public record SubmitWorkResponse(
        String submissionId,
        int partitionsCreated,
        List<String> partitionIds,
        int cachedBlobs,
        int uploadedBlobs,
        Long afterSequence,
        Long acceptedAt
) {
    public SubmitWorkResponse(String submissionId, int partitionsCreated, List<String> partitionIds,
                              int cachedBlobs, int uploadedBlobs, Long afterSequence) {
        this(submissionId, partitionsCreated, partitionIds, cachedBlobs, uploadedBlobs, afterSequence, null);
    }

    public SubmitWorkResponse {
        // Older coordinators and stored submission receipts have no stream cursor.
        afterSequence = afterSequence == null ? 0L : afterSequence;
    }

    public SubmitWorkResponse(String submissionId, int partitionsCreated, List<String> partitionIds,
                              int cachedBlobs, int uploadedBlobs) {
        this(submissionId, partitionsCreated, partitionIds, cachedBlobs, uploadedBlobs, 0L);
    }

    public SubmitWorkResponse withAfterSequence(long sequence) {
        return new SubmitWorkResponse(submissionId, partitionsCreated, partitionIds, cachedBlobs, uploadedBlobs, sequence, acceptedAt);
    }
}
