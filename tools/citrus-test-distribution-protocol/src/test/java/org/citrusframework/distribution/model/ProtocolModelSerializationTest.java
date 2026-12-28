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

import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.config.DistributionSettings.OutputCaptureMode;
import org.citrusframework.distribution.factory.TestFactoryShard;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProtocolModelSerializationTest {

    /** A coordinator can hold such work from before an upgrade. Without the selection, a worker would run every test. */
    @Test
    void keepsTheSelectionOfWorkFromProtocol1SoThatItIsRefused() {
        WorkUnitSpec unit = DistributionJson.fromJson("""
                {"key":"pkg.A#f[orders.yaml]","className":"pkg.A","methodName":"f","dynamicSourceName":"orders.yaml"}""",
                WorkUnitSpec.class);

        assertThat(unit.sharded()).isTrue();
        assertThatThrownBy(() -> TestFactoryShard.parse(unit.testFactoryShard())).hasMessageContaining("orders.yaml");
    }

    @Test
    void distinguishesMeasuredZeroFromMissingTiming() {
        String json = """
                {"partitionId":"p","sessionId":"s","attempt":2,"success":true,"timing":{"downloadBytes":0}}
                """;
        var completion = DistributionJson.fromJson(json, PartitionCompletedPayload.class);
        assertThat(completion.timing().downloadBytes()).isZero();
        assertThat(completion.timing().executionMs()).isNull();
        assertRoundTrip(completion, PartitionCompletedPayload.class);
        assertThat(new PartitionCompletedPayload("p", "s", true, null).timing()).isNull();
    }

    @Test
    void showsSelectedMavenOptionsAndRedactsOtherPropertiesBeforeSerialization() {
        var visible = Map.of("aether.checksums.algorithms", "SHA-256,SHA-512",
                "maven.javadoc.skip", "true", "maven.source.skip", "false", "maven.test.failure.ignore", "true");
        var properties = new HashMap<>(visible);
        properties.put("maven.javadoc.skip.token", "private-token");
        properties.put("citrus.test.distribution.ci.clientSecret", "private-secret");

        var snapshot = new MavenSubmission(properties, "core/citrus-api", false);
        assertThat(snapshot.properties()).containsAllEntriesOf(visible)
                .containsEntry("maven.javadoc.skip.token", "[hidden]")
                .containsEntry("citrus.test.distribution.ci.clientSecret", "[hidden]");
        assertThat(DistributionJson.toJson(snapshot)).doesNotContain("private-token", "private-secret");
        assertRoundTrip(snapshot, MavenSubmission.class);
    }

    @Test
    void boundsMavenPropertiesAndKeepsDisplayableSettingsAheadOfHiddenNames() {
        var properties = new java.util.LinkedHashMap<String, String>();
        for (int i = 0; i < 100; i++) properties.put("custom." + i, "private");
        properties.put("maven.repo.local", "/repo");
        var snapshot = new MavenSubmission(properties, "", false);
        assertThat(snapshot.truncated()).isTrue();
        assertThat(snapshot.properties()).hasSize(64).containsEntry("maven.repo.local", "/repo");
        assertThat(DistributionJson.toJson(snapshot)).doesNotContain("private");
        properties.clear();
        for (int i = 0; i < 100; i++) properties.put("x".repeat(180) + i, "private");
        snapshot = new MavenSubmission(properties, "", false);
        assertThat(snapshot.properties().size()).isLessThan(64);
        assertThat(snapshot.truncated()).isTrue();
        assertThat(DistributionJson.fromJson(DistributionJson.toJson(snapshot), MavenSubmission.class)).isEqualTo(snapshot);
    }

    @Test
    void shouldRoundTripAgentPoolsAndRegistrationKeys() {
        Map<String, String> capabilities = Map.of("docker", "true");
        var pool = new AgentPoolRecord("p1", "Linux workers", capabilities, 0, 400L, 500L);
        assertRoundTrip(pool, AgentPoolRecord.class);
        assertRoundTrip(new AgentPoolSummary("p1", "Linux workers", capabilities, 0, 4, 1, 3, 2, 400L, 500L, 2),
                AgentPoolSummary.class);

        var key = new RegistrationKeyRecord("k1", "p1", "ctrk_12345678", "CI worker", 500L, 700L, "w1", null);
        assertRoundTrip(key, RegistrationKeyRecord.class);
        assertRoundTrip(new GeneratedRegistrationKey(key, "example-secret"), GeneratedRegistrationKey.class);
    }

    @Test
    void shouldRoundTripWorkerRegistrationAndStatusMessages() {
        Map<String, String> capabilities = Map.of("docker", "true");
        var stats = new WorkerCacheStats(true, 1_000L, 2, 1_200L, 5_000L, 3L, false);
        var warning = new WorkerWarning(WorkerWarningCode.POOL_CAPABILITY_MISMATCH, "Missing docker", 70L, 100L);
        assertRoundTrip(warning, WorkerWarning.class);
        assertRoundTrip(new WorkerRejectedPayload("INVALID_REGISTRATION_KEY", "Invalid key"),
                WorkerRejectedPayload.class);
        assertRoundTrip(new WorkerRenewPayload("w1", "p1", "example-secret"), WorkerRenewPayload.class);
        assertRoundTrip(new WorkerRegisterPayload("w1", "host", "1.0", "p1", "example-secret", capabilities, stats),
                WorkerRegisterPayload.class);
        assertRoundTrip(new WorkerRecord("w1", "host", "1.0", "p1", "Linux workers", capabilities,
                WorkerState.BUSY, "part-1", "OrderIT > shouldCreate", 55L, 60L, 50L, stats, List.of(warning)),
                WorkerRecord.class);
        assertThat(WorkerWsMessage.WORKER_REJECTED).isEqualTo("worker.rejected");
        assertThat(WorkerWsMessage.WORKER_RENEW).isEqualTo("worker.renew");
        assertThat(WorkerWsMessage.WORKER_RENEWED).isEqualTo("worker.renewed");
    }

    @Test
    void carriesTheTestRunnerFromTheBuildToTheWorker() {
        var runner = new RunnerBundle(1,
                List.of(new ArtifactRef("runner.jar", "a1", ArtifactKind.JAR, 10L)),
                List.of(new ArtifactRef("junit-platform-launcher.jar", "b2", ArtifactKind.JAR, 20L)));

        assertRoundTrip(new SubmitWorkRequest("s1", "m1", List.of(), Map.of(), List.of(), 0, 0, List.of(), List.of(),
                true, PartitionPolicy.LPT, "", null, 0, runner), SubmitWorkRequest.class);
        assertRoundTrip(new PartitionAssignPayload("p1", "s1", 1, List.of(), Map.of(), List.of(), List.of(), List.of(),
                true, "", "m1", runner), PartitionAssignPayload.class);
    }

    @Test
    void readsWorkWithoutATestRunner() {
        assertThat(DistributionJson.fromJson("{\"submissionId\":\"s1\"}", SubmitWorkRequest.class).runner()).isNull();
        assertThat(DistributionJson.fromJson("{\"partitionId\":\"p1\"}", PartitionAssignPayload.class).runner()).isNull();
    }

    @Test
    void listsRunnerFilesInClasspathOrder() {
        var artifact = new ArtifactRef("runner.jar", "a1", ArtifactKind.JAR, 10L);
        var library = new ArtifactRef("junit-platform-launcher.jar", "b2", ArtifactKind.JAR, 20L);

        assertThat(new RunnerBundle(1, List.of(artifact), List.of(library)).all()).containsExactly(artifact, library);
        assertThat(DistributionJson.fromJson("{\"contract\":1}", RunnerBundle.class).all()).isEmpty();
    }

    @Test
    void shouldReadLegacyWorkerJsonAndPreserveLegacyConstructors() {
        Map<String, String> capabilities = Map.of("docker", "true");
        var stats = new WorkerCacheStats(true, 1_000L, 2, 1_200L, 5_000L, 3L, false);
        var legacyRegistration = new WorkerRegisterPayload("w1", "host", capabilities);
        var readRegistration = DistributionJson.mapper().readValue(
                """
                {"workerId":"w1","host":"host","capabilities":{"docker":"true"}}
                """, WorkerRegisterPayload.class);
        assertThat(readRegistration.protocolVersion()).isNull();
        assertThat(readRegistration).usingRecursiveComparison().ignoringFields("protocolVersion")
                .isEqualTo(legacyRegistration);
        assertThat(new WorkerRegisterPayload("w1", "host", capabilities, stats).cacheStats()).isEqualTo(stats);

        var legacyWorker = new WorkerRecord("w1", "host", capabilities, WorkerState.IDLE, null, 60L, 50L);
        assertThat(DistributionJson.mapper().readValue(
                """
                {"workerId":"w1","host":"host","capabilities":{"docker":"true"},"state":"IDLE",
                 "lastHeartbeatAt":60,"registeredAt":50}
                """, WorkerRecord.class)).isEqualTo(legacyWorker);
        var workerWithCache = new WorkerRecord("w1", "host", capabilities, WorkerState.IDLE, null, 60L, 50L, stats);
        assertThat(workerWithCache.warnings()).isEmpty();
        assertThat(workerWithCache.cacheStats()).isEqualTo(stats);
    }

    @Test
    void shouldReadLegacyRegistrationWithNullCapabilityValues() {
        var registration = DistributionJson.mapper().readValue(
                """
                {"workerId":"w1","host":"host","capabilities":{"docker":null,"os":"linux"}}
                """, WorkerRegisterPayload.class);

        assertThat(registration.capabilities()).containsEntry("docker", null).containsEntry("os", "linux");
        assertRoundTrip(registration, WorkerRegisterPayload.class);
        assertThatThrownBy(() -> registration.capabilities().remove("docker"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void shouldReadLegacyWorkerWithNullCapabilityValues() {
        var worker = DistributionJson.mapper().readValue(
                """
                {"workerId":"w1","host":"host","capabilities":{"docker":null,"os":"linux"},"state":"IDLE",
                 "lastHeartbeatAt":60,"registeredAt":50}
                """, WorkerRecord.class);

        assertThat(worker.capabilities()).containsEntry("docker", null).containsEntry("os", "linux");
        assertRoundTrip(worker, WorkerRecord.class);
        assertThatThrownBy(() -> worker.capabilities().remove("docker"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void shouldRoundTripHistoricalUsageModels() {
        Map<String, String> capabilities = Map.of("docker", "true");
        var sample = new UsageSampleRecord(100L,
                List.of(new UsageSampleRecord.JobDemandBucket(capabilities, 1, 3, 2)),
                List.of(new UsageSampleRecord.PoolSampleBucket("p1", "Linux workers", 0, capabilities, 4, 1)),
                List.of(new UsageSampleRecord.UnpooledWorkerBucket(Map.of("os", "macos"), 2, 1)));
        assertRoundTrip(sample, UsageSampleRecord.class);

        var point = new UsagePoint(100L, 1, 3, 1, 3, 4);
        var pool = new PoolUsageSeries("p1", "Linux workers", capabilities, List.of(point));
        assertRoundTrip(new HistoricalUsageResponse("1h", 100L, 200L, 60L, capabilities, List.of(point), List.of(pool)),
                HistoricalUsageResponse.class);
    }

    @Test
    void shouldDefaultMissingCollectionsAndSnapshotMutableInputs() {
        var response = DistributionJson.mapper().readValue(
                """
                {"filter":null,"pools":[{"capabilities":null,"points":null}]}
                """, HistoricalUsageResponse.class);
        assertThat(response.filter()).isEmpty();
        assertThat(response.series()).isEmpty();
        assertThat(response.pools()).containsExactly(new PoolUsageSeries(null, null, Map.of(), List.of()));
        assertThat(DistributionJson.mapper().readValue("{}", UsageSampleRecord.class))
                .isEqualTo(new UsageSampleRecord(0L, List.of(), List.of(), List.of()));
        assertThat(DistributionJson.mapper().readValue("{\"warnings\":null}", WorkerRecord.class).warnings())
                .isEmpty();

        Map<String, String> capabilities = new HashMap<>(Map.of("docker", "true"));
        var activeJobs = new ArrayList<>(List.of(new UsageSampleRecord.JobDemandBucket(capabilities, 1, 1, 0)));
        var sample = new UsageSampleRecord(100L, activeJobs, null, null);
        var registration = new WorkerRegisterPayload("w1", "host", capabilities);
        var worker = new WorkerRecord("w1", "host", capabilities, WorkerState.IDLE, null, 60L, 50L);
        capabilities.clear();
        activeJobs.clear();
        assertThat(sample.activeJobs()).singleElement().satisfies(job ->
                assertThat(job.requiredCapabilities()).containsExactlyEntriesOf(Map.of("docker", "true")));
        assertThat(registration.capabilities()).containsExactlyEntriesOf(Map.of("docker", "true"));
        assertThat(worker.capabilities()).containsExactlyEntriesOf(Map.of("docker", "true"));
    }

    private static <T> void assertRoundTrip(T value, Class<T> type) {
        assertThat(DistributionJson.mapper().readValue(DistributionJson.mapper().writeValueAsString(value), type))
                .isEqualTo(value);
    }

    @Test
    void shouldRoundTripHistoricalDurationsDtos() {
        HistoricalDurationsRequest request = new HistoricalDurationsRequest(List.of("pkg.A"), 10);
        HistoricalDurationsResponse response = new HistoricalDurationsResponse(Map.of("pkg.A", 450L));

        assertThat(DistributionJson.fromJson(DistributionJson.toJson(request), HistoricalDurationsRequest.class))
                .isEqualTo(request);
        assertThat(DistributionJson.fromJson(DistributionJson.toJson(response), HistoricalDurationsResponse.class))
                .isEqualTo(response);
        assertThat(DistributionJson.fromJson("{\"testKeys\":null}", HistoricalDurationsRequest.class).testKeys())
                .isEmpty();
        assertThat(DistributionJson.fromJson("{\"durationsMs\":null}", HistoricalDurationsResponse.class).durationsMs())
                .isEmpty();
    }

    @Test
    void shouldRoundTripExtendedTestHistorySummaryAndSupportLegacyConstructor() {
        TestHistorySummary full = new TestHistorySummary(
                "OrderIT#createOrder",
                "com.acme.OrderIT",
                "createOrder",
                420L,
                850L,
                10,
                9,
                1,
                2,
                TestOutcomeStatus.PASSED
        );

        String json = DistributionJson.toJson(full);
        TestHistorySummary decoded = DistributionJson.fromJson(json, TestHistorySummary.class);
        assertThat(decoded).isEqualTo(full);
        assertThat(decoded.passedRuns()).isEqualTo(9);
        assertThat(decoded.maxDurationMs()).isEqualTo(850L);
        assertThat(decoded.lastStatus()).isEqualTo(TestOutcomeStatus.PASSED);

        TestHistorySummary legacy = new TestHistorySummary(
                "OrderIT#cancelOrder",
                "com.acme.OrderIT",
                "cancelOrder",
                300L,
                5,
                1,
                0
        );
        assertThat(legacy.passedRuns()).isEqualTo(4);
        assertThat(legacy.maxDurationMs()).isEqualTo(300L);
        assertThat(legacy.lastStatus()).isEqualTo(TestOutcomeStatus.FAILED);
    }

    @Test
    void shouldRoundTripExtendedPartitionRecordAndSupportLegacyConstructor() {
        WorkUnitSpec unit = new WorkUnitSpec(
                "OrderIT#createOrder", "com.acme.OrderIT", "createOrder", null, Map.of("docker", "true"), 500L);
        PartitionRecord full = new PartitionRecord(
                "part-1",
                "sess-1",
                "worker-1",
                PartitionState.FAILED,
                2,
                500L,
                1_000L,
                1_600L,
                Map.of("docker", "true"),
                List.of(unit),
                "citrus-http",
                true,
                "sub-dir",
                List.of("src/test/resources/data.json"),
                List.of("target/reports"),
                List.of("target/reports/out.xml"),
                "Undeclared CWD write detected: rogue.tmp"
        );

        String json = DistributionJson.toJson(full);
        PartitionRecord decoded = DistributionJson.fromJson(json, PartitionRecord.class);
        assertThat(decoded).isEqualTo(full);
        assertThat(decoded.moduleName()).isEqualTo("citrus-http");
        assertThat(decoded.forkWorkspace()).isTrue();
        assertThat(decoded.workingDirectory()).isEqualTo("sub-dir");
        assertThat(decoded.inputPaths()).containsExactly("src/test/resources/data.json");
        assertThat(decoded.outputPaths()).containsExactly("target/reports");
        assertThat(decoded.producedOutputs()).containsExactly("target/reports/out.xml");
        assertThat(decoded.errorMessage()).isEqualTo("Undeclared CWD write detected: rogue.tmp");

        PartitionRecord legacy = new PartitionRecord(
                "part-legacy",
                "sess-1",
                "worker-1",
                PartitionState.COMPLETED,
                1,
                500L,
                1_000L,
                1_500L,
                Map.of(),
                List.of(unit)
        );
        assertThat(legacy.moduleName()).isNull();
        assertThat(legacy.forkWorkspace()).isFalse();
        assertThat(legacy.workingDirectory()).isEmpty();
        assertThat(legacy.inputPaths()).isEmpty();
        assertThat(legacy.outputPaths()).isEmpty();
        assertThat(legacy.producedOutputs()).isEmpty();
        assertThat(legacy.errorMessage()).isNull();
    }

    @Test
    void shouldRoundTripReportLocalTestsRequest() {
        WorkerTestEventPayload localEvt = new WorkerTestEventPayload(
                "local-only",
                "sess-1",
                1,
                "LocalIT#runLocal",
                "com.acme.LocalIT",
                "runLocal",
                TestOutcomeStatus.PASSED,
                120L,
                null,
                null,
                List.of("localHttpServer")
        );
        ReportLocalTestsRequest req = new ReportLocalTestsRequest("local-maven", List.of(localEvt));

        String json = DistributionJson.toJson(req);
        ReportLocalTestsRequest decoded = DistributionJson.fromJson(json, ReportLocalTestsRequest.class);
        assertThat(decoded).isEqualTo(req);
        assertThat(decoded.workerId()).isEqualTo("local-maven");
        assertThat(decoded.executions()).hasSize(1);
    }

    @Test
    void shouldRoundTripCompleteSessionRequestWithBuildFailedFlagAndSupportLegacyConstructor() {
        CompleteSessionRequest full = new CompleteSessionRequest(2, 1, 0, 150L, true);
        String json = DistributionJson.toJson(full);
        CompleteSessionRequest decoded = DistributionJson.fromJson(json, CompleteSessionRequest.class);
        assertThat(decoded).isEqualTo(full);
        assertThat(decoded.buildFailed()).isTrue();

        CompleteSessionRequest legacy = new CompleteSessionRequest(2, 0, 1, 80L);
        assertThat(legacy.buildFailed()).isFalse();

        CompleteSessionRequest omittedJson = DistributionJson.fromJson(
                "{\"localPassedTests\":1,\"localFailedTests\":0,\"localSkippedTests\":0,\"localSerialDurationMs\":50}",
                CompleteSessionRequest.class);
        assertThat(omittedJson.buildFailed()).isFalse();
    }

    private static WorkerTestEventPayload event(TestFailureKind kind, FailureOutput output) {
        return new WorkerTestEventPayload("p1", "s1", 0, "k", "OrderIT", "shouldCreate", TestOutcomeStatus.FAILED,
                12L, "boom", "trace", List.of("ep"), "uid", kind, output);
    }

    @Test
    void eventWithoutOutputSerializesWithoutNewFields() {
        var event = new WorkerTestEventPayload("p1", "s1", 0, "k", "OrderIT", "shouldCreate",
                TestOutcomeStatus.PASSED, 12L, null, null, List.of("ep"), "uid");
        String json = DistributionJson.toJson(event);
        assertThat(json).doesNotContain("\"output\"").doesNotContain("\"failureKind\"");
    }

    @Test
    void failureOutputRoundTrips() {
        var output = new FailureOutput(TestOutputState.CAPTURED,
                List.of(OutputChunk.out("a\n"), OutputChunk.gap(10), OutputChunk.err("b\n")), 14, 4, true);
        var event = event(TestFailureKind.ERROR, output);
        var decoded = DistributionJson.fromJson(DistributionJson.toJson(event), WorkerTestEventPayload.class);
        assertThat(decoded).isEqualTo(event);

        var stripped = event.withoutOutput();
        assertThat(stripped.output()).isNull();
        assertThat(stripped).isEqualTo(event(TestFailureKind.ERROR, null));
    }

    @Test
    void completedPayloadCarriesTestLogs() {
        var logs = new ArtifactRef("test-logs.jsonl.gz", "abc", ArtifactKind.JAR, 42L);
        var payload = new PartitionCompletedPayload("p1", "s1", 0, true, null, List.of(), null, logs,
                TestOutputState.NOT_CAPTURED_IN_WORKER);
        var decoded = DistributionJson.fromJson(DistributionJson.toJson(payload), PartitionCompletedPayload.class);
        assertThat(decoded).isEqualTo(payload);
        assertThat(decoded.testLogs()).isEqualTo(logs);
        assertThat(decoded.outputCapture()).isEqualTo(TestOutputState.NOT_CAPTURED_IN_WORKER);
    }

    @Test
    void outputCaptureModeDefaultsToAll() {
        assertThat(DistributionSettings.parseOutputCaptureMode(null))
                .isEqualTo(DistributionSettings.OutputCaptureMode.ALL);
        assertThat(DistributionSettings.parseOutputCaptureMode("failed"))
                .isEqualTo(DistributionSettings.OutputCaptureMode.FAILED);
        assertThatThrownBy(() -> DistributionSettings.parseOutputCaptureMode("x"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void outputCaptureModeParsesWithoutTheSettingsClass() {
        assertThat(DistributionSettings.OutputCaptureMode.parse(" ")).isEqualTo(DistributionSettings.OutputCaptureMode.ALL);
        assertThat(DistributionSettings.OutputCaptureMode.parse(" none ")).isEqualTo(DistributionSettings.OutputCaptureMode.NONE);
        assertThatThrownBy(() -> DistributionSettings.OutputCaptureMode.parse("x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid value 'x' for " + DistributionSettings.OUTPUT_CAPTURE_PROPERTY
                        + " - expected one of ALL, FAILED, NONE");
    }

    @Test
    void outputCaptureModeComesFromThePartitionsProperties() {
        assertThat(OutputCaptureMode.of(null)).isEqualTo(OutputCaptureMode.ALL);
        assertThat(OutputCaptureMode.of(Map.of())).isEqualTo(OutputCaptureMode.ALL);
        assertThat(OutputCaptureMode.of(Map.of(DistributionSettings.OUTPUT_CAPTURE_PROPERTY, "failed")))
                .isEqualTo(OutputCaptureMode.FAILED);
        assertThat(OutputCaptureMode.of(Map.of(DistributionSettings.OUTPUT_CAPTURE_PROPERTY, "x")))
                .as("an invalid value never fails the partition").isEqualTo(OutputCaptureMode.ALL);
    }

    @Test
    void outputCaptureModeIsReadWithoutStartingALoggingFramework() throws Exception {
        URL protocolOnly = OutputCaptureMode.class.getProtectionDomain().getCodeSource().getLocation();
        // SLF4J is missing here, so anything that starts logging fails with a NoClassDefFoundError.
        try (var loader = new URLClassLoader(new URL[] {protocolOnly}, ClassLoader.getPlatformClassLoader())) {
            var of = loader.loadClass(OutputCaptureMode.class.getName()).getMethod("of", Map.class);
            assertThat(of.invoke(null, Map.of(DistributionSettings.OUTPUT_CAPTURE_PROPERTY, "NONE"))).hasToString("NONE");
            assertThat(of.invoke(null, Map.of(DistributionSettings.OUTPUT_CAPTURE_PROPERTY, "x"))).hasToString("ALL");
        }
    }

    @Test
    void carriesTheRerunNumberAndDefaultsToTheFirstRun() {
        var event = new WorkerTestEventPayload("local", "session", 1, "unit", "pkg.Tests", "test",
                TestOutcomeStatus.PASSED, 1L, null, null, List.of(), "uid");
        assertThat(event.rerun()).isZero();
        assertThat(DistributionJson.toJson(event)).as("older coordinators see the message they know").doesNotContain("rerun");
        var repeated = DistributionJson.fromJson(DistributionJson.toJson(event.withRerun(2)), WorkerTestEventPayload.class);
        assertThat(repeated).isEqualTo(event.withRerun(2));
        assertThat(repeated.withoutOutput().rerun()).isEqualTo(2);
        assertThat(DistributionJson.fromJson(DistributionJson.toJson(event), WorkerTestEventPayload.class)).isEqualTo(event);

        var submission = DistributionJson.fromJson("""
                {"submissionId":"s","moduleName":"m","cachedBlobs":0,"uploadedBlobs":0,"forkWorkspace":false}""",
                SubmitWorkRequest.class);
        assertThat(submission.rerun()).isZero();
        assertThat(DistributionJson.toJson(submission)).doesNotContain("rerun");
    }
}
