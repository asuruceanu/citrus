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

public record SessionDetailResponse(
        BuildSessionRecord session,
        List<String> changedFiles,
        List<PartitionRecord> partitions,
        List<TestExecutionRecord> tests,
        List<WorkspaceChange> workspaceChanges,
        ManagedSessionReceipt placement,
        Long firstSubmittedAt,
        List<ShardPartition> otherShardPartitions
) {

    public SessionDetailResponse {
        otherShardPartitions = otherShardPartitions == null ? List.of() : List.copyOf(otherShardPartitions);
    }

    public SessionDetailResponse(BuildSessionRecord session, List<String> changedFiles,
                                 List<PartitionRecord> partitions, List<TestExecutionRecord> tests,
                                 List<WorkspaceChange> workspaceChanges) {
        this(session, changedFiles, partitions, tests, workspaceChanges, null);
    }

    public SessionDetailResponse(BuildSessionRecord session, List<String> changedFiles, List<PartitionRecord> partitions,
                                 List<TestExecutionRecord> tests, List<WorkspaceChange> workspaceChanges, ManagedSessionReceipt placement) {
        this(session, changedFiles, partitions, tests, workspaceChanges, placement, null, List.of());
    }

    public SessionDetailResponse(BuildSessionRecord session, List<String> changedFiles, List<PartitionRecord> partitions,
                                 List<TestExecutionRecord> tests) {
        this(session, changedFiles, partitions, tests, List.of());
    }
}
