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
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.TestSandbox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HostedSandboxTest {

    private static final String ID = "r-1";
    private static final String IMAGE = "ghcr.io/example/ctd-worker@sha256:" + "a".repeat(64);
    private static final TestSandbox OUTBOUND = new TestSandbox("off", "outbound", null, null, null, null);
    private static final TestSandbox ISOLATED = new TestSandbox("isolated", null, null, 2048, null, null);

    @TempDir
    Path exchange;

    /**
     * Records every command and answers with the scripted result, or success with no output. Each command advances
     * the clock by the time it takes, 1 s unless scripted; one that takes at least its timeout advances the clock by
     * the timeout and fails like a timed-out Docker CLI.
     */
    static final class RecordingDocker implements HostedSandbox.Docker {
        static final Duration FOREVER = Duration.ofDays(1);
        final List<List<String>> commands = Collections.synchronizedList(new ArrayList<>());
        final List<Duration> timeouts = Collections.synchronizedList(new ArrayList<>());
        final AtomicLong clock = new AtomicLong();
        Function<List<String>, HostedSandbox.Result> answer = command -> new HostedSandbox.Result(0, "");
        Function<List<String>, Duration> takes = command -> Duration.ofSeconds(1);

        @Override
        public HostedSandbox.Result output(List<String> command, Duration timeout) {
            commands.add(List.copyOf(command));
            timeouts.add(timeout);
            Duration duration = takes.apply(command);
            if (duration.compareTo(timeout) >= 0) {
                clock.addAndGet(timeout.toNanos());
                return new HostedSandbox.Result(-1, "timed out after " + timeout.toSeconds() + " s");
            }
            clock.addAndGet(duration.toNanos());
            return answer.apply(command);
        }
    }

    /** Empties the partition directory in the test Docker without following links. */
    private static final List<String> EMPTY_P1 = List.of("docker", "exec", "ctd-test-docker-" + ID, "rootlesskit",
            "find", "-P", "/ctd-work/p-1", "-mindepth", "1", "-delete");

    /** Stands in for the test Docker emptying a partition folder that holds {@code tmp/data}. */
    private static void emptyFolder(Path work) {
        try {
            Files.deleteIfExists(work.resolve("tmp").resolve("data"));
            Files.deleteIfExists(work.resolve("tmp"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Collects the warnings {@link HostedSandbox} logs while open. */
    private static final class Warnings extends Handler implements AutoCloseable {
        private final Logger logger = Logger.getLogger(HostedSandbox.class.getName());
        final List<String> messages = new CopyOnWriteArrayList<>();

        Warnings() {
            logger.addHandler(this);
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
            logger.removeHandler(this);
        }
    }

    private HostedSandbox sandbox(TestSandbox settings, RecordingDocker docker) {
        return new HostedSandbox(ID, IMAGE, settings, exchange, docker, docker.clock::get,
                Duration.ZERO, Duration.ofSeconds(150));
    }

    private static boolean isHealthCheck(List<String> command) {
        return command.size() > 1 && command.get(1).equals("exec");
    }

    @Test
    void offAndNoNetworkStartsNothing() throws Exception {
        var docker = new RecordingDocker();
        var sandbox = sandbox(TestSandbox.DEFAULT, docker);

        sandbox.start();

        assertThat(docker.commands).isEmpty();
        assertThat(sandbox.network()).isNull();
        assertThat(sandbox.testDockerName()).isEqualTo("ctd-test-docker-" + ID);
        assertThat(sandbox.workRoot()).isEqualTo(exchange.resolve("test-work"));
    }

    @Test
    void outboundWithoutDockerCreatesOnlyTheNetwork() throws Exception {
        var docker = new RecordingDocker();
        var sandbox = sandbox(OUTBOUND, docker);

        sandbox.start();

        assertThat(docker.commands).containsExactly(List.of("docker", "network", "create", "ctd-" + ID));
        assertThat(sandbox.network()).isEqualTo("ctd-" + ID);
    }

    @Test
    void isolatedStartsTestDockerThenChecksHealth() throws Exception {
        var docker = new RecordingDocker();
        var sandbox = sandbox(ISOLATED, docker);

        sandbox.start();

        assertThat(docker.commands.get(0)).isEqualTo(List.of("docker", "network", "create", "ctd-" + ID));
        List<String> run = docker.commands.get(1);
        assertThat(run).containsExactly("docker", "run", "-d", "--name", "ctd-test-docker-" + ID,
                "--network", "ctd-" + ID, "--network-alias", "test-docker", "--pull=never", "--user=10003:10003",
                "--security-opt=seccomp=unconfined", "--security-opt=apparmor=unconfined",
                "--security-opt=systempaths=unconfined", "--device=/dev/fuse", "--device=/dev/net/tun",
                "--memory=2048m",
                "--mount", "type=volume,src=ctd-test-docker-" + ID + "-data,dst=/home/rootless/.local/share/docker",
                "--mount", "type=bind,src=" + exchange.resolve("test-work") + ",dst=/ctd-work",
                "--entrypoint=/usr/local/bin/ctd-test-docker", IMAGE);
        // The exact command above is the contract; these name what it must never contain.
        assertThat(run).containsAll(HostedSandbox.ENGINE_FLAGS)
                .contains("--memory=2048m", "--user=10003:10003")
                .containsSubsequence("--mount", "type=bind,src=" + exchange.resolve("test-work") + ",dst=/ctd-work")
                .containsSubsequence("--mount", "type=volume,src=ctd-test-docker-" + ID + "-data,dst="
                        + HostedSandbox.DATA_ROOT)
                .doesNotContain("--privileged", "-p", "--publish", "-P", "--publish-all", "-v", "--volume", "-e",
                        "--env", "--network=host", "--net=host", "--pid=host", "--ipc=host", "--userns=host")
                .noneMatch(arg -> arg.startsWith("--cap-add") || arg.startsWith("--publish") || arg.startsWith("-p=")
                        || arg.startsWith("--volume") || arg.startsWith("-v=") || arg.startsWith("--env")
                        || arg.startsWith("--device-cgroup-rule") || arg.contains("/var/run/docker.sock")
                        || arg.contains("bootstrap.json"));
        assertThat(run.stream().filter("--mount"::equals)).hasSize(2);
        assertThat(run.stream().filter(arg -> arg.startsWith("--security-opt") || arg.startsWith("--device")
                || arg.startsWith("--privileged") || arg.startsWith("--cap-"))).containsExactlyElementsOf(HostedSandbox.ENGINE_FLAGS);
        assertThat(run.get(run.size() - 1)).isEqualTo(IMAGE);
        assertThat(HostedSandbox.testDockerCommand("ctd-test-docker-" + ID, "ctd-" + ID, IMAGE,
                exchange.resolve("test-work"), ISOLATED)).isEqualTo(run);

        List<List<String>> health = docker.commands.subList(2, docker.commands.size());
        assertThat(health).isNotEmpty().allMatch(HostedSandboxTest::isHealthCheck);
        assertThat(health.get(0)).containsExactly("docker", "exec", "ctd-test-docker-" + ID, "docker", "-H",
                "unix://" + HostedSandbox.DAEMON_SOCKET, "version");
        assertThat(String.join(" ", health.get(health.size() - 1)))
                .contains("run --rm --pull=never --network=none ctd-health /docker-init --version");
        assertThat(health).anySatisfy(command -> assertThat(String.join(" ", command)).contains("import - ctd-health"));
        assertThat(Files.isDirectory(exchange.resolve("test-work"))).isTrue();
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(exchange.resolve("test-work"))))
                .isEqualTo("rwxr-xr-x");
    }

    @Test
    void startRefusesAWorkRootThatIsALink() throws Exception {
        Files.createSymbolicLink(exchange.resolve("test-work"), exchange);
        var docker = new RecordingDocker();

        assertThatThrownBy(() -> sandbox(ISOLATED, docker).start()).isInstanceOf(HostedSandbox.Unavailable.class)
                .hasMessageContaining("not a directory");
        assertThat(docker.commands).noneMatch(command -> command.get(1).equals("run"));
    }

    @Test
    void partitionWorkDirsAreTheOnlySharedDirectories() throws Exception {
        var sandbox = sandbox(ISOLATED, new RecordingDocker());
        sandbox.start();

        Path work = sandbox.createPartitionWorkDir("p-1");

        assertThat(work).isEqualTo(exchange.resolve("test-work").resolve("p-1"));
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(work))).isEqualTo("rwxrwxrwx");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(work.resolve("tmp")))).isEqualTo("rwxrwxrwx");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(exchange.resolve("test-work"))))
                .isEqualTo("rwxr-xr-x");
    }

    @Test
    void partitionWorkDirNeverReusesOrFollowsAnExistingEntry() throws Exception {
        var sandbox = sandbox(ISOLATED, new RecordingDocker());
        sandbox.start();
        String exchangeMode = PosixFilePermissions.toString(Files.getPosixFilePermissions(exchange));
        Files.createDirectory(exchange.resolve("test-work").resolve("existing"));
        Files.createSymbolicLink(exchange.resolve("test-work").resolve("planted"), Path.of(".."));
        Files.createSymbolicLink(exchange.resolve("test-work").resolve("dangling"), exchange.resolve("missing"));

        assertThatThrownBy(() -> sandbox.createPartitionWorkDir("existing")).isInstanceOf(FileAlreadyExistsException.class);
        assertThatThrownBy(() -> sandbox.createPartitionWorkDir("planted")).isInstanceOf(FileAlreadyExistsException.class);
        assertThatThrownBy(() -> sandbox.createPartitionWorkDir("dangling")).isInstanceOf(FileAlreadyExistsException.class);
        assertThat(Files.exists(exchange.resolve("missing"), LinkOption.NOFOLLOW_LINKS)).isFalse();
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(exchange))).isEqualTo(exchangeMode);
        for (String name : List.of("..", ".", "a/b", "", "../x", ".hidden")) {
            assertThatThrownBy(() -> sandbox.createPartitionWorkDir(name)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void removesPartitionWorkDirThroughTheTestDocker() throws Exception {
        var docker = new RecordingDocker();
        var sandbox = sandbox(ISOLATED, docker);
        sandbox.start();
        Path work = sandbox.createPartitionWorkDir("p-1");
        Files.writeString(work.resolve("tmp").resolve("data"), "x");
        // The test Docker empties the folder; it cannot remove the folder from the supervisor's work root.
        docker.answer = command -> {
            if (command.contains("rootlesskit")) {
                emptyFolder(work);
            }
            return new HostedSandbox.Result(0, "");
        };
        docker.commands.clear();

        sandbox.removePartitionWorkDir(work);

        // As an argument list without a shell; no janitor, since nothing was left.
        assertThat(docker.commands).containsExactly(EMPTY_P1);
        assertThat(Files.exists(work, LinkOption.NOFOLLOW_LINKS)).isFalse();
    }

    @Test
    void emptiesOnlyTheContentsInTheTestDockerAndWarnsOnlyWhenDataIsLeft() throws Exception {
        var docker = new RecordingDocker();
        var sandbox = sandbox(ISOLATED, docker);
        sandbox.start();
        Path work = sandbox.createPartitionWorkDir("p-1");
        Files.writeString(work.resolve("tmp").resolve("data"), "x");
        // In its user namespace the test Docker cannot unlink the folder itself, so find reports status 1.
        docker.answer = command -> {
            if (command.contains("rootlesskit")) {
                emptyFolder(work);
                return new HostedSandbox.Result(1, "find: cannot delete '/ctd-work/p-1': Permission denied");
            }
            return new HostedSandbox.Result(0, "");
        };
        docker.commands.clear();

        try (var warnings = new Warnings()) {
            sandbox.removePartitionWorkDir(work);
            assertThat(warnings.messages).isEmpty();
        }
        assertThat(docker.commands).containsExactly(EMPTY_P1);
        assertThat(Files.exists(work, LinkOption.NOFOLLOW_LINKS)).isFalse();
    }

    @Test
    void warnsWhenDataIsLeftAfterTheJanitor() throws Exception {
        var docker = new RecordingDocker();
        var sandbox = sandbox(ISOLATED, docker);
        sandbox.start();
        Path work = sandbox.createPartitionWorkDir("p-1");
        Files.writeString(work.resolve("tmp").resolve("data"), "x");
        docker.answer = command -> new HostedSandbox.Result(1, "Permission denied");
        docker.commands.clear();

        try (var warnings = new Warnings()) {
            sandbox.removePartitionWorkDir(work);
            assertThat(warnings.messages).singleElement().asString().contains("still holds data", "janitor (exit 1)");
        }
        // Find's status 1 ends the janitor normally, so there is no container to remove.
        assertThat(docker.commands).hasSize(3).doesNotContain(List.of("docker", "rm", "-f", "ctd-janitor-p-1"));
    }

    @Test
    void removesAJanitorThatDockerDidNotFinish() throws Exception {
        var docker = new RecordingDocker();
        var sandbox = sandbox(ISOLATED, docker);
        sandbox.start();
        Path work = sandbox.createPartitionWorkDir("p-1");
        Files.writeString(work.resolve("tmp").resolve("data"), "x");
        docker.answer = command -> command.get(1).equals("run")
                ? new HostedSandbox.Result(125, "docker: Error response from daemon") : new HostedSandbox.Result(1, "");
        docker.commands.clear();

        sandbox.removePartitionWorkDir(work);

        assertThat(docker.commands).contains(List.of("docker", "rm", "-f", "ctd-janitor-p-1"));
    }

    @Test
    void janitorOpensTheExecutorsDirectoriesWhenDataIsLeft() throws Exception {
        var docker = new RecordingDocker();
        var sandbox = sandbox(ISOLATED, docker);
        sandbox.start();
        Path work = sandbox.createPartitionWorkDir("p-1");
        Files.writeString(work.resolve("tmp").resolve("data"), "x");
        var removals = new AtomicInteger();
        // The executor's directories block the first removal; the janitor opens them for the second.
        docker.answer = command -> {
            if (command.contains("rootlesskit") && removals.incrementAndGet() == 2) {
                emptyFolder(work);
            }
            // Find exits with 1 whenever it leaves something, also in the janitor.
            return new HostedSandbox.Result(command.contains("rootlesskit") || command.get(1).equals("run") ? 1 : 0, "");
        };
        docker.commands.clear();

        try (var warnings = new Warnings()) {
            sandbox.removePartitionWorkDir(work);
            assertThat(warnings.messages).as("data is gone at the end").isEmpty();
        }

        assertThat(docker.commands).hasSize(3);
        assertThat(docker.commands.get(0)).isEqualTo(EMPTY_P1);
        assertThat(docker.commands.get(1)).isEqualTo(List.of("docker", "run", "--rm", "--name", "ctd-janitor-p-1",
                "--pull=never", "--network=none", "--user=10002:10002", "--cap-drop=ALL",
                "--security-opt=no-new-privileges", "--read-only", "--pids-limit=64", "--memory=128m",
                "--log-driver=none", "--mount",
                "type=bind,src=" + work + ",dst=/ctd-work/p-1", "--entrypoint=find", IMAGE, "-P", "/ctd-work/p-1",
                "-user", "10002", "(", "-type", "d", "-exec", "chmod", "0777", "{}", ";", "-o", "-type", "f", "-exec",
                "rm", "-f", "--", "{}", "+", ")"));
        assertThat(docker.commands.get(2)).isEqualTo(EMPTY_P1);
        assertThat(Files.exists(work, LinkOption.NOFOLLOW_LINKS)).isFalse();
    }

    @Test
    void janitorKeepsTheExecutorsSafetyFloor() {
        var command = HostedSandbox.janitorCommand("ctd-janitor-p", IMAGE, Path.of("/x/test-work/p"));
        var flags = Set.of("--rm", "--pull=never", "--network=none", "--user=10002:10002", "--cap-drop=ALL",
                "--security-opt=no-new-privileges", "--read-only", "--log-driver=none", "--entrypoint=find",
                "--pids-limit=" + HostedSandbox.JANITOR_PIDS_LIMIT, "--memory=" + HostedSandbox.JANITOR_MEMORY);
        var options = command.subList(2, command.indexOf(IMAGE));
        var mounts = new ArrayList<String>();
        for (int i = 0; i < options.size(); i++) {
            switch (options.get(i)) {
                case "--name" -> assertThat(options.get(++i)).isEqualTo("ctd-janitor-p");
                case "--mount" -> mounts.add(options.get(++i));
                default -> assertThat(flags).as("unexpected janitor option " + options.get(i)).contains(options.get(i));
            }
        }
        assertThat(options).containsAll(flags);
        assertThat(mounts).containsExactly("type=bind,src=/x/test-work/p,dst=/ctd-work/p");
        // Never follows links, and touches only what the executor's user owns.
        assertThat(command.subList(command.indexOf(IMAGE) + 1, command.size()))
                .startsWith("-P", "/ctd-work/p", "-user", "10002")
                .doesNotContain("-L", "-H", "-follow");
    }

    @Test
    void readsTheSmallestFreeSpaceOfTheDataAndWorkRoots() {
        var docker = new RecordingDocker();
        var sandbox = sandbox(ISOLATED, docker);
        docker.answer = command -> new HostedSandbox.Result(0, """
                Filesystem     1024-blocks     Used Available Capacity Mounted on
                /dev/root         30297152 20000000   9000000      69% /home/rootless/.local/share/docker
                /dev/sdb1         71000000  1000000  70000000       2% /ctd-work
                """);

        assertThat(sandbox.freeDiskBytes()).hasValue(9000000L * 1024);
        assertThat(docker.commands).containsExactly(List.of("docker", "exec", "ctd-test-docker-" + ID, "df", "-Pk",
                "/home/rootless/.local/share/docker", "/ctd-work"));
    }

    @Test
    void unreadableFreeSpaceIsUnknown() {
        var docker = new RecordingDocker();
        var sandbox = sandbox(ISOLATED, docker);
        docker.answer = command -> new HostedSandbox.Result(1, "df: /ctd-work: No such file or directory");
        assertThat(sandbox.freeDiskBytes()).isEmpty();

        String header = "Filesystem 1024-blocks Used Available Capacity Mounted on\n";
        String row = "overlay 100 50 50 50% /\n";
        for (String output : List.of("", header, header + row, header + row + row + row, "garbage\n" + row + row,
                header + row + "overlay 100 50 - 50% /\n", header + row + "overlay 100 50 99999999999999999999 50% /\n")) {
            assertThat(HostedSandbox.availableKilobytes(output, 2)).as(output).isEmpty();
        }
        assertThat(HostedSandbox.availableKilobytes(header + row + "my disk 100 60 40 60% /mnt/my disk\n", 2)).hasValue(40);
    }

    @Test
    void interruptedHealthCheckIsNotALostTestDocker() {
        var docker = new RecordingDocker();
        var sandbox = sandbox(ISOLATED, docker);
        HostedSandbox.Docker interrupted = (command, timeout) -> {
            throw new InterruptedException();
        };
        var shutdown = new HostedSandbox(ID, IMAGE, ISOLATED, exchange, interrupted, docker.clock::get,
                Duration.ZERO, Duration.ofSeconds(150));
        try {
            assertThat(shutdown.testDockerHealthy()).isFalse();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(sandbox.testDockerHealthy()).isTrue();
    }

    @Test
    void healthCheckTriesOnceMoreBeforeDeclaringTheTestDockerLost() {
        var docker = new RecordingDocker();
        var sandbox = sandbox(ISOLATED, docker);
        var calls = new AtomicInteger();
        // One stalled exec is not a lost test Docker.
        docker.answer = command -> calls.getAndIncrement() == 0
                ? new HostedSandbox.Result(-1, "timed out after 10 s") : new HostedSandbox.Result(0, "");
        assertThat(sandbox.testDockerHealthy()).isTrue();
        assertThat(docker.commands).hasSize(3);

        docker.commands.clear();
        docker.answer = command -> new HostedSandbox.Result(1, "Cannot connect to the Docker daemon");
        assertThat(sandbox.testDockerHealthy()).isFalse();
        assertThat(docker.commands).as("two tries, each stopping at its first failure").hasSize(2);
        assertThat(docker.timeouts).allMatch(timeout -> timeout.compareTo(Duration.ofSeconds(10)) <= 0);
    }

    @Test
    void interruptedHealthCheckIsNotRetried() {
        var docker = new RecordingDocker();
        var sandbox = sandbox(ISOLATED, docker);
        docker.answer = command -> {
            Thread.currentThread().interrupt();
            return new HostedSandbox.Result(-1, "interrupted");
        };
        try {
            assertThat(sandbox.testDockerHealthy()).isFalse();
            assertThat(docker.commands).hasSize(1);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void slotsCommandPrintsOnlyTheAllowedSlots() throws Exception {
        Path isolated = bootstrap("isolated.json", ISOLATED);
        Path off = bootstrap("off.json", TestSandbox.DEFAULT);
        assertThat(HostedSandbox.slots(isolated, "2")).isEqualTo(1);
        assertThat(HostedSandbox.slots(isolated, "1")).isEqualTo(1);
        assertThat(HostedSandbox.slots(off, "2")).isEqualTo(2);
        assertThat(HostedSandbox.slots(off, "1")).isEqualTo(1);
        for (String requested : Arrays.asList("0", "3", "", " 2", null)) {
            assertThatThrownBy(() -> HostedSandbox.slots(off, requested)).as(String.valueOf(requested))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("Slots per worker must be 1 or 2");
        }
        Path broken = Files.writeString(exchange.resolve("broken.json"), "{\"registrationCredential\":\"secret-value\"");
        assertThatThrownBy(() -> HostedSandbox.slots(broken, "2")).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Cannot read hosted worker bootstrap");
        assertThatThrownBy(() -> HostedSandbox.slots(exchange.resolve("missing.json"), "2"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Cannot read hosted worker bootstrap");
    }

    private Path bootstrap(String name, TestSandbox settings) throws IOException {
        var hosted = new DistributionWorkerConfig.Hosted(ID, "session", "credential", "reconnect", "pool", "key",
                "pool-secret", IMAGE, exchange, settings, Map.of());
        return Files.writeString(exchange.resolve(name), DistributionJson.toJson(hosted));
    }

    @Test
    void dockerForTestsRunsOneSlot() {
        assertThat(HostedSandbox.effectiveSlots(ISOLATED, 2)).isEqualTo(1);
        assertThat(HostedSandbox.effectiveSlots(ISOLATED, 1)).isEqualTo(1);
        assertThat(HostedSandbox.effectiveSlots(TestSandbox.DEFAULT, 2)).isEqualTo(2);
        assertThat(HostedSandbox.effectiveSlots(TestSandbox.DEFAULT, 1)).isEqualTo(1);
    }

    @Test
    void failedWorkDirRemovalNeverFollowsLinksOrFails() throws Exception {
        var docker = new RecordingDocker();
        var sandbox = sandbox(ISOLATED, docker);
        sandbox.start();
        Path work = sandbox.createPartitionWorkDir("p-1");
        Path outside = Files.writeString(exchange.resolve("outside"), "keep");
        Files.createSymbolicLink(work.resolve("link"), outside);
        Files.createSymbolicLink(work.resolve("tmp").resolve("up"), exchange);
        docker.answer = command -> new HostedSandbox.Result(1, "Error: No such container");

        sandbox.removePartitionWorkDir(work);

        assertThat(outside).hasContent("keep");
        assertThat(Files.isDirectory(exchange.resolve("test-work"), LinkOption.NOFOLLOW_LINKS)).isTrue();
        assertThat(Files.exists(work.resolve("link"), LinkOption.NOFOLLOW_LINKS)).isTrue();
    }

    @Test
    void removesOnlyFoldersDirectlyBelowTheWorkRoot() throws Exception {
        var docker = new RecordingDocker();
        var sandbox = sandbox(ISOLATED, docker);
        sandbox.start();
        docker.commands.clear();
        Path root = exchange.resolve("test-work");
        for (Path path : List.of(exchange, root, exchange.resolve("p-1"), root.resolve("p-1").resolve("tmp"),
                root.resolve(".."), root.resolve(".hidden"), Path.of("p-1"))) {
            assertThatThrownBy(() -> sandbox.removePartitionWorkDir(path)).as(path.toString())
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(docker.commands).isEmpty();
    }

    @Test
    void secondStartReusesTheRunningTestDocker() throws Exception {
        var docker = new RecordingDocker();
        docker.answer = command -> {
            String line = String.join(" ", command);
            if (line.startsWith("docker network create")) {
                return new HostedSandbox.Result(1, "Error response from daemon: network with name ctd-" + ID + " already exists");
            }
            if (line.startsWith("docker run -d --name")) {
                return new HostedSandbox.Result(125, "docker: Error response from daemon: Conflict. The container name "
                        + "\"/ctd-test-docker-" + ID + "\" is already in use by container \"abc\".");
            }
            return new HostedSandbox.Result(0, "");
        };
        var sandbox = sandbox(ISOLATED, docker);

        sandbox.start();

        assertThat(docker.commands).contains(List.of("docker", "start", "ctd-test-docker-" + ID));
        assertThat(docker.commands).anyMatch(HostedSandboxTest::isHealthCheck);
        assertThat(String.join(" ", docker.commands.get(docker.commands.size() - 1))).contains("ctd-health /docker-init --version");
    }

    @Test
    void otherConflictsOfTheTestDockerRunAreNotReuse() {
        var docker = new RecordingDocker();
        docker.answer = command -> command.get(1).equals("run") ? new HostedSandbox.Result(125,
                "docker: Error response from daemon: Bind for 0.0.0.0:2375 failed: port is already in use")
                : new HostedSandbox.Result(0, "");

        assertThatThrownBy(() -> sandbox(ISOLATED, docker).start()).isInstanceOf(HostedSandbox.Unavailable.class)
                .hasMessageContaining("port is already in use");
        assertThat(docker.commands).noneMatch(command -> command.get(1).equals("start"));
    }

    @Test
    void otherNetworkErrorsAreNotReuse() {
        var docker = new RecordingDocker();
        docker.answer = command -> command.get(1).equals("network") ? new HostedSandbox.Result(1,
                "Error response from daemon: network with name ctd-other already exists")
                : new HostedSandbox.Result(0, "");

        assertThatThrownBy(() -> sandbox(OUTBOUND, docker).start()).isInstanceOf(HostedSandbox.Unavailable.class)
                .hasMessageContaining("ctd-other");
    }

    @Test
    void failedStartOfTestDockerThrowsUnavailableWithDockerOutput() {
        var docker = new RecordingDocker();
        docker.answer = command -> command.get(1).equals("run")
                ? new HostedSandbox.Result(125, "docker: unknown device /dev/fuse") : new HostedSandbox.Result(0, "");

        assertThatThrownBy(() -> sandbox(ISOLATED, docker).start()).isInstanceOf(HostedSandbox.Unavailable.class)
                .hasMessageContaining("ctd-test-docker-" + ID).hasMessageContaining("unknown device /dev/fuse");
    }

    @Test
    void failedHealthCheckThrowsUnavailable() {
        var docker = new RecordingDocker();
        docker.answer = command -> {
            if (command.get(1).equals("inspect")) return new HostedSandbox.Result(0, "running exit=0");
            if (command.get(1).equals("logs")) return new HostedSandbox.Result(0, "daemon still starting");
            return new HostedSandbox.Result(isHealthCheck(command) ? 1 : 0, "");
        };
        var sandbox = sandbox(ISOLATED, docker);

        assertThatThrownBy(sandbox::start).isInstanceOf(HostedSandbox.Unavailable.class)
                .hasMessageContaining("ctd-test-docker-" + ID)
                .hasMessageContaining("within 150 s")
                .hasMessageContaining("running exit=0")
                .hasMessageContaining("daemon still starting");
        assertThat(docker.clock.get()).isGreaterThanOrEqualTo(Duration.ofSeconds(140).toNanos())
                .isLessThanOrEqualTo(Duration.ofSeconds(150).toNanos());
        assertThat(docker.timeouts).allMatch(timeout -> timeout.compareTo(Duration.ofSeconds(60)) <= 0);
        assertThat(docker.commands.stream().filter(HostedSandboxTest::isHealthCheck).count()).isGreaterThan(1);
    }

    @Test
    void stoppedTestDockerFailsAtOnce() {
        var docker = new RecordingDocker();
        docker.answer = command -> {
            if (command.get(1).equals("inspect")) return new HostedSandbox.Result(0, "exited exit=1");
            if (command.get(1).equals("logs")) return new HostedSandbox.Result(0, "newuidmap: write to uid_map failed");
            return new HostedSandbox.Result(isHealthCheck(command) ? 1 : 0, "");
        };

        assertThatThrownBy(() -> sandbox(ISOLATED, docker).start()).isInstanceOf(HostedSandbox.Unavailable.class)
                .hasMessageContaining("ctd-test-docker-" + ID + " stopped")
                .hasMessageContaining("exited exit=1")
                .hasMessageContaining("newuidmap: write to uid_map failed");
        assertThat(docker.clock.get()).isLessThan(Duration.ofSeconds(10).toNanos());
    }

    @Test
    void startEndsWithinTheDeadlineWhenEveryCheckHangs() {
        var docker = new RecordingDocker();
        docker.takes = command -> command.get(1).equals("network") || command.get(1).equals("run")
                ? Duration.ofSeconds(1) : RecordingDocker.FOREVER;

        assertThatThrownBy(() -> sandbox(ISOLATED, docker).start()).isInstanceOf(HostedSandbox.Unavailable.class)
                .hasMessageContaining("failed its health check within 150 s");

        assertThat(docker.clock.get()).isLessThanOrEqualTo(Duration.ofSeconds(150).toNanos());
        // The checks near the end get only the time left, not their full timeout.
        assertThat(docker.timeouts).anyMatch(timeout -> timeout.compareTo(Duration.ZERO) > 0
                && timeout.compareTo(Duration.ofSeconds(10)) < 0);
        // The evidence reuses the last inspect: inspect, then logs, with no second inspect.
        List<List<String>> last = docker.commands.subList(docker.commands.size() - 3, docker.commands.size());
        assertThat(last).extracting(command -> command.get(1)).containsExactly("exec", "inspect", "logs");
    }

    @Test
    void startEndsWithinTheDeadlineWhenOnlyTheTcpCheckHangs() {
        var docker = new RecordingDocker();
        docker.takes = command -> String.join(" ", command).contains("tcp://localhost:2375")
                || command.get(1).equals("inspect") || command.get(1).equals("logs")
                ? RecordingDocker.FOREVER : Duration.ofSeconds(1);

        assertThatThrownBy(() -> sandbox(ISOLATED, docker).start()).isInstanceOf(HostedSandbox.Unavailable.class)
                .hasMessageContaining("within 150 s");

        assertThat(docker.clock.get()).isLessThanOrEqualTo(Duration.ofSeconds(150).toNanos());
    }

    @Test
    void startEndsWithinTheDeadlineWhenTheEvidenceNeedsAFreshInspect() {
        var docker = new RecordingDocker();
        // Slow setup leaves 1 s for the first check, so the deadline passes before any inspect: the evidence
        // inspects once, within its own allowance.
        docker.takes = command -> switch (command.get(1)) {
            case "network", "run" -> Duration.ofSeconds(59);
            case "start" -> Duration.ofSeconds(21);
            default -> RecordingDocker.FOREVER;
        };
        docker.answer = command -> command.get(1).equals("run") ? new HostedSandbox.Result(125,
                "Conflict. The container name \"/ctd-test-docker-" + ID + "\" is already in use by container \"abc\".")
                : new HostedSandbox.Result(0, "");

        assertThatThrownBy(() -> sandbox(ISOLATED, docker).start()).isInstanceOf(HostedSandbox.Unavailable.class)
                .hasMessageContaining("within 150 s");

        assertThat(docker.commands).extracting(command -> command.get(1))
                .containsExactly("network", "run", "start", "exec", "inspect", "logs");
        assertThat(docker.timeouts.subList(3, 6)).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(5),
                Duration.ofSeconds(5));
        assertThat(docker.clock.get()).isEqualTo(Duration.ofSeconds(150).toNanos());
    }

    @Test
    void hangingNetworkCreateFailsWithDockerOutput() {
        var docker = new RecordingDocker();
        docker.takes = command -> RecordingDocker.FOREVER;

        assertThatThrownBy(() -> sandbox(OUTBOUND, docker).start()).isInstanceOf(HostedSandbox.Unavailable.class)
                .hasMessageContaining("Could not create network ctd-" + ID).hasMessageContaining("timed out");
        assertThat(docker.clock.get()).isEqualTo(Duration.ofSeconds(60).toNanos());
    }

    @Test
    void engineFlagsStayWithinTheApprovedList() {
        assertThat(Set.of("--security-opt=seccomp=unconfined", "--security-opt=apparmor=unconfined",
                "--security-opt=systempaths=unconfined", "--device=/dev/fuse", "--device=/dev/net/tun"))
                .containsAll(HostedSandbox.ENGINE_FLAGS);
        assertThat(HostedSandbox.ENGINE_FLAGS).doesNotHaveDuplicates();
    }

    @Test
    void removeDeletesContainerVolumeAndNetworkIgnoringMissingOnes() {
        var docker = new RecordingDocker();
        docker.answer = command -> new HostedSandbox.Result(1, "Error response from daemon: No such container: x");

        sandbox(ISOLATED, docker).remove();

        assertThat(docker.commands).containsExactly(
                List.of("docker", "rm", "-f", "ctd-test-docker-" + ID),
                List.of("docker", "volume", "rm", "-f", "ctd-test-docker-" + ID + "-data"),
                List.of("docker", "ps", "-aq", "--filter", "network=ctd-" + ID),
                List.of("docker", "network", "rm", "ctd-" + ID));
    }

    @Test
    void removeForceRemovesContainersStillOnTheNetworkFirst() {
        var docker = new RecordingDocker();
        docker.answer = command -> command.get(1).equals("ps") ? new HostedSandbox.Result(0, "abc\ndef\n")
                : new HostedSandbox.Result(0, "");

        sandbox(OUTBOUND, docker).remove();

        assertThat(docker.commands).containsExactly(
                List.of("docker", "ps", "-aq", "--filter", "network=ctd-" + ID),
                List.of("docker", "rm", "-f", "abc", "def"),
                List.of("docker", "network", "rm", "ctd-" + ID));
    }

    @Test
    void removeWithoutNetworkOrDockerDoesNothing() {
        var docker = new RecordingDocker();

        sandbox(TestSandbox.DEFAULT, docker).remove();

        assertThat(docker.commands).isEmpty();
    }

    @Test
    void cleanBetweenPartitionsRemovesTestContainersNetworksAndVolumes() {
        var docker = new RecordingDocker();

        sandbox(ISOLATED, docker).cleanBetweenPartitions();

        assertThat(docker.commands).containsExactly(List.of("docker", "exec",
                "--env", "DOCKER_HOST=unix://" + HostedSandbox.DAEMON_SOCKET, "ctd-test-docker-" + ID, "sh", "-c",
                "docker rm -f $(docker ps -aq); docker network prune -f; docker volume prune -af"));
    }

    @Test
    void pruneImagesRemovesAllImagesOfTheTestDocker() {
        var docker = new RecordingDocker();

        sandbox(ISOLATED, docker).pruneImages();

        assertThat(docker.commands).containsExactly(List.of("docker", "exec", "ctd-test-docker-" + ID, "docker", "-H",
                "unix://" + HostedSandbox.DAEMON_SOCKET, "image", "prune", "-af"));
    }

    @Test
    void cleanAndPruneAreNoOpsWhenDockerIsOff() {
        var docker = new RecordingDocker();
        var sandbox = sandbox(OUTBOUND, docker);

        sandbox.cleanBetweenPartitions();
        sandbox.pruneImages();

        assertThat(docker.commands).isEmpty();
    }

    @Test
    void rejectsReservationIdsThatAreNotDockerNames() {
        assertThatThrownBy(() -> new HostedSandbox("bad id;", IMAGE, ISOLATED, exchange, new RecordingDocker()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
