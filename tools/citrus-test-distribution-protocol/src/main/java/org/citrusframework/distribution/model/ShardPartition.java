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

/** When and where another shard of the same build ran a partition; {@code finishedAt} is 0 while it runs. */
public record ShardPartition(
        String sessionId,
        String projectName,
        String moduleName,
        String partitionId,
        int attempt,
        String workerId,
        String workerOrigin,
        Integer workerSlot,
        PartitionState state,
        long startedAt,
        long finishedAt
) {
}
