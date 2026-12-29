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

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import java.util.zip.ZipInputStream;

import org.citrusframework.distribution.cache.BlobCacheDirectory;
import org.citrusframework.distribution.cache.ClasspathPackager;
import org.citrusframework.distribution.cache.WorkspacePackager;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.config.JacocoAgent;
import org.citrusframework.distribution.config.RunnerContract;
import org.citrusframework.distribution.logs.TestLogReader;
import org.citrusframework.distribution.model.ArtifactKind;
import org.citrusframework.distribution.model.ArtifactRef;
import org.citrusframework.distribution.model.OutputChunk;
import org.citrusframework.distribution.model.TestFailureKind;
import org.citrusframework.distribution.model.TestOutputState;
import org.citrusframework.distribution.model.PartitionAssignPayload;
import org.citrusframework.distribution.model.RunnerBundle;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.citrusframework.distribution.model.WorkspaceFileSet;
import org.citrusframework.distribution.workspace.IsolatedTestLock;
import org.citrusframework.distribution.workspace.WorkspaceLease;
import org.jacoco.agent.rt.RT;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import tools.jackson.core.type.TypeReference;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.citrusframework.distribution.worker.ForkedPartitionRunnerTest.Checks.check;
import static org.citrusframework.distribution.worker.SuppliedRunner.execute;

class ForkedPartitionRunnerTest {

    @Test
    void doesNotPassTheWorkersOwnSettingsToTests() {
        var environment = new java.util.HashMap<>(Map.of("CITRUS_DIST_WORKER_POOL", "pool",
                "CITRUS_DIST_WORKER_REGISTRATION_KEY", "key", "CITRUS_DIST_WORKER_MAX_SLOTS", "2",
                "CITRUS_DIST_WORKER_OVERFLOW_DIR", "/worker/overflow-slot", "DOCKER_HOST", "tcp://docker:2375"));

        ForkedPartitionRunner.removeWorkerSettings(environment);

        assertThat(environment).containsOnlyKeys("DOCKER_HOST");
    }

    @TempDir
    Path tempDir;

    @Test
    void readsCompleteProtocolLinesAcrossBufferBoundariesAndEnforcesTheirLimit() throws Exception {
        String full = "x".repeat(8192);
        var reader = new ForkedPartitionRunner.ProtocolReader(
                new StringReader(full + "\nshort\n\ntruncated"));
        assertThat(reader.readLine(full.length())).isEqualTo(full);
        assertThat(reader.ready()).isTrue();
        assertThat(reader.readLine(5)).isEqualTo("short");
        assertThat(reader.readLine(0)).isEmpty();
        assertThat(reader.readLine(10)).isNull();
        var oversized = new ForkedPartitionRunner.ProtocolReader(new StringReader(full + "x\n"));
        assertThatThrownBy(() -> oversized.readLine(full.length())).isInstanceOf(IOException.class);
    }

    /** Runs in the child JVM; plain JUnit so the child needs no assertion library. */
    public static class WorkspaceFixture {
        @Test
        void readInputsAndWriteOutputs() throws Exception {
            String greeting = Files.readString(new File("src/test/resources/greeting.txt").toPath());
            check("hello".equals(greeting.trim()), "relative input readable from CWD, got " + greeting);
            Path basedir = Path.of(System.getProperty("basedir"));
            check(Path.of("").toRealPath().equals(basedir.toRealPath()), "CWD is the workspace");
            String ticket = System.getProperty(WorkspaceLease.TICKET_PROPERTY);
            check(ticket != null, "opted-in partition receives a workspace lease ticket");
            try (WorkspaceLease lease = WorkspaceLease.acquire(Path.of(ticket))) {
                check(lease.workspace().equals(basedir), "lease resolves to the workspace");
            }
            check(System.getProperty("custom.dir").equals(basedir + File.separator + "conf"), "token expanded: "
                    + System.getProperty("custom.dir"));
            String tmp = System.getProperty("java.io.tmpdir");
            check(File.separatorChar == '\\' || tmp.length() <= 40, "short tmpdir: " + tmp);
            check(System.getProperty("citrus.report.directory") == null,
                    "forked JVMs keep Citrus' default report directory (relative to the working directory, as locally)");
            check(DistributionSettings.ROLE_WORKER.equals(System.getProperty(DistributionSettings.ROLE_PROPERTY)), "role");
            Files.createDirectories(Path.of("target/docs"));
            Files.writeString(Path.of("target/docs/report.html"), "<html>report</html>");
        }

        @Test
        void failingAssertion() {
            throw new AssertionError("expected failure");
        }
    }

    /** Reports the forked JVM's temp directory as its failure message. */
    public static class TempDirFixture {
        @Test
        void reportTempDir() {
            throw new AssertionError("tmpdir=" + System.getProperty("java.io.tmpdir"));
        }
    }

    /** Gives an independently started helper a chance to claim its ticket before this fork finishes. */
    public static class WorkspaceLeaseFixture {
        @Test
        void offerWorkspaceToHelper() throws Exception {
            Path info = Path.of(System.getProperty("fixture.info"));
            Path workspace = Path.of(System.getProperty("basedir"));
            Files.writeString(workspace.resolve(WorkerWorkspaceLeaseTest.SENTINEL), WorkerWorkspaceLeaseTest.SENTINEL);
            Path staging = Files.write(info.resolveSibling("lease.pending"), List.of(
                    System.getProperty(WorkspaceLease.TICKET_PROPERTY), workspace.toString(), System.getProperty("java.io.tmpdir")));
            Files.move(staging, info, ATOMIC_MOVE);

            Path resume = info.resolveSibling("lease-acquired");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!Files.exists(resume) && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            check(Files.exists(resume), "independent helper acquired the lease before the fork completed");
        }
    }

    /** Expects the module's Surefire working directory (target/) inside the workspace. */
    public static class WorkingDirectoryFixture {
        @Test
        void runInTargetDirectory() throws Exception {
            Path basedir = Path.of(System.getProperty("basedir")).toRealPath();
            check(System.getProperty(WorkspaceLease.TICKET_PROPERTY) == null, "no ticket without opt-in");
            check(Path.of("").toRealPath().equals(basedir.resolve("target")), "CWD is <workspace>/target: " + Path.of("").toRealPath());
            Files.writeString(Path.of("relative-output.txt"), "written relative to the working directory");
        }
    }

    public static class PlainFixture {
        @Test
        void passes() {
        }
    }

    public static class BlockingFixture {
        @Test
        void spawnGrandchildAndBlock() throws Exception {
            Process grandchild = new ProcessBuilder("sleep", "300").start();
            Files.createDirectories(Path.of("target/docs"));
            Files.writeString(Path.of("target/docs/out.txt"), "partial");
            Path info = Path.of(System.getProperty("fixture.info"));
            Files.writeString(info.resolveSibling(info.getFileName() + ".tmp"), ProcessHandle.current().pid() + "\n"
                    + grandchild.pid() + "\n" + System.getProperty("basedir") + "\n" + System.getProperty("java.io.tmpdir"));
            Files.move(info.resolveSibling(info.getFileName() + ".tmp"), info);
            Thread.sleep(300_000);
        }
    }

    /** Leaves a background process behind and passes. */
    public static class LeakingFixture {
        @Test
        void leaveProcessBehind() throws Exception {
            Process leaked = new ProcessBuilder("sleep", "300").start();
            Files.writeString(Path.of(System.getProperty("fixture.info")), String.valueOf(leaked.pid()));
        }
    }

    /** Writes a declared output from a JVM shutdown hook, the way coverage agents and log flushers do. */
    public static class ShutdownHookFixture {
        @Test
        void registerHook() {
            Path out = Path.of("target/docs/hook.txt").toAbsolutePath();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    Thread.sleep(200);
                    Files.createDirectories(out.getParent());
                    Files.writeString(out, "written on exit");
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }));
        }
    }

    /** Invokes the worker's real callback in a separate JVM because it permanently fences fork launches. */
    public static class WorkerShutdownProbe {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]);
            Path info = root.resolve("shutdown-info.txt");
            DistributionWorkerConfig activeConfig = workerConfig(root.resolve("active-cache"), "http://127.0.0.1:9");
            PartitionAssignPayload blocking = assignment(new BlobCacheDirectory(activeConfig.cacheDir()),
                    Map.of("fixture.info", info.toString()), List.of(), List.of(),
                    unit(BlockingFixture.class, "spawnGrandchildAndBlock"));
            ForkedPartitionRunner activeRunner = new ForkedPartitionRunner(activeConfig);
            CompletableFuture<PartitionExecutionResult> running =
                    CompletableFuture.supplyAsync(() -> execute(activeRunner, blocking, new CancellationSignal(), e -> { }));

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!Files.exists(info) && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertThat(info).as("forked JVM started").exists();
            List<String> lines = Files.readAllLines(info);
            ProcessHandle child = ProcessHandle.of(Long.parseLong(lines.get(0))).orElseThrow();
            ProcessHandle grandchild = ProcessHandle.of(Long.parseLong(lines.get(1))).orElseThrow();

            DistributionWorkerConfig lateConfig = workerConfig(root.resolve("late-cache"), "http://127.0.0.1:9");
            PartitionAssignPayload late = assignment(new BlobCacheDirectory(lateConfig.cacheDir()),
                    Map.of(), List.of(), List.of(), unit(PlainFixture.class, "passes"));
            CountDownLatch preparingClasspath = new CountDownLatch(1);
            CountDownLatch resumePreparation = new CountDownLatch(1);
            List<ArtifactRef> delayedClasspath = new AbstractList<>() {
                @Override
                public ArtifactRef get(int index) {
                    preparingClasspath.countDown();
                    try {
                        assertThat(resumePreparation.await(20, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    return late.classpathArtifacts().get(index);
                }

                @Override
                public int size() {
                    return late.classpathArtifacts().size();
                }
            };
            PartitionAssignPayload pending = new PartitionAssignPayload(late.partitionId(), late.sessionId(),
                    late.attempt(), delayedClasspath, late.systemProperties(), late.workUnits(), List.of(), List.of(), "", null,
                    late.runner());
            ForkedPartitionRunner lateRunner = new ForkedPartitionRunner(lateConfig);
            CompletableFuture<PartitionExecutionResult> preparing =
                    CompletableFuture.supplyAsync(() -> execute(lateRunner, pending, new CancellationSignal(), e -> { }));
            try {
                assertThat(preparingClasspath.await(10, TimeUnit.SECONDS)).isTrue();
                Field field = ForkedPartitionRunner.class.getDeclaredField("SHUTDOWN_HOOK");
                field.setAccessible(true);
                ((Thread) field.get(null)).run();
            } finally {
                resumePreparation.countDown();
            }

            assertThat(running.get(10, TimeUnit.SECONDS).success()).isFalse();
            assertThat(child.isAlive()).as("forked JVM terminated").isFalse();
            assertThat(grandchild.isAlive()).as("grandchild process terminated").isFalse();
            assertThat(Path.of(lines.get(3))).as("active fork temp directory").doesNotExist();

            PartitionExecutionResult pendingResult = preparing.get(20, TimeUnit.SECONDS);
            assertThat(pendingResult.success()).as("fork prepared before shutdown").isFalse();
            assertThat(pendingResult.errorMessage()).containsIgnoringCase("cancelled");
            PartitionExecutionResult lateResult =
                    execute(lateRunner, late, new CancellationSignal(), e -> { });
            assertThat(lateResult.success()).as("fork requested after shutdown").isFalse();
            assertThat(lateResult.errorMessage()).containsIgnoringCase("cancelled");
            assertThat(root.toFile().list((directory, name) -> name.startsWith("cdist-")))
                    .as("active and delayed fork workspaces").isEmpty();
        }
    }

    /** Pauses preparation across the real JVM shutdown hook and leaves the JVM to halt it. */
    public static class PreparingWorkerShutdownProbe {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]);
            DistributionWorkerConfig config = workerConfig(root.resolve("preparing-cache"), "http://127.0.0.1:9");
            PartitionAssignPayload pending = assignment(new BlobCacheDirectory(config.cacheDir()),
                    Map.of(), List.of(), List.of(), unit(PlainFixture.class, "passes"));
            CountDownLatch verifying = new CountDownLatch(1);
            CountDownLatch resume = new CountDownLatch(1);
            CountDownLatch materializedOrFinished = new CountDownLatch(1);
            WorkerFileCache cache = WorkerFileCache.open(config.cacheDir(), false, 0L, null, Clock.systemUTC(),
                    FileChannel::tryLock, path -> new BlobCacheDirectory(path) {
                        @Override
                        public boolean isIntact(String sha256) throws IOException {
                            verifying.countDown();
                            await(resume);
                            return super.isIntact(sha256);
                        }

                        @Override
                        public Path materializeForClasspath(ArtifactRef ref, Path verifiedBlob, Path workspaceDir)
                                throws IOException {
                            Path materialized = super.materializeForClasspath(ref, verifiedBlob, workspaceDir);
                            materializedOrFinished.countDown();
                            // Keep any recreated paths on disk until the JVM has exited.
                            await(new CountDownLatch(1));
                            return materialized;
                        }
                    });
            CoordinatorBlobClient blobs = new CoordinatorBlobClient(config, cache);
            ForkedPartitionRunner runner = new ForkedPartitionRunner(config, cache, blobs);
            CompletableFuture<PartitionExecutionResult> execution =
                    CompletableFuture.supplyAsync(() -> execute(runner, pending, new CancellationSignal(), e -> { }));
            execution.whenComplete((result, error) -> materializedOrFinished.countDown());
            assertThat(verifying.await(10, TimeUnit.SECONDS)).isTrue();

            Object fork = ((java.util.Set<?>) readField(ForkedPartitionRunner.class, runner, "forks"))
                    .iterator().next();
            Path partitionRoot = (Path) readField(fork.getClass(), fork, "partitionRoot");
            Path tmpDir = (Path) readField(fork.getClass(), fork, "tmpDir");
            assertThat(partitionRoot).exists();
            assertThat(tmpDir).exists();
            Files.write(root.resolve("preparing-paths.txt"), List.of(partitionRoot.toString(), tmpDir.toString()));

            Thread workerHook = (Thread) readField(ForkedPartitionRunner.class, null, "SHUTDOWN_HOOK");
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (workerHook.getState() == Thread.State.NEW && System.nanoTime() < deadline) {
                        Thread.sleep(10);
                    }
                    workerHook.join(10_000);
                    assertThat(workerHook.getState()).isEqualTo(Thread.State.TERMINATED);
                    assertThat(partitionRoot).doesNotExist();
                    assertThat(tmpDir).doesNotExist();
                    resume.countDown();
                    assertThat(materializedOrFinished.await(10, TimeUnit.SECONDS)).isTrue();
                    assertThat(execution).isDone();
                    PartitionExecutionResult result = execution.get();
                    assertThat(result.success()).isFalse();
                    assertThat(result.errorMessage()).isEqualTo("Partition cancelled");
                    Files.createFile(root.resolve("preparing-shutdown-complete"));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }));
            System.exit(0);
        }

        private static Object readField(Class<?> type, Object instance, String name) throws ReflectiveOperationException {
            Field field = type.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(instance);
        }

        private static void await(CountDownLatch latch) throws IOException {
            try {
                if (!latch.await(45, TimeUnit.SECONDS)) {
                    throw new IOException("Timed out waiting during workspace preparation");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
        }
    }

    /** Prints one line per test; {@code printA} also records the workspace so the test can find the log path. */
    public static class LogFixture {
        @Test
        void printA() throws Exception {
            System.out.println("hello-A");
            String info = System.getProperty("fixture.info");
            if (info != null) {
                Files.writeString(Path.of(info), System.getProperty("basedir"));
            }
        }

        @Test
        void printB() {
            System.out.println("hello-B");
        }
    }

    /** Logs through SLF4J, as Citrus tests do; the test binds SLF4J to Log4j's default console configuration. */
    public static class LoggingFixture {
        @Test
        void logsAndFails() {
            LoggerFactory.getLogger(LoggingFixture.class).error("logged-through-slf4j");
            throw new AssertionError("expected failure");
        }
    }

    public static class FailingOutputFixture {
        @Test
        void failsWithContext() {
            System.out.println("boom-context");
            throw new AssertionError("expected failure");
        }

        @Test
        void errors() {
            throw new IllegalStateException("bad state");
        }
    }

    /** The first test completes, the second kills the JVM without any shutdown processing. */
    @TestMethodOrder(MethodOrderer.MethodName.class)
    public static class HaltingFixture {
        @Test
        void a_printsBeforeCrash() {
            System.out.println("before-crash");
        }

        @Test
        void b_halts() {
            System.out.println("during-crash");
            Runtime.getRuntime().halt(1);
        }
    }

    /** Dies without printing anything. */
    public static class SilentHaltFixture {
        @Test
        void halts() {
            Runtime.getRuntime().halt(1);
        }
    }

    public static class CrashingFixture {
        @Test
        void exitAbruptly() {
            System.err.println("FATAL BOOM");
            System.exit(42);
        }
    }

    /** Fails with exceptions whose own methods fail too. */
    public static class BrokenExceptionFixture {
        @Test
        void message() {
            throw new RuntimeException() {
                @Override
                public String getMessage() {
                    throw new IllegalStateException("no message");
                }
            };
        }

        @Test
        void cause() {
            throw new RuntimeException() {
                @Override
                public synchronized Throwable getCause() {
                    throw new IllegalStateException("no cause");
                }
            };
        }
    }

    /** Apart from the test class, which needs the worker's classes: a test process has only the runner's. */
    static final class Checks {
        static void check(boolean condition, String message) {
            if (!condition) {
                throw new AssertionError(message);
            }
        }
    }

    @Test
    void shouldMaterializeRelativeCwdInputsRewriteBasedirAndExportDifferentialOutputs() throws Exception {
        try (StubCoordinator coordinator = new StubCoordinator(201)) {
            DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), coordinator.url());
            BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());

            Path module = Files.createDirectories(tempDir.resolve("module"));
            Files.createDirectories(module.resolve("src/test/resources"));
            Files.writeString(module.resolve("src/test/resources/greeting.txt"), "hello");
            Files.createDirectories(module.resolve("target/docs"));
            Files.writeString(module.resolve("target/docs/preexisting.txt"), "kept");
            List<WorkspaceFileSet> inputs = List.of(
                    WorkspacePackager.packageInputToCache(cache, module, "src/test/resources", false).orElseThrow(),
                    WorkspacePackager.packageInputToCache(cache, module, "target/docs", false).orElseThrow());

            List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
            PartitionExecutionResult result = execute(new ForkedPartitionRunner(config),
                    assignment(cache, Map.of("custom.dir", DistributionSettings.WORKSPACE_TOKEN + "/conf",
                            WorkspaceLease.ENABLED_PROPERTY, "true"), inputs,
                            List.of("target/docs"), unit(WorkspaceFixture.class, "readInputsAndWriteOutputs"),
                            unit(WorkspaceFixture.class, "failingAssertion")),
                    new CancellationSignal(), events::add);

            assertThat(result.success()).as(result.errorMessage()).isTrue();
            assertThat(finished(events)).extracting(WorkerTestEventPayload::testName, WorkerTestEventPayload::status)
                    .containsExactly(
                            org.assertj.core.groups.Tuple.tuple("readInputsAndWriteOutputs()", TestOutcomeStatus.PASSED),
                            org.assertj.core.groups.Tuple.tuple("failingAssertion()", TestOutcomeStatus.FAILED));
            assertThat(finished(events).getFirst().errorMessage()).isNull();

            assertThat(result.outputArtifacts()).singleElement().satisfies(out -> assertThat(out.relativePath()).isEqualTo("target/docs"));
            Path materialized = Files.createDirectories(tempDir.resolve("host"));
            List<WorkspacePackager.MaterializedEntry> files = WorkspacePackager.materializeIntoDirectory(
                    cache, result.outputArtifacts().getFirst(), materialized);
            assertThat(files).extracting(WorkspacePackager.MaterializedEntry::workspaceRelativePath)
                    .as("only the new file, not the unchanged input")
                    .containsExactly("target/docs/report.html");

            String digest = result.outputArtifacts().getFirst().artifact().sha256();
            assertThat(coordinator.puts).anySatisfy(put -> {
                assertThat(put.path()).endsWith("/" + digest);
                assertThat(ClasspathPackager.sha256Hex(put.body())).isEqualTo(digest);
            });
        }
    }

    @Test
    void shouldKeepWorkspaceForIndependentLeaseHolderAfterTheForkCompletes() throws Exception {
        Path info = tempDir.resolve("lease-info.txt");
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), "http://127.0.0.1:9");
        PartitionAssignPayload partition = assignment(new BlobCacheDirectory(config.cacheDir()),
                Map.of("fixture.info", info.toString(), WorkspaceLease.ENABLED_PROPERTY, "true"),
                List.of(), List.of(), unit(WorkspaceLeaseFixture.class, "offerWorkspaceToHelper"));
        CancellationSignal token = new CancellationSignal();
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        ForkedPartitionRunner runner = new ForkedPartitionRunner(config);
        CompletableFuture<PartitionExecutionResult> running =
                CompletableFuture.supplyAsync(() -> execute(runner, partition, token, events::add));
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!Files.exists(info) && !running.isDone() && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertThat(info).as("fork published the ticket").exists();
            List<String> paths = Files.readAllLines(info);
            Path ticket = Path.of(paths.get(0));
            try (var helper = WorkerWorkspaceLeaseTest.startLeaseHolder(tempDir, ticket)) {
                // Launch from the test JVM so the worker's fork descendant cleanup never owns this process.
                helper.awaitOutput(WorkerWorkspaceLeaseTest.LEASE_ACQUIRED);
                Files.createFile(tempDir.resolve("lease-acquired"));
                var result = running.get(30, TimeUnit.SECONDS);
                assertThat(result.success()).as(result.errorMessage()).isTrue();
                assertThat(finished(events)).singleElement().satisfies(event ->
                        assertThat(event.status()).as(event.errorMessage()).isEqualTo(TestOutcomeStatus.PASSED));

                WorkerWorkspaceLeaseTest.assertRetired(ticket);
                assertThat(Path.of(paths.get(2))).isDirectory();
                helper.signal();
                helper.awaitOutput(WorkerWorkspaceLeaseTest.SENTINEL);
                helper.signal();
                helper.assertExit(0);
            }
        } finally {
            if (!running.isDone()) {
                token.cancel();
                running.get(30, TimeUnit.SECONDS);
            }
            if (Files.exists(info)) {
                List<String> paths = Files.readAllLines(info);
                WorkerWorkspaceLeaseTest.deleteTestTree(Path.of(paths.get(2)));
                WorkerWorkspaceLeaseTest.deleteTestTree(Path.of(paths.get(1)).getParent());
            }
        }
    }

    @Test
    void forkedJvmKeepsItsTempFilesInTheConfiguredDirectory() throws Exception {
        try (StubCoordinator coordinator = new StubCoordinator(201)) {
            Path shared = Files.createDirectories(tempDir.resolve("ctd-work").resolve("n").resolve("tmp"));
            DistributionWorkerConfig base = workerConfig(tempDir.resolve("worker-cache"), coordinator.url());
            DistributionWorkerConfig config = DistributionWorkerConfig.builder().workerId(base.workerId())
                    .cacheDir(base.cacheDir()).coordinatorUrl(base.coordinatorUrl()).forkJvmArgs(base.forkJvmArgs())
                    .forkTempDir(shared).build();

            assertThat(tempDirOfFork(config)).startsWith(shared.toRealPath().resolve("cdtmp-").toString());
            try (var left = Files.list(shared)) {
                assertThat(left).as("fork temp directories are removed").isEmpty();
            }
            // Without the setting, forks keep today's short temp directory.
            assertThat(tempDirOfFork(base)).startsWith(Path.of("/tmp").resolve("cdtmp-").toString());
        }
    }

    private String tempDirOfFork(DistributionWorkerConfig config) throws Exception {
        PartitionAssignPayload assignment = assignment(new BlobCacheDirectory(config.cacheDir()), Map.of(), List.of(),
                List.of(), unit(TempDirFixture.class, "reportTempDir"));
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        var result = execute(new ForkedPartitionRunner(config), assignment, new CancellationSignal(), events::add);
        assertThat(finished(events)).as(result.errorMessage()).singleElement()
                .extracting(WorkerTestEventPayload::status).isEqualTo(TestOutcomeStatus.FAILED);
        String message = finished(events).getFirst().errorMessage();
        assertThat(message).contains("tmpdir=");
        return message.substring(message.indexOf("tmpdir=") + "tmpdir=".length()).strip();
    }

    @Test
    void shouldRunTestsInTheRequestedWorkingDirectoryInsideTheWorkspace() throws Exception {
        try (StubCoordinator coordinator = new StubCoordinator(201)) {
            DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), coordinator.url());
            BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());
            PartitionAssignPayload base = assignment(cache, Map.of(), List.of(), List.of("target"),
                    unit(WorkingDirectoryFixture.class, "runInTargetDirectory"));
            PartitionAssignPayload inTarget = new PartitionAssignPayload(base.partitionId(), base.sessionId(), base.attempt(),
                    base.classpathArtifacts(), base.systemProperties(), base.workUnits(), base.inputArtifacts(),
                    base.outputPaths(), "target", null, base.runner());

            List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
            PartitionExecutionResult result = execute(new ForkedPartitionRunner(config),
                    inTarget, new CancellationSignal(), events::add);

            assertThat(result.success()).as(result.errorMessage()).isTrue();
            assertThat(finished(events)).singleElement().satisfies(e -> assertThat(e.status()).as(e.errorMessage())
                    .isEqualTo(TestOutcomeStatus.PASSED));
            Path host = Files.createDirectories(tempDir.resolve("host-wd"));
            assertThat(WorkspacePackager.materializeIntoDirectory(cache, result.outputArtifacts().getFirst(), host))
                    .extracting(WorkspacePackager.MaterializedEntry::workspaceRelativePath)
                    .containsExactly("target/relative-output.txt");
        }
    }

    @Test
    void shouldRejectWorkingDirectoriesOutsideTheWorkspace() throws Exception {
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), "http://127.0.0.1:9");
        BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());
        PartitionAssignPayload base = assignment(cache, Map.of(), List.of(), List.of(), unit(PlainFixture.class, "passes"));
        PartitionAssignPayload escaping = new PartitionAssignPayload(base.partitionId(), base.sessionId(), base.attempt(),
                base.classpathArtifacts(), base.systemProperties(), base.workUnits(), List.of(), List.of(), "../outside",
                null, base.runner());

        PartitionExecutionResult result = execute(new ForkedPartitionRunner(config),
                escaping, new CancellationSignal(), e -> { });
        assertThat(result.success()).isFalse();
        assertThat(result.errorMessage()).contains("../outside");
    }

    @Test
    void shouldLaunchChildJvmWhenWorkspaceAndClasspathContainSpacesAndHash() throws Exception {
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("dir #1 with spaces/cache \"q\""), "http://127.0.0.1:9");
        BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();

        PartitionExecutionResult result = execute(new ForkedPartitionRunner(config),
                assignment(cache, Map.of(), List.of(), List.of(), unit(PlainFixture.class, "passes")),
                new CancellationSignal(), events::add);

        assertThat(result.success()).as(result.errorMessage()).isTrue();
        assertThat(finished(events)).singleElement().satisfies(e -> assertThat(e.status()).isEqualTo(TestOutcomeStatus.PASSED));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void shouldKillChildAndDescendantProcessesOnCancellationAndSkipOutputUpload() throws Exception {
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), "http://127.0.0.1:9");
        BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());
        Path info = tempDir.resolve("fixture-info.txt");
        CancellationSignal token = new CancellationSignal();

        PartitionAssignPayload blocking = assignment(cache, Map.of("fixture.info", info.toString()), List.of(),
                List.of("target/docs"), unit(BlockingFixture.class, "spawnGrandchildAndBlock"));
        CompletableFuture<PartitionExecutionResult> running = CompletableFuture.supplyAsync(() ->
                execute(new ForkedPartitionRunner(config), blocking, token, e -> { }));

        long deadline = System.currentTimeMillis() + 30_000;
        while (!Files.exists(info) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertThat(info).as("fixture started").exists();
        List<String> lines = Files.readAllLines(info);
        ProcessHandle child = ProcessHandle.of(Long.parseLong(lines.get(0))).orElseThrow();
        ProcessHandle grandchild = ProcessHandle.of(Long.parseLong(lines.get(1))).orElseThrow();
        Path partitionRoot = Path.of(lines.get(2)).getParent();
        Path partitionTmp = Path.of(lines.get(3));

        token.cancel();
        PartitionExecutionResult result = running.get(20, TimeUnit.SECONDS);

        assertThat(result.success()).isFalse();
        assertThat(result.outputArtifacts()).isEmpty();
        assertThat(child.isAlive()).isFalse();
        long until = System.currentTimeMillis() + 5_000;
        while (grandchild.isAlive() && System.currentTimeMillis() < until) {
            Thread.sleep(50);
        }
        assertThat(grandchild.isAlive()).as("grandchild process terminated").isFalse();
        assertThat(partitionRoot).doesNotExist();
        assertThat(partitionTmp).doesNotExist();
    }

    /**
     * Reports the test process once it waits for the lock. The process reads the annotations of a test class just before
     * it takes the lock, and that initializes this enum.
     */
    public enum LockWait {
        REPORTED;

        static {
            String report = System.getProperty("fixture.waiting");
            if (report != null) {
                Thread main = Thread.currentThread();
                Thread watcher = new Thread(() -> reportWhenWaiting(main, Path.of(report)), "lock-wait-watcher");
                watcher.setDaemon(true);
                watcher.start();
            }
        }

        private static void reportWhenWaiting(Thread thread, Path report) {
            try {
                while (!waitsForLock(thread.getStackTrace())) {
                    Thread.sleep(10);
                }
                Path complete = report.resolveSibling(report.getFileName() + ".tmp");
                Files.writeString(complete, Long.toString(ProcessHandle.current().pid()));
                Files.move(complete, report, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException("Could not report the wait for the lock", e);
            }
        }

        private static boolean waitsForLock(StackTraceElement[] stack) {
            for (int i = 1; i < stack.length; i++) {
                if (stack[i].getClassName().equals(IsolatedTestLock.class.getName()) && stack[i].getMethodName().equals("acquire")) {
                    return stack[i - 1].getClassName().equals(Thread.class.getName())
                            && stack[i - 1].getMethodName().equals("sleep");
                }
            }
            return false;
        }
    }

    @Retention(RetentionPolicy.RUNTIME)
    public @interface ReportsLockWait {
        LockWait value();
    }

    @Isolated
    @ReportsLockWait(LockWait.REPORTED)
    public static class IsolatedFixture {
        @Test
        void neverRuns() {
            throw new AssertionError("a cancelled test must not run");
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void shouldCancelAPartitionThatWaitsForAnotherPartitionsIsolatedTests() throws Exception {
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), "http://127.0.0.1:9");
        WorkUnitSpec isolated = unit(IsolatedFixture.class, "neverRuns");
        // The lock file is in the user's home folder. Both sides use a private one.
        String home = Files.createDirectories(tempDir.resolve("home")).toString();
        Path waiting = tempDir.resolve("waiting.pid");
        PartitionAssignPayload assignment = assignment(new BlobCacheDirectory(config.cacheDir()), Map.of("user.home", home,
                "fixture.waiting", waiting.toString()), List.of(), List.of(), isolated);
        CancellationSignal token = new CancellationSignal();
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        String previousHome = System.setProperty("user.home", home);
        try (IsolatedTestLock holder = IsolatedTestLock.acquire(List.of(isolated), getClass().getClassLoader())) {
            assertThat(holder).isNotNull();
            CompletableFuture<PartitionExecutionResult> running = CompletableFuture.supplyAsync(() ->
                    execute(new ForkedPartitionRunner(config), assignment, token, events::add));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!Files.exists(waiting) && !running.isDone() && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertThat(waiting).as("the test process waits for the lock").exists();
            ProcessHandle process = ProcessHandle.of(Long.parseLong(Files.readString(waiting))).orElseThrow();
            assertThat(running).isNotDone();

            token.cancel();

            PartitionExecutionResult result = running.get(10, TimeUnit.SECONDS);
            assertThat(result.success()).isFalse();
            assertThat(result.errorMessage()).isEqualTo("Partition cancelled");
            assertThat(events).as("no test started").isEmpty();
            assertThat(process.isAlive()).as("test process").isFalse();
        } finally {
            System.setProperty("user.home", previousHome);
        }
    }

    @Test
    void shouldRunAWarmForkedPartitionWithoutRehashingClasspathOrInputBlobs() throws Exception {
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), "http://127.0.0.1:9");
        BlobCacheDirectory seeding = new BlobCacheDirectory(config.cacheDir());
        Path module = Files.createDirectories(tempDir.resolve("module/src/test/resources")).getParent().getParent().getParent();
        Files.writeString(module.resolve("src/test/resources/greeting.txt"), "hello");
        List<WorkspaceFileSet> inputs = List.of(
                WorkspacePackager.packageInputToCache(seeding, module, "src/test/resources", false).orElseThrow());
        PartitionAssignPayload cold = assignment(seeding, Map.of(), inputs, List.of(), unit(PlainFixture.class, "passes"));
        PartitionAssignPayload warm = assignment(seeding, Map.of(), inputs, List.of(), unit(PlainFixture.class, "passes"));

        int expectedHashes = cold.classpathArtifacts().size() + cold.runner().all().size() + inputs.size();
        AtomicInteger hashes = new AtomicInteger();
        try (WorkerFileCache cache = WorkerFileCache.open(config.cacheDir(), false, 0L, null, Clock.systemUTC(),
                FileChannel::tryLock, root -> new BlobCacheDirectory(root) {
                    @Override
                    public boolean isIntact(String sha256) throws IOException {
                        hashes.incrementAndGet();
                        return super.isIntact(sha256);
                    }

                    @Override
                    public Path getVerifiedPath(String sha256) {
                        throw new AssertionError("blobs are verified through WorkerFileCache only");
                    }
                });
             CoordinatorBlobClient blobs = new CoordinatorBlobClient(config, cache)) {
            ForkedPartitionRunner runner = new ForkedPartitionRunner(config, cache, blobs);
            var timing = new WorkerAttemptTiming();
            PartitionExecutionResult first = execute(runner, cold, new CancellationSignal(), e -> { }, timing);
            var measured = timing.snapshot();
            assertThat(measured.reusedJvm()).isFalse();
            assertThat(measured.executorStartupMs()).isNotNegative();
            assertThat(measured.junitStartupMs()).isNotNegative();
            assertThat(measured.executionMs()).isNotNegative();
            assertThat(measured.testSumMs()).isNotNegative();
            assertThat(measured.reportingMs()).isNotNegative();
            assertThat(first.success()).as(first.errorMessage()).isTrue();
            assertThat(hashes).as("each blob found on disk is verified once")
                    .hasValue(expectedHashes);

            var warmTiming = new WorkerAttemptTiming();
            PartitionExecutionResult second = execute(runner, warm, new CancellationSignal(), e -> { }, warmTiming);
            var warmInputs = warmTiming.snapshot();
            assertThat(warmInputs.downloadBytes()).isZero();
            assertThat(warmInputs.downloads()).isZero();
            assertThat(warmInputs.cacheHits()).isPositive();
            assertThat(warmInputs.preparationMs()).isNotNegative();
            assertThat(second.success()).as(second.errorMessage()).isTrue();
            assertThat(hashes).as("a warm partition re-hashes nothing")
                    .hasValue(expectedHashes);
        }
    }

    @Test
    void shouldPreventAForkStillPreparingItsClasspathFromLaunchingAfterShutdown() throws Exception {
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), "http://127.0.0.1:9");
        BlobCacheDirectory seeding = new BlobCacheDirectory(config.cacheDir());
        PartitionAssignPayload pending = assignment(seeding, Map.of(), List.of(), List.of(),
                unit(PlainFixture.class, "passes"));
        CountDownLatch verifying = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (WorkerFileCache cache = WorkerFileCache.open(config.cacheDir(), false, 0L, null, Clock.systemUTC(),
                FileChannel::tryLock, root -> new BlobCacheDirectory(root) {
                    @Override
                    public boolean isIntact(String sha256) throws IOException {
                        verifying.countDown();
                        try {
                            if (!release.await(10, TimeUnit.SECONDS)) {
                                throw new IOException("Timed out waiting to continue classpath verification");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException(e);
                        }
                        return super.isIntact(sha256);
                    }
                });
             CoordinatorBlobClient blobs = new CoordinatorBlobClient(config, cache)) {
            ForkedPartitionRunner runner = new ForkedPartitionRunner(config, cache, blobs);
            List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
            CompletableFuture<PartitionExecutionResult> execution =
                    CompletableFuture.supplyAsync(() -> execute(runner, pending, new CancellationSignal(), events::add));
            try {
                assertThat(verifying.await(5, TimeUnit.SECONDS)).isTrue();
                runner.killActiveForks();
            } finally {
                release.countDown();
            }
            PartitionExecutionResult result = execution.get(20, TimeUnit.SECONDS);
            assertThat(result.success()).isFalse();
            assertThat(result.errorMessage()).containsIgnoringCase("cancelled");
            assertThat(events).isEmpty();
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void shouldKillTheRunningForkWhenAskedToKillActiveForks() throws Exception {
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), "http://127.0.0.1:9");
        BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());
        Path info = tempDir.resolve("kill-info.txt");
        PartitionAssignPayload blocking = assignment(cache, Map.of("fixture.info", info.toString()), List.of(),
                List.of(), unit(BlockingFixture.class, "spawnGrandchildAndBlock"));
        ForkedPartitionRunner runner = new ForkedPartitionRunner(config);
        CompletableFuture<PartitionExecutionResult> running = CompletableFuture.supplyAsync(() ->
                execute(runner, blocking, new CancellationSignal(), e -> { }));

        long deadline = System.currentTimeMillis() + 30_000;
        while (!Files.exists(info) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertThat(info).as("fixture started").exists();
        List<String> lines = Files.readAllLines(info);
        ProcessHandle child = ProcessHandle.of(Long.parseLong(lines.get(0))).orElseThrow();
        ProcessHandle grandchild = ProcessHandle.of(Long.parseLong(lines.get(1))).orElseThrow();

        runner.killActiveForks();
        PartitionExecutionResult result = running.get(20, TimeUnit.SECONDS);

        assertThat(result.success()).isFalse();
        assertThat(child.isAlive()).isFalse();
        long until = System.currentTimeMillis() + 5_000;
        while (grandchild.isAlive() && System.currentTimeMillis() < until) {
            Thread.sleep(50);
        }
        assertThat(grandchild.isAlive()).as("grandchild process terminated").isFalse();
        assertThatNoException().as("nothing left to kill").isThrownBy(runner::killActiveForks);
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void shouldReapActiveForksAndPreventLaterLaunchesOnJvmShutdown() throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Path log = tempDir.resolve("shutdown-probe.log");
        Process probe = new ProcessBuilder(java.toString(), "-Djava.io.tmpdir=" + tempDir,
                "-cp", System.getProperty("java.class.path"),
                WorkerShutdownProbe.class.getName(), tempDir.toString())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        try {
            assertThat(probe.waitFor(60, TimeUnit.SECONDS)).as("worker shutdown probe finished").isTrue();
            assertThat(probe.exitValue()).as(Files.readString(log)).isZero();
        } finally {
            if (probe.isAlive()) {
                List<ProcessHandle> handles = new ArrayList<>(probe.descendants().toList());
                handles.add(probe.toHandle());
                ForkedPartitionRunner.destroyAll(handles);
            }
        }
    }

    @Test
    void shouldLeaveNoPrivateWorkspaceAfterJvmExitDuringPreparation() throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin",
                File.separatorChar == '\\' ? "java.exe" : "java");
        Path log = tempDir.resolve("preparing-shutdown-probe.log");
        Process probe = new ProcessBuilder(java.toString(), "-Djava.io.tmpdir=" + tempDir,
                "-cp", System.getProperty("java.class.path"),
                PreparingWorkerShutdownProbe.class.getName(), tempDir.toString())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        try {
            assertThat(probe.waitFor(60, TimeUnit.SECONDS)).as("worker shutdown probe finished").isTrue();
            assertThat(probe.exitValue()).as(Files.readString(log)).isZero();
            for (String path : Files.readAllLines(tempDir.resolve("preparing-paths.txt"))) {
                assertThat(Path.of(path)).as("private path after worker exit").doesNotExist();
            }
            assertThat(tempDir.resolve("preparing-shutdown-complete")).as(Files.readString(log)).exists();
        } finally {
            if (probe.isAlive()) {
                ForkedPartitionRunner.destroyAll(List.of(probe.toHandle()));
            }
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void shouldKillProcessesLeftBehindByPassingTests() throws Exception {
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), "http://127.0.0.1:9");
        BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());
        Path info = tempDir.resolve("leaked.pid");

        PartitionExecutionResult result = execute(new ForkedPartitionRunner(config),
                assignment(cache, Map.of("fixture.info", info.toString()), List.of(), List.of(),
                        unit(LeakingFixture.class, "leaveProcessBehind")),
                new CancellationSignal(), e -> { });

        assertThat(result.success()).as(result.errorMessage()).isTrue();
        Optional<ProcessHandle> leaked = ProcessHandle.of(Long.parseLong(Files.readString(info).trim()));
        long until = System.currentTimeMillis() + 5_000;
        while (leaked.map(ProcessHandle::isAlive).orElse(false) && System.currentTimeMillis() < until) {
            Thread.sleep(50);
        }
        assertThat(leaked.map(ProcessHandle::isAlive).orElse(false)).as("process left behind by the test is killed").isFalse();
    }

    @Test
    void shouldRunChildShutdownHooksBeforePackagingOutputs() throws Exception {
        try (StubCoordinator coordinator = new StubCoordinator(201)) {
            DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), coordinator.url());
            BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());

            PartitionExecutionResult result = execute(new ForkedPartitionRunner(config),
                    assignment(cache, Map.of(), List.of(), List.of("target/docs"), unit(ShutdownHookFixture.class, "registerHook")),
                    new CancellationSignal(), e -> { });

            assertThat(result.success()).as(result.errorMessage()).isTrue();
            assertThat(result.outputArtifacts()).as("file written by a shutdown hook is packaged").singleElement();
            Path host = Files.createDirectories(tempDir.resolve("host"));
            assertThat(WorkspacePackager.materializeIntoDirectory(cache, result.outputArtifacts().getFirst(), host))
                    .extracting(WorkspacePackager.MaterializedEntry::workspaceRelativePath)
                    .containsExactly("target/docs/hook.txt");
        }
    }

    @Test
    void shouldReturnCoverageOnlyToBuildsThatMeasureItAndReplaceTheWorkersOwnAgent() throws Exception {
        Path agent = Path.of(RT.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path workersOwn = tempDir.resolve("workers-own.exec");
        try (StubCoordinator coordinator = new StubCoordinator(201)) {
            DistributionWorkerConfig config = DistributionWorkerConfig.builder().workerId("coverage")
                    .cacheDir(tempDir.resolve("worker-cache")).coordinatorUrl(coordinator.url())
                    .forkJvmArgs(List.of("-Xmx256m", "-javaagent:" + agent + "=destfile=" + workersOwn)).build();
            BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());
            String digest = ClasspathPackager.sha256Hex(agent);
            cache.putFromFile(digest, agent);
            var input = new WorkspaceFileSet(JacocoAgent.JAR_PATH,
                    new ArtifactRef("agent.jar", digest, ArtifactKind.REGULAR_FILE, Files.size(agent)));

            var measured = execute(new ForkedPartitionRunner(config), assignment(cache,
                    Map.of(JacocoAgent.OPTIONS_PROPERTY, "includes=" + ForkedPartitionRunnerTest.class.getName() + "*"),
                    List.of(input), List.of(), unit(PlainFixture.class, "passes")), new CancellationSignal(), e -> { });

            assertThat(measured.success()).as(measured.errorMessage()).isTrue();
            assertThat(measured.outputArtifacts()).singleElement().satisfies(output -> {
                assertThat(output.relativePath()).isEqualTo(JacocoAgent.DATA_PATH);
                assertThat(output.artifact().name()).isEqualTo(PartitionBlobs.COVERAGE_NAME);
                assertThat(output.artifact().sizeBytes()).isPositive();
            });
            assertThat(workersOwn).as("the build's agent replaces the worker's").doesNotExist();
            String data = measured.outputArtifacts().getFirst().artifact().sha256();
            assertThat(coordinator.puts).as("kept for this run only, not in the blob cache").extracting(StubCoordinator.Put::path)
                    .filteredOn(path -> path.endsWith(data)).singleElement().asString().endsWith("/test-log-blobs/" + data);

            var plain = execute(new ForkedPartitionRunner(config), assignment(cache, Map.of(), List.of(), List.of(),
                    unit(PlainFixture.class, "passes")), new CancellationSignal(), e -> { });

            assertThat(plain.success()).as(plain.errorMessage()).isTrue();
            assertThat(plain.outputArtifacts()).isEmpty();
            assertThat(workersOwn).as("the worker's agent stays for other builds").exists();
        }
    }

    @Test
    void shouldPassThePartitionWhenItsCoverageCannotBeUploaded() throws Exception {
        Path agent = Path.of(RT.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        try (StubCoordinator coordinator = new StubCoordinator(500)) {
            DistributionWorkerConfig config = DistributionWorkerConfig.builder().workerId("coverage-lost")
                    .cacheDir(tempDir.resolve("worker-cache")).coordinatorUrl(coordinator.url()).build();
            BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());
            String digest = ClasspathPackager.sha256Hex(agent);
            cache.putFromFile(digest, agent);
            var input = new WorkspaceFileSet(JacocoAgent.JAR_PATH,
                    new ArtifactRef("agent.jar", digest, ArtifactKind.REGULAR_FILE, Files.size(agent)));

            var result = execute(new ForkedPartitionRunner(config), assignment(cache, Map.of(JacocoAgent.OPTIONS_PROPERTY, ""),
                    List.of(input), List.of(), unit(PlainFixture.class, "passes")), new CancellationSignal(), e -> { });

            assertThat(result.success()).as(result.errorMessage()).isTrue();
            assertThat(result.outputArtifacts()).isEmpty();
        }
    }

    @Test
    void shouldSayWhyThereIsNoCoverage() throws Exception {
        Path data = tempDir.resolve("jacoco.exec");
        assertThat(ForkedPartitionRunner.coverageProblem(data, true)).get().asString().contains("wrote none");
        Files.createFile(data);
        assertThat(ForkedPartitionRunner.coverageProblem(data, true)).get().asString().contains("wrote none");
        Files.writeString(data, "x");
        assertThat(ForkedPartitionRunner.coverageProblem(data, true)).isEmpty();
        assertThat(ForkedPartitionRunner.coverageProblem(data, false)).get().asString().contains("coordinator does not accept");
    }

    @Test
    void shouldRetryTheCoverageUploadAndReportWhyItFailed() throws Exception {
        var assignment = SuppliedRunner.partition("partition", "session", 1, List.of(), Map.of(), List.of());
        Path data = tempDir.resolve(JacocoAgent.DATA_PATH);
        for (int failures : List.of(1, 3)) {
            Files.createDirectories(data.getParent());
            Files.writeString(data, "x");
            List<String> problems = new ArrayList<>();
            var uploads = new java.util.concurrent.atomic.AtomicInteger();
            PartitionBlobs blobs = new PartitionBlobs() {
                public Path ensureCached(ArtifactRef artifact, WorkerInputMetrics metrics) { throw new AssertionError("No inputs"); }
                public void uploadMissing(List<String> digests) { throw new AssertionError("No outputs"); }
                public ArtifactRef uploadRunBlob(String session, String name, Path file) throws IOException {
                    if (uploads.incrementAndGet() <= failures) throw new IOException("connection reset");
                    return new ArtifactRef(name, "0".repeat(64), ArtifactKind.REGULAR_FILE, 1);
                }
                public void coverageMissing(String reason) { problems.add(reason); }
            };

            assertThat(ForkedPartitionRunner.uploadCoverage(blobs, assignment, tempDir, true).isPresent()).isEqualTo(failures == 1);

            if (failures == 1) {
                assertThat(problems).isEmpty();
            } else {
                assertThat(problems).singleElement().asString().contains("connection reset");
            }
            assertThat(data).doesNotExist();
        }
    }

    @Test
    void shouldNameTheFileThatCouldNotBeUploaded() throws Exception {
        Path data = Files.writeString(tempDir.resolve("data"), "x");
        try (StubCoordinator coordinator = new StubCoordinator(500)) {
            DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), coordinator.url());
            try (WorkerFileCache cache = WorkerFileCache.open(config.cacheDir(), false, 0);
                 CoordinatorBlobClient blobs = new CoordinatorBlobClient(config, cache)) {
                assertThatThrownBy(() -> blobs.uploadRunBlob("session", PartitionBlobs.COVERAGE_NAME, data))
                        .hasMessageContaining("upload jacoco.exec").hasMessageContaining("HTTP 500");
            }
        }
    }

    @Test
    void shouldStartTheBuildsJacocoAgentBeforeOtherAgentsOfTheWorker() throws Exception {
        String jacoco = "-javaagent:" + Path.of(RT.class.getProtectionDomain().getCodeSource().getLocation().toURI()) + "=append=false";
        List<String> worker = List.of("-Xmx256m", "-javaagent:weaver.jar", jacoco);

        assertThat(ForkedPartitionRunner.forkJvmOptions(worker, tempDir, "includes=org.foo.*")).containsExactly(
                JacocoAgent.workerArgument(tempDir, "includes=org.foo.*"), "-Xmx256m", "-javaagent:weaver.jar");
        assertThat(ForkedPartitionRunner.forkJvmOptions(worker, tempDir, null)).isEqualTo(worker);
    }

    /** Runs on the module's own JUnit, not on the worker's. */
    public static class OlderJUnitFixture {
        @Test
        void runsWithTheModulesPlatform() {
            check(getClass().getClassLoader().getResource("org/junit/platform/engine/CancellationToken.class") == null,
                    "JUnit Platform 6 is on the classpath");
        }

        @Test
        void fails() {
            throw new AssertionError("expected failure");
        }

        @TestFactory
        Stream<DynamicTest> made() {
            return Stream.of("made-a", "made-b", "made-c").map(name -> DynamicTest.dynamicTest(name, () -> { }));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"junit-5.10", "junit-5.14"})
    void shouldRunPartitionsOfModulesWithAnOlderJUnit(String jars) throws Exception {
        List<Path> junit;
        try (Stream<Path> files = Files.list(Path.of(ForkedPartitionRunnerTest.class.getResource("/" + jars).toURI()))) {
            junit = files.toList();
        }
        assertThat(junit).hasSize(5);
        // Surefire keeps the launcher off the test classpath, so it comes with the runner.
        Path launcher = junit.stream().filter(jar -> jar.getFileName().toString().startsWith("junit-platform-launcher"))
                .findFirst().orElseThrow();
        Path testClasses = Path.of(ForkedPartitionRunnerTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        try (StubCoordinator coordinator = new StubCoordinator(201)) {
            DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), coordinator.url());
            BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());
            List<Path> classpath = Stream.concat(Stream.of(testClasses), junit.stream().filter(jar -> !jar.equals(launcher))).toList();
            // Every share of a test factory runs in a JUnit execution of its own.
            WorkUnitSpec first = new WorkUnitSpec("first", OlderJUnitFixture.class.getName(), "made", "1/2", Map.of(), 0L);
            WorkUnitSpec second = new WorkUnitSpec("second", OlderJUnitFixture.class.getName(), "made", "2/2", Map.of(), 0L);
            List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();

            var result = execute(new ForkedPartitionRunner(config), assignmentOf(cache, Map.of(), List.of(), List.of(), classpath,
                    SuppliedRunner.withJUnit(launcher), unit(OlderJUnitFixture.class, "runsWithTheModulesPlatform"), unit(OlderJUnitFixture.class, "fails"), first, second),
                    new CancellationSignal(), events::add);

            assertThat(result.success()).as(result.errorMessage()).isTrue();
            assertThat(finishedEvent(events, "runsWithTheModulesPlatform()").status()).isEqualTo(TestOutcomeStatus.PASSED);
            assertThat(finishedEvent(events, "fails()").status()).isEqualTo(TestOutcomeStatus.FAILED);
            assertThat(events).filteredOn(event -> event.testName().startsWith("made-") && event.status() == TestOutcomeStatus.PASSED)
                    .extracting(WorkerTestEventPayload::testName).containsExactlyInAnyOrder("made-a", "made-b", "made-c");
        }
    }

    /** JUnit 4, run by the Vintage engine. */
    public static class VintageFixture {
        @org.junit.Test
        public void runs() {
        }
    }

    @Test
    // JUnit deprecated the Vintage engine, but workers still run JUnit 4 suites through it.
    @SuppressWarnings("deprecation")
    void shouldRunJUnit4TestsThroughTheVintageEngine() throws Exception {
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), "http://127.0.0.1:9");
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();

        var result = execute(new ForkedPartitionRunner(config), assignment(new BlobCacheDirectory(config.cacheDir()), Map.of(),
                List.of(org.junit.Test.class, org.hamcrest.core.Is.class, org.junit.vintage.engine.VintageTestEngine.class),
                unit(VintageFixture.class, "runs")), new CancellationSignal(), events::add);

        assertThat(result.success()).as(result.errorMessage()).isTrue();
        assertThat(finished(events)).singleElement().satisfies(event -> {
            assertThat(event.status()).as(event.errorMessage()).isEqualTo(TestOutcomeStatus.PASSED);
            assertThat(event.uniqueId()).startsWith("[engine:junit-vintage]");
        });
    }

    @Test
    void childClasspathIsRunnerThenTestsThenLibraries() {
        Path runner = Path.of("runner.jar");
        Path protocol = Path.of("protocol.jar");
        Path tests = Path.of("test-classes");
        Path module = Path.of("module.jar");
        Path launcher = Path.of("launcher.jar");

        assertThat(ForkedPartitionRunner.childClasspath(List.of(runner, protocol), List.of(tests, protocol, module, tests),
                List.of(module, launcher))).as("a path present twice keeps its first place")
                .containsExactly(runner, protocol, tests, module, launcher);
    }

    /** Writes down the class path of its process. */
    public static class ClasspathFixture {
        @Test
        void writeClasspath() throws Exception {
            Files.writeString(Path.of(System.getProperty("fixture.info")), System.getProperty("java.class.path"));
        }
    }

    @Test
    void runsTheSuppliedRunner() throws Exception {
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), "http://127.0.0.1:9");
        Path info = tempDir.resolve("classpath.txt");
        List<Path> modulePath = Stream.concat(Stream.of(otherProtocolJar()), moduleClasspath(List.of()).stream()).toList();
        PartitionAssignPayload assignment = assignmentOf(new BlobCacheDirectory(config.cacheDir()),
                Map.of("fixture.info", info.toString()), List.of(), List.of(), modulePath, SuppliedRunner.create(),
                unit(ClasspathFixture.class, "writeClasspath"));
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();

        var result = execute(new ForkedPartitionRunner(config), assignment, new CancellationSignal(), events::add);

        assertThat(result.success()).as(result.errorMessage()).isTrue();
        assertThat(finishedEvent(events, "writeClasspath()").status()).isEqualTo(TestOutcomeStatus.PASSED);
        // The worker names every entry after the digest of its file.
        List<String> digests = Stream.of(assignment.runner().artifacts(), assignment.classpathArtifacts(), assignment.runner().libraries())
                .flatMap(List::stream).map(ArtifactRef::sha256).toList();
        List<String> entries = List.of(Files.readString(info).split(File.pathSeparator));
        assertThat(entries).as("only what the assignment names").hasSameSizeAs(digests);
        for (int i = 0; i < digests.size(); i++) {
            assertThat(entries.get(i)).contains(digests.get(i));
        }
    }

    /** The protocol classes of another release: one of them cannot be loaded here. */
    private Path otherProtocolJar() throws IOException {
        String changed = RunnerContract.class.getName().replace('.', '/') + ".class";
        Path jar = tempDir.resolve("citrus-test-distribution-protocol-other.jar");
        byte[] classes = ClasspathPackager.packagePath(SuppliedRunner.locate(RunnerContract.class.getName())).bytes();
        try (var in = new ZipInputStream(new ByteArrayInputStream(classes));
             var out = new JarOutputStream(Files.newOutputStream(jar))) {
            for (var entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                out.putNextEntry(new JarEntry(entry.getName()));
                out.write(entry.getName().equals(changed) ? new byte[] {1} : in.readAllBytes());
                out.closeEntry();
            }
        }
        return jar;
    }

    @Test
    void corruptedRunnerIsDownloadedAgainThenFailsThePartition() throws Exception {
        for (int badDownloads : List.of(1, 2)) {
            try (StubCoordinator coordinator = new StubCoordinator(201)) {
                DistributionWorkerConfig config = workerConfig(tempDir.resolve("cache-" + badDownloads), coordinator.url());
                PartitionAssignPayload assignment = plainAssignment(config);
                String runner = removeFromCache(config, assignment.runner().artifacts().getFirst());
                coordinator.serve(SuppliedRunner.create().files());
                coordinator.corrupt(runner, badDownloads);
                var timing = new WorkerAttemptTiming();

                var result = execute(new ForkedPartitionRunner(config), assignment, new CancellationSignal(), e -> { }, timing);

                assertThat(coordinator.blobGets).containsExactly(runner, runner);
                assertThat(timing.snapshot().downloads()).isEqualTo(2);
                if (badDownloads == 1) {
                    assertThat(result.success()).as(result.errorMessage()).isTrue();
                } else {
                    assertThat(result.success()).isFalse();
                    assertThat(result.errorMessage()).contains(runner);
                    assertThat(timing.snapshot().reusedJvm()).as("no process started").isNull();
                }
            }
        }
    }

    @Test
    void missingRunnerFileFailsWithItsDigest() throws Exception {
        try (StubCoordinator coordinator = new StubCoordinator(201)) {
            DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), coordinator.url());
            PartitionAssignPayload assignment = plainAssignment(config);
            String library = removeFromCache(config, assignment.runner().libraries().getLast());
            var timing = new WorkerAttemptTiming();

            var result = execute(new ForkedPartitionRunner(config), assignment, new CancellationSignal(), e -> { }, timing);

            assertThat(result.success()).isFalse();
            assertThat(result.errorMessage()).isEqualTo("Failed to download blob " + library + " from coordinator: HTTP 404");
            assertThat(timing.snapshot().reusedJvm()).as("no process started").isNull();
        }
    }

    @Test
    void secondPartitionDownloadsNothing() throws Exception {
        try (StubCoordinator coordinator = new StubCoordinator(201)) {
            DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), coordinator.url());
            PartitionAssignPayload assignment = plainAssignment(config);
            for (ArtifactRef file : assignment.runner().all()) {
                removeFromCache(config, file);
            }
            coordinator.serve(SuppliedRunner.create().files());
            int runnerFiles = assignment.runner().all().size();
            var first = new WorkerAttemptTiming();
            var second = new WorkerAttemptTiming();

            for (var timing : List.of(first, second)) {
                var result = execute(new ForkedPartitionRunner(config), assignment, new CancellationSignal(), e -> { }, timing);
                assertThat(result.success()).as(result.errorMessage()).isTrue();
            }

            assertThat(first.snapshot().downloads()).isEqualTo(runnerFiles);
            assertThat(first.snapshot().downloadBytes())
                    .isEqualTo(assignment.runner().all().stream().mapToLong(ArtifactRef::sizeBytes).sum());
            assertThat(second.snapshot().downloads()).isZero();
            assertThat(second.snapshot().cacheHits()).isEqualTo(assignment.classpathArtifacts().size() + runnerFiles);
            assertThat(coordinator.blobGets).hasSize(runnerFiles);
        }
    }

    /** Says that it runs and waits until it may finish. */
    public static class WaitingFixture {
        @Test
        void waitForRelease() throws Exception {
            Path started = Path.of(System.getProperty("fixture.info"));
            Files.createFile(started);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!Files.exists(started.resolveSibling("release")) && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
        }
    }

    @Test
    void runnerFilesStayPinnedWhileTheProcessRuns() throws Exception {
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), "http://127.0.0.1:9");
        BlobCacheDirectory directory = new BlobCacheDirectory(config.cacheDir());
        Path started = tempDir.resolve("started");
        PartitionAssignPayload assignment = assignment(directory, Map.of("fixture.info", started.toString()), List.of(),
                List.of(), unit(WaitingFixture.class, "waitForRelease"));
        List<String> runner = assignment.runner().all().stream().map(ArtifactRef::sha256).toList();
        var usableBytes = new AtomicLong(Long.MAX_VALUE);
        try (WorkerFileCache cache = WorkerFileCache.open(config.cacheDir(), true, 1L, path -> usableBytes.get(), Clock.systemUTC());
             CoordinatorBlobClient blobs = new CoordinatorBlobClient(config, cache)) {
            var running = CompletableFuture.supplyAsync(() -> execute(new ForkedPartitionRunner(config, cache, blobs), assignment,
                    new CancellationSignal(), e -> { }));
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (!Files.exists(started) && !running.isDone() && System.nanoTime() < deadline) {
                    Thread.sleep(20);
                }
                assertThat(started).as("the test process runs").exists();
                usableBytes.set(0);
                cache.evictAfterPartition();
                assertThat(runner).allSatisfy(digest -> assertThat(directory.resolveBlobPath(digest)).exists());
            } finally {
                Files.createFile(tempDir.resolve("release"));
            }
            var result = running.get(30, TimeUnit.SECONDS);
            assertThat(result.success()).as(result.errorMessage()).isTrue();

            cache.evictAfterPartition();
            assertThat(runner).as("free again after the run")
                    .allSatisfy(digest -> assertThat(directory.resolveBlobPath(digest)).doesNotExist());
        }
    }

    @Test
    void unsupportedContractFailsBeforeAnyDownload() throws Exception {
        try (StubCoordinator coordinator = new StubCoordinator(201)) {
            DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), coordinator.url());
            var runner = SuppliedRunner.create().bundle();
            var partition = SuppliedRunner.partition("p", "s1", 1, runner.libraries(), Map.of(), List.of());
            Map<String, Object> message = new LinkedHashMap<>(DistributionJson.fromJson(DistributionJson.toJson(
                    SuppliedRunner.assign(partition, new RunnerBundle(2, runner.artifacts(), runner.libraries()))),
                    new TypeReference<Map<String, Object>>() { }));
            // A later contract may describe the work in another way. That must not hide the reason.
            message.put("workUnits", List.of(Map.of("key", List.of("class", "method"))));

            var result = new ForkedPartitionRunner(config).execute(WorkerAssignment.from(message), new CancellationSignal(),
                    e -> { }, new WorkerAttemptTiming());

            assertThat(result.success()).isFalse();
            assertThat(result.errorMessage()).isEqualTo(RunnerContract.mismatch(2, RunnerContract.SUPPORTED));
            assertThat(coordinator.requests).hasValue(0);
        }
    }

    @Test
    void assignmentWithoutRunnerFailsClearly() throws Exception {
        try (StubCoordinator coordinator = new StubCoordinator(201)) {
            DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), coordinator.url());

            var result = execute(new ForkedPartitionRunner(config), SuppliedRunner.assign(plainAssignment(config), null),
                    new CancellationSignal(), e -> { });

            assertThat(result.success()).isFalse();
            assertThat(result.errorMessage()).isEqualTo("The assignment names no test runner. Upgrade the coordinator.");
            assertThat(coordinator.requests).hasValue(0);
        }
    }

    @Test
    void unknownEventFieldsAndLongTextReachTheCoordinator() throws Exception {
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), "http://127.0.0.1:9");
        String event = SuppliedRunner.eventOfALaterRunner("p-later", "s1");
        var runner = SuppliedRunner.sending(tempDir.resolve("runner"), RunnerContract.EVENT + event, RunnerContract.EVENT + event,
                "RESULT {\"success\":true,\"futureField\":1}");
        var assignment = SuppliedRunner.received(SuppliedRunner.assign(
                SuppliedRunner.partition("p-later", "s1", 1, List.of(), Map.of(), List.of()),
                runner.seed(new BlobCacheDirectory(config.cacheDir()))));
        List<TestEventMessage> single = new CopyOnWriteArrayList<>();
        List<TestEventMessage> batched = new CopyOnWriteArrayList<>();
        ForkedPartitionRunner.BatchSink batches = batched::addAll;

        for (Consumer<TestEventMessage> sink : List.<Consumer<TestEventMessage>>of(single::add, batches)) {
            var result = new ForkedPartitionRunner(config).execute(assignment, new CancellationSignal(), sink, new WorkerAttemptTiming());
            assertThat(result.success()).as(result.errorMessage()).isTrue();
        }

        assertThat(single).extracting(message -> DistributionJson.toJson(message.fields())).containsExactly(event, event);
        assertThat(batched).extracting(message -> DistributionJson.toJson(message.fields())).containsExactly(event, event);
    }

    @Test
    void eventOfAnotherAttemptFailsThePartition() throws Exception {
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), "http://127.0.0.1:9");
        var runner = SuppliedRunner.sending(tempDir.resolve("runner"),
                "EVENT {\"partitionId\":\"p-1\",\"sessionId\":\"s1\",\"attempt\":2,\"status\":\"PASSED\"}", "RESULT {\"success\":true}");
        var assignment = SuppliedRunner.assign(SuppliedRunner.partition("p-1", "s1", 1, List.of(), Map.of(), List.of()),
                runner.seed(new BlobCacheDirectory(config.cacheDir())));
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();

        var result = execute(new ForkedPartitionRunner(config), assignment, new CancellationSignal(), events::add);

        assertThat(result.success()).isFalse();
        assertThat(result.errorMessage()).contains("malformed message: Unrelated partition result");
        assertThat(events).isEmpty();
    }

    private static PartitionAssignPayload plainAssignment(DistributionWorkerConfig config) throws Exception {
        return assignment(new BlobCacheDirectory(config.cacheDir()), Map.of(), List.of(), List.of(), unit(PlainFixture.class, "passes"));
    }

    private static String removeFromCache(DistributionWorkerConfig config, ArtifactRef file) throws IOException {
        Files.delete(new BlobCacheDirectory(config.cacheDir()).resolveBlobPath(file.sha256()));
        return file.sha256();
    }

    @Test
    void uploadsOneLogBlobPerBatch() throws Exception {
        try (StubCoordinator coordinator = new StubCoordinator(201)) {
            DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), coordinator.url());
            BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());
            Path info = tempDir.resolve("log-info.txt");
            PartitionAssignPayload partition = assignment(cache, Map.of("fixture.info", info.toString()), List.of(),
                    List.of(), unit(LogFixture.class, "printA"), unit(LogFixture.class, "printB"));
            List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();

            PartitionExecutionResult result = execute(new ForkedPartitionRunner(config),
                    partition, new CancellationSignal(), events::add);

            assertThat(result.success()).as(result.errorMessage()).isTrue();
            assertThat(result.outputCapture()).isEqualTo(TestOutputState.CAPTURED);
            assertThat(coordinator.puts).as("one log blob per batch").hasSize(1);
            StubCoordinator.Put put = coordinator.puts.getFirst();
            String sha = ClasspathPackager.sha256Hex(put.body());
            assertThat(put.path()).isEqualTo("/api/v1/sessions/" + partition.sessionId() + "/test-log-blobs/" + sha);
            assertThat(put.authorization()).isNull();
            assertThat(result.testLogs()).isEqualTo(new ArtifactRef("test-logs.gz", sha, ArtifactKind.REGULAR_FILE,
                    put.body().length));

            Path blob = Files.write(tempDir.resolve("uploaded.gz"), put.body());
            try (TestLogReader reader = TestLogReader.index(blob, Files.createDirectories(tempDir.resolve("spool")))) {
                assertThat(reader.test(uniqueId(events, "printA()")).orElseThrow().text(false)).contains("hello-A")
                        .doesNotContain("hello-B");
                assertThat(reader.test(uniqueId(events, "printB()")).orElseThrow().text(false)).contains("hello-B")
                        .doesNotContain("hello-A");
            }
            Path partitionRoot = Path.of(Files.readString(info).trim()).getParent();
            assertThat(partitionRoot.resolve("logs/test-output.gz")).as("local log deleted").doesNotExist();
        }
    }

    @Test
    void failedTestEventCarriesTrimmedOutput() throws Exception {
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), "http://127.0.0.1:9");
        BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();

        PartitionExecutionResult result = execute(new ForkedPartitionRunner(config),
                assignment(cache, Map.of(), List.of(), List.of(), unit(FailingOutputFixture.class, "failsWithContext"),
                        unit(FailingOutputFixture.class, "errors")),
                new CancellationSignal(), events::add);

        assertThat(result.success()).as(result.errorMessage()).isTrue();
        WorkerTestEventPayload assertion = finishedEvent(events, "failsWithContext()");
        assertThat(assertion.status()).isEqualTo(TestOutcomeStatus.FAILED);
        assertThat(assertion.failureKind()).isEqualTo(TestFailureKind.ASSERTION);
        assertThat(assertion.output().state()).isEqualTo(TestOutputState.CAPTURED);
        assertThat(assertion.output().chunks()).extracting(OutputChunk::text).anySatisfy(text ->
                assertThat(text).contains("boom-context"));
        WorkerTestEventPayload error = finishedEvent(events, "errors()");
        assertThat(error.status()).isEqualTo(TestOutcomeStatus.FAILED);
        assertThat(error.failureKind()).isEqualTo(TestFailureKind.ERROR);
        assertThat(error.output()).isNotNull();
        assertThat(events).filteredOn(e -> e.status() != TestOutcomeStatus.FAILED)
                .allSatisfy(e -> assertThat(e.output()).isNull());
    }

    @Test
    void failedTestOutputIncludesWhatTheTestLoggedThroughALoggingFramework() throws Exception {
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), "http://127.0.0.1:9");
        BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        // A console appender keeps the System.out it saw when logging started, so capture must be installed first.
        List<Class<?>> log4j = List.of(Class.forName("org.apache.logging.log4j.LogManager"),
                Class.forName("org.apache.logging.log4j.core.LoggerContext"),
                Class.forName("org.apache.logging.slf4j.SLF4JServiceProvider"));

        PartitionExecutionResult result = execute(new ForkedPartitionRunner(config),
                assignment(cache, Map.of(), log4j, unit(LoggingFixture.class, "logsAndFails")),
                new CancellationSignal(), events::add);

        assertThat(result.success()).as(result.errorMessage()).isTrue();
        WorkerTestEventPayload failed = finishedEvent(events, "logsAndFails()");
        assertThat(failed.status()).isEqualTo(TestOutcomeStatus.FAILED);
        assertThat(failed.output().state()).isEqualTo(TestOutputState.CAPTURED);
        assertThat(failed.output().chunks()).extracting(OutputChunk::text).anySatisfy(text ->
                assertThat(text).contains("logged-through-slf4j"));
    }

    @Test
    void uploadsNoLogToACoordinatorThatDoesNotAcceptOutput() throws Exception {
        try (StubCoordinator coordinator = new StubCoordinator(201)) {
            DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), coordinator.url());
            BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());
            Path info = tempDir.resolve("log-info.txt");

            PartitionExecutionResult result = execute(new ForkedPartitionRunner(config, () -> false),
                    assignment(cache, Map.of("fixture.info", info.toString()), List.of(), List.of(),
                            unit(LogFixture.class, "printA")),
                    new CancellationSignal(), e -> { });

            assertThat(result.success()).as(result.errorMessage()).isTrue();
            assertThat(coordinator.puts).as("no PUT to an older coordinator").isEmpty();
            assertThat(result.testLogs()).isNull();
            assertThat(result.outputCapture()).isEqualTo(TestOutputState.CAPTURED);
            Path partitionRoot = Path.of(Files.readString(info).trim()).getParent();
            assertThat(partitionRoot.resolve("logs/test-output.gz")).as("local log deleted").doesNotExist();
        }
    }

    @Test
    void uploadFailureCompletesWithoutLogs() throws Exception {
        try (StubCoordinator coordinator = new StubCoordinator(500)) {
            DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), coordinator.url());
            BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());

            PartitionExecutionResult result = execute(new ForkedPartitionRunner(config),
                    assignment(cache, Map.of(), List.of(), List.of(), unit(LogFixture.class, "printA")),
                    new CancellationSignal(), e -> { });

            assertThat(coordinator.puts).as("upload attempted").hasSize(1);
            assertThat(result.success()).as(result.errorMessage()).isTrue();
            assertThat(result.errorMessage()).isNull();
            assertThat(result.testLogs()).isNull();
        }
    }

    @Test
    void uploadsPartialLogAfterCrash() throws Exception {
        try (StubCoordinator coordinator = new StubCoordinator(201)) {
            DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), coordinator.url());
            BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());
            List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();

            PartitionExecutionResult result = execute(new ForkedPartitionRunner(config),
                    assignment(cache, Map.of(), List.of(), List.of(), unit(HaltingFixture.class, "a_printsBeforeCrash"),
                            unit(HaltingFixture.class, "b_halts")),
                    new CancellationSignal(), events::add);

            assertThat(result.success()).isFalse();
            assertThat(result.errorMessage()).contains("exited with code 1")
                    .as("captured stdout does not reach the child's stdout pipe").doesNotContain("before-crash");
            assertThat(coordinator.puts).as("partial log uploaded").hasSize(1);
            assertThat(result.testLogs()).isNotNull();
            Path blob = Files.write(tempDir.resolve("partial.gz"), coordinator.puts.getFirst().body());
            try (TestLogReader reader = TestLogReader.index(blob, Files.createDirectories(tempDir.resolve("spool")))) {
                assertThat(reader.test(uniqueId(events, "a_printsBeforeCrash()")).orElseThrow().text(false))
                        .contains("before-crash");
            }
        }
    }

    @Test
    void noUploadWhenCrashedChildPrintedNothing() throws Exception {
        try (StubCoordinator coordinator = new StubCoordinator(201)) {
            DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), coordinator.url());
            BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());

            // Without this, SLF4J warns about its missing provider, and a slow child lives long enough to log that.
            PartitionExecutionResult result = execute(new ForkedPartitionRunner(config),
                    assignment(cache, Map.of("slf4j.internal.verbosity", "ERROR"), List.of(), List.of(),
                            unit(SilentHaltFixture.class, "halts")),
                    new CancellationSignal(), e -> { });

            assertThat(result.success()).isFalse();
            assertThat(result.errorMessage()).contains("exited with code 1");
            assertThat(coordinator.puts).as("no header-only log uploaded").isEmpty();
            assertThat(result.testLogs()).isNull();
        }
    }

    @Test
    void noLogWhenCaptureNone() throws Exception {
        try (StubCoordinator coordinator = new StubCoordinator(201)) {
            DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), coordinator.url());
            BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());
            List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();

            PartitionExecutionResult result = execute(new ForkedPartitionRunner(config),
                    assignment(cache, Map.of(DistributionSettings.OUTPUT_CAPTURE_PROPERTY, "NONE"), List.of(), List.of(),
                            unit(LogFixture.class, "printA"), unit(FailingOutputFixture.class, "failsWithContext")),
                    new CancellationSignal(), events::add);

            assertThat(result.success()).as(result.errorMessage()).isTrue();
            assertThat(coordinator.puts).isEmpty();
            assertThat(result.testLogs()).isNull();
            assertThat(result.outputCapture()).isEqualTo(TestOutputState.DISABLED);
            WorkerTestEventPayload failed = finishedEvent(events, "failsWithContext()");
            assertThat(failed.output()).isEqualTo(org.citrusframework.distribution.model.FailureOutput.of(TestOutputState.DISABLED));
            assertThat(failed.failureKind()).isEqualTo(TestFailureKind.ASSERTION);
        }
    }

    @Test
    void aFailedTestWhoseExceptionCannotDescribeItselfIsReported() throws Exception {
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), "http://127.0.0.1:9");
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();

        PartitionExecutionResult result = execute(new ForkedPartitionRunner(config),
                assignment(new BlobCacheDirectory(config.cacheDir()), Map.of(), List.of(), List.of(),
                        unit(BrokenExceptionFixture.class, "message")), new CancellationSignal(), events::add);

        assertThat(finished(events)).singleElement().satisfies(event -> {
            assertThat(event.testName()).isEqualTo("message()");
            assertThat(event.status()).isEqualTo(TestOutcomeStatus.FAILED);
            assertThat(event.stackTrace()).contains(BrokenExceptionFixture.class.getName());
        });
        assertThat(result.success()).as(result.errorMessage()).isTrue();
    }

    @Test
    void aStartedTestWithoutAnEndFailsThePartition() throws Exception {
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), "http://127.0.0.1:9");

        PartitionExecutionResult result = execute(new ForkedPartitionRunner(config),
                assignment(new BlobCacheDirectory(config.cacheDir()), Map.of(), List.of(), List.of(),
                        unit(BrokenExceptionFixture.class, "cause")), new CancellationSignal(), event -> { });

        assertThat(result.success()).isFalse();
        assertThat(result.errorMessage()).contains("outcome", BrokenExceptionFixture.class.getName(), "cause()");
    }

    @Test
    void shouldReportCrashDiagnosticsWhenChildCallsSystemExit() throws Exception {
        DistributionWorkerConfig config = workerConfig(tempDir.resolve("worker-cache"), "http://127.0.0.1:9");
        BlobCacheDirectory cache = new BlobCacheDirectory(config.cacheDir());

        PartitionExecutionResult result = execute(new ForkedPartitionRunner(config),
                assignment(cache, Map.of(), List.of(), List.of("target/docs"), unit(CrashingFixture.class, "exitAbruptly")),
                new CancellationSignal(), e -> { });

        assertThat(result.success()).isFalse();
        assertThat(result.errorMessage()).contains("42").contains("FATAL BOOM");
        assertThat(result.outputArtifacts()).isEmpty();
    }

    @Test
    void shouldNotSwitchOffTheModulesLauncherInterceptorsInForkedPartitions() {
        assertThat(ForkedPartitionRunner.CHILD_SYSTEM_PROPERTIES)
                .noneMatch(property -> property.startsWith("-Djunit.platform.launcher.interceptors.enabled"));
    }

    @Test
    void shouldQuoteArgfileClasspathAndRejectLineBreaks() {
        assertThat(ForkedPartitionRunner.argfileClasspathLine(List.of(Path.of("/a b/#1"), Path.of("/c\\d/\"e\""))))
                .isEqualTo("-cp \"/a b/#1" + File.pathSeparator + "/c\\\\d/\\\"e\\\"\"");
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        ForkedPartitionRunner.argfileClasspathLine(List.of(Path.of("/a\nb"))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static DistributionWorkerConfig workerConfig(Path cacheDir, String coordinatorUrl) {
        return DistributionWorkerConfig.builder()
                .workerId("forked-" + UUID.randomUUID().toString().substring(0, 6))
                .cacheDir(cacheDir)
                .coordinatorUrl(coordinatorUrl)
                .forkJvmArgs(List.of("-Xmx256m"))
                .build();
    }

    /**
     * Builds an assignment whose files (test classes, the JUnit Jupiter jars and the test runner) are already in the
     * worker cache.
     */
    static PartitionAssignPayload assignment(BlobCacheDirectory cache, Map<String, String> props,
                                                     List<WorkspaceFileSet> inputs, List<String> outputs,
                                                     WorkUnitSpec... units) throws Exception {
        return assignment(cache, props, inputs, outputs, List.of(), units);
    }

    /** A partition whose classpath also holds the code sources of {@code extraAnchors}. */
    private static PartitionAssignPayload assignment(BlobCacheDirectory cache, Map<String, String> props,
                                                     List<Class<?>> extraAnchors, WorkUnitSpec... units)
            throws Exception {
        return assignment(cache, props, List.of(), List.of(), extraAnchors, units);
    }

    private static PartitionAssignPayload assignment(BlobCacheDirectory cache, Map<String, String> props,
                                                     List<WorkspaceFileSet> inputs, List<String> outputs,
                                                     List<Class<?>> extraAnchors, WorkUnitSpec... units)
            throws Exception {
        return assignmentOf(cache, props, inputs, outputs, moduleClasspath(extraAnchors), SuppliedRunner.create(), units);
    }

    /** The test classes, JUnit Jupiter and the code sources of {@code extraAnchors}. */
    private static List<Path> moduleClasspath(List<Class<?>> extraAnchors) throws Exception {
        List<Class<?>> anchors = new ArrayList<>(List.of(ForkedPartitionRunnerTest.class, Test.class,
                Class.forName("org.junit.jupiter.engine.JupiterTestEngine")));
        anchors.addAll(extraAnchors);
        List<Path> locations = new ArrayList<>();
        for (Class<?> anchor : anchors) {
            locations.add(Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI()));
        }
        return locations;
    }

    private static PartitionAssignPayload assignmentOf(BlobCacheDirectory cache, Map<String, String> props,
                                                       List<WorkspaceFileSet> inputs, List<String> outputs,
                                                       List<Path> locations, SuppliedRunner runner, WorkUnitSpec... units) throws Exception {
        List<ArtifactRef> classpath = new ArrayList<>();
        for (Path location : locations) {
            ClasspathPackager.PackagedArtifact packaged = ClasspathPackager.packagePath(location);
            if (packaged.sourceFile() != null) {
                cache.putFromFile(packaged.ref().sha256(), packaged.sourceFile());
            } else {
                cache.put(packaged.ref().sha256(), packaged.bytes());
            }
            classpath.add(packaged.ref());
        }
        return new PartitionAssignPayload("p-" + UUID.randomUUID(), "s1", 1, classpath, props, List.of(units),
                inputs, outputs, "", null, runner.seed(cache));
    }

    static WorkUnitSpec unit(Class<?> fixture, String method) {
        return new WorkUnitSpec(fixture.getName() + "#" + method, fixture.getName(), method, null, Map.of(), 0L);
    }

    private static List<WorkerTestEventPayload> finished(List<WorkerTestEventPayload> events) {
        return events.stream().filter(e -> e.status() != TestOutcomeStatus.STARTED).toList();
    }

    private static WorkerTestEventPayload finishedEvent(List<WorkerTestEventPayload> events, String testName) {
        return finished(events).stream().filter(e -> testName.equals(e.testName())).findFirst().orElseThrow();
    }

    private static String uniqueId(List<WorkerTestEventPayload> events, String testName) {
        return finishedEvent(events, testName).uniqueId();
    }

    /** Minimal coordinator that records PUT requests, answers them with a fixed status and serves blobs. */
    private static final class StubCoordinator implements AutoCloseable {
        record Put(String path, String authorization, byte[] body) {
        }

        private final HttpServer server;
        final List<Put> puts = new CopyOnWriteArrayList<>();
        final AtomicInteger requests = new AtomicInteger();
        final List<String> blobGets = new CopyOnWriteArrayList<>();
        private final Map<String, byte[]> blobs = new ConcurrentHashMap<>();
        private final Map<String, Integer> corrupt = new ConcurrentHashMap<>();

        StubCoordinator(int status) throws IOException {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/", exchange -> {
                requests.incrementAndGet();
                byte[] body = exchange.getRequestBody().readAllBytes();
                if ("PUT".equals(exchange.getRequestMethod())) {
                    puts.add(new Put(exchange.getRequestURI().getPath(),
                            exchange.getRequestHeaders().getFirst("Authorization"), body));
                    exchange.sendResponseHeaders(status, -1);
                } else if (exchange.getRequestURI().getPath().equals("/api/v1/cache/missing")) {
                    var request = DistributionJson.fromJson(new String(body, StandardCharsets.UTF_8),
                            org.citrusframework.distribution.model.MissingDigestsRequest.class);
                    byte[] response = DistributionJson.toJson(Map.of("missing", request.digests())).getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                } else {
                    String path = exchange.getRequestURI().getPath();
                    String digest = path.substring(path.lastIndexOf('/') + 1);
                    blobGets.add(digest);
                    byte[] blob = blobs.get(digest);
                    if (blob == null) {
                        exchange.sendResponseHeaders(404, -1);
                    } else {
                        byte[] response = corrupt.merge(digest, -1, Integer::sum) >= 0 ? new byte[] {1} : blob;
                        exchange.sendResponseHeaders(200, response.length);
                        exchange.getResponseBody().write(response);
                    }
                }
                exchange.close();
            });
            server.start();
        }

        void serve(List<ClasspathPackager.PackagedArtifact> files) {
            files.forEach(file -> blobs.put(file.ref().sha256(), file.bytes()));
        }

        /** Answers the next {@code times} requests for {@code digest} with other bytes. */
        void corrupt(String digest, int times) {
            corrupt.put(digest, times);
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
