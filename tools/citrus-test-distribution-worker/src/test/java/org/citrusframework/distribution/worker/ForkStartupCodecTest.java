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
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.TestFailureKind;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.TestOutputState;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ForkStartupCodecTest {
    @Test
    void preservesEveryAssignmentFieldAndRejectsTruncation(@TempDir Path directory) throws IOException {
        var unit = new WorkUnitSpec("nested", "Outer$Inner", "method(int)", "source", Map.of("db", "pg"), 12L,
                List.of("Outer"), true);
        var other = new WorkUnitSpec("regular", "Regular", null, null, null, 0L, List.of(), false);
        var request = new ForkedPartitionMain.ForkRequest("partition", "session", 2, "token",
                Map.of("unicode", "λ".repeat(80_000)), List.of(unit, other), null, "ALL");
        Path file = directory.resolve("assignment.bin");
        byte[] bytes = ForkAssignmentFile.encode(request);
        Files.write(file, bytes);
        assertEquals(request, ForkAssignmentFile.read(file));
        Files.write(file, Arrays.copyOf(bytes, bytes.length - 1));
        assertThrows(IOException.class, () -> ForkAssignmentFile.read(file));
    }

    @Test
    void sendsTheSameEventAndSummaryJsonAsTheCoordinatorMapper() {
        for (var status : TestOutcomeStatus.values()) {
            var event = new WorkerTestEventPayload("partition", "session", 2, "unit", "Class", "λ\n\"", status,
                    9876543210L, null, null, List.of("a\nb", "λ"), "unique");
            assertSameJson(event, ForkEventJson.event(event));
        }
        var failure = new WorkerTestEventPayload("partition", "session", 2, "unit", "Class", "name",
                TestOutcomeStatus.FAILED, 0, "message", "trace", null, null,
                TestFailureKind.ERROR, FailureOutput.of(TestOutputState.EMPTY));
        assertSameJson(failure, ForkEventJson.event(failure));
        var summary = new ForkedPartitionMain.ForkedExecutionSummary(false, "failure\n", 20,
                new PartitionJUnitLauncher.JUnitMeasurements(null, null, 0, null));
        assertSameJson(summary, ForkEventJson.result(summary));
    }

    private static void assertSameJson(Object value, String actual) {
        var mapper = DistributionJson.mapper();
        assertEquals(mapper.readTree(DistributionJson.toJson(value)), mapper.readTree(actual));
    }
}
