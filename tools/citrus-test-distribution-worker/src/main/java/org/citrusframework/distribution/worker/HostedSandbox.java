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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.TestSandbox;

/**
 * Private network and test Docker of one hosted worker. The supervisor creates them on the runner's Docker engine
 * before its slots start and removes them after the slots exit. Test containers reach the rootless test Docker only
 * through the private network, under {@link #TEST_DOCKER_ALIAS}; the runner's own Docker socket is never shared.
 */
final class HostedSandbox {

    static final String TEST_DOCKER_ALIAS = "test-docker";
    static final int TEST_DOCKER_PORT = 2375;
    static final String WORK_ROOT = "/ctd-work";
    /** The only engine flags the test Docker container gets. It never runs privileged and never adds capabilities. */
    static final List<String> ENGINE_FLAGS = List.of("--security-opt=seccomp=unconfined",
            "--security-opt=apparmor=unconfined", "--security-opt=systempaths=unconfined", "--device=/dev/fuse",
            "--device=/dev/net/tun");
    static final String DAEMON_SOCKET = "/home/rootless/run/docker.sock";
    static final String ROOTLESS_USER = "10003:10003";
    static final String DATA_ROOT = "/home/rootless/.local/share/docker";
    static final String LAUNCHER = "/usr/local/bin/ctd-test-docker";
    static final String HEALTH_IMAGE = "ctd-health";

    private static final System.Logger LOG = System.getLogger(HostedSandbox.class.getName());
    private static final Pattern DOCKER_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]*");
    private static final Duration POLL_INTERVAL = Duration.ofMillis(500);
    private static final Duration START_DEADLINE = Duration.ofSeconds(150);
    private static final Duration CHECK_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration CLEAN_TIMEOUT = Duration.ofMinutes(2);
    private static final String DAEMON = "unix://" + DAEMON_SOCKET;
    private static final int EVIDENCE_LIMIT = 8192;
    /** Only the supervisor creates entries in the work root, so test code cannot plant links there. */
    private static final Set<PosixFilePermission> SUPERVISOR_ONLY = PosixFilePermissions.fromString("rwxr-xr-x");
    private static final Set<PosixFilePermission> SHARED = PosixFilePermissions.fromString("rwxrwxrwx");

    /** Runs a Docker CLI command on the runner's engine. */
    interface Docker {
        /** Runs the command and returns its exit code with its combined standard output and error. */
        Result output(List<String> command, Duration timeout) throws IOException, InterruptedException;

        default int run(List<String> command, Duration timeout) throws IOException, InterruptedException {
            return output(command, timeout).exitCode();
        }
    }

    /** Exit code and combined standard output and error of one Docker command. */
    record Result(int exitCode, String output) {
        Result {
            output = output == null ? "" : output;
        }

        boolean failedWith(String message) {
            return exitCode != 0 && output.contains(message);
        }

        boolean notFound() {
            return exitCode != 0 && (output.contains("No such") || output.contains("not found"));
        }
    }

    /** The test sandbox could not be prepared; hosted slots must not start. */
    static final class Unavailable extends RuntimeException {
        Unavailable(String message) {
            super(message);
        }
    }

    private final String reservationId;
    private final String image;
    private final TestSandbox settings;
    private final Path exchange;
    private final Docker docker;
    private final LongSupplier nanoTime;
    private final Duration pollInterval;
    private final Duration startDeadline;

    HostedSandbox(String reservationId, String image, TestSandbox settings, Path exchange, Docker docker) {
        this(reservationId, image, settings, exchange, docker, System::nanoTime, POLL_INTERVAL, START_DEADLINE);
    }

    HostedSandbox(String reservationId, String image, TestSandbox settings, Path exchange, Docker docker,
                  LongSupplier nanoTime, Duration pollInterval, Duration startDeadline) {
        if (reservationId == null || !DOCKER_NAME.matcher(reservationId).matches()) {
            throw new IllegalArgumentException("Reservation ID is not a valid Docker name");
        }
        if (image == null || image.isBlank()) {
            throw new IllegalArgumentException("Test sandbox requires a worker image");
        }
        this.reservationId = reservationId;
        this.image = image;
        this.settings = settings == null ? TestSandbox.DEFAULT : settings;
        this.exchange = Objects.requireNonNull(exchange, "exchange").toAbsolutePath().normalize();
        this.docker = Objects.requireNonNull(docker, "docker");
        this.nanoTime = nanoTime;
        this.pollInterval = pollInterval;
        this.startDeadline = startDeadline;
    }

    TestSandbox settings() {
        return settings;
    }

    /** Private network of this worker, or {@code null} when its tests get no network. */
    String network() {
        return TestSandbox.NETWORK_NONE.equals(settings.network()) ? null : "ctd-" + reservationId;
    }

    String testDockerName() {
        return "ctd-test-docker-" + reservationId;
    }

    /** Directory shared by test containers and the test Docker at {@link #WORK_ROOT}, so bind mounts resolve alike. */
    Path workRoot() {
        return exchange.resolve("test-work");
    }

    private String dataVolume() {
        return testDockerName() + "-data";
    }

    static List<String> testDockerCommand(String name, String network, String image, Path workRoot, TestSandbox settings) {
        List<String> command = new ArrayList<>(List.of("docker", "run", "-d", "--name", name, "--network", network,
                "--network-alias", TEST_DOCKER_ALIAS, "--pull=never", "--user=" + ROOTLESS_USER));
        command.addAll(ENGINE_FLAGS);
        command.addAll(List.of("--memory=" + settings.dockerMemoryMb() + "m",
                "--mount", "type=volume,src=" + name + "-data,dst=" + DATA_ROOT,
                "--mount", "type=bind,src=" + workRoot + ",dst=" + WORK_ROOT,
                "--entrypoint=" + LAUNCHER, image));
        return List.copyOf(command);
    }

    /**
     * Creates the network and starts the test Docker, reusing both when they already exist. Every command is bounded
     * by the time left before the start deadline.
     */
    void start() throws IOException {
        String network = network();
        if (network == null) {
            return;
        }
        long begun = nanoTime.getAsLong();
        Result created = call(List.of("docker", "network", "create", network), budget(begun, COMMAND_TIMEOUT, null));
        if (created.exitCode() != 0 && !created.failedWith("network with name " + network + " already exists")) {
            throw new Unavailable("Could not create network " + network + ": " + created.output().strip());
        }
        if (!settings.dockerEnabled()) {
            return;
        }
        prepareWorkRoot();
        String name = testDockerName();
        Result started = call(testDockerCommand(name, network, image, workRoot(), settings),
                budget(begun, COMMAND_TIMEOUT, null));
        if (started.failedWith("container name \"/" + name + "\" is already in use")) {
            started = call(List.of("docker", "start", name), budget(begun, COMMAND_TIMEOUT, null));
        }
        if (started.exitCode() != 0) {
            throw new Unavailable("Could not start test Docker " + name + ": " + started.output().strip());
        }
        awaitHealthy(name, begun);
    }

    private void prepareWorkRoot() throws IOException {
        Path root = workRoot();
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(root);
        }
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new Unavailable("Test work root " + root + " is not a directory");
        }
        setPermissions(root, SUPERVISOR_ONLY);
    }

    /**
     * Creates the working directory of one partition below {@link #workRoot()}, with a {@code tmp} directory inside.
     * Fails when any entry of that name exists, so a planted link is never followed. Only these two directories are
     * writable by the test containers and the test Docker.
     */
    Path createPartitionWorkDir(String name) throws IOException {
        if (name == null || !DOCKER_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Partition work directory name must be a plain file name");
        }
        Path root = workRoot();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Test work root " + root + " is not a directory");
        }
        Path directory = Files.createDirectory(root.resolve(name));
        Path tmp = Files.createDirectory(directory.resolve("tmp"));
        setPermissions(directory, SHARED);
        setPermissions(tmp, SHARED);
        return directory;
    }

    private static void setPermissions(Path path, Set<PosixFilePermission> permissions) throws IOException {
        Files.getFileAttributeView(path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).setPermissions(permissions);
    }

    /** Whether the test Docker answers on its socket and on the TCP port that test containers use. */
    boolean testDockerHealthy() {
        return healthy(CHECK_TIMEOUT, CHECK_TIMEOUT);
    }

    private boolean healthy(Duration socketTimeout, Duration tcpTimeout) {
        String name = testDockerName();
        return succeeds(List.of("docker", "exec", name, "docker", "-H", DAEMON, "version"), socketTimeout)
                && succeeds(List.of("docker", "exec", name, "docker", "-H", "tcp://localhost:" + TEST_DOCKER_PORT,
                "version"), tcpTimeout);
    }

    private void awaitHealthy(String name, long begun) {
        boolean imported = false;
        while (true) {
            if (healthy(budget(begun, CHECK_TIMEOUT, name), budget(begun, CHECK_TIMEOUT, name))) {
                // The engine answers. Proves it can also create and run a container without pulling.
                imported = imported || succeeds(List.of("docker", "exec", name, "sh", "-c",
                        "tar -C /usr/local/bin -c docker-init | docker -H " + DAEMON + " import - " + HEALTH_IMAGE),
                        budget(begun, COMMAND_TIMEOUT, name));
                if (imported && succeeds(List.of("docker", "exec", name, "docker", "-H", DAEMON, "run", "--rm",
                        "--pull=never", "--network=none", HEALTH_IMAGE, "/docker-init", "--version"),
                        budget(begun, COMMAND_TIMEOUT, name))) {
                    return;
                }
            }
            // Without a restart policy a stopped test Docker never recovers.
            String state = state(name);
            if (state.startsWith("exited") || state.startsWith("dead")) {
                throw unhealthy(name, "stopped", state);
            }
            budget(begun, COMMAND_TIMEOUT, name);
            pause();
        }
    }

    /**
     * Time left for the next command, at most {@code limit}. Throws when the start deadline has passed, so start
     * overruns it by no more than one command.
     */
    private Duration budget(long begun, Duration limit, String testDocker) {
        Duration left = startDeadline.minusNanos(nanoTime.getAsLong() - begun);
        if (left.isZero() || left.isNegative()) {
            if (testDocker == null) {
                throw new Unavailable("Test sandbox did not start within " + startDeadline.toSeconds() + " s");
            }
            throw unhealthy(testDocker, "failed its health check within " + startDeadline.toSeconds() + " s",
                    state(testDocker));
        }
        return left.compareTo(limit) < 0 ? left : limit;
    }

    private String state(String name) {
        return callQuietly(List.of("docker", "inspect", "-f", "{{.State.Status}} exit={{.State.ExitCode}}", name),
                CHECK_TIMEOUT).output().strip();
    }

    private Unavailable unhealthy(String name, String problem, String state) {
        Result logs = callQuietly(List.of("docker", "logs", "--tail", "40", name), CHECK_TIMEOUT);
        return new Unavailable("Test Docker " + name + " " + problem + "; state: " + state + "; logs:\n"
                + logs.output().strip());
    }

    private void pause() {
        if (pollInterval.isZero()) {
            return;
        }
        try {
            Thread.sleep(pollInterval);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable("Interrupted while waiting for test Docker " + testDockerName());
        }
    }

    /**
     * Removes the test Docker, its data volume, every container left on the network and the network itself.
     * Missing ones are ignored.
     */
    void remove() {
        if (settings.dockerEnabled()) {
            removeQuietly(List.of("docker", "rm", "-f", testDockerName()));
            removeQuietly(List.of("docker", "volume", "rm", "-f", dataVolume()));
        }
        String network = network();
        if (network == null) {
            return;
        }
        Result attached = callQuietly(List.of("docker", "ps", "-aq", "--filter", "network=" + network), COMMAND_TIMEOUT);
        List<String> containers = attached.exitCode() == 0 ? attached.output().lines().map(String::strip)
                .filter(id -> !id.isEmpty()).toList() : List.of();
        if (!containers.isEmpty()) {
            List<String> removal = new ArrayList<>(List.of("docker", "rm", "-f"));
            removal.addAll(containers);
            removeQuietly(removal);
        }
        removeQuietly(List.of("docker", "network", "rm", network));
    }

    /** Removes what the previous partition left in the test Docker, keeping its images as a cache. */
    void cleanBetweenPartitions() {
        if (!settings.dockerEnabled()) {
            return;
        }
        warnOnFailure(List.of("docker", "exec", "--env", "DOCKER_HOST=" + DAEMON, testDockerName(), "sh", "-c",
                "docker rm -f $(docker ps -aq); docker network prune -f; docker volume prune -af"), "clean");
    }

    /** Removes every image of the test Docker, for example when its disk runs low. */
    void pruneImages() {
        if (!settings.dockerEnabled()) {
            return;
        }
        warnOnFailure(List.of("docker", "exec", testDockerName(), "docker", "-H", DAEMON, "image", "prune", "-af"),
                "prune images of");
    }

    private void warnOnFailure(List<String> command, String action) {
        Result result = callQuietly(command, CLEAN_TIMEOUT);
        if (result.exitCode() != 0) {
            LOG.log(System.Logger.Level.WARNING, "Could not " + action + " test Docker " + testDockerName() + ": "
                    + result.output().strip());
        }
    }

    private void removeQuietly(List<String> command) {
        Result result = callQuietly(command, COMMAND_TIMEOUT);
        if (result.exitCode() != 0 && !result.notFound()) {
            LOG.log(System.Logger.Level.WARNING, "Could not run " + String.join(" ", command) + ": "
                    + result.output().strip());
        }
    }

    private boolean succeeds(List<String> command, Duration timeout) {
        return callQuietly(command, timeout).exitCode() == 0;
    }

    private Result callQuietly(List<String> command, Duration timeout) {
        try {
            return call(command, timeout);
        } catch (IOException e) {
            return new Result(-1, e.getMessage());
        }
    }

    private Result call(List<String> command, Duration timeout) throws IOException {
        try {
            return docker.output(command, timeout);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable("Interrupted while running " + command.get(1) + " for " + testDockerName());
        }
    }

    static HostedSandbox fromBootstrap(Path bootstrap) {
        DistributionWorkerConfig.Hosted hosted;
        try {
            hosted = DistributionJson.fromJson(Files.readString(bootstrap), DistributionWorkerConfig.Hosted.class);
        } catch (Exception invalid) {
            // The bootstrap carries credentials. Parser messages may quote it, so they are not passed on.
            throw new IllegalArgumentException("Cannot read hosted worker bootstrap");
        }
        return new HostedSandbox(hosted.reservationId(), hosted.image(), hosted.testSandbox(), hosted.exchange(),
                new ProcessDocker());
    }

    /** {@code start} or {@code remove} the sandbox of the bootstrap in {@code CITRUS_DIST_HOSTED_BOOTSTRAP}. */
    public static void main(String[] args) {
        String bootstrap = System.getenv("CITRUS_DIST_HOSTED_BOOTSTRAP");
        if (args.length != 1 || !List.of("start", "remove").contains(args[0]) || bootstrap == null) {
            System.err.println("Usage: CITRUS_DIST_HOSTED_BOOTSTRAP=<file> HostedSandbox start|remove");
            System.exit(2);
        }
        try {
            HostedSandbox sandbox = fromBootstrap(Path.of(bootstrap));
            if (args[0].equals("start")) {
                sandbox.start();
            } else {
                sandbox.remove();
            }
        } catch (Unavailable e) {
            System.err.println("Test sandbox unavailable: " + e.getMessage());
            System.exit(3);
        } catch (IOException | RuntimeException e) {
            System.err.println("Test sandbox " + args[0] + " failed: " + e);
            System.exit(1);
        }
        System.exit(0);
    }

    /** Runs the Docker CLI on the engine that {@code DOCKER_HOST} or the default socket names. */
    static final class ProcessDocker implements Docker {
        // A stopped helper must not leave a Docker CLI running behind the entrypoint's cleanup.
        private static final Set<Process> RUNNING = ConcurrentHashMap.newKeySet();

        static {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> RUNNING.forEach(Process::destroyForcibly)));
        }

        @Override
        public Result output(List<String> command, Duration timeout) throws IOException, InterruptedException {
            Path log = Files.createTempFile("ctd-docker-", ".log");
            try {
                Process process = new ProcessBuilder(command).redirectErrorStream(true)
                        .redirectOutput(log.toFile()).start();
                RUNNING.add(process);
                try {
                    process.getOutputStream().close();
                    if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                        return new Result(-1, "timed out after " + timeout.toSeconds() + " s: " + tail(log));
                    }
                } finally {
                    if (process.isAlive()) {
                        process.destroyForcibly().onExit().join();
                    }
                    RUNNING.remove(process);
                }
                return new Result(process.exitValue(), tail(log));
            } finally {
                Files.deleteIfExists(log);
            }
        }

        private static String tail(Path log) throws IOException {
            String text = new String(Files.readAllBytes(log), StandardCharsets.UTF_8);
            return text.length() <= EVIDENCE_LIMIT ? text : text.substring(text.length() - EVIDENCE_LIMIT);
        }
    }
}
