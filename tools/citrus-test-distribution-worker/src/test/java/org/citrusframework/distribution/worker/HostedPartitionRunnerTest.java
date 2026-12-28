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
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

import com.sun.net.httpserver.HttpServer;

import org.citrusframework.distribution.cache.BlobCacheDirectory;
import org.citrusframework.distribution.cache.ClasspathPackager;
import org.citrusframework.distribution.cache.WorkspacePackager;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.JacocoAgent;
import org.citrusframework.distribution.config.RunnerContract;
import org.citrusframework.distribution.model.ArtifactKind;
import org.citrusframework.distribution.model.ArtifactRef;
import org.citrusframework.distribution.model.PartitionAssignPayload;
import org.citrusframework.distribution.model.RunnerBundle;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.WorkerWsMessage;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.citrusframework.distribution.model.WorkspaceFileSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.MethodSource;

import tools.jackson.core.type.TypeReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.citrusframework.distribution.worker.SuppliedRunner.execute;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

class HostedPartitionRunnerTest {
    private static final String IMAGE = "ghcr.io/fixture/ctd-worker@sha256:" + "0".repeat(64);
    private static final String CLASS_PATH = "/opt/citrus/worker/citrus-test-distribution-worker.jar:/opt/citrus/worker/lib/*";
    private static final Path IN = Path.of("/x/in");
    private static final Path OUT = Path.of("/x/out");
    private static final Path WORK_DIR = Path.of("/ctd-work");
    private static final Path PARTITION_WORK = WORK_DIR.resolve("0123456789abcdef");
    private static final Map<String, String> TEST_DOCKER = Map.of("DOCKER_HOST", "tcp://test-docker:2375");
    private static final String SUCCEEDS = "printf '{\"success\":true,\"outputArtifacts\":[]}' > result.json";
    private static final PartitionAssignPayload ASSIGNMENT = assignment(Map.of());

    private static PartitionAssignPayload assignment(Map<String, String> properties) {
        return SuppliedRunner.assign(new PartitionAssignPayload("partition", "session", 1, List.of(), properties, List.of()),
                SuppliedRunner.NO_FILES);
    }

    @TempDir Path work;

    /** Work roots below {@code /tmp}, short enough for {@link ExecutorOptions}; removed after each test. */
    private final List<Path> shortRoots = new ArrayList<>();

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

    @AfterEach
    void removeShortRoots() throws IOException {
        for (Path root : shortRoots) {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.filter(Files::isDirectory).toList()) {
                    path.toFile().setWritable(true, true);
                }
            }
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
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
                ExecutorOptions.DEFAULT, null);
        assertThat(command).contains("--network=none","--read-only","--cap-drop=ALL","--user=10002:10002");
        assertThat(command.stream().filter("--mount"::equals)).hasSize(2);
        assertThat(command.toString()).doesNotContain("docker.sock", "ctd-supervisor", "GITHUB_", "--privileged");
    }

    @Test
    void defaultCommandIsTheBaseLockedExecutor() {
        assertThat(HostedPartitionRunner.command("n", "img", IN, OUT, ExecutorOptions.DEFAULT, null)).containsExactly(
                "docker", "run", "--rm", "--pull=never", "--name", "n", "--network=none",
                "--user=10002:10002", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                "--read-only", "--pids-limit=512", "--memory=4g", "--log-driver=none",
                "--tmpfs", "/tmp:rw,exec,nosuid,nodev,size=3g,mode=1777", "--workdir=/tmp",
                "--env", "HOME=/tmp", "--mount", "type=bind,src=" + IN + ",dst=/inputs,readonly",
                "--mount", "type=bind,src=" + OUT + ",dst=/outputs", "--entrypoint=java", "img", "-cp",
                CLASS_PATH, HostedPartitionRunner.class.getName());
    }

    @Test
    void attachesNetworkEnvironmentAndWorkFolder() {
        var options = new ExecutorOptions("ctd-1", TEST_DOCKER, WORK_DIR, 8192, 1024, 4096);
        assertThat(HostedPartitionRunner.command("n", "img", IN, OUT, options, PARTITION_WORK)).containsExactly(
                "docker", "run", "--rm", "--pull=never", "--name", "n", "--network=ctd-1",
                "--user=10002:10002", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                "--read-only", "--pids-limit=1024", "--memory=8g", "--log-driver=none",
                "--tmpfs", "/tmp:rw,exec,nosuid,nodev,size=4g,mode=1777", "--workdir=/ctd-work/0123456789abcdef",
                "--env", "HOME=/tmp",
                "--env", "TMPDIR=/ctd-work/0123456789abcdef/tmp",
                "--env", "DOCKER_HOST=tcp://test-docker:2375",
                "--mount", "type=bind,src=/x/in,dst=/inputs,readonly",
                "--mount", "type=bind,src=/x/out,dst=/outputs",
                "--mount", "type=bind,src=/ctd-work/0123456789abcdef,dst=/ctd-work/0123456789abcdef",
                "--entrypoint=java", "img", "-cp", CLASS_PATH, "-Djava.io.tmpdir=/ctd-work/0123456789abcdef/tmp",
                HostedPartitionRunner.class.getName());
    }

    @Test
    void aWorkFolderWithASpaceStaysOneTempDirectoryArgument() {
        Path workDir = Path.of("/ctd work");
        Path partitionWork = workDir.resolve("0123456789abcdef");
        var options = new ExecutorOptions(null, Map.of(), workDir, 4096, 512, 3072);
        var command = HostedPartitionRunner.command("n", "img", IN, OUT, options, partitionWork);
        // A JVM option of its own: JAVA_TOOL_OPTIONS splits at whitespace and the JVM would reject "work/.../tmp".
        assertThat(command.subList(command.indexOf("img"), command.size())).containsExactly("img", "-cp", CLASS_PATH,
                "-Djava.io.tmpdir=/ctd work/0123456789abcdef/tmp", HostedPartitionRunner.class.getName());
        assertThat(command).containsSequence("--env", "TMPDIR=/ctd work/0123456789abcdef/tmp")
                .noneMatch(arg -> arg.contains("JAVA_TOOL_OPTIONS"));
    }

    @Test
    void sizesThatAreNotWholeGibibytesUseMebibytes() {
        var options = new ExecutorOptions(null, Map.of(), null, 1536, 512, 2560);
        assertThat(HostedPartitionRunner.command("n", "img", IN, OUT, options, null))
                .contains("--memory=1536m", "/tmp:rw,exec,nosuid,nodev,size=2560m,mode=1777");
    }

    @Test
    void requiresAPartitionWorkFolderExactlyWithAWorkDirectory() {
        var shared = new ExecutorOptions(null, Map.of(), WORK_DIR, 4096, 512, 3072);
        assertThatThrownBy(() -> HostedPartitionRunner.command("n", "img", IN, OUT, shared, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HostedPartitionRunner.command("n", "img", IN, OUT, ExecutorOptions.DEFAULT,
                PARTITION_WORK)).isInstanceOf(IllegalArgumentException.class);
        // Only a folder directly below the work directory is mounted.
        assertThatThrownBy(() -> HostedPartitionRunner.command("n", "img", IN, OUT, shared, Path.of("/etc/x")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HostedPartitionRunner.command("n", "img", Path.of("/x/a,dst=/etc"), OUT,
                ExecutorOptions.DEFAULT, null)).isInstanceOf(IllegalArgumentException.class);
    }

    static Stream<ExecutorOptions> everyOptionCombination() {
        var combinations = new ArrayList<ExecutorOptions>();
        for (String network : Arrays.asList(null, "ctd-1")) {
            for (Map<String, String> environment : List.of(Map.<String, String>of(), TEST_DOCKER)) {
                for (Path workDir : Arrays.asList(null, WORK_DIR)) {
                    combinations.add(new ExecutorOptions(network, environment, workDir, 512, 64, 256));
                    combinations.add(new ExecutorOptions(network, environment, workDir, 65536, 32768, 65536));
                }
            }
        }
        return combinations.stream();
    }

    @ParameterizedTest
    @MethodSource("everyOptionCombination")
    void keepsTheSafetyFloor(ExecutorOptions options) {
        Path partitionWork = options.workDir() == null ? null : PARTITION_WORK;
        var command = HostedPartitionRunner.command("n", "img", IN, OUT, options, partitionWork);
        assertThat(command).as(options.toString())
                .startsWith("docker", "run", "--rm", "--pull=never")
                .contains("--user=10002:10002", "--cap-drop=ALL", "--security-opt=no-new-privileges", "--read-only",
                        "--log-driver=none", "--entrypoint=java")
                .containsSequence("--mount", "type=bind,src=/x/in,dst=/inputs,readonly")
                .containsSequence("--mount", "type=bind,src=/x/out,dst=/outputs")
                .noneMatch(arg -> arg.startsWith("--privileged") || arg.startsWith("--cap-add") || arg.equals("-p")
                        || arg.startsWith("--publish") || arg.contains("docker.sock") || arg.contains("bootstrap.json")
                        || arg.equals("-v") || arg.startsWith("--volume") || arg.startsWith("--device")
                        || arg.startsWith("--pid=") || arg.startsWith("--ipc") || arg.startsWith("--userns")
                        || arg.equals("--network=host"));
        assertThat(command.stream().filter("--mount"::equals)).hasSize(partitionWork == null ? 2 : 3);
        List<String> launch = new ArrayList<>(List.of("--entrypoint=java", "img", "-cp", CLASS_PATH));
        if (partitionWork != null) {
            launch.add("-Djava.io.tmpdir=" + partitionWork + "/tmp");
        }
        launch.add(HostedPartitionRunner.class.getName());
        assertThat(command.subList(command.indexOf("--entrypoint=java"), command.size())).containsExactlyElementsOf(launch);
    }

    @Test
    void partitionFoldersAreDistinct() throws IOException {
        Path first = HostedPartitionRunner.createPartitionWork(work);
        Path second = HostedPartitionRunner.createPartitionWork(work);
        assertThat(first).isNotEqualTo(second);
        for (Path folder : List.of(first, second)) {
            assertThat(folder.getParent()).isEqualTo(work);
            assertThat(folder.getFileName().toString()).matches("[0-9a-f]{16}");
            for (Path shared : List.of(folder, folder.resolve("tmp"))) {
                assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(shared)))
                        .as(shared.toString()).isEqualTo("rwxrwxrwx");
            }
        }
    }

    @Test
    void partitionFolderIsWidenedOnlyAfterItsTmpIsShared() throws IOException {
        var checked = new AtomicBoolean();
        Path folder = HostedPartitionRunner.createPartitionWork(work, created -> {
            try {
                assertThat(Files.getPosixFilePermissions(created)).as("nobody else can write the folder yet")
                        .doesNotContain(PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE);
                assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(created.resolve("tmp"))))
                        .isEqualTo("rwxrwxrwx");
                checked.set(true);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        assertThat(checked).isTrue();
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(folder))).isEqualTo("rwxrwxrwx");
    }

    @Test
    void aLinkStandingInForTmpIsNeverShared() throws IOException {
        Path outside = Files.createDirectory(work.resolve("outside"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path folder = HostedPartitionRunner.createPartitionWork(Files.createDirectory(work.resolve("root")), created -> {
            try {
                // What another user could plant if the folder were shared before its tmp.
                Files.delete(created.resolve("tmp"));
                Files.createSymbolicLink(created.resolve("tmp"), outside);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        assertThat(folder.resolve("tmp")).isSymbolicLink();
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(outside))).isEqualTo("rwx------");
        assertThatThrownBy(() -> HostedPartitionRunner.shareWithoutFollowingLinks(folder.resolve("tmp")))
                .isInstanceOf(IOException.class);
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(outside))).isEqualTo("rwx------");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void supervisorRemovalDoesNotFollowLinksOutOfThePartitionFolder() throws IOException {
        Path folder = HostedPartitionRunner.createPartitionWork(Files.createDirectory(work.resolve("root")));
        Path nested = Files.createDirectories(folder.resolve("tmp/cdtmp-1/compose/data"));
        Files.writeString(nested.resolve("file"), "x");
        Path outside = Files.createDirectory(work.resolve("outside"));
        Path kept = Files.writeString(outside.resolve("kept"), "x");
        Files.createSymbolicLink(nested.resolve("link"), outside);
        Files.createSymbolicLink(folder.resolve("file-link"), kept);

        try (var warnings = new Warnings()) {
            HostedPartitionRunner.removePartitionWork(folder);
            assertThat(warnings.messages).isEmpty();
        }
        assertThat(folder).doesNotExist();
        assertThat(kept).hasContent("x");
        try (var targets = Files.list(outside)) {
            assertThat(targets).containsExactly(kept);
        }
    }

    @Test
    void executorWorksInItsOwnPartitionFolderThatIsRemovedAfterwards() throws Exception {
        Path root = shortWorkRoot();
        var options = new ExecutorOptions(null, Map.of(), root, 4096, 512, 3072);
        var started = new ArrayList<Path>();
        // Like the real executor, the fixture empties its partition folder before it exits.
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0);
             var runner = runner(cache, options, "mkdir \"$1/tmp/fork\" && touch \"$1/tmp/fork/file\" && "
                     + "rm -rf \"$1\"/* && " + SUCCEEDS, started)) {
            for (int attempt = 0; attempt < 2; attempt++) {
                var result = execute(runner, ASSIGNMENT, new CancellationSignal(), event -> { });
                assertThat(result.success()).as(result.errorMessage()).isTrue();
            }
        }
        assertThat(started).hasSize(2).doesNotHaveDuplicates().allSatisfy(folder -> {
            assertThat(folder.getParent()).isEqualTo(root);
            assertThat(folder.getFileName().toString()).matches("[0-9a-f]{16}");
        });
        try (var left = Files.list(root)) {
            assertThat(left).isEmpty();
        }
    }

    @Test
    void executorWithoutAWorkDirectoryGetsNoPartitionFolder() throws Exception {
        var started = new ArrayList<Path>();
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0)) {
            var result = execute(runner(cache, ExecutorOptions.DEFAULT, SUCCEEDS, started), ASSIGNMENT,
                    new CancellationSignal(), event -> { });
            assertThat(result.success()).as(result.errorMessage()).isTrue();
        }
        assertThat(started).containsExactly((Path) null);
    }

    @Test
    void leftoverPartitionFolderDoesNotFailThePartition() throws Exception {
        assumeFalse("root".equals(System.getProperty("user.name")), "root removes read-only folders");
        Path root = shortWorkRoot();
        var options = new ExecutorOptions(null, Map.of(), root, 4096, 512, 3072);
        var started = new ArrayList<Path>();
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0);
             var warnings = new Warnings()) {
            var runner = runner(cache, options, "mkdir \"$1/locked\" && touch \"$1/locked/file\" && chmod 555 "
                    + "\"$1/locked\" && " + SUCCEEDS, started);
            var result = execute(runner, ASSIGNMENT, new CancellationSignal(), event -> { });
            assertThat(result.success()).as(result.errorMessage()).isTrue();
            runner.close();
            assertThat(started.getFirst().resolve("locked/file")).exists();
            assertThat(warnings.messages).singleElement().asString().contains(started.getFirst().toString());
        }
    }

    @Test
    void aBlockedRemovalNeverHoldsTheResultAndIsAbandonedAfterItsDeadline() throws Exception {
        Path root = shortWorkRoot();
        var options = new ExecutorOptions(null, Map.of(), root, 4096, 512, 3072);
        var started = new ArrayList<Path>();
        var release = new CountDownLatch(1);
        var removals = new AtomicInteger();
        Consumer<Path> blockingFirst = folder -> {
            if (removals.getAndIncrement() == 0) {
                // Like an open() of a FIFO that no writer ever opens.
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else {
                HostedPartitionRunner.removePartitionWork(folder);
            }
        };
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0);
             var warnings = new Warnings();
             var runner = runner(cache, options, SUCCEEDS, started, blockingFirst, Duration.ofMillis(300))) {
            for (int attempt = 0; attempt < 2; attempt++) {
                var result = assertTimeoutPreemptively(Duration.ofSeconds(10),
                        () -> execute(runner, ASSIGNMENT, new CancellationSignal(), event -> { }));
                assertThat(result.success()).as(result.errorMessage()).isTrue();
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (warnings.messages.isEmpty() && System.nanoTime() < deadline) {
                TimeUnit.MILLISECONDS.sleep(20);
            }
            assertThat(warnings.messages).singleElement().asString().contains(started.getFirst().toString());
            // The stuck removal is left behind; a fresh thread removes the next folder.
            long removed = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (Files.exists(started.get(1)) && System.nanoTime() < removed) {
                TimeUnit.MILLISECONDS.sleep(20);
            }
            assertThat(started.get(1)).doesNotExist();
            assertThat(started.getFirst()).exists();
        } finally {
            release.countDown();
        }
    }

    @Test
    void aFolderThatVanishedDuringRemovalLeavesNoWarning() throws IOException {
        Path folder = HostedPartitionRunner.createPartitionWork(Files.createDirectory(work.resolve("root")));
        Files.delete(folder.resolve("tmp"));
        Files.delete(folder);
        try (var warnings = new Warnings()) {
            HostedPartitionRunner.removePartitionWork(folder);
            assertThat(warnings.messages).isEmpty();
        }
    }

    @Test
    void executorEmptiesItsPartitionFolderWithoutFollowingLinks() throws IOException {
        Path folder = HostedPartitionRunner.createPartitionWork(Files.createDirectory(work.resolve("root")));
        Path nested = Files.createDirectories(folder.resolve("tmp/cdtmp-1/compose/data"));
        Files.writeString(nested.resolve("file"), "x");
        Files.writeString(folder.resolve("top"), "x");
        Path outside = Files.createDirectory(work.resolve("outside"));
        Path kept = Files.writeString(outside.resolve("kept"), "x");
        Files.createSymbolicLink(folder.resolve("tmp/link"), outside);
        Files.createSymbolicLink(folder.resolve("file-link"), kept);

        HostedPartitionRunner.emptyPartitionWork(folder);

        assertThat(folder).isDirectory().isEmptyDirectory();
        assertThat(kept).hasContent("x");
        try (var targets = Files.list(outside)) {
            assertThat(targets).containsExactly(kept);
        }
        // The supervisor then removes the folder itself.
        HostedPartitionRunner.removePartitionWork(folder);
        assertThat(folder).doesNotExist();
    }

    @Test
    void aStalledExecutorCleanupIsAbandonedAfterItsGrace() throws Exception {
        Path folder = HostedPartitionRunner.createPartitionWork(Files.createDirectory(work.resolve("root")));
        Files.writeString(folder.resolve("top"), "x");
        var release = new CountDownLatch(1);
        var cleanupThread = new AtomicReference<Thread>();
        Runnable stalled = () -> {
            cleanupThread.set(Thread.currentThread());
            // Like a delete on a shared file system that stopped answering.
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        try (var warnings = new Warnings()) {
            boolean finished = assertTimeoutPreemptively(Duration.ofSeconds(10),
                    () -> HostedPartitionRunner.emptyPartitionWork(folder, stalled, Duration.ofMillis(200)));
            assertThat(finished).isFalse();
            assertThat(warnings.messages).singleElement().asString().contains(folder.toString());
            // Never keeps the executor alive; the supervisor's removal takes what is left.
            assertThat(cleanupThread.get().isDaemon()).isTrue();
        } finally {
            release.countDown();
        }
        assertThat(folder.resolve("top")).exists();
        assertThat(HostedPartitionRunner.EXECUTOR_CLEANUP_GRACE)
                .isLessThan(PartitionWorkCleanup.REMOVAL_DEADLINE).isPositive();
    }

    @Test
    void aTimelyExecutorCleanupEmptiesTheFolder() throws IOException {
        Path folder = HostedPartitionRunner.createPartitionWork(Files.createDirectory(work.resolve("root")));
        Files.writeString(Files.createDirectories(folder.resolve("tmp/cdtmp-1")).resolve("file"), "x");
        try (var warnings = new Warnings()) {
            assertThat(HostedPartitionRunner.emptyPartitionWork(folder,
                    () -> HostedPartitionRunner.emptyPartitionWork(folder), Duration.ofSeconds(10))).isTrue();
            assertThat(warnings.messages).isEmpty();
        }
        assertThat(folder).isEmptyDirectory();
    }

    @Test
    void executorFindsItsPartitionFolderOnlyThroughTheSharedTempDirectory() {
        assertThat(HostedPartitionRunner.executorPartitionWork("/ctd-work/0123456789abcdef/tmp"))
                .isEqualTo(PARTITION_WORK);
        for (String other : Arrays.asList(null, " ", "/tmp", "tmp", "/ctd-work/x/other", "/ctd-work/x/../tmp")) {
            assertThat(HostedPartitionRunner.executorPartitionWork(other)).as(String.valueOf(other)).isNull();
        }
    }

    @Test
    void forkedTempDirectoryLeavesRoomForUnixSocketNames() throws Exception {
        // The longest partition folder, below the longest work directory the executor options accept.
        String longest = "/" + "w".repeat(ExecutorOptions.MAX_WORK_DIR_LENGTH - 1) + "/" + "f".repeat(16);
        Path shared = Files.createDirectories(work.resolve("shared").resolve("tmp"));
        var config = HostedPartitionRunner.executorConfig(work.resolve("cache"), shared.toString());
        try (var cache = HostedPartitionRunner.openExecutorCache(config);
             var workspace = cache.createWorkspace()) {
            // The registry's temp directory for a forked JVM, moved from this test's folder to the executor's.
            Path forkTemp = workspace.childTmpDir();
            assertThat(forkTemp.getParent()).isEqualTo(shared.toRealPath());
            String inExecutor = longest + "/tmp/" + forkTemp.getFileName();
            assertThat(inExecutor).hasSizeLessThanOrEqualTo(64);
            // sun_path holds 108 bytes including the terminating NUL; a socket there keeps a 42-byte name.
            String socket = inExecutor + "/" + "s".repeat(42);
            assertThat(socket.getBytes(StandardCharsets.UTF_8).length + 1).isLessThanOrEqualTo(108);
        }
    }

    @Test
    void executorForksUseThePartitionFolderTempDirectory() throws Exception {
        Path shared = Files.createDirectories(work.resolve("ctd-work").resolve("n").resolve("tmp"));
        var config = HostedPartitionRunner.executorConfig(work.resolve("cache"), shared.toString());
        assertThat(config.forkTempDir()).isEqualTo(shared);
        try (var cache = HostedPartitionRunner.openExecutorCache(config);
             var workspace = cache.createWorkspace()) {
            assertThat(workspace.childTmpDir()).startsWith(shared.toRealPath());
            assertThat(workspace.childTmpDir()).isDirectory();
            // The launcher's Docker runs as another user and must read files a test bind-mounts from its temp
            // directory; nobody else may write there, and its owner marker stays private.
            assertThat(Files.getPosixFilePermissions(workspace.childTmpDir()))
                    .isEqualTo(PosixFilePermissions.fromString("rwxr-xr-x"));
            assertThat(Files.getPosixFilePermissions(workspace.childTmpDir().resolve(".citrus-workspace-owner")))
                    .isEqualTo(PosixFilePermissions.fromString("rw-------"));
        }

        // Without a work folder no TMPDIR is set, and forks keep today's short temp directory.
        for (String unset : Arrays.asList(null, " ")) {
            var off = HostedPartitionRunner.executorConfig(work.resolve("cache-off"), unset);
            assertThat(off.forkTempDir()).isNull();
            try (var cache = HostedPartitionRunner.openExecutorCache(off);
                 var workspace = cache.createWorkspace()) {
                assertThat(workspace.childTmpDir().getParent()).isEqualTo(Path.of("/tmp"));
                // The shared system temp directory keeps forked temp directories private.
                assertThat(Files.getPosixFilePermissions(workspace.childTmpDir()))
                        .isEqualTo(PosixFilePermissions.fromString("rwx------"));
            }
        }
    }

    @Test
    void deliversHostedEventsBeforeExecutorExitAndDrainsTheFinalFrameOnce() throws Exception {
        var first = new WorkerTestEventPayload("partition", "session", 1, "unit", "Test", "first",
                TestOutcomeStatus.PASSED, 1, null, null, List.of());
        var last = new WorkerTestEventPayload("partition", "session", 1, "unit", "Test", "last",
                TestOutcomeStatus.PASSED, 1, null, null, List.of());
        var child = new AtomicReference<Process>();
        var acknowledged = work.resolve("first-received");
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0)) {
            var runner = new HostedPartitionRunner(work, IMAGE, cache, cachedBlobs(cache), ExecutorOptions.DEFAULT) {
                @Override
                Process startExecutor(String name, Path input, Path output, Path partitionWork) throws IOException {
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
            var result = runner.execute(SuppliedRunner.received(ASSIGNMENT), new CancellationSignal(), batches(batch -> {
                received.addAll(batch);
                if (batch.contains(first)) {
                    aliveAtFirstEvent.set(child.get().isAlive());
                    try {
                        Files.createFile(acknowledged);
                    } catch (IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                }
            }), new WorkerAttemptTiming());
            assertThat(result.success()).as(result.errorMessage()).isTrue();
            assertThat(aliveAtFirstEvent).as("executor alive when the first result arrives").isTrue();
            assertThat(received).containsExactly(first, last);
        }
    }

    @Test
    void executorGetsTheRunnerFilesAndUnknownFields() throws Exception {
        Path inputs = work.resolve("seen");
        String event = SuppliedRunner.eventOfALaterRunner("partition", "session");
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0)) {
            var runnerFiles = SuppliedRunner.create();
            RunnerBundle bundle = runnerFiles.seed(new BlobCacheDirectory(work.resolve("cache")));
            var workUnit = Map.<String, Object>of("key", "unit", "futureField", Map.of("a", List.of(1)));
            var assignment = new WorkerAssignment(SuppliedRunner.assign(ASSIGNMENT, bundle), List.of(workUnit));
            var runner = new HostedPartitionRunner(work, IMAGE, cache, cachedBlobs(cache), ExecutorOptions.DEFAULT) {
                @Override
                Process startExecutor(String name, Path input, Path output, Path partitionWork) throws IOException {
                    Files.writeString(output.resolve("events.jsonl"), event + "\n");
                    return new ProcessBuilder("sh", "-c", "cp -R \"$1\" \"$2\" && " + SUCCEEDS, "executor", input.toString(),
                            inputs.toString()).directory(output.toFile()).start();
                }
            };
            List<TestEventMessage> events = new ArrayList<>();
            var timing = new WorkerAttemptTiming();

            var result = runner.execute(assignment, new CancellationSignal(), events::add, timing);

            assertThat(result.success()).as(result.errorMessage()).isTrue();
            assertThat(bundle.all()).isNotEmpty().allSatisfy(file -> {
                Path given = inputs.resolve(file.sha256());
                assertThat(ClasspathPackager.sha256Hex(given)).isEqualTo(file.sha256());
                assertThat(Files.getPosixFilePermissions(given)).isEqualTo(PosixFilePermissions.fromString("r--r--r--"));
            });
            assertThat(timing.snapshot().cacheHits()).isEqualTo(bundle.all().size());
            var received = WorkerAssignment.from(DistributionJson.fromJson(Files.readString(inputs.resolve("assignment.json")),
                    new TypeReference<Map<String, Object>>() { }));
            assertThat(received.workUnits()).containsExactly(workUnit);
            assertThat(received.payload().runner()).isEqualTo(bundle);
            assertThat(events).extracting(message -> DistributionJson.toJson(message.fields())).containsExactly(event);
        }
    }

    @Test
    void refusesAMissingOrUnsupportedRunnerBeforeAnyDownload() throws Exception {
        var artifacts = List.of(new ArtifactRef("runner.jar", "a".repeat(64), ArtifactKind.JAR, 1));
        var started = new ArrayList<Path>();
        // These blobs fail the test when they are asked for a file.
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0);
             var runner = runner(cache, ExecutorOptions.DEFAULT, SUCCEEDS, started)) {
            assertThat(execute(runner, SuppliedRunner.assign(ASSIGNMENT, new RunnerBundle(2, artifacts, List.of())),
                    new CancellationSignal(), event -> { }).errorMessage())
                    .isEqualTo(RunnerContract.mismatch(2, RunnerContract.SUPPORTED));
            assertThat(execute(runner, SuppliedRunner.assign(ASSIGNMENT, null), new CancellationSignal(), event -> { }).errorMessage())
                    .isEqualTo("The assignment names no test runner. Upgrade the coordinator.");
        }
        assertThat(started).isEmpty();
    }

    @Test
    void namesTheRunnerFileThatIsMissingOrDamagedAndHidesOtherErrors() throws Exception {
        var file = new ArtifactRef("file.jar", "a".repeat(64), ArtifactKind.JAR, 1);
        var withRunnerFile = SuppliedRunner.assign(ASSIGNMENT, new RunnerBundle(1, List.of(), List.of(file)));
        var withSharedFile = SuppliedRunner.assign(new PartitionAssignPayload("partition", "session", 1, List.of(file),
                Map.of(), List.of()), withRunnerFile.runner());
        var withClasspathFile = SuppliedRunner.assign(new PartitionAssignPayload("partition", "session", 1, List.of(file),
                Map.of(), List.of()), SuppliedRunner.NO_FILES);
        var answer = new AtomicReference<byte[]>();
        HttpServer coordinator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        coordinator.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(answer.get() == null ? 404 : 200, answer.get() == null ? -1 : answer.get().length);
                if (answer.get() != null) exchange.getResponseBody().write(answer.get());
            }
        });
        coordinator.start();
        var config = DistributionWorkerConfig.builder().cacheDir(work.resolve("cache"))
                .coordinatorUrl("http://127.0.0.1:" + coordinator.getAddress().getPort()).build();
        try (var cache = WorkerFileCache.open(config.cacheDir(), false, 0);
             var blobs = new CoordinatorBlobClient(config, cache);
             var runner = new HostedPartitionRunner(work, IMAGE, cache, blobs, ExecutorOptions.DEFAULT)) {
            assertThat(execute(runner, withRunnerFile, new CancellationSignal(), event -> { }).errorMessage())
                    .isEqualTo("Failed to download blob " + file.sha256() + " from coordinator: HTTP 404");
            assertThat(execute(runner, withSharedFile, new CancellationSignal(), event -> { }).errorMessage())
                    .as("also on the test classpath")
                    .isEqualTo("Failed to download blob " + file.sha256() + " from coordinator: HTTP 404");
            assertThat(execute(runner, withClasspathFile, new CancellationSignal(), event -> { }).errorMessage())
                    .startsWith("Hosted partition failed: ").doesNotContain(file.sha256());
            answer.set(new byte[] {1});
            assertThat(execute(runner, withRunnerFile, new CancellationSignal(), event -> { }).errorMessage())
                    .isEqualTo("Blob " + file.sha256() + " failed verification twice after download");
            assertThat(execute(runner, withSharedFile, new CancellationSignal(), event -> { }).errorMessage())
                    .as("also on the test classpath")
                    .isEqualTo("Blob " + file.sha256() + " failed verification twice after download");
        } finally {
            coordinator.stop(0);
        }
        try (var cache = WorkerFileCache.open(config.cacheDir(), false, 0);
             var blobs = new CoordinatorBlobClient(config, cache);
             var runner = new HostedPartitionRunner(work, IMAGE, cache, blobs, ExecutorOptions.DEFAULT)) {
            assertThat(execute(runner, withRunnerFile, new CancellationSignal(), event -> { }).errorMessage())
                    .as("coordinator unreachable").startsWith("Hosted partition failed: ");
        }
    }

    @Test
    void drainsBoundedBatchesInFileOrderAndSupportsSingleEventSinks() throws Exception {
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
        drainEvents(file.toString(), ASSIGNMENT,
                batches(batches::add));
        assertThat(batches).extracting(List::size).containsExactly(WorkerWsMessage.MAX_BATCH_EVENTS, 2, 1, 1);
        assertThat(batches.stream().flatMap(List::stream).toList()).containsExactlyElementsOf(events);

        var singles = new ArrayList<WorkerTestEventPayload>();
        drainEvents(file.toString(), ASSIGNMENT, event -> singles.add(SuppliedRunner.event(event)));
        assertThat(singles).containsExactlyElementsOf(events);
    }

    @Test
    void preservesValidNeighborsAndFailsReplayForAMissingStatus() {
        var lines = new StringBuilder();
        for (var name : List.of("before", "invalid", "after")) {
            var event = new WorkerTestEventPayload("partition", "session", 1, "unit", "Test", name,
                    name.equals("invalid") ? null : TestOutcomeStatus.PASSED, 1, null, null, List.of());
            lines.append(DistributionJson.toJson(event)).append('\n');
        }
        var batches = new ArrayList<List<WorkerTestEventPayload>>();
        assertThatThrownBy(() -> drainEvents(lines.toString(),
                ASSIGNMENT, batches(batches::add))).isInstanceOf(IOException.class)
                .hasMessageContaining("without a status");
        assertThat(batches).singleElement().satisfies(batch ->
                assertThat(batch).extracting(WorkerTestEventPayload::testName).containsExactly("before", "after"));
    }

    @Test
    void rejectsAnotherAttemptsEventAndKeepsTheValidatedPrefix() {
        var lines = new StringBuilder();
        for (int attempt : List.of(1, 2)) {
            var event = new WorkerTestEventPayload("partition", "session", attempt, "unit", "Test", "test",
                    TestOutcomeStatus.PASSED, 1, null, null, List.of());
            lines.append(DistributionJson.toJson(event)).append('\n');
        }
        var batches = new ArrayList<List<WorkerTestEventPayload>>();
        assertThatThrownBy(() -> drainEvents(lines.toString(), ASSIGNMENT,
                batches(batches::add))).isInstanceOf(IOException.class);
        assertThat(batches).singleElement().satisfies(batch ->
                assertThat(batch).extracting(WorkerTestEventPayload::attempt).containsExactly(1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acceptsCoverageFromTheExecutorOnlyWhenTheBuildMeasuresIt(boolean uploadFails) throws Exception {
        String digest = ClasspathPackager.sha256Hex("coverage".getBytes(StandardCharsets.UTF_8));
        var coverage = new WorkspaceFileSet(JacocoAgent.DATA_PATH,
                new ArtifactRef("jacoco.exec", digest, ArtifactKind.REGULAR_FILE, 8));
        String result = DistributionJson.toJson(new PartitionExecutionResult(true, null, List.of(coverage)));
        for (boolean measures : List.of(true, false)) {
            var assignment = assignment(measures ? Map.of(JacocoAgent.OPTIONS_PROPERTY, "") : Map.of());
            try (var cache = WorkerFileCache.open(work.resolve("cache-" + measures), false, 0)) {
                List<String> uploads = new ArrayList<>();
                PartitionBlobs blobs = new PartitionBlobs() {
                    public Path ensureCached(ArtifactRef ref, WorkerInputMetrics metrics) { throw new AssertionError("No inputs"); }
                    public void uploadMissing(List<String> digests) { assertThat(digests).isEmpty(); }
                    public ArtifactRef uploadRunBlob(String session, String name, Path file) throws IOException {
                        uploads.add(Files.readString(file));
                        if (uploadFails) throw new IOException("coordinator unavailable");
                        return coverage.artifact();
                    }
                };
                var runner = new HostedPartitionRunner(work, IMAGE, cache, blobs, ExecutorOptions.DEFAULT) {
                    @Override
                    Process startExecutor(String name, Path input, Path output, Path partitionWork) throws IOException {
                        return new ProcessBuilder("sh", "-c", """
                                printf coverage > "$1"
                                printf '%s' "$2" > result.json
                                touch events.jsonl
                                """, "fixture", digest, result).directory(output.toFile()).start();
                    }
                };
                var outcome = execute(runner, assignment, new CancellationSignal(), event -> { });
                assertThat(outcome.success()).as(outcome.errorMessage()).isEqualTo(measures);
                if (measures) {
                    // One failed request must not cost the build its coverage.
                    assertThat(uploads).hasSize(uploadFails ? 3 : 1).containsOnly("coverage");
                    assertThat(outcome.outputArtifacts()).isEqualTo(uploadFails ? List.of() : List.of(coverage));
                }
            }
        }
    }

    @Test
    void warnsWithTheCauseWhenTheExecutorReturnsNoCoverage() throws Exception {
        String result = DistributionJson.toJson(new PartitionExecutionResult(true, null, List.of()));
        PartitionBlobs blobs = new PartitionBlobs() {
            public Path ensureCached(ArtifactRef ref, WorkerInputMetrics metrics) { throw new AssertionError("No inputs"); }
            public void uploadMissing(List<String> digests) { assertThat(digests).isEmpty(); }
            public ArtifactRef uploadRunBlob(String session, String name, Path file) { throw new AssertionError("Nothing to upload"); }
        };
        var problem = new AtomicReference<>("the agent failed\nforged line" + "x".repeat(10_000));
        try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0); var warnings = new Warnings()) {
            var runner = new HostedPartitionRunner(work, IMAGE, cache, blobs, ExecutorOptions.DEFAULT) {
                @Override
                Process startExecutor(String name, Path input, Path output, Path partitionWork) throws IOException {
                    if (problem.get() != null) HostedPartitionRunner.writeCoverageProblem(output, problem.get());
                    return new ProcessBuilder("sh", "-c", "printf '%s' \"$1\" > result.json; touch events.jsonl", "fixture", result)
                            .directory(output.toFile()).start();
                }
            };
            for (boolean measures : List.of(false, true)) {
                var assignment = assignment(measures ? Map.of(JacocoAgent.OPTIONS_PROPERTY, "") : Map.of());
                assertThat(execute(runner, assignment, new CancellationSignal(), event -> { }).success()).isTrue();
                if (measures) {
                    assertThat(warnings.messages).singleElement().asString().contains("coverage", "partition", "the agent failed forged line")
                            .satisfies(message -> assertThat(message.toString()).hasSizeLessThan(2_000));
                } else {
                    assertThat(warnings.messages).isEmpty();
                }
            }
            // An executor image from before the reason was reported.
            warnings.messages.clear();
            problem.set(null);
            var assignment = assignment(Map.of(JacocoAgent.OPTIONS_PROPERTY, ""));
            assertThat(execute(runner, assignment, new CancellationSignal(), event -> { }).success()).isTrue();
            assertThat(warnings.messages).singleElement().asString().contains("did not report why");
        }
    }

    @Test
    void waitsForNewlineAndRejectsAnIncompleteFinalFrame() throws Exception {
        var event = new WorkerTestEventPayload("partition", "session", 1, "unit", "Test", "test",
                TestOutcomeStatus.PASSED, 1, null, null, List.of());
        String json = DistributionJson.toJson(event);
        var received = new ArrayList<WorkerTestEventPayload>();
        Path file = work.resolve("events.jsonl");
        try (var stream = new HostedEventStream(file, ASSIGNMENT, message -> received.add(SuppliedRunner.event(message)))) {
            Files.writeString(file, json);
            stream.drain(false);
            assertThat(received).isEmpty();
            Files.writeString(file, "\n" + json, StandardOpenOption.APPEND);
            assertThatThrownBy(() -> stream.drain(true)).isInstanceOf(IOException.class)
                    .hasMessageContaining("Incomplete");
            assertThat(received).containsExactly(event);
        }
    }

    private static ForkedPartitionRunner.BatchSink batches(Consumer<List<WorkerTestEventPayload>> sink) {
        return batch -> sink.accept(batch.stream().map(SuppliedRunner::event).toList());
    }

    private void drainEvents(String contents, PartitionAssignPayload assignment,
                             Consumer<TestEventMessage> sink) throws IOException {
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
                        cachedBlobs(cache), ExecutorOptions.DEFAULT);
                var events = new ArrayList<WorkerTestEventPayload>();
                var timing = new WorkerAttemptTiming();
                var result = execute(runner, assignment, new CancellationSignal(), events::add, timing);
                assertThat(result.success()).as(result.errorMessage()).isTrue();
                var measured = timing.snapshot();
                assertThat(measured.reusedJvm()).isFalse();
                assertThat(measured.executorStartupMs()).isPositive();
                assertThat(measured.junitStartupMs()).isNotNull();
                assertThat(measured.executionMs()).isNotNull();
                assertThat(measured.reportingMs()).isNotNull();
                assertThat(measured.downloadBytes()).isZero();
                assertThat(measured.downloads()).isZero();
                assertThat(measured.cacheHits()).isEqualTo(Stream.concat(
                        assignment.classpathArtifacts().stream(), assignment.runner().all().stream()).map(ArtifactRef::sha256).distinct().count());
                assertThat(events).anyMatch(e -> e.status().name().equals("PASSED"));
                assertThat(result.outputArtifacts()).hasSize(outputs.size());
                assertThat(result.testLogs()).as("log of the container").isNotNull();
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
                    cachedBlobs(cache), ExecutorOptions.DEFAULT);
            var events = new ArrayList<WorkerTestEventPayload>();
            ready.await(30, TimeUnit.SECONDS);
            var result = execute(runner, assignment, new CancellationSignal(), events::add);
            assertThat(result.success()).as(result.errorMessage()).isTrue();
            assertThat(events).isNotEmpty().allMatch(event -> event.partitionId().equals(assignment.partitionId()))
                    .anyMatch(event -> event.status() == TestOutcomeStatus.PASSED);
            assertThat(result.outputArtifacts()).hasSize(1);
            assertThat(result.testLogs()).as("log of the container").isNotNull();
            Path report = Files.createDirectory(work.resolve("result-" + marker));
            WorkspacePackager.materializeIntoDirectory(seeded, result.outputArtifacts().getFirst(), report);
            return Files.readString(report.resolve("target/report/passed"));
        }
    }

    /** A work root below {@code /tmp}, short enough for {@link ExecutorOptions#MAX_WORK_DIR_LENGTH}. */
    private Path shortWorkRoot() throws IOException {
        Path root = Files.createDirectory(Path.of("/tmp", "ctd-" + HexFormat.of().toHexDigits(new SecureRandom().nextInt())));
        shortRoots.add(root);
        return root;
    }

    /**
     * A runner whose executor runs {@code script} in its output folder, with the partition folder (or an empty string)
     * as {@code $1}; it records the partition folder of every start.
     */
    private HostedPartitionRunner runner(WorkerFileCache cache, ExecutorOptions options, String script,
                                         List<Path> started) {
        return runner(cache, options, script, started, HostedPartitionRunner::removePartitionWork,
                PartitionWorkCleanup.REMOVAL_DEADLINE);
    }

    private HostedPartitionRunner runner(WorkerFileCache cache, ExecutorOptions options, String script,
                                         List<Path> started, Consumer<Path> removal, Duration removalDeadline) {
        return new HostedPartitionRunner(work, IMAGE, cache, cachedBlobs(cache), options, removal, removalDeadline) {
            @Override
            Process startExecutor(String name, Path input, Path output, Path partitionWork) throws IOException {
                started.add(partitionWork);
                return new ProcessBuilder("sh", "-c", script, "executor",
                        partitionWork == null ? "" : partitionWork.toString()).directory(output.toFile()).start();
            }

            @Override
            void removeExecutor(String name) {
                // No container was started.
            }
        };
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
            public ArtifactRef uploadRunBlob(String session, String name, Path file) throws IOException {
                byte[] log = Files.readAllBytes(file);
                return new ArtifactRef(name, ClasspathPackager.sha256Hex(log), ArtifactKind.REGULAR_FILE, log.length);
            }
        };
    }

    /** Collects the warnings {@link HostedPartitionRunner} and its {@link PartitionWorkCleanup} log while open. */
    private static final class Warnings extends Handler implements AutoCloseable {
        private final List<Logger> loggers = List.of(Logger.getLogger(HostedPartitionRunner.class.getName()),
                Logger.getLogger(PartitionWorkCleanup.class.getName()));
        final List<String> messages = new CopyOnWriteArrayList<>();

        Warnings() {
            loggers.forEach(logger -> logger.addHandler(this));
        }

        @Override
        public void publish(LogRecord record) {
            if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                messages.add(record.getMessage());
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
            loggers.forEach(logger -> logger.removeHandler(this));
        }
    }
}
