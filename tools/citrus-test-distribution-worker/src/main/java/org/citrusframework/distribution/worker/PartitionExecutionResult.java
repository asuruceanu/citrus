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

package org.citrusframework.distribution.worker;

import java.util.List;

import org.citrusframework.distribution.model.ArtifactRef;
import org.citrusframework.distribution.model.InputPreparation;
import org.citrusframework.distribution.model.TestOutputState;
import org.citrusframework.distribution.model.WorkspaceFileSet;

/**
 * Outcome of a partition run. {@code success} is {@code false} when the partition could not be executed; failing tests
 * are reported as test events.
 */
record PartitionExecutionResult(boolean success, String errorMessage, List<WorkspaceFileSet> outputArtifacts,
                                InputPreparation inputPreparation, ArtifactRef testLogs,
                                TestOutputState outputCapture) {

    PartitionExecutionResult {
        outputArtifacts = outputArtifacts == null ? List.of() : List.copyOf(outputArtifacts);
    }

    PartitionExecutionResult(boolean success, String errorMessage, List<WorkspaceFileSet> outputArtifacts,
                             InputPreparation inputPreparation) {
        this(success, errorMessage, outputArtifacts, inputPreparation, null, null);
    }

    PartitionExecutionResult(boolean success, String errorMessage, List<WorkspaceFileSet> outputArtifacts) {
        this(success, errorMessage, outputArtifacts, null);
    }

    PartitionExecutionResult(boolean success, String errorMessage) {
        this(success, errorMessage, List.of());
    }

    /** Copy of this result with the given test log blob and output capture state. */
    PartitionExecutionResult withTestOutput(ArtifactRef logs, TestOutputState capture) {
        return new PartitionExecutionResult(success, errorMessage, outputArtifacts, inputPreparation, logs, capture);
    }
}
