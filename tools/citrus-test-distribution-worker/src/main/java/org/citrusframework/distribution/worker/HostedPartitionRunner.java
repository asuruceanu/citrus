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
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.citrusframework.distribution.cache.ClasspathPackager;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.*;
import org.citrusframework.distribution.scheduler.CapabilityMatcher;
import org.citrusframework.distribution.worker.IsolatedPartitionRunner.PartitionExecutionResult;
import org.junit.platform.engine.CancellationToken;

/** Trusted supervisor side of a file exchange with one credential-free, network-isolated test container. */
class HostedPartitionRunner implements PartitionRunner {
    private final Path exchange;
    private final String image;
    private final PartitionBlobs blobs;
    private final WorkerFileCache cache;
    private final Path dockerArchive;
    private volatile boolean quarantined;

    HostedPartitionRunner(Path exchange, String image, WorkerFileCache cache, PartitionBlobs blobs) {
        this(exchange, image, cache, blobs, null);
    }

    HostedPartitionRunner(Path exchange, String image, WorkerFileCache cache, PartitionBlobs blobs, Path dockerArchive) {
        this.dockerArchive = dockerArchive;
        if (image == null || !image.matches("ghcr\\.io/[a-z0-9_-]+/ctd-worker@sha256:[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Hosted partition execution requires a pinned worker image");
        }
        this.exchange = exchange.toAbsolutePath().normalize();
        this.image = image;
        this.blobs = blobs;
        this.cache = cache;
    }

    static List<String> command(String name, String image, Path input, Path output) {
        return command(name, image, input, output, null);
    }

    static List<String> command(String name, String image, Path input, Path output, String daemon) {
        var command = new ArrayList<>(List.of("docker", "run", "--rm", "--pull=never", "--name", name));
        if (daemon == null) {
            command.add("--network=none");
        } else {
            command.addAll(List.of("--network=container:" + daemon, "--env", "DOCKER_HOST=tcp://127.0.0.1:2375",
                    "--env", "TESTCONTAINERS_HOST_OVERRIDE=127.0.0.1",
                    "--env", "TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock"));
        }
        command.addAll(List.of(
                "--user=10002:10002", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                "--read-only", "--pids-limit=512", "--memory=4g", "--log-driver=none",
                "--tmpfs", "/tmp:rw,exec,nosuid,nodev,size=3g,mode=1777", "--workdir=/tmp",
                "--env", "HOME=/tmp", "--mount", "type=bind,src=" + input + ",dst=/inputs,readonly",
                "--mount", "type=bind,src=" + output + ",dst=/outputs", "--entrypoint=java", image, "-cp",
                "/opt/citrus/worker/citrus-test-distribution-worker.jar:/opt/citrus/worker/lib/*",
                HostedPartitionRunner.class.getName()));
        return List.copyOf(command);
    }

    Process startExecutor(String name, Path input, Path output) throws IOException {
        return startExecutor(command(name, image, input, output));
    }

    private Process startExecutor(List<String> command) throws IOException {
        return new ProcessBuilder(command)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }

    @Override
    public PartitionExecutionResult execute(PartitionAssignPayload assignment, CancellationToken cancel,
                                            Consumer<WorkerTestEventPayload> sink, WorkerAttemptTiming timing) {
        if (quarantined) return new PartitionExecutionResult(false, "Hosted slot is awaiting runner teardown");
        String name = "ctd-partition-" + UUID.randomUUID();
        Path root = null;
        Process process = null;
        HostedDockerDaemon daemon = null;
        try {
            timing.inputs.beginPreparation();
            root = Files.createDirectory(exchange.resolve(name),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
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
            try (var events = new HostedEventStream(output.resolve("events.jsonl"), assignment, sink)) {
                boolean needsDocker = assignment.workUnits().stream()
                        .anyMatch(unit -> CapabilityMatcher.matchesRequirement("docker", unit.requiredCapabilities().get("docker"), "true"));
                if (needsDocker) {
                    if (dockerArchive == null) return new PartitionExecutionResult(false, "Hosted worker has no isolated Docker runtime");
                    daemon = HostedDockerDaemon.start(name + "-docker", dockerArchive, cancel, this::cleanContainer);
                }
                timing.inputs.finishPreparation();
                timing.hostedFinished(null);
                long launchStart = System.nanoTime();
                process = daemon == null ? startExecutor(name, input, output)
                        : startExecutor(command(name, image, input, output, daemon.name()));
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
                    System.getLogger(HostedPartitionRunner.class.getName()).log(System.Logger.Level.WARNING,
                            "Could not upload test log for partition " + assignment.partitionId());
                    return result.withTestOutput(null, result.outputCapture());
                }
            }
            return result;
        } catch (HostedDockerDaemon.StartFailure e) {
            return new PartitionExecutionResult(false, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new PartitionExecutionResult(false, "Hosted partition interrupted");
        } catch (Exception e) {
            return new PartitionExecutionResult(false, "Hosted partition failed: " + e.getClass().getSimpleName());
        } finally {
            if (process != null && (process.isAlive() || process.exitValue() != 0)) {
                process.destroyForcibly();
                cleanContainer(name);
            }
            if (daemon != null) daemon.close();
            if (root != null && quarantined) {
                deferCleanup(root);
            } else if (root != null) {
                try (var paths = Files.walk(root)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
                } catch (IOException e) {
                    System.getLogger(HostedPartitionRunner.class.getName()).log(System.Logger.Level.WARNING, "Could not remove partition exchange");
                }
            }
        }
    }

    boolean isQuarantined() {
        return quarantined;
    }

    private void cleanContainer(String name) {
        if (!tryRemove(name)) {
            quarantined = true;
            System.getLogger(HostedPartitionRunner.class.getName()).log(System.Logger.Level.WARNING,
                    "Retiring hosted slot after unconfirmed removal of " + name);
        }
    }

    // A separate process in the trusted supervisor can outlive this slot while its sibling finishes.
    void deferCleanup(Path root) {
        try {
            new ProcessBuilder("/usr/local/bin/citrus-partition-cleanup", root.toString()).inheritIO().start();
        } catch (IOException unavailable) {
            System.getLogger(HostedPartitionRunner.class.getName()).log(System.Logger.Level.WARNING,
                    "Could not launch deferred cleanup for " + root.getFileName() + ". Hosted VM teardown will reclaim it");
        }
    }

    boolean tryRemove(String name) {
        return removeContainer(name);
    }

    static boolean removeContainer(String name) {
        Process removal = null;
        try {
            removal = new ProcessBuilder("docker", "rm", "-fv", name)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            return removal.waitFor(5, TimeUnit.SECONDS) && removal.exitValue() == 0;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException unavailable) {
            return false;
        } finally {
            if (removal != null && removal.isAlive()) removal.destroyForcibly();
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
        var config = DistributionWorkerConfig.builder().cacheDir(Path.of("/tmp/ctd-cache")).build();
        try (var cache = WorkerFileCache.open(config.cacheDir(), false, 0);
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
