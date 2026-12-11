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
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.security.SecureRandom;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.citrusframework.distribution.cache.ClasspathPackager;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.*;
import org.citrusframework.distribution.worker.IsolatedPartitionRunner.PartitionExecutionResult;
import org.junit.platform.engine.CancellationToken;

/**
 * Trusted supervisor side of a file exchange with one credential-free test container, limited by the pool's
 * {@link TestSandbox}. With Docker on, the container reaches the worker's test Docker through the private network and
 * shares one fresh working directory with it; the test Docker is cleaned after every partition.
 */
class HostedPartitionRunner implements PartitionRunner {
    /** Free space below which the test Docker's images are removed before a Docker-on partition starts. */
    static final long MIN_FREE_DISK_MB = 2048;

    private static final System.Logger LOG = System.getLogger(HostedPartitionRunner.class.getName());
    private static final String TEST_DOCKER_HOST = "tcp://" + HostedSandbox.TEST_DOCKER_ALIAS + ":"
            + HostedSandbox.TEST_DOCKER_PORT;
    /**
     * Longest temp directory of a forked test JVM below a partition directory, {@code /ctd-work/<n>/tmp/cdtmp-<id>}. A
     * Unix socket path is limited to 108 bytes with its terminating NUL, so a socket created there keeps 42 bytes for
     * its own name.
     */
    static final int MAX_FORK_TEMP_PATH = 64;
    /** The executor's cache, on its private {@code /tmp}. */
    private static final Path EXECUTOR_CACHE = Path.of("/tmp/ctd-cache");
    private static final Pattern NOT_IN_DOCKER_NAME = Pattern.compile("[^A-Za-z0-9_.-]");
    /** Keeps {@code /ctd-work/<prefix>-<16 hex>/tmp/cdtmp-<13 hex>} within {@link #MAX_FORK_TEMP_PATH}. */
    private static final int MAX_WORK_FOLDER_PREFIX = 12;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Path exchange;
    private final String image;
    private final PartitionBlobs blobs;
    private final WorkerFileCache cache;
    private final HostedSandbox sandbox;
    private final Supplier<OptionalLong> freeDiskBytes;

    HostedPartitionRunner(Path exchange, String image, WorkerFileCache cache, PartitionBlobs blobs, HostedSandbox sandbox) {
        this(exchange, image, cache, blobs, sandbox, null);
    }

    /**
     * {@code freeDiskBytes} measures the free space for test images, empty when unknown; {@code null} asks the test
     * Docker ({@link HostedSandbox#freeDiskBytes()}).
     */
    HostedPartitionRunner(Path exchange, String image, WorkerFileCache cache, PartitionBlobs blobs, HostedSandbox sandbox,
                          Supplier<OptionalLong> freeDiskBytes) {
        if (image == null || !image.matches("ghcr\\.io/[a-z0-9_-]+/ctd-worker@sha256:[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Hosted partition execution requires a pinned worker image");
        }
        this.exchange = exchange.toAbsolutePath().normalize();
        this.image = image;
        this.blobs = blobs;
        this.cache = cache;
        this.sandbox = Objects.requireNonNull(sandbox, "sandbox");
        this.freeDiskBytes = freeDiskBytes != null ? freeDiskBytes : this.sandbox::freeDiskBytes;
    }

    /**
     * The executor command. {@code network} is the worker's private network, {@code null} when tests get no network.
     * {@code work} is the partition's directory below the test Docker's work root, {@code null} unless Docker is on.
     * Whatever the settings, the executor runs as an unprivileged user without capabilities on a read-only root and
     * never sees the runner's Docker socket or the worker bootstrap.
     */
    static List<String> command(String name, String image, Path input, Path output, TestSandbox settings,
                                String network, Path work) {
        if (TestSandbox.NETWORK_NONE.equals(settings.network()) != (network == null)) {
            throw new IllegalArgumentException("The executor network must match the test sandbox network");
        }
        if (settings.dockerEnabled() != (work != null)) {
            throw new IllegalArgumentException("A partition work directory is required exactly when Docker is on");
        }
        String shared = work == null ? null : HostedSandbox.WORK_ROOT + "/" + work.getFileName();
        List<String> command = new ArrayList<>(List.of("docker", "run", "--rm", "--pull=never", "--name", name,
                "--network=" + (network == null ? "none" : network),
                "--user=10002:10002", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                "--read-only", "--pids-limit=" + settings.pidsLimit(), "--memory=" + size(settings.memoryMb()),
                "--log-driver=none", "--tmpfs", "/tmp:rw,exec,nosuid,nodev,size=" + size(settings.tmpMb()) + ",mode=1777",
                "--workdir=" + (shared == null ? "/tmp" : shared), "--env", "HOME=/tmp"));
        if (shared != null) {
            // Testcontainers bind mounts below the shared directory resolve alike in the test Docker.
            command.addAll(List.of("--env", "DOCKER_HOST=" + TEST_DOCKER_HOST,
                    "--env", "TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=" + HostedSandbox.DAEMON_SOCKET,
                    "--env", "TMPDIR=" + shared + "/tmp",
                    "--env", "JAVA_TOOL_OPTIONS=-Djava.io.tmpdir=" + shared + "/tmp"));
        }
        command.addAll(List.of("--mount", "type=bind,src=" + mountSource(input) + ",dst=/inputs,readonly",
                "--mount", "type=bind,src=" + mountSource(output) + ",dst=/outputs"));
        if (shared != null) {
            command.addAll(List.of("--mount", "type=bind,src=" + mountSource(work) + ",dst=" + shared));
        }
        command.addAll(List.of("--entrypoint=java", image, "-cp",
                "/opt/citrus/worker/citrus-test-distribution-worker.jar:/opt/citrus/worker/lib/*",
                HostedPartitionRunner.class.getName()));
        return List.copyOf(command);
    }

    /** Megabytes as a Docker size; whole gibibytes keep the {@code g} unit, so default limits read as before. */
    private static String size(int megabytes) {
        return megabytes % 1024 == 0 ? megabytes / 1024 + "g" : megabytes + "m";
    }

    /** A comma would end the mount source and start another mount option. */
    private static String mountSource(Path path) {
        String source = path.toString();
        if (source.indexOf(',') >= 0) {
            throw new IllegalArgumentException("Mount source must not contain a comma: " + source);
        }
        return source;
    }

    /**
     * A fresh, unpredictable directory name for one attempt: the start of the partition ID in Docker name characters,
     * then 64 random bits. Short, so socket paths in the forked JVM's temp directory stay within their limit.
     */
    static String workFolderName(String partitionId) {
        String prefix = NOT_IN_DOCKER_NAME.matcher(partitionId == null ? "" : partitionId).replaceAll("-")
                .replaceFirst("^[^A-Za-z0-9]+", "");
        if (prefix.length() > MAX_WORK_FOLDER_PREFIX) {
            prefix = prefix.substring(0, MAX_WORK_FOLDER_PREFIX);
        }
        return (prefix.isEmpty() ? "partition" : prefix) + "-" + HexFormat.of().toHexDigits(RANDOM.nextLong());
    }

    Process startExecutor(String name, Path input, Path output, Path work) throws IOException {
        return new ProcessBuilder(command(name, image, input, output, sandbox.settings(), sandbox.network(), work))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }

    /**
     * Runs the partition. With Docker on, every attempt ends with a health check of the test Docker, after its cleanup:
     * test failures, and even a completed run, may be caused by a test Docker that stopped.
     *
     * @throws HostedSandbox.Unavailable if the test Docker no longer passes its health check; no result is reported, so
     *                                   the coordinator retries the partition on another worker
     */
    @Override
    public PartitionExecutionResult execute(PartitionAssignPayload assignment, CancellationToken cancel,
                                            Consumer<WorkerTestEventPayload> sink, WorkerAttemptTiming timing) {
        boolean docker = sandbox.settings().dockerEnabled();
        PartitionExecutionResult result = attempt(assignment, cancel, sink, timing, docker);
        if (docker && !shuttingDown() && !sandbox.testDockerHealthy() && !shuttingDown()) {
            throw new HostedSandbox.Unavailable("Test Docker unavailable");
        }
        return result;
    }

    /** An interrupted worker is shutting down, which says nothing about the test Docker, also during the check. */
    private static boolean shuttingDown() {
        return Thread.currentThread().isInterrupted();
    }

    private PartitionExecutionResult attempt(PartitionAssignPayload assignment, CancellationToken cancel,
                                             Consumer<WorkerTestEventPayload> sink, WorkerAttemptTiming timing,
                                             boolean docker) {
        String name = "ctd-partition-" + UUID.randomUUID();
        Path root = null;
        Path work = null;
        Process process = null;
        try {
            timing.inputs.beginPreparation();
            if (docker) {
                PartitionExecutionResult full = reserveDiskForTestImages();
                if (full != null) {
                    return full;
                }
            }
            root = Files.createTempDirectory(exchange, "partition-");
            Path input = Files.createDirectory(root.resolve("inputs"));
            Path output = Files.createDirectory(root.resolve("outputs"));
            Files.setPosixFilePermissions(input, PosixFilePermissions.fromString("rwxr-xr-x"));
            Files.setPosixFilePermissions(output, PosixFilePermissions.fromString("rwxrwxrwx"));
            var artifacts = Stream.concat(assignment.classpathArtifacts().stream(),
                    assignment.inputArtifacts().stream().map(WorkspaceFileSet::artifact)).toList();
            for (var artifact : artifacts) {
                String digest = artifact.sha256();
                if (!digest.matches("[0-9a-f]{64}")) throw new IOException("Invalid artifact digest");
                Path destination = input.resolve(digest);
                if (!Files.exists(destination)) {
                    Files.copy(blobs.ensureCached(artifact, timing.inputs), destination);
                    Files.setPosixFilePermissions(destination, PosixFilePermissions.fromString("r--r--r--"));
                }
            }
            Files.setPosixFilePermissions(Files.writeString(input.resolve("assignment.json"), DistributionJson.toJson(assignment)),
                    PosixFilePermissions.fromString("r--r--r--"));
            Files.createFile(input.resolve("measure-startup"));
            if (docker) {
                work = sandbox.createPartitionWorkDir(workFolderName(assignment.partitionId()));
            }
            try (var events = new HostedEventStream(output.resolve("events.jsonl"), assignment, sink)) {
                timing.inputs.finishPreparation();
                timing.hostedFinished(null);
                long launchStart = System.nanoTime();
                process = startExecutor(name, input, output, work);
                boolean startupAcknowledged = false;
                while (process.isAlive()) {
                    if (cancel.isCancellationRequested()) throw new IOException("Partition cancelled");
                    if (!startupAcknowledged && Files.isRegularFile(output.resolve("executor-ready"), LinkOption.NOFOLLOW_LINKS)) {
                        timing.hostedReady(launchStart);
                        Files.createFile(input.resolve("startup-recorded"));
                        startupAcknowledged = true;
                    }
                    // Older images omit the startup handshake but use the same event file.
                    events.drain(false);
                    process.waitFor(startupAcknowledged ? 50 : 10, TimeUnit.MILLISECONDS);
                }
                events.drain(true);
            }
            if (process.exitValue() != 0) throw new IOException("Isolated executor exited with status " + process.exitValue());
            timing.hostedFinished(readTiming(output));
            var result = DistributionJson.fromJson(Files.readString(regular(output, "result.json", 4L << 20)), PartitionExecutionResult.class);
            for (var file : result.outputArtifacts()) {
                if (!assignment.outputPaths().contains(file.relativePath())) throw new IOException("Undeclared partition output");
                Path data = exportedBlob(output, file.artifact());
                var temp = cache.newDownloadTempFile();
                try {
                    Files.copy(data, temp, StandardCopyOption.REPLACE_EXISTING);
                    cache.promoteDownload(file.artifact().sha256(), temp);
                } finally {
                    Files.deleteIfExists(temp);
                }
            }
            blobs.uploadMissing(result.outputArtifacts().stream().map(o -> o.artifact().sha256()).toList());
            if (result.testLogs() != null) {
                Path log = exportedBlob(output, result.testLogs());
                try {
                    var logs = blobs.uploadTestLog(assignment.sessionId(), log);
                    return result.withTestOutput(logs, result.outputCapture());
                } catch (IOException uploadFailure) {
                    LOG.log(System.Logger.Level.WARNING,
                            "Could not upload test log for partition " + assignment.partitionId());
                    return result.withTestOutput(null, result.outputCapture());
                }
            }
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new PartitionExecutionResult(false, "Hosted partition interrupted");
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING, "Hosted partition " + assignment.partitionId() + " failed: " + e.getMessage());
            return new PartitionExecutionResult(false, "Hosted partition failed: " + e.getClass().getSimpleName());
        } finally {
            if (process != null && (process.isAlive() || process.exitValue() != 0)) {
                process.destroyForcibly().onExit().join();
                removeExecutor(name);
            }
            if (docker) {
                // Only after the executor is gone: nothing may start new test containers or write the directory.
                quietly("clean the test Docker", sandbox::cleanBetweenPartitions);
                Path created = work;
                if (created != null) {
                    quietly("remove " + created, () -> sandbox.removePartitionWorkDir(created));
                }
            }
            if (root != null) {
                try (var paths = Files.walk(root)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
                } catch (IOException e) {
                    LOG.log(System.Logger.Level.WARNING, "Could not remove partition exchange");
                }
            }
        }
    }

    /**
     * Keeps the test Docker's images within the runner's disk: below {@link #MIN_FREE_DISK_MB} they are removed. Unknown
     * free space neither prunes nor refuses the partition.
     *
     * @return the failure of this partition when the disk stays below the limit, otherwise {@code null}
     */
    private PartitionExecutionResult reserveDiskForTestImages() {
        OptionalLong free = freeDiskBytes.get();
        if (free.isEmpty() || free.getAsLong() >> 20 >= MIN_FREE_DISK_MB) {
            return null;
        }
        sandbox.pruneImages();
        free = freeDiskBytes.get();
        if (free.isEmpty() || free.getAsLong() >> 20 >= MIN_FREE_DISK_MB) {
            return null;
        }
        return new PartitionExecutionResult(false, "Runner disk nearly full (" + (free.getAsLong() >> 20) + " MB free "
                + "after removing test images); the runner cannot hold this partition's test images");
    }

    /** Runs a cleanup step even when the thread is interrupted, then restores the interrupt. Failures are logged. */
    private static void quietly(String action, Runnable step) {
        boolean interrupted = Thread.interrupted();
        try {
            step.run();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Could not " + action + ": " + e.getMessage());
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** Keeps the slot occupied until the engine acknowledges removal (also succeeds for an absent container). */
    void removeExecutor(String name) {
        boolean interrupted = Thread.interrupted();
        try {
            while (true) {
                Process removal = null;
                try {
                    removal = new ProcessBuilder("docker", "rm", "-f", name)
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                    if (removal.waitFor(10, TimeUnit.SECONDS) && removal.exitValue() == 0) return;
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (IOException unavailable) {
                    // Retry when the engine or CLI becomes available again.
                } finally {
                    if (removal != null && removal.isAlive()) removal.destroyForcibly().onExit().join();
                }
                LOG.log(System.Logger.Level.WARNING,
                        "Could not confirm removal of " + name + ", retrying");
                try {
                    TimeUnit.SECONDS.sleep(5);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    static void publishTiming(Path output, PartitionTiming timing) {
        // The result is published before this optional write. A stalled mount must not hold the worker slot.
        Thread writer = Thread.ofVirtual().start(() -> {
            try {
                Files.writeString(output.resolve("timing.json"), DistributionJson.toJson(timing),
                        java.nio.file.StandardOpenOption.CREATE_NEW);
            } catch (IOException | RuntimeException ignored) {
                // A missing timing report is supported by the supervisor.
            }
        });
        try {
            writer.join(java.time.Duration.ofMillis(100));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    // Older workload images omit this optional file. A damaged timing report must not discard test results.
    static PartitionTiming readTiming(Path output) {
        try {
            if (Files.exists(output.resolve("timing.json"), LinkOption.NOFOLLOW_LINKS)) {
                return DistributionJson.fromJson(Files.readString(regular(output, "timing.json", 4096)),
                        PartitionTiming.class);
            }
        } catch (IOException | RuntimeException e) {
            System.getLogger(HostedPartitionRunner.class.getName()).log(System.Logger.Level.WARNING,
                    "Ignoring invalid partition timing report");
        }
        return null;
    }

    private static Path regular(Path directory, String name, long limit) throws IOException {
        Path file = directory.resolve(name);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > limit) throw new IOException("Invalid partition output");
        return file;
    }

    private static Path exportedBlob(Path output, ArtifactRef ref) throws IOException {
        if (!ref.sha256().matches("[0-9a-f]{64}")) throw new IOException("Invalid output digest");
        Path data = regular(output, ref.sha256(), 1L << 30);
        if (Files.size(data) != ref.sizeBytes() || !ref.sha256().equals(ClasspathPackager.sha256Hex(data))) {
            throw new IOException("Output digest mismatch");
        }
        return data;
    }

    /**
     * The executor's worker settings. With Docker on, {@code TMPDIR} is the partition directory's {@code tmp}, shared
     * with the test Docker; forked test JVMs then keep their temp files there, so bind mounts of them resolve.
     */
    static DistributionWorkerConfig executorConfig(Path cacheDir, String tmpdir) {
        var builder = DistributionWorkerConfig.builder().cacheDir(cacheDir);
        if (tmpdir != null && !tmpdir.isBlank()) {
            builder.forkTempDir(Path.of(tmpdir));
        }
        return builder.build();
    }

    /** The executor's cache, whose forked partitions get their temp directories in the configured place. */
    static WorkerFileCache openExecutorCache(DistributionWorkerConfig config) {
        return WorkerFileCache.open(config.cacheDir(), false, 0, config.forkTempDir());
    }

    /** Inside the disposable workload container. Its cache and forked JVM are private to this attempt. */
    public static void main(String[] args) throws Exception {
        Path input = Path.of("/inputs");
        Path output = Path.of("/outputs");
        if (Files.exists(input.resolve("measure-startup"))) {
            Files.createFile(output.resolve("executor-ready"));
            long waitStart = System.nanoTime();
            while (!Files.exists(input.resolve("startup-recorded"))) {
                if (System.nanoTime() - waitStart > TimeUnit.MINUTES.toNanos(1)) {
                    throw new IOException("Supervisor did not acknowledge executor startup");
                }
                TimeUnit.MILLISECONDS.sleep(5);
            }
        }
        var assignment = DistributionJson.fromJson(Files.readString(input.resolve("assignment.json")), PartitionAssignPayload.class);
        var config = executorConfig(EXECUTOR_CACHE, System.getenv("TMPDIR"));
        try (var cache = openExecutorCache(config);
             var events = Files.newBufferedWriter(output.resolve("events.jsonl"))) {
            PartitionBlobs files = new PartitionBlobs() {
                public Path ensureCached(ArtifactRef artifact, WorkerInputMetrics metrics) throws IOException {
                    Path existing = cache.verifyOrInvalidate(artifact.sha256());
                    if (existing != null) return existing;
                    Path temp = cache.newDownloadTempFile();
                    try {
                        Files.copy(exportedBlob(input, artifact), temp, StandardCopyOption.REPLACE_EXISTING);
                        return cache.promoteDownload(artifact.sha256(), temp);
                    } finally {
                        Files.deleteIfExists(temp);
                    }
                }
                public void uploadMissing(List<String> digests) throws IOException {
                    for (String digest : digests) Files.copy(cache.verifyOrInvalidate(digest), output.resolve(digest),
                            StandardCopyOption.REPLACE_EXISTING);
                }
                public ArtifactRef uploadTestLog(String session, Path file) throws IOException {
                    String digest = ClasspathPackager.sha256Hex(file);
                    Files.copy(file, output.resolve(digest), StandardCopyOption.REPLACE_EXISTING);
                    return new ArtifactRef("test-logs.gz", digest, ArtifactKind.REGULAR_FILE, Files.size(file));
                }
            };
            var executor = new ForkedPartitionRunner(config, cache, files);
            var timing = new WorkerAttemptTiming();
            var result = executor.execute(assignment, CancellationToken.disabled(), event -> {
                try {
                    events.write(DistributionJson.toJson(event));
                    events.newLine();
                    events.flush();
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }, timing);
            Files.writeString(output.resolve("result.json"), DistributionJson.toJson(result));
            events.flush();
            publishTiming(output, timing.snapshot());
        }
    }
}
