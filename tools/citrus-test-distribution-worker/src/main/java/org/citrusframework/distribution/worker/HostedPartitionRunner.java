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
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.citrusframework.distribution.cache.ClasspathPackager;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.JacocoAgent;
import org.citrusframework.distribution.config.TransferRetry;
import org.citrusframework.distribution.model.*;

import tools.jackson.core.type.TypeReference;

/**
 * Trusted supervisor side of a file exchange with one credential-free test container, the executor. The executor is
 * locked down whatever its {@link ExecutorOptions}: they only attach it to what the worker's launcher provides (a
 * network, environment variables, a shared work folder) and size it.
 */
class HostedPartitionRunner implements PartitionRunner, AutoCloseable {
    private static final System.Logger LOG = System.getLogger(HostedPartitionRunner.class.getName());
    private static final String COVERAGE_PROBLEM_FILE = "coverage-problem.txt";
    private static final int MAX_COVERAGE_PROBLEM_LENGTH = 1_000;
    /** The executor's cache, on its private {@code /tmp}. */
    private static final Path EXECUTOR_CACHE = Path.of("/tmp/ctd-cache");
    /** Partition folders are shared with whatever the launcher attached, whose users may differ from the executor's. */
    private static final Set<PosixFilePermission> SHARED_FOLDER = PosixFilePermissions.fromString("rwxrwxrwx");
    private static final Set<PosixFilePermission> PRIVATE_FOLDER = PosixFilePermissions.fromString("rwxr-xr-x");
    /**
     * How long an executor spends emptying its partition folder before it exits. The supervisor waits for the exit to
     * read the result, so a stalled shared file system must not hold it longer; the supervisor's own background
     * removal takes whatever is left.
     */
    static final Duration EXECUTOR_CLEANUP_GRACE = Duration.ofSeconds(20);
    /** Deeper partition folders are left in place rather than risk the supervisor's stack. */
    private static final int MAX_REMOVAL_DEPTH = 256;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Path exchange;
    private final String image;
    private final PartitionBlobs blobs;
    private final WorkerFileCache cache;
    private final ExecutorOptions options;
    private final PartitionWorkCleanup cleanup;

    HostedPartitionRunner(Path exchange, String image, WorkerFileCache cache, PartitionBlobs blobs,
                          ExecutorOptions options) {
        this(exchange, image, cache, blobs, options, HostedPartitionRunner::removePartitionWork,
                PartitionWorkCleanup.REMOVAL_DEADLINE);
    }

    /**
     * @param removal         removes one partition work folder, on the cleanup thread
     * @param removalDeadline time after which a removal is abandoned
     */
    HostedPartitionRunner(Path exchange, String image, WorkerFileCache cache, PartitionBlobs blobs,
                          ExecutorOptions options, Consumer<Path> removal, Duration removalDeadline) {
        if (image == null || !image.matches("ghcr\\.io/[a-z0-9_-]+/ctd-worker@sha256:[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Hosted partition execution requires a pinned worker image");
        }
        this.exchange = exchange.toAbsolutePath().normalize();
        this.image = image;
        this.blobs = blobs;
        this.cache = cache;
        this.options = Objects.requireNonNull(options, "options");
        this.cleanup = new PartitionWorkCleanup(removal, removalDeadline);
    }

    /**
     * The executor command. {@code partitionWork} is the partition's folder directly below the options' work
     * directory, mounted at the identical path; {@code null} without a work directory. Whatever the options, the
     * executor runs as an unprivileged user without capabilities on a read-only root and never sees the runner's
     * Docker socket or the worker bootstrap.
     *
     * @throws IllegalArgumentException if {@code partitionWork} does not match the options' work directory
     */
    static List<String> command(String name, String image, Path input, Path output, ExecutorOptions options,
                                Path partitionWork) {
        if (options.workDir() == null ? partitionWork != null
                : partitionWork == null || !options.workDir().equals(partitionWork.getParent())) {
            throw new IllegalArgumentException("A partition work folder is required exactly below the executor's "
                    + "work directory");
        }
        String work = partitionWork == null ? null : mountSource(partitionWork);
        List<String> command = new ArrayList<>(List.of("docker", "run", "--rm", "--pull=never", "--name", name,
                "--network=" + (options.network() == null ? "none" : options.network()),
                "--user=10002:10002", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                "--read-only", "--pids-limit=" + options.pidsLimit(), "--memory=" + size(options.memoryMb()),
                "--log-driver=none", "--tmpfs", "/tmp:rw,exec,nosuid,nodev,size=" + size(options.tmpMb()) + ",mode=1777",
                "--workdir=" + (work == null ? "/tmp" : work), "--env", "HOME=/tmp"));
        if (work != null) {
            // Forked test JVMs keep their temp files in the shared folder, so paths handed to the launcher's services
            // resolve there too.
            command.addAll(List.of("--env", "TMPDIR=" + work + "/tmp"));
        }
        options.environment().forEach((variable, value) -> command.addAll(List.of("--env", variable + "=" + value)));
        command.addAll(List.of("--mount", "type=bind,src=" + mountSource(input) + ",dst=/inputs,readonly",
                "--mount", "type=bind,src=" + mountSource(output) + ",dst=/outputs"));
        if (work != null) {
            command.addAll(List.of("--mount", "type=bind,src=" + work + ",dst=" + work));
        }
        command.addAll(List.of("--entrypoint=java", image, "-cp",
                "/opt/citrus/worker/citrus-test-distribution-worker.jar:/opt/citrus/worker/lib/*"));
        if (work != null) {
            // One argument of its own, so a work folder with a space stays one path; JAVA_TOOL_OPTIONS would split it.
            command.add("-Djava.io.tmpdir=" + work + "/tmp");
        }
        command.add(HostedPartitionRunner.class.getName());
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
     * Creates a fresh, unpredictable folder for one partition directly below {@code workDir}, with a {@code tmp} folder
     * inside; both end up writable for everyone, since the executor and whatever the launcher attached use them.
     */
    static Path createPartitionWork(Path workDir) throws IOException {
        return createPartitionWork(workDir, folder -> { });
    }

    /**
     * Creates the partition folder. {@code tmp} is created and shared while only this process can write the folder, so
     * nothing can stand in for it; the folder itself is widened last. Modes are set without following links.
     *
     * @param beforeSharing called with the folder right before it is widened
     */
    static Path createPartitionWork(Path workDir, Consumer<Path> beforeSharing) throws IOException {
        while (true) {
            Path folder = workDir.resolve(HexFormat.of().toHexDigits(RANDOM.nextLong()));
            try {
                Files.createDirectory(folder, PosixFilePermissions.asFileAttribute(PRIVATE_FOLDER));
            } catch (FileAlreadyExistsException taken) {
                continue;
            }
            try {
                shareWithoutFollowingLinks(Files.createDirectory(folder.resolve("tmp")));
                beforeSharing.accept(folder);
                shareWithoutFollowingLinks(folder);
                return folder;
            } catch (IOException | RuntimeException failure) {
                removePartitionWork(folder);
                throw failure;
            }
        }
    }

    /**
     * Makes a folder writable for everyone; a link is refused, never followed. Linux refuses to change a link's mode
     * without following it; the explicit check covers JDKs on other platforms that follow it anyway.
     */
    static void shareWithoutFollowingLinks(Path folder) throws IOException {
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileSystemException(folder.toString(), null, "Not a directory; refusing to share it");
        }
        Files.getFileAttributeView(folder, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                .setPermissions(SHARED_FOLDER);
    }

    /**
     * Removes a partition folder after its executor is gone. Others may still write the folder, so where the platform
     * offers a {@link SecureDirectoryStream} its entries are deleted depth-first relative to open directories, never
     * following links; elsewhere only the folder itself is deleted, which succeeds once the executor emptied it.
     * Whatever is left is logged once; it never changes the partition's result.
     */
    static void removePartitionWork(Path folder) {
        List<String> left = new ArrayList<>();
        Path name = folder.getFileName();
        try (DirectoryStream<Path> parent = Files.newDirectoryStream(folder.getParent())) {
            if (parent instanceof SecureDirectoryStream<Path> secure) {
                emptySecurely(secure, name, folder, 0, left);
                try {
                    secure.deleteDirectory(name);
                } catch (IOException failure) {
                    leave(left, folder, failure);
                }
            } else {
                Files.delete(folder);
            }
        } catch (IOException failure) {
            leave(left, folder, failure);
        }
        if (!left.isEmpty()) {
            LOG.log(System.Logger.Level.WARNING, "Could not remove partition work folder " + folder + " completely; "
                    + left.size() + " entries left, first: " + left.getFirst());
        }
    }

    /**
     * Deletes the entries of directory {@code name}, opened relative to {@code parent} without following links, and
     * of its subdirectories depth-first. An entry swapped for a link is deleted as the link or left, never followed.
     */
    private static void emptySecurely(SecureDirectoryStream<Path> parent, Path name, Path shown, int depth,
                                      List<String> left) {
        if (depth >= MAX_REMOVAL_DEPTH) {
            left.add(shown + " (nested too deeply)");
            return;
        }
        try (SecureDirectoryStream<Path> directory = parent.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
            List<Path> entries = new ArrayList<>();
            directory.forEach(entry -> entries.add(entry.getFileName()));
            for (Path entry : entries) {
                try {
                    boolean isDirectory = directory.getFileAttributeView(entry, BasicFileAttributeView.class,
                            LinkOption.NOFOLLOW_LINKS).readAttributes().isDirectory();
                    if (isDirectory) {
                        emptySecurely(directory, entry, shown.resolve(entry), depth + 1, left);
                        directory.deleteDirectory(entry);
                    } else {
                        directory.deleteFile(entry);
                    }
                } catch (IOException failure) {
                    leave(left, shown.resolve(entry), failure);
                }
            }
        } catch (IOException failure) {
            leave(left, shown, failure);
        } catch (DirectoryIteratorException failure) {
            leave(left, shown, failure.getCause());
        }
    }

    /** Records an entry that could not be deleted; one that vanished meanwhile counts as removed. */
    private static void leave(List<String> left, Path path, IOException failure) {
        if (!(failure instanceof NoSuchFileException)) {
            left.add(path + " (" + failure.getClass().getSimpleName() + ")");
        }
    }

    /**
     * Executor side: empties its partition folder, bottom-up without following links, before the executor exits. The
     * supervisor cannot delete what the executor's user created, so this leaves it only the folder itself and files of
     * other users, such as those of the launcher's services. Best effort: whatever cannot be deleted stays.
     */
    static void emptyPartitionWork(Path folder) {
        deleteEntries(folder);
    }

    /**
     * Runs {@code emptying} of the executor's partition {@code folder} on a daemon thread and waits at most
     * {@code grace} for it, so the executor exits on time even when the shared file system stalls. An unfinished
     * emptying is logged and left to the supervisor's background removal; the daemon thread never keeps the executor
     * alive.
     *
     * @return whether the emptying finished within {@code grace}
     */
    static boolean emptyPartitionWork(Path folder, Runnable emptying, Duration grace) {
        Thread worker = Thread.ofPlatform().daemon().name("ctd-executor-work-cleanup").start(emptying);
        boolean finished;
        try {
            finished = worker.join(grace);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finished = false;
        }
        if (!finished) {
            LOG.log(System.Logger.Level.WARNING, "Could not empty partition work folder " + folder + " within "
                    + grace.toMillis() + " ms; leaving the rest to the worker");
        }
        return finished;
    }

    /**
     * The executor's partition folder: the parent of {@code TMPDIR}, which the supervisor sets to the folder's
     * {@code tmp} only when it mounts a work folder; {@code null} without one.
     */
    static Path executorPartitionWork(String tmpdir) {
        if (tmpdir == null || tmpdir.isBlank()) {
            return null;
        }
        Path tmp = Path.of(tmpdir);
        return tmp.isAbsolute() && tmp.equals(tmp.normalize()) && tmp.getNameCount() > 1
                && tmp.getFileName().toString().equals("tmp") ? tmp.getParent() : null;
    }

    /** Deletes {@code folder}'s entries bottom-up without following links; failures are skipped. */
    private static void deleteEntries(Path folder) {
        try {
            Files.walkFileTree(folder, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                    deleteQuietly(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException failure) {
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path directory, IOException failure) {
                    if (!directory.equals(folder)) {
                        deleteQuietly(directory);
                    }
                    return FileVisitResult.CONTINUE;
                }

                private void deleteQuietly(Path path) {
                    try {
                        Files.delete(path);
                    } catch (IOException ignored) {
                        // Best effort: what is left belongs to someone else or is removed by the supervisor.
                    }
                }
            });
        } catch (IOException ignored) {
            // Best effort, as above.
        }
    }

    Process startExecutor(String name, Path input, Path output, Path partitionWork) throws IOException {
        return new ProcessBuilder(command(name, image, input, output, options, partitionWork))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }

    @Override
    public PartitionExecutionResult execute(WorkerAssignment work, CancellationSignal cancel,
                                            Consumer<TestEventMessage> sink, WorkerAttemptTiming timing) {
        PartitionAssignPayload assignment = work.payload();
        String runnerProblem = work.runnerProblem().orElse(null);
        if (runnerProblem != null) {
            return new PartitionExecutionResult(false, runnerProblem);
        }
        String name = "ctd-partition-" + UUID.randomUUID();
        Path root = null;
        Path partitionWork = null;
        Process process = null;
        try {
            timing.inputs.beginPreparation();
            root = Files.createTempDirectory(exchange, "partition-");
            Path input = Files.createDirectory(root.resolve("inputs"));
            Path output = Files.createDirectory(root.resolve("outputs"));
            Files.setPosixFilePermissions(input, PosixFilePermissions.fromString("rwxr-xr-x"));
            Files.setPosixFilePermissions(output, PosixFilePermissions.fromString("rwxrwxrwx"));
            var artifacts = Stream.concat(assignment.classpathArtifacts().stream(),
                    assignment.inputArtifacts().stream().map(WorkspaceFileSet::artifact)).toList();
            // The runner first: a file that is also on the test classpath must fail with the runner's message.
            for (var file : assignment.runner().all()) {
                try {
                    copyInput(file, input, timing.inputs);
                } catch (UnusableBlobException e) {
                    // The build can act on this one: it sent the file.
                    LOG.log(System.Logger.Level.WARNING, "Hosted partition " + assignment.partitionId() + " failed: " + e.getMessage());
                    return new PartitionExecutionResult(false, e.getMessage());
                }
            }
            for (var artifact : artifacts) {
                copyInput(artifact, input, timing.inputs);
            }
            Files.setPosixFilePermissions(Files.writeString(input.resolve("assignment.json"), DistributionJson.toJson(work.toMessage())),
                    PosixFilePermissions.fromString("r--r--r--"));
            Files.createFile(input.resolve("measure-startup"));
            if (options.workDir() != null) {
                partitionWork = createPartitionWork(options.workDir());
            }
            try (var events = new HostedEventStream(output.resolve("events.jsonl"), assignment, sink)) {
                timing.inputs.finishPreparation();
                timing.hostedFinished(null);
                long launchStart = System.nanoTime();
                process = startExecutor(name, input, output, partitionWork);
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
            boolean measured = assignment.systemProperties() != null
                    && assignment.systemProperties().containsKey(JacocoAgent.OPTIONS_PROPERTY);
            if (measured && result.success()
                    && result.outputArtifacts().stream().noneMatch(file -> JacocoAgent.DATA_PATH.equals(file.relativePath()))) {
                LOG.log(System.Logger.Level.WARNING, "The executor returned no coverage data for partition "
                        + assignment.partitionId() + ": " + readCoverageProblem(output));
            }
            List<WorkspaceFileSet> outputs = new ArrayList<>();
            for (var file : result.outputArtifacts()) {
                if (measured && JacocoAgent.DATA_PATH.equals(file.relativePath())) {
                    try {
                        Path data = exportedBlob(output, file.artifact());
                        outputs.add(new WorkspaceFileSet(file.relativePath(), TransferRetry.retry(() ->
                                blobs.uploadRunBlob(assignment.sessionId(), PartitionBlobs.COVERAGE_NAME, data))));
                    } catch (IOException uploadFailure) {
                        // The build warns that its coverage is too low.
                        LOG.log(System.Logger.Level.WARNING,
                                "Could not upload coverage data for partition " + assignment.partitionId() + ": " + uploadFailure.getMessage());
                    }
                    continue;
                }
                if (!assignment.outputPaths().contains(file.relativePath())) throw new IOException("Undeclared partition output");
                Path data = exportedBlob(output, file.artifact());
                var temp = cache.newDownloadTempFile();
                try {
                    Files.copy(data, temp, StandardCopyOption.REPLACE_EXISTING);
                    cache.promoteDownload(file.artifact().sha256(), temp);
                } finally {
                    Files.deleteIfExists(temp);
                }
                outputs.add(file);
            }
            blobs.uploadMissing(outputs.stream().filter(o -> assignment.outputPaths().contains(o.relativePath()))
                    .map(o -> o.artifact().sha256()).toList());
            result = new PartitionExecutionResult(result.success(), result.errorMessage(), outputs, result.inputPreparation(),
                    result.testLogs(), result.outputCapture());
            if (result.testLogs() != null) {
                Path log = exportedBlob(output, result.testLogs());
                try {
                    var logs = blobs.uploadRunBlob(assignment.sessionId(), PartitionBlobs.TEST_LOG_NAME, log);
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
            if (partitionWork != null) {
                // Only after the executor is gone; in the background, since others sharing the folder may block it.
                cleanup.submit(partitionWork);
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

    /** Copies the verified file to where the executor reads it. */
    private void copyInput(ArtifactRef artifact, Path input, WorkerInputMetrics metrics) throws IOException, InterruptedException {
        String digest = artifact.sha256();
        if (!digest.matches("[0-9a-f]{64}")) throw new IOException("Invalid artifact digest");
        Path destination = input.resolve(digest);
        if (!Files.exists(destination)) {
            Files.copy(blobs.ensureCached(artifact, metrics), destination);
            Files.setPosixFilePermissions(destination, PosixFilePermissions.fromString("r--r--r--"));
        }
    }

    /** Gives pending partition work removals a short grace; whatever still runs is left to its daemon thread. */
    @Override
    public void close() {
        cleanup.close();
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

    /** Tells the supervisor why there is no coverage data: the executor's own output is discarded. */
    static void writeCoverageProblem(Path output, String reason) {
        try {
            Files.writeString(output.resolve(COVERAGE_PROBLEM_FILE),
                    reason.substring(0, Math.min(reason.length(), MAX_COVERAGE_PROBLEM_LENGTH)));
        } catch (IOException e) {
            // The supervisor then says that there is no reason. Missing coverage never fails the partition.
            LOG.log(System.Logger.Level.DEBUG, "Could not report the coverage problem", e);
        }
    }

    /** The executor's reason, on one line: tests can write to the same directory, so the text is not trusted. */
    private static String readCoverageProblem(Path output) {
        try {
            // Up to four bytes per character in UTF-8.
            return Files.readString(regular(output, COVERAGE_PROBLEM_FILE, 4L * MAX_COVERAGE_PROBLEM_LENGTH))
                    .replaceAll("[\\p{C}\\p{Zl}\\p{Zp}]+", " ");
        } catch (IOException e) {
            return "the executor did not report why";
        }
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
     * The executor's worker settings. With a partition work folder, {@code TMPDIR} is that folder's {@code tmp}; forked
     * test JVMs then keep their temp files in the folder the executor shares with what the launcher attached.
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
        var assignment = WorkerAssignment.from(DistributionJson.fromJson(Files.readString(input.resolve("assignment.json")),
                new TypeReference<Map<String, Object>>() {}));
        String tmpdir = System.getenv("TMPDIR");
        var config = executorConfig(EXECUTOR_CACHE, tmpdir);
        try {
            execute(input, output, assignment, config);
        } finally {
            // After the result and outputs are written to /outputs; the forked test JVM is gone by now.
            Path partitionWork = executorPartitionWork(tmpdir);
            if (partitionWork != null) {
                emptyPartitionWork(partitionWork, () -> emptyPartitionWork(partitionWork), EXECUTOR_CLEANUP_GRACE);
            }
        }
    }

    /** Runs the assignment in a forked JVM and writes its events, result and timing to {@code output}. */
    private static void execute(Path input, Path output, WorkerAssignment assignment,
                                DistributionWorkerConfig config) throws IOException {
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
                public ArtifactRef uploadRunBlob(String session, String name, Path file) throws IOException {
                    String digest = ClasspathPackager.sha256Hex(file);
                    Files.copy(file, output.resolve(digest), StandardCopyOption.REPLACE_EXISTING);
                    return new ArtifactRef(name, digest, ArtifactKind.REGULAR_FILE, Files.size(file));
                }
                public void coverageMissing(String reason) {
                    writeCoverageProblem(output, reason);
                }
            };
            var executor = new ForkedPartitionRunner(config, cache, files);
            var timing = new WorkerAttemptTiming();
            var result = executor.execute(assignment, new CancellationSignal(), event -> {
                try {
                    events.write(DistributionJson.toJson(event.fields()));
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
