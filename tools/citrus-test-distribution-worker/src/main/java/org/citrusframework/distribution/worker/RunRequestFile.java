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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.PartitionAssignPayload;

/** Writes the request file of {@link org.citrusframework.distribution.config.RunnerContract}. */
final class RunRequestFile {
    private RunRequestFile() {
    }

    /**
     * @param systemProperties the assignment's properties as the test process must see them
     * @param workUnits        written unchanged, so a newer runner gets fields this worker does not know
     * @param testLogFile      {@code null} when the tests' output is not kept
     */
    static void write(Path file, PartitionAssignPayload assignment, String token, Map<String, String> systemProperties,
                      List<Map<String, Object>> workUnits, Path testLogFile) throws IOException {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("partitionId", assignment.partitionId());
        request.put("sessionId", assignment.sessionId());
        request.put("attempt", assignment.attempt());
        request.put("token", token);
        request.put("systemProperties", systemProperties);
        request.put("workUnits", workUnits);
        request.put("testLogFile", testLogFile == null ? null : testLogFile.toString());
        Files.write(file, DistributionJson.mapper().writeValueAsBytes(request));
    }
}
