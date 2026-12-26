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

package org.citrusframework.distribution.junit;

import java.io.BufferedOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.citrusframework.distribution.cache.ClasspathPackager;
import org.citrusframework.distribution.config.JacocoAgent;
import org.citrusframework.distribution.model.ArtifactKind;
import org.citrusframework.distribution.model.ArtifactRef;

/**
 * Code coverage of the tests that run on workers, for a build whose test JVM runs the JaCoCo agent.
 * <p>
 * Workers run the same agent. Their execution data is merged and appended to the file the build's own agent writes, so
 * reports, coverage rules and external quality gates read one file, as after a local run. The build's agent appends the
 * coverage of the tests that ran in this JVM when the JVM exits.
 * <p>
 * Missing data never fails the tests: it can only make coverage look lower than it is, and a warning says so.
 */
final class WorkerCoverage {

    private static final System.Logger LOG = System.getLogger(WorkerCoverage.class.getName());
    private static final Duration LOCK_TIMEOUT = Duration.ofSeconds(30);
    private static final long LOCK_RETRY_MS = 10;
    private static final String TEST_ENGINE = "org/junit/platform/engine/TestEngine.class";
    /** Added in JUnit Platform 6. */
    private static final String CANCELLATION_TOKEN = "org/junit/platform/engine/CancellationToken.class";

    private final JacocoAgent agent;
    private final Path destination;
    private final JacocoExecutionData merged = new JacocoExecutionData();

    private WorkerCoverage(JacocoAgent agent) {
        this.agent = agent;
        // Relative paths start at the JVM's working directory, for the agent as well as here.
        this.destination = Path.of(agent.options().getOrDefault("destfile", "jacoco.exec")).toAbsolutePath();
    }

    /**
     * Coverage to collect for a test JVM started with {@code jvmArguments}, if it measures any into a shared file.
     *
     * @param testClasspath loads the module's tests
     */
    static Optional<WorkerCoverage> of(List<String> jvmArguments, ClassLoader testClasspath) {
        Optional<JacocoAgent> agent = JacocoAgent.find(jvmArguments);
        if (agent.isEmpty()) {
            return Optional.empty();
        }
        String output = agent.get().options().getOrDefault("output", "file");
        if (!"file".equals(output)) {
            LOG.log(System.Logger.Level.WARNING, "Code coverage of tests on workers is not collected: "
                    + "the JaCoCo agent uses output={0}, only output=file is supported", output);
            return Optional.empty();
        }
        if (!Boolean.parseBoolean(agent.get().options().getOrDefault("append", "true"))) {
            LOG.log(System.Logger.Level.WARNING, "Code coverage of tests on workers is not collected: "
                    + "with append=false the JaCoCo agent of this JVM would overwrite it. Remove append=false from the JaCoCo configuration");
            return Optional.empty();
        }
        if (testClasspath.getResource(TEST_ENGINE) != null && testClasspath.getResource(CANCELLATION_TOKEN) == null) {
            // Only a forked partition can run the agent, and forks need JUnit Platform 6. The tests still run without it.
            LOG.log(System.Logger.Level.WARNING, "Code coverage of tests on workers is not collected: "
                    + "it needs JUnit Platform 6 or newer on the module's test classpath");
            return Optional.empty();
        }
        return Optional.of(new WorkerCoverage(agent.get()));
    }

    /** What to measure, for the workers. */
    String options() {
        return agent.forwardedOptions();
    }

    /** The build's agent, to be placed into the workspace of every partition. */
    ClasspathPackager.PackagedArtifact agentJar() throws IOException {
        ArtifactRef file = new ArtifactRef(agent.jar().getFileName().toString(), ClasspathPackager.sha256Hex(agent.jar()),
                ArtifactKind.REGULAR_FILE, Files.size(agent.jar()));
        return new ClasspathPackager.PackagedArtifact(file, agent.jar(), null);
    }

    /** Adds the execution data of one partition. */
    void add(String partitionId, Path executionData) {
        try (InputStream input = Files.newInputStream(executionData)) {
            merged.merge(JacocoExecutionData.read(input));
        } catch (IOException e) {
            missing(partitionId, e.getMessage() == null ? "the file is cut off" : e.getMessage());
        }
    }

    void missing(String partitionId, String reason) {
        LOG.log(System.Logger.Level.WARNING, "Reported code coverage will be too low: no coverage from partition {0} ({1})",
                partitionId, reason);
    }

    /** Appends the merged data to the build's file, or leaves that file as it was. */
    void write() {
        write(LOCK_TIMEOUT);
    }

    void write(Duration lockTimeout) {
        if (merged.isEmpty()) {
            return;
        }
        try {
            Files.createDirectories(destination.getParent());
            append(lockTimeout);
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Reported code coverage will be too low: could not add the coverage from workers to "
                    + destination, e);
        }
    }

    private void append(Duration lockTimeout) throws IOException {
        // Not written through the channel: an interrupt would close it half way, and the file could not be repaired.
        try (var file = new RandomAccessFile(destination.toFile(), "rw");
             // JaCoCo agents take the same lock, so forks of one module can write to one file.
             FileLock ignored = lock(file.getChannel(), lockTimeout)) {
            long end = file.length();
            file.seek(end);
            try {
                merged.write(new BufferedOutputStream(new FileOutputStream(file.getFD())));
            } catch (IOException | RuntimeException e) {
                // A cut-off block would make the whole file unreadable.
                file.setLength(end);
                throw e;
            }
        }
    }

    /** Waits for other processes, and for this JVM's own agent or another launcher, which the file lock refuses instead. */
    private static FileLock lock(FileChannel channel, Duration timeout) throws IOException {
        long start = System.nanoTime();
        while (true) {
            try {
                return channel.lock();
            } catch (OverlappingFileLockException e) {
                if (System.nanoTime() - start >= timeout.toNanos()) {
                    throw new IOException("the file is still locked in this JVM after " + timeout, e);
                }
            }
            try {
                Thread.sleep(LOCK_RETRY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted while waiting for the file lock");
            }
        }
    }
}
