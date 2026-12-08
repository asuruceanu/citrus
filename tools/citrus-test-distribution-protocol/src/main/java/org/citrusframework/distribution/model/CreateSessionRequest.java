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

public record CreateSessionRequest(
        String projectName,
        String gitBranch,
        String gitCommit,
        List<String> changedFiles,
        int maxPartitionSize,
        int maxRetries,
        List<WorkspaceChange> workspaceChanges,
        String projectKey,
        String runGroup,
        String poolId,
        Boolean prewarm,
        String submissionOrigin,
        MavenSubmission mavenSubmission
) {

    public CreateSessionRequest(String projectName, String gitBranch, String gitCommit, List<String> changedFiles,
                                int maxPartitionSize, int maxRetries, List<WorkspaceChange> workspaceChanges,
                                String projectKey, String runGroup) {
        this(projectName, gitBranch, gitCommit, changedFiles, maxPartitionSize, maxRetries, workspaceChanges,
                projectKey, runGroup, null, null, null);
    }

    public CreateSessionRequest(String projectName, String gitBranch, String gitCommit, List<String> changedFiles,
                                int maxPartitionSize, int maxRetries, List<WorkspaceChange> workspaceChanges,
                                String projectKey, String runGroup, String poolId, Boolean prewarm, String submissionOrigin) {
        this(projectName, gitBranch, gitCommit, changedFiles, maxPartitionSize, maxRetries, workspaceChanges,
                projectKey, runGroup, poolId, prewarm, submissionOrigin, null);
    }

    public CreateSessionRequest {
        runGroup = runGroup == null || runGroup.isBlank() ? null : runGroup.strip();
        if (runGroup != null && runGroup.length() > 255) {
            throw new IllegalArgumentException("runGroup must be at most 255 characters");
        }
    }

    public CreateSessionRequest(String projectName, String gitBranch, String gitCommit, List<String> changedFiles,
                                int maxPartitionSize, int maxRetries, List<WorkspaceChange> workspaceChanges, String projectKey) {
        this(projectName, gitBranch, gitCommit, changedFiles, maxPartitionSize, maxRetries, workspaceChanges, projectKey, null);
    }

    public CreateSessionRequest(String projectName, String gitBranch, String gitCommit, List<String> changedFiles,
                                int maxPartitionSize, int maxRetries) {
        this(projectName, gitBranch, gitCommit, changedFiles, maxPartitionSize, maxRetries, List.of(), null);
    }
    public CreateSessionRequest(String projectName, String gitBranch, String gitCommit, List<String> changedFiles,
                                int maxPartitionSize, int maxRetries, List<WorkspaceChange> workspaceChanges) {
        this(projectName, gitBranch, gitCommit, changedFiles, maxPartitionSize, maxRetries, workspaceChanges, null);
    }
}
