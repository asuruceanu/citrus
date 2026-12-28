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
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.RunnerContract;
import org.citrusframework.distribution.model.PartitionAssignPayload;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Compares the worker with the recorded files of contract 1, which the runner's own tests read too. */
class RunRequestFileTest {

    @Test
    void writesTheRecordedRequestWithTheWorkUnitsUnchanged(@TempDir Path directory) throws Exception {
        var assignment = new PartitionAssignPayload("partition-1", "session-1", 2, List.of(), Map.of(), List.of());
        Map<String, String> properties = new HashMap<>();
        properties.put("greeting", "Grüße \"λ\"\nC:\\temp");
        properties.put("cleared", null);
        List<Map<String, Object>> units = List.of(
                Map.of("key", "nested", "className", "com.example.Outer$Inner", "methodName", "tests(java.lang.String)",
                        "testFactoryShard", "2/4", "requiredCapabilities", Map.of("db", "PostgreSQL \"16\"\nλ"),
                        "estimatedDurationMs", 9_876_543_210L, "enclosingClassNames", List.of("com.example.Outer"),
                        "isolated", true, "futureField", Map.of("a", List.of(1))),
                Map.of("key", "plain", "className", "com.example.Plain"));
        Path file = directory.resolve("request.json");

        RunRequestFile.write(file, assignment, "0123abcd", properties, units, Path.of("test-output.gz"));

        var expected = (ObjectNode) DistributionJson.mapper().readTree(recorded("request.json"));
        // Only a newer worker would write this field.
        expected.remove("futureField");
        assertThat(DistributionJson.mapper().readTree(Files.readString(file))).isEqualTo(expected);
    }

    @Test
    void readsTheRecordedResults() throws Exception {
        assertThat(recorded("result.txt").lines().map(line -> line.substring(RunnerContract.RESULT.length()))
                .map(json -> DistributionJson.fromJson(json, RunResult.class)))
                .containsExactly(
                        new RunResult(true, null, 4, new RunResult.Timing(120L, 30L, 25L, 3L)),
                        new RunResult(false, "Test class not found: \"λ\"\nC:\\temp", 0,
                                new RunResult.Timing(null, null, 0L, null)));
    }

    @Test
    void forwardsTheRecordedEventsUnchanged() throws Exception {
        List<String> events = recorded("event.txt").lines().map(line -> line.substring(RunnerContract.EVENT.length())).toList();
        assertThat(events).isNotEmpty();
        for (String event : events) {
            var ids = DistributionJson.fromJson(event, WorkerTestEventPayload.class);
            var assignment = new PartitionAssignPayload(ids.partitionId(), ids.sessionId(), ids.attempt(), List.of(), Map.of(), List.of());

            var forwarded = TestEventMessage.parse(event, assignment);

            assertThat(DistributionJson.mapper().readTree(DistributionJson.toJson(forwarded.fields())))
                    .isEqualTo(DistributionJson.mapper().readTree(event));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"partitionId\":\"other\",\"sessionId\":\"s\",\"attempt\":1,\"status\":\"PASSED\"}",
            "{\"partitionId\":\"p\",\"sessionId\":\"other\",\"attempt\":1,\"status\":\"PASSED\"}",
            "{\"partitionId\":\"p\",\"sessionId\":\"s\",\"attempt\":2,\"status\":\"PASSED\"}",
            "{\"partitionId\":\"p\",\"sessionId\":\"s\",\"status\":\"PASSED\"}",
            "{\"partitionId\":\"p\",\"sessionId\":\"s\",\"attempt\":1,\"status\":null}",
            "{\"partitionId\":\"p\",\"sessionId\":\"s\",\"attempt\":1}",
            "null"})
    void refusesAnEventOfAnotherAttemptOrWithoutAStatus(String event) {
        var assignment = new PartitionAssignPayload("p", "s", 1, List.of(), Map.of(), List.of());
        assertThatThrownBy(() -> TestEventMessage.parse(event, assignment)).isInstanceOf(IOException.class);
    }

    private static String recorded(String name) throws IOException {
        try (InputStream in = RunRequestFileTest.class.getResourceAsStream("/contract-1/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
