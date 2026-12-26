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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.LongStream;

import io.vertx.core.net.PemKeyCertOptions;
import org.citrusframework.distribution.annotations.LocalOnly;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.config.JacocoAgent;
import org.citrusframework.distribution.coordinator.AuthenticatedTestCluster;
import org.jacoco.agent.rt.RT;
import org.jacoco.core.analysis.Analyzer;
import org.jacoco.core.analysis.CoverageBuilder;
import org.jacoco.core.analysis.ICounter;
import org.jacoco.core.data.ExecutionData;
import org.jacoco.core.tools.ExecFileLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class WorkerCoverageTest {


    @TempDir
    Path directory;

    @BeforeEach
    void trustCoordinator() throws Exception {
        AuthenticatedTestCluster.trustTestCoordinator();
    }

    @AfterEach
    void forgetCoordinator() {
        System.clearProperty(DistributionSettings.CI_CLIENT_ID_PROPERTY);
        System.clearProperty(DistributionSettings.CI_CLIENT_SECRET_PROPERTY);
        AuthenticatedTestCluster.restoreTrust();
    }

    /** Only the tests together cover this method: two run on workers in partitions of their own, one on the host. */
    static final class Covered {
        private Covered() {
        }

        static String side(int number) {
            if (number < 0) {
                return "negative";
            }
            if (number > 0) {
                return "positive";
            }
            return "zero";
        }
    }

    static class NegativeFixture {
        @Test
        void negative() {
            assertThat(Covered.side(-1)).isEqualTo("negative");
        }
    }

    static class PositiveFixture {
        @Test
        void positiveThenFails() {
            assertThat(Covered.side(1)).isEqualTo("a failed test covers code too");
        }
    }

    @LocalOnly
    static class ZeroFixture {
        @Test
        void zero() {
            assertThat(Covered.side(0)).isEqualTo("zero");
        }
    }

    /** The build's test JVM. */
    static final class Build {
        public static void main(String[] args) {
            var outcome = DistributedLauncherTest.run(NegativeFixture.class, PositiveFixture.class, ZeroFixture.class);
            assertThat(outcome.passed()).isEqualTo(2);
            assertThat(outcome.failed()).isEqualTo(1);
        }
    }

    /** On a worker, puts a directory where the agent wants to write, so that no coverage data is left to return. */
    static class LosesCoverageFixture {
        @Test
        void losesCoverage() throws IOException {
            if (DistributionSettings.isWorkerRole()) {
                Path data = Path.of(JacocoAgent.find(ManagementFactory.getRuntimeMXBean().getInputArguments()).orElseThrow()
                        .options().get("destfile"));
                Files.deleteIfExists(data);
                Files.createDirectory(data);
            }
        }
    }

    /** A build whose worker returns no coverage. */
    static final class LosingBuild {
        public static void main(String[] args) {
            assertThat(DistributedLauncherTest.run(LosesCoverageFixture.class).passed()).isEqualTo(1);
        }
    }

    /** A build whose coverage file becomes unwritable after its own agent started. */
    static final class UnwritableBuild {
        public static void main(String[] args) throws IOException {
            Path file = Path.of(JacocoAgent.find(ManagementFactory.getRuntimeMXBean().getInputArguments()).orElseThrow()
                    .options().get("destfile"));
            Files.deleteIfExists(file);
            Files.createDirectory(file);
            assertThat(DistributedLauncherTest.run(NegativeFixture.class).passed()).isEqualTo(1);
        }
    }

    /** Another JVM that holds the file's lock until its input ends. */
    static final class LockHolder {
        public static void main(String[] args) throws IOException {
            try (var channel = FileChannel.open(Path.of(args[0]), StandardOpenOption.WRITE); var ignored = channel.lock()) {
                System.out.println("locked");
                System.in.read();
            }
        }
    }

    @Test
    void addsTheCoverageOfWorkersToTheFileOfTheBuildsOwnAgent() throws Exception {
        Path file = directory.resolve("module/target/jacoco.exec");
        try (var cluster = DistributedLauncherTest.Cluster.start(directory)) {
            // Requiring the coverage changes nothing when all of it arrives.
            assertThat(runBuild(cluster.coordinator().baseUrl(), "destfile=" + file, true, Build.class)).as(buildLog()).isZero();
            assertThat(coverageFilesIn(directory.resolve("coordinator-cache")))
                    .as("coverage belongs to one run, so the coordinator must not keep it").isEmpty();
        }

        assertCoverageOfAllTests(file, buildLog());
    }

    /** Checks the file that {@link Build} leaves. */
    static void assertCoverageOfAllTests(Path file, String buildLog) throws IOException {
        ExecFileLoader coverage = load(file);
        assertThat(coverage.getSessionInfoStore().getInfos())
                .as("two partitions and the build's own JVM%n%s", buildLog).hasSize(3);
        assertThat(coverage.getExecutionDataStore().getContents()).as("only what the build measures")
                .extracting(ExecutionData::getName).allMatch(name -> name.startsWith("org/citrusframework/distribution/junit/WorkerCoverageTest"));
        CoverageBuilder report = new CoverageBuilder();
        try (var bytecode = Covered.class.getResourceAsStream("WorkerCoverageTest$Covered.class")) {
            new Analyzer(coverage.getExecutionDataStore(), report).analyzeClass(bytecode, "Covered");
        }
        var side = report.getClasses().iterator().next();
        assertThat(side.getBranchCounter().getStatus()).isEqualTo(ICounter.FULLY_COVERED);
        assertThat(side.getInstructionCounter().getStatus()).isEqualTo(ICounter.FULLY_COVERED);
    }

    @Test
    void failsTheBuildForMissingCoverageOnlyWhenItIsRequired() throws Exception {
        String agentOptions = "destfile=" + directory.resolve("module/target/jacoco.exec");
        try (var cluster = DistributedLauncherTest.Cluster.start(directory)) {
            String coordinator = cluster.coordinator().baseUrl();
            assertThat(runBuild(coordinator, agentOptions, false, LosingBuild.class)).as(buildLog()).isZero();

            assertThat(runBuild(coordinator, agentOptions, true, LosingBuild.class)).as(buildLog()).isNotZero();
            assertThat(buildLog()).contains("no coverage from partition");
        }
    }

    @Test
    void failsTheBuildWhenRequiredCoverageCannotBeCollected() throws Exception {
        try (var cluster = DistributedLauncherTest.Cluster.start(directory)) {
            assertThat(runBuild(cluster.coordinator().baseUrl(), "destfile=" + directory.resolve("jacoco.exec") + ",append=false",
                    true, Build.class)).as(buildLog()).isNotZero();
            assertThat(buildLog()).contains("IllegalStateException", "append=false");
        }
    }

    @Test
    void failsTheBuildWhenRequiredCoverageCannotBeWritten() throws Exception {
        try (var cluster = DistributedLauncherTest.Cluster.start(directory)) {
            String coordinator = cluster.coordinator().baseUrl();
            assertThat(runBuild(coordinator, "destfile=" + directory.resolve("optional.exec"), false, UnwritableBuild.class))
                    .as(buildLog()).isZero();

            assertThat(runBuild(coordinator, "destfile=" + directory.resolve("required.exec"), true, UnwritableBuild.class))
                    .as(buildLog()).isNotZero();
            assertThat(buildLog()).contains("IllegalStateException", "could not add the coverage from workers");
        }
    }

    @Test
    void requiresNothingFromWorkersWhenTheBuildFallsBackToThisHost() throws Exception {
        assertThat(runBuild("https://127.0.0.1:1", "destfile=" + directory.resolve("jacoco.exec") + ",append=false", true,
                Build.class, "-D" + DistributionSettings.FALLBACK_LOCAL_PROPERTY + "=true")).as(buildLog()).isZero();
    }

    private String buildLog() throws IOException {
        return Files.readString(directory.resolve("build.log"));
    }

    private int runBuild(String coordinator, String agentOptions, boolean coverageRequired, Class<?> main,
                         String... jvmOptions) throws Exception {
        Path module = Files.createDirectories(directory.resolve("module"));
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                agent(agentOptions + ",includes=" + WorkerCoverageTest.class.getName() + "*"),
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"))));
        for (String credential : List.of(DistributionSettings.CI_CLIENT_ID_PROPERTY, DistributionSettings.CI_CLIENT_SECRET_PROPERTY)) {
            command.add("-D" + credential + "=" + System.getProperty(credential));
        }
        command.addAll(List.of("-D" + DistributionSettings.ENABLED_PROPERTY + "=true",
                "-Djavax.net.ssl.trustStore=" + trustStore(), "-Djavax.net.ssl.trustStorePassword=changeit",
                "-D" + DistributionSettings.COORDINATOR_URL_PROPERTY + "=" + coordinator,
                "-D" + DistributionSettings.FALLBACK_LOCAL_PROPERTY + "=false",
                "-D" + DistributionSettings.BASEDIR_PROPERTY + "=" + module,
                "-D" + DistributionSettings.MAX_PARTITION_SIZE_PROPERTY + "=1",
                // A second build knows how short the tests are and would keep them on the host.
                "-D" + DistributionSettings.MIN_REMOTE_DURATION_MS_PROPERTY + "=0",
                "-D" + DistributionSettings.COVERAGE_REQUIRED_PROPERTY + "=" + coverageRequired));
        command.addAll(List.of(jvmOptions));
        command.add(main.getName());
        Path log = directory.resolve("build.log");
        Process build = new ProcessBuilder(command).directory(module.toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile()).start();
        try {
            assertThat(build.waitFor(2, TimeUnit.MINUTES)).as("build finished").isTrue();
        } finally {
            build.destroyForcibly();
        }
        return build.exitValue();
    }

    /** The coordinator's certificate exists only in this JVM. */
    private Path trustStore() throws Exception {
        var certificate = ((PemKeyCertOptions) AuthenticatedTestCluster.serverTls().getKeyCertOptions()).getCertPath();
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        try (var input = Files.newInputStream(Path.of(certificate))) {
            store.setCertificateEntry("coordinator", CertificateFactory.getInstance("X.509").generateCertificate(input));
        }
        Path file = directory.resolve("trust.p12");
        try (var output = Files.newOutputStream(file)) {
            store.store(output, "changeit".toCharArray());
        }
        return file;
    }

    @Test
    void appendsToExistingDataAndSkipsWhatAWorkerDidNotFinishWriting() throws Exception {
        Path file = directory.resolve("target/jacoco.exec");
        Files.createDirectories(file.getParent());
        Files.write(file, JacocoExecutionDataTest.file("earlier fork", new ExecutionData(1L, "a/A", new boolean[] {true, false})));
        byte[] worker = JacocoExecutionDataTest.file("worker", new ExecutionData(1L, "a/A", new boolean[] {false, true}));
        Path complete = Files.write(directory.resolve("complete.exec"), worker);
        Path cut = Files.write(directory.resolve("cut.exec"), Arrays.copyOf(worker, worker.length - 1));

        WorkerCoverage coverage = WorkerCoverage.of(List.of(agent("destfile=" + file)), false).orElseThrow();
        coverage.add("p1", cut);
        coverage.write();
        assertThat(load(file).getSessionInfoStore().getInfos()).as("nothing usable, nothing written").hasSize(1);
        coverage.add("p2", complete);
        coverage.write();

        assertThat(load(file).getExecutionDataStore().get(1L).getProbes()).containsExactly(true, true);
    }

    @Test
    void collectsNothingWhenTheBuildsAgentWouldNotKeepIt() {
        assertThat(WorkerCoverage.of(List.of("-Xmx1g"), false)).isEmpty();
        assertThat(WorkerCoverage.of(List.of(agent("output=tcpserver")), false)).isEmpty();
        assertThat(WorkerCoverage.of(List.of(agent("destfile=x,append=false")), false)).isEmpty();
        assertThat(WorkerCoverage.of(List.of(agent("destfile=x,append=true,output=file")), false)).isPresent();
    }

    @Test
    void waitsForALockHeldInTheSameJvmAndGivesUpWithoutFailing() throws Exception {
        Path file = Files.write(directory.resolve("jacoco.exec"),
                JacocoExecutionDataTest.file("earlier fork", new ExecutionData(1L, "a/A", new boolean[] {true, false})));
        byte[] before = Files.readAllBytes(file);
        WorkerCoverage coverage = measured(file, new ExecutionData(1L, "a/A", new boolean[] {false, true}));

        try (var agent = FileChannel.open(file, StandardOpenOption.WRITE)) {
            var lock = agent.lock();
            coverage.write(Duration.ofMillis(50));
            assertThat(file).as("nothing written without the lock").hasBinaryContent(before);

            CompletableFuture.delayedExecutor(200, TimeUnit.MILLISECONDS).execute(() -> {
                try {
                    lock.release();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            coverage.write(Duration.ofSeconds(30));
        }

        assertThat(load(file).getExecutionDataStore().get(1L).getProbes()).containsExactly(true, true);
    }

    @Test
    void givesUpOnALockHeldByAnotherProcess() throws Exception {
        Path file = Files.write(directory.resolve("jacoco.exec"),
                JacocoExecutionDataTest.file("earlier fork", new ExecutionData(1L, "a/A", new boolean[] {true, false})));
        byte[] before = Files.readAllBytes(file);
        WorkerCoverage coverage = measured(file, new ExecutionData(1L, "a/A", new boolean[] {false, true}));
        Process holder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                LockHolder.class.getName(), file.toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            assertThat(holder.inputReader().readLine()).isEqualTo("locked");

            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> coverage.write(Duration.ofMillis(200)));
            assertThat(Files.size(file)).as("nothing written without the lock").isEqualTo(before.length);

            holder.getOutputStream().close();
            coverage.write(Duration.ofSeconds(30));
        } finally {
            holder.destroyForcibly().waitFor();
        }
        assertThat(load(file).getExecutionDataStore().get(1L).getProbes()).containsExactly(true, true);
    }

    @Test
    void finishesTheFileWhenInterruptedWhileWriting() throws Exception {
        Path file = directory.resolve("jacoco.exec");
        boolean[] probes = new boolean[800_000];
        probes[probes.length - 1] = true;
        ExecutionData[] classes = LongStream.range(0, 100).mapToObj(id -> new ExecutionData(id, "a/C" + id, probes))
                .toArray(ExecutionData[]::new);
        WorkerCoverage coverage = measured(file, classes);
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread writer = Thread.ofPlatform().start(() -> {
            coverage.write();
            interrupted.set(Thread.interrupted());
        });
        while (writer.isAlive() && file.toFile().length() == 0) {
            Thread.onSpinWait();
        }
        writer.interrupt();
        writer.join();

        assertThat(interrupted).as("interrupted before the write ended").isTrue();
        assertThat(load(file).getExecutionDataStore().getContents()).hasSize(classes.length);
    }

    @Test
    void reportsAFailedWriteOnlyWhenTheCoverageIsRequired() throws Exception {
        // The file cannot be created below another file.
        Path destination = Files.writeString(directory.resolve("file"), "").resolve("jacoco.exec");
        Path data = Files.write(directory.resolve("worker.exec"),
                JacocoExecutionDataTest.file("worker", new ExecutionData(1L, "a/A", new boolean[] {true})));
        for (boolean required : List.of(false, true)) {
            WorkerCoverage coverage = WorkerCoverage.of(List.of(agent("destfile=" + destination)), required).orElseThrow();
            coverage.add("partition", data);
            assertThat(coverage.failures()).isEmpty();
            coverage.write();
            assertThat(coverage.failures()).hasSize(required ? 1 : 0).allMatch(failure -> failure.contains("could not add the coverage"));
        }
    }

    private WorkerCoverage measured(Path destination, ExecutionData... classes) throws IOException {
        WorkerCoverage coverage = WorkerCoverage.of(List.of(agent("destfile=" + destination)), false).orElseThrow();
        coverage.add("partition", Files.write(directory.resolve("worker.exec"), JacocoExecutionDataTest.file("worker", classes)));
        return coverage;
    }

    private static List<Path> coverageFilesIn(Path root) throws IOException {
        List<Path> found = new ArrayList<>();
        try (var files = Files.walk(root)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                try (var input = Files.newInputStream(file)) {
                    // The header of every JaCoCo file.
                    if (Arrays.equals(input.readNBytes(3), new byte[] {0x01, (byte) 0xC0, (byte) 0xC0})) {
                        found.add(file);
                    }
                }
            }
        }
        return found;
    }

    static String agent(String options) {
        return "-javaagent:" + Path.of(java.net.URI.create(RT.class.getProtectionDomain().getCodeSource().getLocation().toString()))
                + "=" + options;
    }

    private static ExecFileLoader load(Path file) throws IOException {
        ExecFileLoader loader = new ExecFileLoader();
        loader.load(file.toFile());
        return loader;
    }
}
