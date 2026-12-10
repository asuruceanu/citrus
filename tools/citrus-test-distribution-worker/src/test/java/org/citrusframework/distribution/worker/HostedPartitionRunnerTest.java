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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.citrusframework.distribution.cache.BlobCacheDirectory;
import org.citrusframework.distribution.cache.WorkspacePackager;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.ArtifactRef;
import org.citrusframework.distribution.model.PartitionAssignPayload;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.WorkerWsMessage;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.CancellationToken;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HostedPartitionRunnerTest {
    @TempDir Path work;

    public static class Workload {
        @Test
        void writesReport() throws Exception {
            for (String name : List.of("GITHUB_TOKEN", "GITHUB_ENV", "ACTIONS_ID_TOKEN_REQUEST_TOKEN",
                    "ACTIONS_ID_TOKEN_REQUEST_URL", "CITRUS_DIST_HOSTED_BOOTSTRAP", "CITRUS_DIST_WORKER_REGISTRATION_KEY")) {
                if (System.getenv(name) != null) throw new AssertionError("Workload inherited " + name);
            }
            if (Files.exists(Path.of("/var/run/docker.sock")) || Files.exists(Path.of("/run/ctd/bootstrap.json"))) {
                throw new AssertionError("Supervisor resources visible in workload");
            }
            if (Files.exists(Path.of("/sys/class/net/eth0"))) throw new AssertionError("Unexpected external network");
            Files.createDirectories(Path.of("target/report"));
            Files.writeString(Path.of("target/report/passed"), System.getProperty("report.marker", "passed"));
        }
    }

    @Test
    void optionalTimingPublicationToleratesAnOccupiedDestination() throws IOException {
        Files.createDirectory(work.resolve("timing.json"));
        HostedPartitionRunner.publishTiming(work, new WorkerAttemptTiming().snapshot());
        assertThat(work.resolve("timing.json")).isDirectory();
    }

    @Test
    void missingOrUnreadableTimingLeavesTheResultUsable() throws IOException {
        assertThat(HostedPartitionRunner.readTiming(work)).isNull();
        Files.writeString(work.resolve("timing.json"), "{");
        assertThat(HostedPartitionRunner.readTiming(work)).isNull();
        Files.writeString(work.resolve("timing.json"), "{\"executionMs\":0}");
        assertThat(HostedPartitionRunner.readTiming(work).executionMs()).isZero();
    }

    @Test
    void honorsTheSameDockerCapabilityValuesAsTheScheduler() {
        var runner = new HostedPartitionRunner(work, "ghcr.io/fixture/ctd-worker@sha256:" + "0".repeat(64), null, null) {
            @Override Process startExecutor(String name, Path input, Path output) throws IOException {
                throw new IOException("Unexpected non-Docker execution");
            }
        };
        var unit = new WorkUnitSpec("key", "Test", null, null, Map.of("docker", " TRUE "), 1);
        var assign = new PartitionAssignPayload("partition", "session", 1, List.of(), Map.of(), List.of(unit));
        var result = runner.execute(assign, CancellationToken.disabled(), event -> {});
        assertThat(result.errorMessage()).isEqualTo("Hosted worker has no isolated Docker runtime");
    }

    @Test
    void retainsTheAttemptOutcomeAndQuarantinesAnExecutorThatCannotBeRemoved() {
        var exactName = new AtomicReference<String>();
        var deferredDirectory = new AtomicReference<Path>();
        var runner = new HostedPartitionRunner(work, "ghcr.io/fixture/ctd-worker@sha256:" + "0".repeat(64), null, null) {
            @Override Process startExecutor(String name, Path input, Path output) throws IOException {
                return new ProcessBuilder("sh", "-c", "exit 17").start();
            }

            @Override boolean tryRemove(String name) {
                exactName.set(name);
                return false;
            }

            @Override void deferCleanup(Path directory) {
                assertThat(directory.getFileName().toString()).isEqualTo(exactName.get());
                deferredDirectory.set(directory);
            }
        };
        var assign = new PartitionAssignPayload("partition", "session", 1, List.of(), Map.of(), List.of());
        var result = runner.execute(assign, CancellationToken.disabled(), event -> {});
        assertThat(result.errorMessage()).isEqualTo("Hosted partition failed: IOException");
        assertThat(runner.isQuarantined()).isTrue();
        assertThat(deferredDirectory.get()).isDirectory();
        assertThat(deferredDirectory.get().getParent()).isEqualTo(work);
        assertThat(runner.execute(assign, CancellationToken.disabled(), event -> {}).errorMessage())
                .contains("runner teardown");
    }

    @Test
    void dockerPartitionKeepsItsMountsAndReachesOnlyItsOwnDaemonOnLoopback() {
        var command = HostedPartitionRunner.command("fixture", "image", work.resolve("in"), work.resolve("out"), "ctd-test-docker");
        assertThat(command).contains("--network=container:ctd-test-docker", "DOCKER_HOST=tcp://127.0.0.1:2375",
                "TESTCONTAINERS_HOST_OVERRIDE=127.0.0.1", "--read-only", "--cap-drop=ALL", "--user=10002:10002");
        assertThat(command.stream().filter("--mount"::equals)).hasSize(2);
        assertThat(command.toString()).doesNotContain("src=/var/run/docker.sock", "--privileged", "--network=host", "/run/ctd/");
    }

    @Test
    void isolatedDaemonHasNoRunnerMountsOrExternalNetwork() {
        var command = HostedDockerDaemon.command("ctd-test-docker");
        assertThat(command).contains("--runtime=sysbox-runc", "--network=none", "--pull=never",
                "--host=tcp://127.0.0.1:2375", "--host=unix:///var/run/docker.sock");
        assertThat(command).doesNotContain("--privileged", "-v", "--mount", "--device", "--network=host", "--userns=host");
        assertThat(command.toString()).doesNotContain("/run/ctd/", "/outputs", "/inputs", "--cap-add");
    }

    @Test
    void executorHasTwoScopedMountsAndAnUnprivilegedIdentity() {
        var command = HostedPartitionRunner.command("fixture","image",work.resolve("in"),work.resolve("out"));
        assertThat(command).contains("--network=none","--read-only","--cap-drop=ALL","--user=10002:10002");
        assertThat(command.stream().filter("--mount"::equals)).hasSize(2);
        assertThat(command.toString()).doesNotContain("docker.sock", "ctd-supervisor", "GITHUB_", "--privileged");
    }

    @Test
    void deliversHostedEventsBeforeExecutorExitAndDrainsTheFinalFrameOnce() throws Exception {
        var assignment = new PartitionAssignPayload("partition", "session", 1, List.of(), Map.of(), List.of());
        var first = new WorkerTestEventPayload("partition", "session", 1, "unit", "Test", "first",
                TestOutcomeStatus.PASSED, 1, null, null, List.of());
        var last = new WorkerTestEventPayload("partition", "session", 1, "unit", "Test", "last",
                TestOutcomeStatus.PASSED, 1, null, null, List.of());
        var child = new AtomicReference<Process>();
        var acknowledged = work.resolve("first-received");
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0)) {
            var runner = new HostedPartitionRunner(work, "ghcr.io/fixture/ctd-worker@sha256:" + "0".repeat(64),
                    cache, cachedBlobs(cache)) {
                @Override
                Process startExecutor(String name, Path input, Path output) throws IOException {
                    // An older image can produce events without participating in the startup handshake.
                    var command = new ProcessBuilder("sh", "-c", """
                            printf '%s' "$1" > events.jsonl
                            sleep 0.2
                            printf '\n' >> events.jsonl
                            for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do
                                [ -f "$3" ] && break
                                sleep 0.1
                            done
                            printf '%s\n' "$2" >> events.jsonl
                            printf '{"success":true,"outputArtifacts":[]}' > result.json
                            """, "fixture", DistributionJson.toJson(first), DistributionJson.toJson(last),
                            acknowledged.toString()).directory(output.toFile());
                    child.set(command.start());
                    return child.get();
                }
            };
            var received = new ArrayList<WorkerTestEventPayload>();
            var aliveAtFirstEvent = new AtomicBoolean();
            var result = runner.execute(assignment, CancellationToken.disabled(), (ForkedPartitionRunner.BatchSink) batch -> {
                received.addAll(batch);
                if (batch.contains(first)) {
                    aliveAtFirstEvent.set(child.get().isAlive());
                    try {
                        Files.createFile(acknowledged);
                    } catch (IOException failure) {
                        throw new java.io.UncheckedIOException(failure);
                    }
                }
            });
            assertThat(result.success()).as(result.errorMessage()).isTrue();
            assertThat(aliveAtFirstEvent).as("executor alive when the first result arrives").isTrue();
            assertThat(received).containsExactly(first, last);
        }
    }

    @Test
    void drainsBoundedBatchesInFileOrderAndSupportsSingleEventSinks() throws Exception {
        var assignment = new PartitionAssignPayload("partition", "session", 1, List.of(), Map.of(), List.of());
        var events = new ArrayList<WorkerTestEventPayload>();
        var file = new StringBuilder();
        for (int i = 0; i < WorkerWsMessage.MAX_BATCH_EVENTS + 4; i++) {
            // Two large UTF-8 names fit individually but exceed the byte limit together.
            var name = i >= WorkerWsMessage.MAX_BATCH_EVENTS + 1 ? "界".repeat(10_000) + i : "test" + i;
            var event = new WorkerTestEventPayload("partition", "session", 1, "unit", "Test", name,
                    TestOutcomeStatus.PASSED, 1, null, null, List.of());
            events.add(event);
            file.append(DistributionJson.toJson(event)).append('\n');
        }

        var batches = new ArrayList<List<WorkerTestEventPayload>>();
        drainEvents(file.toString(), assignment,
                (ForkedPartitionRunner.BatchSink) batches::add);
        assertThat(batches).extracting(List::size).containsExactly(WorkerWsMessage.MAX_BATCH_EVENTS, 2, 1, 1);
        assertThat(batches.stream().flatMap(List::stream).toList()).containsExactlyElementsOf(events);

        var singles = new ArrayList<WorkerTestEventPayload>();
        drainEvents(file.toString(), assignment, singles::add);
        assertThat(singles).containsExactlyElementsOf(events);
    }

    @Test
    void preservesValidNeighborsAndFailsReplayForAMissingStatus() {
        var assignment = new PartitionAssignPayload("partition", "session", 1, List.of(), Map.of(), List.of());
        var lines = new StringBuilder();
        for (var name : List.of("before", "invalid", "after")) {
            var event = new WorkerTestEventPayload("partition", "session", 1, "unit", "Test", name,
                    name.equals("invalid") ? null : TestOutcomeStatus.PASSED, 1, null, null, List.of());
            lines.append(DistributionJson.toJson(event)).append('\n');
        }
        var batches = new ArrayList<List<WorkerTestEventPayload>>();
        assertThatThrownBy(() -> drainEvents(lines.toString(),
                assignment, (ForkedPartitionRunner.BatchSink) batches::add)).isInstanceOf(IOException.class)
                .hasMessageContaining("without a status");
        assertThat(batches).singleElement().satisfies(batch ->
                assertThat(batch).extracting(WorkerTestEventPayload::testName).containsExactly("before", "after"));
    }

    @Test
    void rejectsAnotherAttemptsEventAndKeepsTheValidatedPrefix() {
        var assignment = new PartitionAssignPayload("partition", "session", 1, List.of(), Map.of(), List.of());
        var lines = new StringBuilder();
        for (int attempt : List.of(1, 2)) {
            var event = new WorkerTestEventPayload("partition", "session", attempt, "unit", "Test", "test",
                    TestOutcomeStatus.PASSED, 1, null, null, List.of());
            lines.append(DistributionJson.toJson(event)).append('\n');
        }
        var batches = new ArrayList<List<WorkerTestEventPayload>>();
        assertThatThrownBy(() -> drainEvents(lines.toString(), assignment,
                (ForkedPartitionRunner.BatchSink) batches::add)).isInstanceOf(IOException.class);
        assertThat(batches).singleElement().satisfies(batch ->
                assertThat(batch).extracting(WorkerTestEventPayload::attempt).containsExactly(1));
    }

    @Test
    void waitsForNewlineAndRejectsAnIncompleteFinalFrame() throws Exception {
        var assignment = new PartitionAssignPayload("partition", "session", 1, List.of(), Map.of(), List.of());
        var event = new WorkerTestEventPayload("partition", "session", 1, "unit", "Test", "test",
                TestOutcomeStatus.PASSED, 1, null, null, List.of());
        String json = DistributionJson.toJson(event);
        var received = new ArrayList<WorkerTestEventPayload>();
        Path file = work.resolve("events.jsonl");
        try (var stream = new HostedEventStream(file, assignment, received::add)) {
            Files.writeString(file, json);
            stream.drain(false);
            assertThat(received).isEmpty();
            Files.writeString(file, "\n" + json, java.nio.file.StandardOpenOption.APPEND);
            assertThatThrownBy(() -> stream.drain(true)).isInstanceOf(IOException.class)
                    .hasMessageContaining("Incomplete");
            assertThat(received).containsExactly(event);
        }
    }

    private void drainEvents(String contents, PartitionAssignPayload assignment,
                             Consumer<WorkerTestEventPayload> sink) throws IOException {
        Path file = Files.createTempDirectory(work, "stream").resolve("events.jsonl");
        try (var stream = new HostedEventStream(file, assignment, sink)) {
            Files.writeString(file, contents);
            stream.drain(true);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named="CTD_TEST_WORKER_IMAGE", matches=".+")
    void executesPlainAndWorkspacePartitionsThroughThePackagedImage() throws Exception {
        var seeded = new BlobCacheDirectory(work.resolve("cache"));
        for (var outputs : List.of(List.<String>of(), List.of("target/report"))) {
            var assignment = ForkedPartitionRunnerTest.assignment(seeded, Map.of(), List.of(), outputs,
                    ForkedPartitionRunnerTest.unit(Workload.class, "writesReport"));
            try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0)) {
                var runner = new HostedPartitionRunner(work, System.getenv("CTD_TEST_WORKER_IMAGE"), cache, cachedBlobs(cache));
                var events = new ArrayList<WorkerTestEventPayload>();
                var timing = new WorkerAttemptTiming();
                var result = runner.execute(assignment, CancellationToken.disabled(), events::add, timing);
                assertThat(result.success()).as(result.errorMessage()).isTrue();
                var measured = timing.snapshot();
                assertThat(measured.reusedJvm()).isFalse();
                assertThat(measured.executorStartupMs()).isPositive();
                assertThat(measured.junitStartupMs()).isNotNull();
                assertThat(measured.executionMs()).isNotNull();
                assertThat(measured.reportingMs()).isNotNull();
                assertThat(measured.downloadBytes()).isZero();
                assertThat(measured.downloads()).isZero();
                assertThat(measured.cacheHits()).isEqualTo(assignment.classpathArtifacts().stream()
                        .map(ArtifactRef::sha256).distinct().count());
                assertThat(events).anyMatch(e -> e.status().name().equals("PASSED"));
                assertThat(result.outputArtifacts()).hasSize(outputs.size());
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named="CTD_TEST_WORKER_IMAGE", matches=".+")
    void concurrentSlotsReturnTheirOwnReportsForTheSameOutputPath() throws Exception {
        var ready = new CyclicBarrier(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var primary = executor.submit(() -> executeSlot("primary", ready));
            var overflow = executor.submit(() -> executeSlot("overflow", ready));
            assertThat(primary.get(2, TimeUnit.MINUTES)).isEqualTo("primary");
            assertThat(overflow.get(2, TimeUnit.MINUTES)).isEqualTo("overflow");
        }
    }

    private String executeSlot(String marker, CyclicBarrier ready) throws Exception {
        Path cacheDir = work.resolve(marker);
        var seeded = new BlobCacheDirectory(cacheDir);
        var assignment = ForkedPartitionRunnerTest.assignment(seeded, Map.of("report.marker", marker),
                List.of(), List.of("target/report"), ForkedPartitionRunnerTest.unit(Workload.class, "writesReport"));
        try (var cache = WorkerFileCache.open(cacheDir, false, 0)) {
            var runner = new HostedPartitionRunner(work, System.getenv("CTD_TEST_WORKER_IMAGE"), cache, cachedBlobs(cache));
            var events = new ArrayList<WorkerTestEventPayload>();
            ready.await(30, TimeUnit.SECONDS);
            var result = runner.execute(assignment, CancellationToken.disabled(), events::add);
            assertThat(result.success()).as(result.errorMessage()).isTrue();
            assertThat(events).isNotEmpty().allMatch(event -> event.partitionId().equals(assignment.partitionId()))
                    .anyMatch(event -> event.status() == TestOutcomeStatus.PASSED);
            assertThat(result.outputArtifacts()).hasSize(1);
            Path report = Files.createDirectory(work.resolve("result-" + marker));
            WorkspacePackager.materializeIntoDirectory(seeded, result.outputArtifacts().getFirst(), report);
            return Files.readString(report.resolve("target/report/passed"));
        }
    }

    private static PartitionBlobs cachedBlobs(WorkerFileCache cache) {
        return new PartitionBlobs() {
            public Path ensureCached(ArtifactRef ref, WorkerInputMetrics metrics) throws IOException {
                Path verified = cache.verifyOrInvalidate(ref.sha256());
                assertThat(verified).isNotNull();
                metrics.cacheHits(1);
                return verified;
            }
            public void uploadMissing(List<String> digests) throws IOException {
                for (String id : digests) assertThat(cache.verifyOrInvalidate(id)).isRegularFile();
            }
            public ArtifactRef uploadTestLog(String session, Path file) { throw new AssertionError("Unexpected log upload"); }
        };
    }
}
