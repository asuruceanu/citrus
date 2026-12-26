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

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import org.citrusframework.distribution.model.ArtifactRef;

/** Input and output transfer for one executing partition. */
interface PartitionBlobs {
    Path ensureCached(ArtifactRef artifact, WorkerInputMetrics metrics) throws IOException, InterruptedException;
    void uploadMissing(List<String> digests) throws IOException, InterruptedException;
    /** Name of an uploaded test log. */
    String TEST_LOG_NAME = "test-logs.gz";
    /** Name of uploaded JaCoCo execution data. */
    String COVERAGE_NAME = "jacoco.exec";

    /**
     * Uploads a file about one run, a test log or coverage data, and returns its reference under {@code name}. The
     * coordinator drops it once the build has read it.
     */
    ArtifactRef uploadRunBlob(String sessionId, String name, Path file) throws IOException, InterruptedException;

    /** Called when the partition should return coverage data and does not, with the reason. */
    default void coverageMissing(String reason) {
    }
}
