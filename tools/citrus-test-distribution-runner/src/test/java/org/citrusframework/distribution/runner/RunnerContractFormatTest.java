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
package org.citrusframework.distribution.runner;

import java.io.IOException;
import java.lang.reflect.RecordComponent;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.RunnerContract;
import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.OutputChunk;
import org.citrusframework.distribution.model.TestFailureKind;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.TestOutputState;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Compares the runner with the recorded files of contract 1. When one of these tests fails, the change may break workers
 * that are already running: see {@link RunnerContract} for what needs a new contract number.
 */
class RunnerContractFormatTest {

    @TempDir
    Path tempDir;

    @Test
    void readsTheRecordedRequestAndIgnoresUnknownFields() throws Exception {
        Map<String, String> properties = new HashMap<>();
        properties.put("greeting", "Grüße \"λ\"\nC:\\temp");
        properties.put("cleared", null);

        assertThat(RunRequestReader.read(recorded("request.json"))).isEqualTo(new RunRequest("partition-1", "session-1", 2,
                "0123abcd", properties, List.of(
                        new WorkUnitSpec("nested", "com.example.Outer$Inner", "tests(java.lang.String)", "2/4",
                                Map.of("db", "PostgreSQL \"16\"\nλ"), 9_876_543_210L, List.of("com.example.Outer"), true),
                        new WorkUnitSpec("plain", "com.example.Plain", null, null, null, 0L)),
                "test-output.gz"));
    }

    /** A worker copies the work units as the build wrote them, so an absent value can arrive as null. */
    @Test
    void readsAWorkUnitWithoutAnIsolatedValueAsNotIsolated() throws Exception {
        Path file = Files.writeString(tempDir.resolve("request.json"),
                "{\"workUnits\": [{\"key\": \"plain\", \"className\": \"com.example.Plain\", \"isolated\": null}]}");

        assertThat(RunRequestReader.read(file).workUnits())
                .containsExactly(new WorkUnitSpec("plain", "com.example.Plain", null, null, null, 0L));
    }

    @Test
    void refusesATruncatedRequest() throws Exception {
        byte[] complete = Files.readString(recorded("request.json")).strip().getBytes(StandardCharsets.UTF_8);
        Path file = tempDir.resolve("request.json");
        for (int length = 0; length < complete.length; length++) {
            Files.write(file, Arrays.copyOf(complete, length));
            assertThatThrownBy(() -> RunRequestReader.read(file)).as("first %s bytes", length)
                    .isInstanceOf(IOException.class);
        }
    }

    @Test
    void refusesAMalformedRequest() throws Exception {
        for (String content : List.of("[]", "null", "{}", "{\"workUnits\": {}}",
                "{\"workUnits\": [], \"systemProperties\": []}", "{\"workUnits\": []} {}")) {
            Path file = Files.writeString(tempDir.resolve("request.json"), content);
            assertThatThrownBy(() -> RunRequestReader.read(file)).as(content).isInstanceOf(IOException.class);
        }
    }

    @Test
    void readsLongText() throws Exception {
        var request = new RunRequest("partition", "session", 1, "token", Map.of("unicode", "λ".repeat(80_000)),
                List.of(), null);
        Path file = Files.writeString(tempDir.resolve("request.json"), DistributionJson.toJson(request));

        assertThat(RunRequestReader.read(file)).isEqualTo(request);
    }

    @Test
    void writesTheRecordedEvents() throws Exception {
        var passed = new WorkerTestEventPayload("partition-1", "session-1", 2, "plain", "com.example.Plain",
                "größer als \"λ\"\nC:\\temp", TestOutcomeStatus.PASSED, 9_876_543_210L, null, null,
                List.of("orders", "λ"), "[engine:junit-jupiter]/[class:com.example.Plain]/[method:runs()]");
        var failed = new WorkerTestEventPayload("partition-1", "session-1", 2, "nested", "com.example.Outer$Inner",
                "fails()", TestOutcomeStatus.FAILED, 5, "expected \"λ\"", "java.lang.AssertionError\n\tat com.example",
                List.of(), "[engine:junit-jupiter]/[class:com.example.Outer]", TestFailureKind.ASSERTION,
                new FailureOutput(TestOutputState.CAPTURED, List.of(OutputChunk.out("printed λ\n"), OutputChunk.gap(7),
                        OutputChunk.err("\"error\"\n")), 40, 33, true));

        assertThat(List.of(RunnerContract.EVENT + RunEventJson.event(passed),
                RunnerContract.EVENT + RunEventJson.event(failed))).isEqualTo(Files.readAllLines(recorded("event.txt")));
    }

    @Test
    void writesTheRecordedResults() throws Exception {
        var success = new TestRunnerMain.RunSummary(true, null, 4,
                new PartitionJUnitLauncher.JUnitMeasurements(120L, 30L, 25L, 3L));
        var failure = new TestRunnerMain.RunSummary(false, "Test class not found: \"λ\"\nC:\\temp", 0,
                new PartitionJUnitLauncher.JUnitMeasurements(null, null, 0L, null));

        assertThat(List.of(RunnerContract.RESULT + RunEventJson.result(success),
                RunnerContract.RESULT + RunEventJson.result(failure))).isEqualTo(Files.readAllLines(recorded("result.txt")));
    }

    @Test
    void writesTheSameEventAsTheCommonMapperForEveryStatus() {
        for (var status : TestOutcomeStatus.values()) {
            var event = new WorkerTestEventPayload("partition", "session", 2, "unit", "Class", "λ\n\"", status,
                    9876543210L, null, null, List.of("a\nb", "λ"), "unique");
            assertThat(DistributionJson.mapper().readTree(RunEventJson.event(event)))
                    .isEqualTo(DistributionJson.mapper().readTree(DistributionJson.toJson(event)));
        }
    }

    /**
     * The reader names every field by hand, so it would drop a new one without an error. Here each field has a value that
     * differs from the one it gets when it is absent.
     */
    @Test
    void readsEveryFieldOfTheRequestAndItsWorkUnits() throws Exception {
        RunRequest request = sample(RunRequest.class);
        Path file = Files.writeString(tempDir.resolve("request.json"), DistributionJson.toJson(request));

        assertThat(RunRequestReader.read(file)).isEqualTo(request);
        var recorded = DistributionJson.mapper().readTree(Files.readString(recorded("request.json")));
        assertThat(recorded.propertyNames()).as("the recorded request").containsAll(componentsOf(RunRequest.class));
        assertThat(recorded.get("workUnits").get(0).propertyNames()).as("the recorded work unit")
                .containsAll(componentsOf(WorkUnitSpec.class));
    }

    /** The common events and the result are written by hand too, so a new field would be missing without an error. */
    @Test
    void writesEveryFieldOfEventsAndResults() {
        var event = new WorkerTestEventPayload("partition", "session", 1, "unit", "Class", "test", TestOutcomeStatus.PASSED, 1,
                null, null, List.of(), "unique");
        List<String> written = new ArrayList<>(componentsOf(WorkerTestEventPayload.class));
        // An event with one of the first two is written by the common mapper. The coordinator adds the last one.
        assertThat(written.removeAll(List.of("failureKind", "output", "rerun"))).isTrue();
        var result = DistributionJson.mapper().readTree(RunEventJson.result(new TestRunnerMain.RunSummary(true, null, 0,
                new PartitionJUnitLauncher.JUnitMeasurements(null, null, 0L, null))));

        assertThat(DistributionJson.mapper().readTree(RunEventJson.event(event)).propertyNames())
                .containsExactlyInAnyOrderElementsOf(written);
        assertThat(result.propertyNames()).containsExactlyInAnyOrderElementsOf(componentsOf(TestRunnerMain.RunSummary.class));
        assertThat(result.get("timing").propertyNames())
                .containsExactlyInAnyOrderElementsOf(componentsOf(PartitionJUnitLauncher.JUnitMeasurements.class));
    }

    private static List<String> componentsOf(Class<? extends Record> type) {
        return Arrays.stream(type.getRecordComponents()).map(RecordComponent::getName).toList();
    }

    /** A record in which no component has the value of an absent field. */
    private static <T extends Record> T sample(Class<T> type) throws ReflectiveOperationException {
        List<Class<?>> types = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        for (RecordComponent component : type.getRecordComponents()) {
            types.add(component.getType());
            values.add(switch (component.getGenericType().getTypeName()) {
                case "java.lang.String" -> component.getName();
                case "int" -> 7;
                case "long" -> 7L;
                case "boolean", "java.lang.Boolean" -> true;
                case "java.util.List<java.lang.String>" -> List.of(component.getName());
                case "java.util.Map<java.lang.String, java.lang.String>" -> Map.of(component.getName(), "value");
                case "java.util.List<org.citrusframework.distribution.model.WorkUnitSpec>" -> List.of(sample(WorkUnitSpec.class));
                default -> throw new AssertionError("No sample value for " + component);
            });
        }
        return type.getDeclaredConstructor(types.toArray(Class<?>[]::new)).newInstance(values.toArray());
    }

    private static Path recorded(String name) throws URISyntaxException {
        return Path.of(RunnerContractFormatTest.class.getResource("/contract-1/" + name).toURI());
    }
}
