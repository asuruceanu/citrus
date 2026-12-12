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
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.citrusframework.distribution.cache.BlobCacheDirectory;
import org.citrusframework.distribution.cache.WorkspacePackager;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.ArtifactRef;
import org.citrusframework.distribution.model.PartitionAssignPayload;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.TestSandbox;
import org.citrusframework.distribution.model.WorkerWsMessage;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.CancellationToken;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HostedPartitionRunnerTest {
    private static final String IMAGE = "ghcr.io/fixture/ctd-worker@sha256:" + "0".repeat(64);
    private static final TestSandbox ISOLATED = new TestSandbox(TestSandbox.DOCKER_ISOLATED, null, null, null, null, null);
    private static final String TEST_DOCKER = "ctd-test-docker-r-1";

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
    void executorHasTwoScopedMountsAndAnUnprivilegedIdentity() {
        var command = HostedPartitionRunner.command("fixture", "image", work.resolve("in"), work.resolve("out"),
                TestSandbox.DEFAULT, null, null);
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
            var runner = new HostedPartitionRunner(work, IMAGE, cache, cachedBlobs(cache),
                    sandbox(TestSandbox.DEFAULT, new HostedSandboxTest.RecordingDocker())) {
                @Override
                Process startExecutor(String name, Path input, Path output, Path testWork) throws IOException {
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
                        throw new UncheckedIOException(failure);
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
            Files.writeString(file, "\n" + json, StandardOpenOption.APPEND);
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
                var runner = new HostedPartitionRunner(work, System.getenv("CTD_TEST_WORKER_IMAGE"), cache,
                        cachedBlobs(cache), packagedSandbox());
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
            var runner = new HostedPartitionRunner(work, System.getenv("CTD_TEST_WORKER_IMAGE"), cache,
                    cachedBlobs(cache), packagedSandbox());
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

    @Test
    void defaultSettingsReproduceTodaysCommand() {
        Path in = Path.of("/x/in");
        Path out = Path.of("/x/out");
        assertThat(HostedPartitionRunner.command("n", "img", in, out, TestSandbox.DEFAULT, null, null)).isEqualTo(List.of(
                "docker", "run", "--rm", "--pull=never", "--name", "n", "--network=none",
                "--user=10002:10002", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                "--read-only", "--pids-limit=512", "--memory=4g", "--log-driver=none",
                "--tmpfs", "/tmp:rw,exec,nosuid,nodev,size=3g,mode=1777", "--workdir=/tmp",
                "--env", "HOME=/tmp", "--mount", "type=bind,src=" + in + ",dst=/inputs,readonly",
                "--mount", "type=bind,src=" + out + ",dst=/outputs", "--entrypoint=java", "img", "-cp",
                "/opt/citrus/worker/citrus-test-distribution-worker.jar:/opt/citrus/worker/lib/*",
                HostedPartitionRunner.class.getName()));
    }

    @Test
    void settingsChangeOnlyTheirOwnFlags() {
        Path in = Path.of("/x/in");
        Path out = Path.of("/x/out");
        var defaults = HostedPartitionRunner.command("n", "img", in, out, TestSandbox.DEFAULT, null, null);
        var settings = new TestSandbox(TestSandbox.DOCKER_OFF, TestSandbox.NETWORK_OUTBOUND, 6144, null, 1024, 4096);
        var command = HostedPartitionRunner.command("n", "img", in, out, settings, "ctd-r1", null);

        // Whole gibibytes keep today's spelling, so the defaults stay byte-identical; other sizes use mebibytes.
        assertThat(command).contains("--memory=6g", "--pids-limit=1024", "--network=ctd-r1",
                "/tmp:rw,exec,nosuid,nodev,size=4g,mode=1777");
        assertThat(changed(defaults, command)).containsExactlyInAnyOrder("--network=ctd-r1", "--pids-limit=1024",
                "--memory=6g", "/tmp:rw,exec,nosuid,nodev,size=4g,mode=1777");
        var odd = new TestSandbox(TestSandbox.DOCKER_OFF, TestSandbox.NETWORK_NONE, 1536, null, null, 2560);
        assertThat(changed(defaults, HostedPartitionRunner.command("n", "img", in, out, odd, null, null)))
                .containsExactlyInAnyOrder("--memory=1536m", "/tmp:rw,exec,nosuid,nodev,size=2560m,mode=1777");
    }

    private static List<String> changed(List<String> before, List<String> after) {
        assertThat(after).hasSameSizeAs(before);
        var changed = new ArrayList<String>();
        for (int i = 0; i < before.size(); i++) {
            if (!before.get(i).equals(after.get(i))) changed.add(after.get(i));
        }
        return changed;
    }

    @Test
    void safetyFloorHoldsForEverySetting() {
        var bounds = List.of(new int[]{512, 512, 64, 256}, new int[]{65536, 65536, 32768, 65536});
        for (String docker : List.of(TestSandbox.DOCKER_OFF, TestSandbox.DOCKER_ISOLATED)) {
            for (String network : List.of(TestSandbox.NETWORK_NONE, TestSandbox.NETWORK_OUTBOUND)) {
                for (int[] limits : bounds) {
                    var settings = new TestSandbox(docker, network, limits[0], limits[1], limits[2], limits[3]);
                    String privateNetwork = TestSandbox.NETWORK_NONE.equals(settings.network()) ? null : "ctd-r1";
                    Path testWork = settings.dockerEnabled() ? Path.of("/x/test-work/n") : null;
                    var command = HostedPartitionRunner.command("n", "img", Path.of("/x/in"), Path.of("/x/out"),
                            settings, privateNetwork, testWork);
                    assertThat(command).as(settings.toString())
                            .contains("--user=10002:10002", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                                    "--read-only", "--pull=never")
                            .noneMatch(arg -> arg.startsWith("--privileged") || arg.startsWith("--cap-add")
                                    || arg.contains("/var/run/docker.sock") || arg.contains("bootstrap.json")
                                    || arg.equals("-v") || arg.startsWith("--volume") || arg.startsWith("--device")
                                    || arg.startsWith("--pid") && !arg.startsWith("--pids-limit=")
                                    || arg.startsWith("--ipc") || arg.startsWith("--userns"));
                    assertOnlyAllowedOptions(command, settings.dockerEnabled());
                }
            }
        }
    }

    /**
     * Every {@code docker run} option is one the executor may have: environment variables from a fixed set, and exactly
     * the inputs, the outputs and, with Docker on, the partition directory as mounts.
     */
    private static void assertOnlyAllowedOptions(List<String> command, boolean docker) {
        var envs = Set.of("HOME", "DOCKER_HOST", "TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE", "TMPDIR", "JAVA_TOOL_OPTIONS");
        var flags = Set.of("--rm", "--pull=never", "--user=10002:10002", "--cap-drop=ALL",
                "--security-opt=no-new-privileges", "--read-only", "--log-driver=none", "--entrypoint=java");
        var prefixes = List.of("--network=", "--pids-limit=", "--memory=", "--workdir=");
        var mounts = new ArrayList<String>();
        List<String> options = command.subList(2, command.indexOf("img"));
        for (int i = 0; i < options.size(); i++) {
            String option = options.get(i);
            switch (option) {
                case "--name" -> assertThat(options.get(++i)).isEqualTo("n");
                case "--tmpfs" -> assertThat(options.get(++i)).startsWith("/tmp:rw,exec,nosuid,nodev,size=");
                case "--env" -> assertThat(envs).as(options.get(i + 1)).contains(options.get(++i).split("=", 2)[0]);
                case "--mount" -> mounts.add(options.get(++i));
                default -> assertThat(flags.contains(option) || prefixes.stream().anyMatch(option::startsWith))
                        .as("unexpected executor option " + option).isTrue();
            }
        }
        var expected = new ArrayList<>(List.of("type=bind,src=/x/in,dst=/inputs,readonly", "type=bind,src=/x/out,dst=/outputs"));
        if (docker) expected.add("type=bind,src=/x/test-work/n,dst=/ctd-work/n");
        assertThat(mounts).containsExactlyElementsOf(expected);
    }

    @Test
    void isolatedDockerPointsTestsAtTheTestDocker() {
        var command = HostedPartitionRunner.command("n", "img", Path.of("/x/in"), Path.of("/x/out"), ISOLATED,
                "ctd-r1", Path.of("/x/test-work/n"));
        assertThat(command)
                .containsSequence("--env", "DOCKER_HOST=tcp://test-docker:2375")
                .containsSequence("--env", "TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=" + HostedSandbox.DAEMON_SOCKET)
                .containsSequence("--mount", "type=bind,src=/x/test-work/n,dst=/ctd-work/n")
                .contains("--workdir=/ctd-work/n", "--network=ctd-r1")
                .containsSequence("--env", "TMPDIR=/ctd-work/n/tmp")
                .containsSequence("--env", "JAVA_TOOL_OPTIONS=-Djava.io.tmpdir=/ctd-work/n/tmp")
                .doesNotContain("--workdir=/tmp")
                // Ryuk stays on; the cleanup between partitions is only the safety net.
                .noneMatch(arg -> arg.contains("RYUK"));
        // Only the partition's own folder is shared, never its tmp, the work root or anything else.
        assertThat(command.stream().filter(arg -> arg.startsWith("type=bind,src=/x/test-work")))
                .containsExactly("type=bind,src=/x/test-work/n,dst=/ctd-work/n");
        assertThat(command.stream().filter("--mount"::equals)).hasSize(3);
    }

    @Test
    void rejectsWorkFolderOrNetworkThatContradictTheSettings() {
        Path in = Path.of("/x/in");
        Path out = Path.of("/x/out");
        Path testWork = Path.of("/x/test-work/n");
        assertThatThrownBy(() -> HostedPartitionRunner.command("n", "img", in, out, ISOLATED, "ctd-r1", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HostedPartitionRunner.command("n", "img", in, out, TestSandbox.DEFAULT, null, testWork))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HostedPartitionRunner.command("n", "img", in, out, TestSandbox.DEFAULT, "ctd-r1", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HostedPartitionRunner.command("n", "img", in, out, ISOLATED, null, testWork))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HostedPartitionRunner.command("n", "img", in, out, ISOLATED, "ctd-r1",
                Path.of("/x/test-work/a,dst=/etc"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void dockerOffRunsWithoutTheTestDocker() throws Exception {
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0)) {
            var docker = new HostedSandboxTest.RecordingDocker();
            var started = new ArrayList<Path>();
            var runner = runner(cache, sandbox(TestSandbox.DEFAULT, docker), docker, () -> OptionalLong.of(0), SUCCEEDS,
                    started);
            var result = runner.execute(ASSIGNMENT, CancellationToken.disabled(), event -> { });
            assertThat(result.success()).as(result.errorMessage()).isTrue();
            assertThat(started).containsExactly((Path) null);
            assertThat(docker.commands).extracting(command -> command.getFirst()).containsExactly("start-executor");
        }
    }

    @Test
    void reportsExecutorFailureWhenTestDockerIsHealthy() throws Exception {
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0)) {
            var docker = emptyingDocker();
            var runner = runner(cache, isolated(docker), docker, PLENTY, "exit 1", new ArrayList<>());

            var result = runner.execute(ASSIGNMENT, CancellationToken.disabled(), event -> { });

            assertThat(result.success()).isFalse();
            // "Isolated executor exited with status 1" is mapped as before.
            assertThat(result.errorMessage()).isEqualTo("Hosted partition failed: IOException");
            assertCleanedInOrder(docker);
            assertThat(docker.commands).anyMatch(HostedPartitionRunnerTest::isHealthCheck);
        }
    }

    @Test
    void lostTestDockerThrowsUnavailable() throws Exception {
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0)) {
            var docker = emptyingDocker();
            var emptying = docker.answer;
            docker.answer = command -> isHealthCheck(command)
                    ? new HostedSandbox.Result(1, "Cannot connect to the Docker daemon") : emptying.apply(command);
            var runner = runner(cache, isolated(docker), docker, PLENTY, "exit 1", new ArrayList<>());

            assertThatThrownBy(() -> runner.execute(ASSIGNMENT, CancellationToken.disabled(), event -> { }))
                    .isInstanceOf(HostedSandbox.Unavailable.class).hasMessage("Test Docker unavailable");
            assertCleanedInOrder(docker);
        }
    }

    @Test
    void cleansTestDockerBetweenPartitions() throws Exception {
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0)) {
            var docker = emptyingDocker();
            var started = new ArrayList<Path>();
            var runner = runner(cache, isolated(docker), docker, PLENTY, SUCCEEDS, started);

            for (int attempt = 0; attempt < 2; attempt++) {
                var result = runner.execute(ASSIGNMENT, CancellationToken.disabled(), event -> { });
                assertThat(result.success()).as(result.errorMessage()).isTrue();
            }

            assertThat(docker.commands).contains(List.of("docker", "exec", "--env",
                    "DOCKER_HOST=unix:///home/rootless/run/docker.sock", TEST_DOCKER, "sh", "-c",
                    "docker rm -f $(docker ps -aq); docker network prune -f; docker volume prune -af"));
            assertThat(docker.commands).noneMatch(command -> command.contains("image"));
            // Every attempt gets a fresh, unpredictable folder directly below the work root.
            assertThat(started).hasSize(2).doesNotHaveDuplicates().allSatisfy(folder -> {
                assertThat(folder.getParent()).isEqualTo(work.resolve("test-work"));
                assertThat(folder.getFileName().toString()).matches("partition-[0-9a-f]{16}");
            });
            for (Path folder : started) {
                String name = folder.getFileName().toString();
                assertThat(indexOf(docker, List.of("docker", "exec", TEST_DOCKER, "rootlesskit", "find", "-P",
                        "/ctd-work/" + name, "-mindepth", "1", "-delete")))
                        .isGreaterThan(docker.commands.indexOf(List.of("start-executor", name)));
            }
            try (var left = Files.list(work.resolve("test-work"))) {
                assertThat(left).isEmpty();
            }
        }
    }

    @Test
    void workFolderNameKeepsOnlyDockerNameCharacters() {
        assertThat(HostedPartitionRunner.workFolderName("../a b/ü:c")).matches("a-b---c-[0-9a-f]{16}");
        assertThat(HostedPartitionRunner.workFolderName("..")).matches("partition-[0-9a-f]{16}");
        assertThat(HostedPartitionRunner.workFolderName("p".repeat(200))).matches("p{12}-[0-9a-f]{16}");
        assertThat(HostedPartitionRunner.workFolderName("p")).isNotEqualTo(HostedPartitionRunner.workFolderName("p"));
    }

    @Test
    void forkedTempDirectoryLeavesRoomForUnixSocketNames() throws Exception {
        // The longest partition directory the name generator makes, as the executor sees it.
        String longest = HostedSandbox.WORK_ROOT + "/" + HostedPartitionRunner.workFolderName("p".repeat(200));
        Path shared = Files.createDirectories(work.resolve("shared").resolve("tmp"));
        var config = HostedPartitionRunner.executorConfig(work.resolve("cache"), shared.toString());
        try (var cache = HostedPartitionRunner.openExecutorCache(config);
             var workspace = cache.createWorkspace(true)) {
            // The registry's temp directory for a forked JVM, moved from this test's folder to the executor's.
            Path forkTemp = workspace.childTmpDir();
            assertThat(forkTemp.getParent()).isEqualTo(shared.toRealPath());
            String inExecutor = longest + "/tmp/" + forkTemp.getFileName();
            assertThat(inExecutor).hasSizeLessThanOrEqualTo(HostedPartitionRunner.MAX_FORK_TEMP_PATH);
            // sun_path holds 108 bytes including the terminating NUL; a socket there keeps a 42-byte name.
            String socket = inExecutor + "/" + "s".repeat(42);
            assertThat(socket.getBytes(StandardCharsets.UTF_8).length + 1).isLessThanOrEqualTo(108);
        }
    }

    @Test
    void executorForksUseTheDirectorySharedWithTheTestDocker() throws Exception {
        Path shared = Files.createDirectories(work.resolve("ctd-work").resolve("n").resolve("tmp"));
        var config = HostedPartitionRunner.executorConfig(work.resolve("cache"), shared.toString());
        assertThat(config.forkTempDir()).isEqualTo(shared);
        try (var cache = HostedPartitionRunner.openExecutorCache(config);
             var workspace = cache.createWorkspace(true)) {
            assertThat(workspace.childTmpDir()).startsWith(shared.toRealPath());
            assertThat(workspace.childTmpDir()).isDirectory();
        }

        // Docker off sets no TMPDIR, and forks keep today's short temp directory.
        for (String unset : Arrays.asList(null, " ")) {
            var off = HostedPartitionRunner.executorConfig(work.resolve("cache-off"), unset);
            assertThat(off.forkTempDir()).isNull();
            try (var cache = HostedPartitionRunner.openExecutorCache(off);
                 var workspace = cache.createWorkspace(true)) {
                assertThat(workspace.childTmpDir().getParent()).isEqualTo(Path.of("/tmp"));
            }
        }
    }

    @Test
    void completedRunWithALostTestDockerThrowsUnavailable() throws Exception {
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0)) {
            var docker = emptyingDocker();
            var emptying = docker.answer;
            docker.answer = command -> isHealthCheck(command)
                    ? new HostedSandbox.Result(1, "Cannot connect to the Docker daemon") : emptying.apply(command);
            var runner = runner(cache, isolated(docker), docker, PLENTY, SUCCEEDS, new ArrayList<>());

            // The executor reports a completed run, but its test failures may be the stopped test Docker's.
            assertThatThrownBy(() -> runner.execute(ASSIGNMENT, CancellationToken.disabled(), event -> { }))
                    .isInstanceOf(HostedSandbox.Unavailable.class).hasMessage("Test Docker unavailable");
        }
    }

    @Test
    void failedCleanupWithALostTestDockerThrowsUnavailable() throws Exception {
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0)) {
            var docker = emptyingDocker();
            var emptying = docker.answer;
            var cleaned = new AtomicBoolean();
            docker.answer = command -> {
                if (command.contains("docker rm -f $(docker ps -aq); docker network prune -f; docker volume prune -af")) {
                    cleaned.set(true);
                    return new HostedSandbox.Result(1, "Cannot connect to the Docker daemon");
                }
                // The test Docker answers until its cleanup fails.
                return isHealthCheck(command) && cleaned.get()
                        ? new HostedSandbox.Result(1, "Cannot connect to the Docker daemon") : emptying.apply(command);
            };
            var runner = runner(cache, isolated(docker), docker, PLENTY, SUCCEEDS, new ArrayList<>());

            assertThatThrownBy(() -> runner.execute(ASSIGNMENT, CancellationToken.disabled(), event -> { }))
                    .isInstanceOf(HostedSandbox.Unavailable.class).hasMessage("Test Docker unavailable");
        }
    }

    @Test
    void failedCleanupOfAHealthyTestDockerKeepsTheResult() throws Exception {
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0)) {
            var docker = emptyingDocker();
            var emptying = docker.answer;
            docker.answer = command -> command.contains("sh")
                    ? new HostedSandbox.Result(1, "busy") : emptying.apply(command);
            var runner = runner(cache, isolated(docker), docker, PLENTY, SUCCEEDS, new ArrayList<>());

            var result = runner.execute(ASSIGNMENT, CancellationToken.disabled(), event -> { });

            assertThat(result.success()).as(result.errorMessage()).isTrue();
            assertThat(docker.commands).anyMatch(HostedPartitionRunnerTest::isHealthCheck);
        }
    }

    @Test
    void interruptedWorkerIsNotMistakenForALostTestDocker() throws Exception {
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0)) {
            var docker = emptyingDocker();
            var emptying = docker.answer;
            docker.answer = command -> {
                if (isHealthCheck(command)) {
                    // Shutdown interrupts the partition thread while it checks the test Docker.
                    Thread.currentThread().interrupt();
                    return new HostedSandbox.Result(-1, "interrupted");
                }
                return emptying.apply(command);
            };
            var runner = runner(cache, isolated(docker), docker, PLENTY, SUCCEEDS, new ArrayList<>());
            try {
                var result = runner.execute(ASSIGNMENT, CancellationToken.disabled(), event -> { });
                assertThat(result.success()).as(result.errorMessage()).isTrue();
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test
    void prunesImagesWhenRunnerDiskIsLow() throws Exception {
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0)) {
            var docker = emptyingDocker();
            var reads = new AtomicInteger();
            var started = new ArrayList<Path>();
            var runner = runner(cache, isolated(docker), docker, () -> reads.getAndIncrement() == 0
                            ? OptionalLong.of((HostedPartitionRunner.MIN_FREE_DISK_MB - 1) << 20) : PLENTY.get(),
                    SUCCEEDS, started);

            var result = runner.execute(ASSIGNMENT, CancellationToken.disabled(), event -> { });

            assertThat(result.success()).as(result.errorMessage()).isTrue();
            assertThat(started).hasSize(1);
            int prune = indexOf(docker, List.of("docker", "exec", TEST_DOCKER, "docker", "-H",
                    "unix:///home/rootless/run/docker.sock", "image", "prune", "-af"));
            assertThat(prune).isNotNegative()
                    .isLessThan(docker.commands.indexOf(List.of("start-executor", started.getFirst().getFileName().toString())));
        }
    }

    @Test
    void failsClearlyWhenRunnerDiskStaysFull() throws Exception {
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0)) {
            var docker = emptyingDocker();
            var started = new ArrayList<Path>();
            var runner = runner(cache, isolated(docker), docker, () -> OptionalLong.of(100L << 20), SUCCEEDS, started);

            var result = runner.execute(ASSIGNMENT, CancellationToken.disabled(), event -> { });

            assertThat(result.success()).isFalse();
            assertThat(result.errorMessage()).isEqualTo("Runner disk nearly full (100 MB free after removing test "
                    + "images); the runner cannot hold this partition's test images");
            assertThat(started).isEmpty();
            assertThat(docker.commands).anyMatch(command -> command.containsAll(List.of("image", "prune")));
        }
    }

    private static final Supplier<OptionalLong> PLENTY = () -> OptionalLong.of(64L << 30);
    private static final String SUCCEEDS = "printf '{\"success\":true,\"outputArtifacts\":[]}' > result.json";
    private static final PartitionAssignPayload ASSIGNMENT = new PartitionAssignPayload("partition", "session", 1,
            List.of(), Map.of(), List.of());

    /** A sandbox that never pauses, also not before the health check's second try. */
    private HostedSandbox sandbox(TestSandbox settings, HostedSandboxTest.RecordingDocker docker) {
        return new HostedSandbox("r-1", IMAGE, settings, work, docker, docker.clock::get, Duration.ZERO,
                Duration.ZERO, Duration.ofSeconds(150));
    }

    /** A Docker-on sandbox whose work root exists, as after {@link HostedSandbox#start()}. */
    private HostedSandbox isolated(HostedSandboxTest.RecordingDocker docker) throws IOException {
        Files.createDirectory(work.resolve("test-work"));
        return sandbox(ISOLATED, docker);
    }

    /** Runs packaged-image partitions without a test Docker. */
    private HostedSandbox packagedSandbox() {
        return new HostedSandbox("r-1", System.getenv("CTD_TEST_WORKER_IMAGE"), TestSandbox.DEFAULT, work,
                new HostedSandbox.ProcessDocker());
    }

    /**
     * A test Docker that empties a partition folder on its {@code rootlesskit find -delete}, leaving the folder itself
     * like the real one, and answers all else.
     */
    private HostedSandboxTest.RecordingDocker emptyingDocker() {
        var docker = new HostedSandboxTest.RecordingDocker();
        docker.answer = command -> {
            if (command.contains("rootlesskit")) {
                Path folder = work.resolve("test-work").resolve(Path.of(command.get(command.indexOf("-P") + 1))
                        .getFileName());
                try (var paths = Files.walk(folder)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                        if (!path.equals(folder)) Files.delete(path);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            return new HostedSandbox.Result(0, "");
        };
        return docker;
    }

    /** A runner whose executor runs {@code script} in its output folder; it records starts and removals. */
    private HostedPartitionRunner runner(WorkerFileCache cache, HostedSandbox sandbox,
                                         HostedSandboxTest.RecordingDocker docker, Supplier<OptionalLong> freeDiskBytes,
                                         String script, List<Path> started) {
        return new HostedPartitionRunner(work, IMAGE, cache, cachedBlobs(cache), sandbox, freeDiskBytes) {
            @Override
            Process startExecutor(String name, Path input, Path output, Path testWork) throws IOException {
                started.add(testWork);
                docker.commands.add(List.of("start-executor", testWork == null ? name : testWork.getFileName().toString()));
                return new ProcessBuilder("sh", "-c", script).directory(output.toFile()).start();
            }

            @Override
            void removeExecutor(String name) {
                docker.commands.add(List.of("remove-executor", name));
            }
        };
    }

    private static int indexOf(HostedSandboxTest.RecordingDocker docker, List<String> command) {
        return docker.commands.indexOf(command);
    }

    private static boolean isHealthCheck(List<String> command) {
        return command.contains("version");
    }

    /** The executor is removed first, then the test Docker is cleaned, then the partition folder is deleted. */
    private void assertCleanedInOrder(HostedSandboxTest.RecordingDocker docker) throws IOException {
        int removed = -1;
        int cleaned = -1;
        int deleted = -1;
        for (int i = 0; i < docker.commands.size(); i++) {
            var command = docker.commands.get(i);
            if (command.getFirst().equals("remove-executor")) removed = i;
            if (command.contains("docker rm -f $(docker ps -aq); docker network prune -f; docker volume prune -af")) cleaned = i;
            if (command.contains("rootlesskit")) deleted = i;
        }
        assertThat(removed).isNotNegative();
        assertThat(cleaned).isGreaterThan(removed);
        assertThat(deleted).isGreaterThan(cleaned);
        try (var left = Files.list(work.resolve("test-work"))) {
            assertThat(left).isEmpty();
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
