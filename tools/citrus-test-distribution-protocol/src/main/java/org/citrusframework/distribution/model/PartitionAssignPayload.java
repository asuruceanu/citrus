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
import java.util.Map;

public record PartitionAssignPayload(
        String partitionId,
        String sessionId,
        int attempt,
        List<ArtifactRef> classpathArtifacts,
        Map<String, String> systemProperties,
        List<WorkUnitSpec> workUnits,
        List<WorkspaceFileSet> inputArtifacts,
        List<String> outputPaths,
        boolean forkWorkspace,
        String workingDirectory,
        String moduleName,
        RunnerBundle runner
) {

    public PartitionAssignPayload(String partitionId,
                                  String sessionId,
                                  int attempt,
                                  List<ArtifactRef> classpathArtifacts,
                                  Map<String, String> systemProperties,
                                  List<WorkUnitSpec> workUnits,
                                  List<WorkspaceFileSet> inputArtifacts,
                                  List<String> outputPaths,
                                  boolean forkWorkspace,
                                  String workingDirectory,
                                  String moduleName) {
        this(partitionId, sessionId, attempt, classpathArtifacts, systemProperties, workUnits,
                inputArtifacts, outputPaths, forkWorkspace, workingDirectory, moduleName, null);
    }

    public PartitionAssignPayload(String partitionId,
                                  String sessionId,
                                  int attempt,
                                  List<ArtifactRef> classpathArtifacts,
                                  Map<String, String> systemProperties,
                                  List<WorkUnitSpec> workUnits,
                                  List<WorkspaceFileSet> inputArtifacts,
                                  List<String> outputPaths,
                                  boolean forkWorkspace,
                                  String workingDirectory) {
        this(partitionId, sessionId, attempt, classpathArtifacts, systemProperties, workUnits,
                inputArtifacts, outputPaths, forkWorkspace, workingDirectory, null);
    }

    /**
     * Normalizes absent values; {@code workingDirectory} is relative to the workspace, empty for its root.
     * {@code runner} is the build's test runner, null when the build sent none.
     */
    public PartitionAssignPayload {
        inputArtifacts = inputArtifacts == null ? List.of() : List.copyOf(inputArtifacts);
        outputPaths = outputPaths == null ? List.of() : List.copyOf(outputPaths);
        workingDirectory = workingDirectory == null ? "" : workingDirectory;
    }

    public PartitionAssignPayload(String partitionId,
                                  String sessionId,
                                  int attempt,
                                  List<ArtifactRef> classpathArtifacts,
                                  Map<String, String> systemProperties,
                                  List<WorkUnitSpec> workUnits,
                                  List<WorkspaceFileSet> inputArtifacts,
                                  List<String> outputPaths,
                                  boolean forkWorkspace) {
        this(partitionId, sessionId, attempt, classpathArtifacts, systemProperties, workUnits,
                inputArtifacts, outputPaths, forkWorkspace, "");
    }

    public PartitionAssignPayload(String partitionId,
                                  String sessionId,
                                  int attempt,
                                  List<ArtifactRef> classpathArtifacts,
                                  Map<String, String> systemProperties,
                                  List<WorkUnitSpec> workUnits) {
        this(partitionId, sessionId, attempt, classpathArtifacts, systemProperties, workUnits,
                List.of(), List.of(), false, "");
    }
}
