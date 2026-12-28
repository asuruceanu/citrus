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
import java.util.Map;

import org.citrusframework.distribution.model.ArtifactRef;
import org.citrusframework.distribution.model.PartitionPolicy;
import org.citrusframework.distribution.model.SubmitWorkRequest;
import org.citrusframework.distribution.model.WorkUnitSpec;

/** Work that tests submit. */
public final class TestWork {

    private TestWork() {
    }

    /** Work without a workspace. It names no test runner: {@link SubmittedRunner} adds one where the test needs it. */
    public static SubmitWorkRequest submission(String submissionId, String moduleName, List<ArtifactRef> classpathArtifacts,
                                               Map<String, String> systemProperties, List<WorkUnitSpec> workUnits,
                                               int cachedBlobs, int uploadedBlobs) {
        return new SubmitWorkRequest(submissionId, moduleName, classpathArtifacts, systemProperties, workUnits, cachedBlobs,
                uploadedBlobs, List.of(), List.of(), false, PartitionPolicy.LPT, "", null, 0, null);
    }
}
