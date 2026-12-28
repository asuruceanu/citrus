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

package org.citrusframework.distribution.coordinator;

import java.util.List;

import org.citrusframework.distribution.config.RunnerContract;
import org.citrusframework.distribution.model.RunnerBundle;
import org.citrusframework.distribution.model.SubmitWorkRequest;

/** The test runner that tests submit with their work, as every build does. */
final class SubmittedRunner {

    /** Its only file is {@code AuthenticatedTestCluster.artifact(128)}, which a caller of the REST API must stage. */
    static final RunnerBundle RUNNER = new RunnerBundle(RunnerContract.CURRENT,
            List.of(AuthenticatedTestCluster.artifact(128)), List.of());

    private SubmittedRunner() {
    }

    static SubmitWorkRequest withRunner(SubmitWorkRequest work) {
        return withRunner(work, RUNNER);
    }

    static SubmitWorkRequest withRunner(SubmitWorkRequest work, RunnerBundle runner) {
        return new SubmitWorkRequest(work.submissionId(), work.moduleName(), work.classpathArtifacts(),
                work.systemProperties(), work.workUnits(), work.cachedBlobs(), work.uploadedBlobs(), work.inputArtifacts(),
                work.outputPaths(), work.forkWorkspace(), work.partitionPolicy(), work.workingDirectory(),
                work.discoveryId(), work.rerun(), runner);
    }
}
