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
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import javax.tools.ToolProvider;

import org.citrusframework.distribution.cache.BlobCacheDirectory;
import org.citrusframework.distribution.cache.ClasspathPackager;
import org.citrusframework.distribution.cache.ClasspathPackager.PackagedArtifact;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.ProtocolVersion;
import org.citrusframework.distribution.config.RunnerContract;
import org.citrusframework.distribution.model.ArtifactRef;
import org.citrusframework.distribution.model.PartitionAssignPayload;
import org.citrusframework.distribution.model.RunnerBundle;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerTestEventPayload;

import tools.jackson.core.type.TypeReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Sends partitions to a worker with a test runner, as a build does. The runner's files come from this test process. */
final class SuppliedRunner {

    /** The libraries that every module lacks here. JUnit is apart, because some tests bring an older one. */
    private static final List<String> LIBRARIES = List.of(
            "tools.jackson.databind.ObjectMapper",
            "tools.jackson.core.JsonParser",
            "com.fasterxml.jackson.annotation.JsonProperty",
            "org.opentest4j.TestAbortedException",
            "org.slf4j.LoggerFactory");
    private static final List<String> JUNIT_PLATFORM = List.of(
            "org.junit.platform.launcher.core.LauncherFactory",
            "org.junit.platform.engine.TestEngine",
            "org.junit.platform.commons.JUnitException");

    /** A runner without files, for tests that never start a test process. */
    static final RunnerBundle NO_FILES = new RunnerBundle(RunnerContract.CURRENT, List.of(), List.of());

    private final List<PackagedArtifact> artifacts;
    private final List<PackagedArtifact> libraries;

    private SuppliedRunner(List<PackagedArtifact> artifacts, List<PackagedArtifact> libraries) {
        this.artifacts = artifacts;
        this.libraries = libraries;
    }

    /** The real runner for a module that brings JUnit Jupiter of this build. */
    static SuppliedRunner create() throws IOException {
        return create(artifacts(), JUNIT_PLATFORM.stream().map(SuppliedRunner::locate).toList());
    }

    /** The real runner with the JUnit jars that the module lacks. */
    static SuppliedRunner withJUnit(Path... junit) throws IOException {
        return create(artifacts(), List.of(junit));
    }

    /**
     * A runner that runs nothing and sends {@code messages}, one per line. It is a program of its own, so a worker that
     * used another runner would not report them.
     */
    static SuppliedRunner sending(Path directory, String... messages) throws IOException {
        Path source = Files.writeString(Files.createDirectories(directory).resolve("TestRunnerMain.java"), """
                package org.citrusframework.distribution.runner;

                import java.net.*;
                import java.nio.charset.StandardCharsets;
                import java.nio.file.*;
                import java.util.regex.*;

                public final class TestRunnerMain {
                    public static void main(String[] args) throws Exception {
                        Matcher token = Pattern.compile("\\"token\\":\\"(\\\\w+)\\"").matcher(Files.readString(Path.of(args[0])));
                        token.find();
                        try (Socket worker = new Socket(InetAddress.getLoopbackAddress(), Integer.parseInt(args[1]));
                             var messages = TestRunnerMain.class.getResourceAsStream("/messages.txt")) {
                            worker.getOutputStream().write(("HELLO " + token.group(1) + "\\n").getBytes(StandardCharsets.UTF_8));
                            worker.getInputStream().read();
                            messages.transferTo(worker.getOutputStream());
                        }
                    }
                }
                """);
        Path classes = Files.createDirectories(directory.resolve("classes"));
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(), source.toString())).isZero();
        Files.writeString(classes.resolve("messages.txt"), String.join("\n", messages) + "\n");
        return create(List.of(classes), List.of());
    }

    private static SuppliedRunner create(List<Path> artifacts, List<Path> junit) throws IOException {
        return new SuppliedRunner(pack(artifacts),
                pack(Stream.concat(LIBRARIES.stream().map(SuppliedRunner::locate), junit.stream()).toList()));
    }

    private static List<Path> artifacts() {
        return List.of(locate(RunnerContract.MAIN_CLASS), locate(ProtocolVersion.class.getName()));
    }

    static Path locate(String className) {
        try {
            return Path.of(Class.forName(className).getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (ClassNotFoundException | URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<PackagedArtifact> pack(List<Path> paths) throws IOException {
        List<PackagedArtifact> packaged = new ArrayList<>();
        for (Path path : paths) {
            packaged.add(ClasspathPackager.packagePath(path));
        }
        return packaged;
    }

    List<PackagedArtifact> files() {
        return Stream.concat(artifacts.stream(), libraries.stream()).toList();
    }

    RunnerBundle bundle() {
        return new RunnerBundle(RunnerContract.CURRENT, refs(artifacts), refs(libraries));
    }

    private static List<ArtifactRef> refs(List<PackagedArtifact> files) {
        return files.stream().map(PackagedArtifact::ref).toList();
    }

    /** Puts the runner's files into a worker's cache and returns the runner. */
    RunnerBundle seed(BlobCacheDirectory cache) throws IOException {
        for (PackagedArtifact file : files()) {
            cache.put(file.ref().sha256(), file.bytes());
        }
        return bundle();
    }

    /** A partition without a workspace. It names no test runner, see {@link #assign}. */
    static PartitionAssignPayload partition(String partitionId, String sessionId, int attempt, List<ArtifactRef> classpath,
                                            Map<String, String> systemProperties, List<WorkUnitSpec> workUnits) {
        return new PartitionAssignPayload(partitionId, sessionId, attempt, classpath, systemProperties, workUnits, List.of(),
                List.of(), "", null, null);
    }

    static PartitionAssignPayload assign(PartitionAssignPayload partition, RunnerBundle runner) {
        return new PartitionAssignPayload(partition.partitionId(), partition.sessionId(), partition.attempt(),
                partition.classpathArtifacts(), partition.systemProperties(), partition.workUnits(),
                partition.inputArtifacts(), partition.outputPaths(),
                partition.workingDirectory(), partition.moduleName(), runner);
    }

    static PartitionExecutionResult execute(PartitionRunner runner, PartitionAssignPayload assignment,
                                            CancellationSignal cancellation, Consumer<WorkerTestEventPayload> events) {
        return execute(runner, assignment, cancellation, events, new WorkerAttemptTiming());
    }

    static PartitionExecutionResult execute(PartitionRunner runner, PartitionAssignPayload assignment,
                                            CancellationSignal cancellation, Consumer<WorkerTestEventPayload> events,
                                            WorkerAttemptTiming timing) {
        return runner.execute(received(assignment), cancellation, message -> events.accept(event(message)), timing);
    }

    /** An event as a later runner may write it: an unknown field with exact numbers, text of any language, a long trace. */
    static String eventOfALaterRunner(String partitionId, String sessionId) {
        return "{\"partitionId\":\"" + partitionId + "\",\"futureField\":{\"z\":1.10,\"a\":[123456789012345678901234567890,1E+400,null]},"
                + "\"sessionId\":\"" + sessionId + "\",\"attempt\":1,\"workUnitKey\":\"unit\",\"className\":\"Größe\",\"testName\":\"λ 界 😀\","
                + "\"status\":\"FAILED\",\"durationMs\":9876543210,\"errorMessage\":null,\"stackTrace\":\"" + "x".repeat(200_000) + "\"}";
    }

    /** The assignment as a worker receives it. */
    static WorkerAssignment received(PartitionAssignPayload assignment) {
        return new WorkerAssignment(assignment, DistributionJson.mapper().convertValue(assignment.workUnits(),
                new TypeReference<List<Map<String, Object>>>() {}));
    }

    static WorkerTestEventPayload event(TestEventMessage message) {
        return DistributionJson.convert(message.fields(), WorkerTestEventPayload.class);
    }

    @SuppressWarnings("unchecked")
    static TestEventMessage message(WorkerTestEventPayload event) {
        return new TestEventMessage(DistributionJson.convert(event, Map.class));
    }
}
