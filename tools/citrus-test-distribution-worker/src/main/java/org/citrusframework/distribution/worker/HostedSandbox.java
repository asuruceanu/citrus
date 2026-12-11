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
import java.nio.file.DirectoryNotEmptyException;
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
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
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
    /** User of test executors and of the janitor that opens their directories. */
    static final String EXECUTOR_UID = "10002";
    static final String EXECUTOR_USER = EXECUTOR_UID + ":" + EXECUTOR_UID;
    /** Limits of the janitor container: it runs only {@code find} and its {@code chmod} and {@code rm} children. */
    static final int JANITOR_PIDS_LIMIT = 64;
    static final String JANITOR_MEMORY = "128m";
    /** {@code docker run} exits with 125 when Docker fails, and with 126 or 127 when the command cannot run. */
    private static final int DOCKER_RUN_FAILURE = 125;
    /** Pause before the health check's second try; a single stalled {@code docker exec} is not a lost test Docker. */
    private static final Duration HEALTH_RETRY_PAUSE = Duration.ofSeconds(1);

    private static final System.Logger LOG = System.getLogger(HostedSandbox.class.getName());
    private static final Pattern DOCKER_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]*");
    private static final Duration POLL_INTERVAL = Duration.ofMillis(500);
    private static final Duration START_DEADLINE = Duration.ofSeconds(150);
    private static final Duration CHECK_TIMEOUT = Duration.ofSeconds(10);
    /** Part of the start deadline kept for failure evidence: one inspect and one logs call of EVIDENCE_STEP each. */
    private static final Duration EVIDENCE_STEP = Duration.ofSeconds(5);
    private static final Duration EVIDENCE_ALLOWANCE = EVIDENCE_STEP.multipliedBy(2);
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration CLEAN_TIMEOUT = Duration.ofMinutes(2);
    private static final String DAEMON = "unix://" + DAEMON_SOCKET;
    private static final int EVIDENCE_LIMIT = 8192;
    /** A {@code df -P} row; the group is the available space. */
    private static final Pattern DF_ROW = Pattern.compile("\\S.*?\\s+\\d+\\s+\\d+\\s+(\\d+)\\s+\\d+%\\s+/.*");
    /** Only the supervisor creates entries in the work root, so test code cannot plant links there. */
    private static final Set<PosixFilePermission> SUPERVISOR_ONLY = PosixFilePermissions.fromString("rwxr-xr-x");
    private static final Set<PosixFilePermission> SHARED = PosixFilePermissions.fromString("rwxrwxrwx");
    private static final Set<PosixFilePermission> PRIVATE = PosixFilePermissions.fromString("rwx------");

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
    /** Pause before the health check's second try; none for a sandbox that polls without pausing. */
    private final Duration healthRetryPause;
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
        this.healthRetryPause = pollInterval.isZero() ? Duration.ZERO : HEALTH_RETRY_PAUSE;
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
     * Creates the network and starts the test Docker, reusing both when they already exist. Returns or throws within
     * the start deadline (150 s), apart from the moment it takes to stop a timed-out Docker CLI: every command runs
     * within the first 140 s and gets only the time left until then, and the last 10 s are reserved for the
     * failure evidence (one {@code inspect} and one {@code logs}, 5 s each).
     */
    void start() throws IOException {
        String network = network();
        if (network == null) {
            return;
        }
        long begun = nanoTime.getAsLong();
        try {
            Result created = call(List.of("docker", "network", "create", network), budget(begun, COMMAND_TIMEOUT));
            if (created.exitCode() != 0 && !created.failedWith("network with name " + network + " already exists")) {
                throw new Unavailable("Could not create network " + network + ": " + created.output().strip());
            }
            if (!settings.dockerEnabled()) {
                return;
            }
            prepareWorkRoot();
            String name = testDockerName();
            Result started = call(testDockerCommand(name, network, image, workRoot(), settings),
                    budget(begun, COMMAND_TIMEOUT));
            if (started.failedWith("container name \"/" + name + "\" is already in use")) {
                started = call(List.of("docker", "start", name), budget(begun, COMMAND_TIMEOUT));
            }
            if (started.exitCode() != 0) {
                throw new Unavailable("Could not start test Docker " + name + ": " + started.output().strip());
            }
        } catch (DeadlineExceeded e) {
            throw new Unavailable("Test sandbox did not start within " + startDeadline.toSeconds() + " s");
        }
        awaitHealthy(testDockerName(), begun);
    }

    private void prepareWorkRoot() throws IOException {
        Path root = workRoot();
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(root, PosixFilePermissions.asFileAttribute(SUPERVISOR_ONLY));
        }
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new Unavailable("Test work root " + root + " is not a directory");
        }
        setPermissions(root, SUPERVISOR_ONLY);
    }

    /**
     * Creates the working directory of one partition below {@link #workRoot()}, with a {@code tmp} directory inside.
     * Fails when any entry of that name exists, so a planted link is never followed. Only these two directories are
     * writable by the test containers and the test Docker. Both start private and {@code tmp} is opened first, so
     * {@code <name>} is never shared while {@code tmp} is not yet set.
     */
    Path createPartitionWorkDir(String name) throws IOException {
        if (name == null || !DOCKER_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Partition work directory name must be a plain file name");
        }
        Path root = workRoot();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Test work root " + root + " is not a directory");
        }
        Path directory = Files.createDirectory(root.resolve(name), PosixFilePermissions.asFileAttribute(PRIVATE));
        Path tmp = Files.createDirectory(directory.resolve("tmp"), PosixFilePermissions.asFileAttribute(PRIVATE));
        setPermissions(tmp, SHARED);
        setPermissions(directory, SHARED);
        return directory;
    }

    /**
     * Removes a directory that {@link #createPartitionWorkDir(String)} created. Its contents may belong to the rootless
     * test Docker's users, which only its own user namespace can delete, so {@code rootlesskit} empties the directory
     * there. What that leaves belongs to the executor's user; then a janitor container with the executor's safety floor
     * opens those directories, and the directory is emptied once more. The supervisor removes the emptied directory
     * itself, without following links. Only data left at the end is logged; nothing is thrown.
     *
     * @throws IllegalArgumentException if {@code directory} is not a partition directory directly below the work root
     */
    void removePartitionWorkDir(Path directory) {
        Path name = directory == null ? null : directory.getFileName();
        if (name == null || !workRoot().equals(directory.getParent()) || !DOCKER_NAME.matcher(name.toString()).matches()
                || directory.toString().indexOf(',') >= 0) {
            throw new IllegalArgumentException("Not a partition work directory: " + directory);
        }
        Result emptied = emptyInTestDocker(directory);
        if (deleted(directory)) {
            return;
        }
        // Find reports entries it could not change with status 1; only data left at the end is a problem.
        String janitor = "ctd-janitor-" + name;
        Result opened = callQuietly(janitorCommand(janitor, image, directory), CLEAN_TIMEOUT);
        if (opened.exitCode() < 0 || opened.exitCode() >= DOCKER_RUN_FAILURE) {
            // Docker did not run the janitor to its end, so its container may still exist.
            removeQuietly(List.of("docker", "rm", "-f", janitor));
        }
        Result emptiedAgain = emptyInTestDocker(directory);
        if (!deleted(directory)) {
            LOG.log(System.Logger.Level.WARNING, "Partition work directory " + directory + " still holds data; "
                    + "test Docker removal (exit " + emptied.exitCode() + ", then " + emptiedAgain.exitCode() + "): "
                    + emptiedAgain.output().strip() + "; janitor (exit " + opened.exitCode() + "): "
                    + opened.output().strip());
        }
    }

    /**
     * The janitor of a partition directory: the executor's user and safety floor, no network, only that directory. It
     * makes the executor's directories writable for everyone and unlinks the executor's files, never following links.
     */
    static List<String> janitorCommand(String name, String image, Path directory) {
        String shared = WORK_ROOT + "/" + directory.getFileName();
        return List.of("docker", "run", "--rm", "--name", name, "--pull=never", "--network=none",
                "--user=" + EXECUTOR_USER, "--cap-drop=ALL", "--security-opt=no-new-privileges", "--read-only",
                "--pids-limit=" + JANITOR_PIDS_LIMIT, "--memory=" + JANITOR_MEMORY, "--log-driver=none", "--mount", "type=bind,src=" + directory + ",dst=" + shared, "--entrypoint=find",
                image, "-P", shared, "-user", EXECUTOR_UID, "(", "-type", "d", "-exec", "chmod", "0777", "{}", ";",
                "-o", "-type", "f", "-exec", "rm", "-f", "--", "{}", "+", ")");
    }

    /**
     * Deletes the directory's contents, never the directory itself, in the test Docker's user namespace: its owner, the
     * supervisor, is not mapped there. Does not follow links. Status 1 means some entries are left.
     */
    private Result emptyInTestDocker(Path directory) {
        String shared = WORK_ROOT + "/" + directory.getFileName();
        return callQuietly(List.of("docker", "exec", testDockerName(), "rootlesskit", "find", "-P", shared,
                "-mindepth", "1", "-delete"), CLEAN_TIMEOUT);
    }

    /**
     * Deletes the emptied directory as the supervisor. False only when entries are left; any other failure is logged,
     * since emptying the directory again would not help.
     */
    private static boolean deleted(Path directory) {
        try {
            // Deletes a link itself, never its target, and refuses a directory that is not empty.
            Files.deleteIfExists(directory);
            return true;
        } catch (DirectoryNotEmptyException e) {
            return false;
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Could not remove partition work directory " + directory + ": " + e);
            return true;
        }
    }

    /**
     * Free space where the test Docker keeps images and where test containers write: the smaller of its data root and
     * the work root. Empty when it cannot be read, so callers neither prune nor refuse work on a guess.
     */
    OptionalLong freeDiskBytes() {
        Result result = callQuietly(List.of("docker", "exec", testDockerName(), "df", "-Pk", DATA_ROOT, WORK_ROOT),
                CHECK_TIMEOUT);
        OptionalLong available = result.exitCode() == 0 ? availableKilobytes(result.output(), 2) : OptionalLong.empty();
        if (available.isEmpty()) {
            LOG.log(System.Logger.Level.WARNING, "Could not read the free space of test Docker " + testDockerName()
                    + " (exit " + result.exitCode() + "): " + result.output().strip());
            return available;
        }
        return OptionalLong.of(available.getAsLong() * 1024);
    }

    /**
     * The smallest available space in POSIX {@code df -Pk} output with exactly {@code filesystems} rows, or empty for
     * anything else.
     */
    static OptionalLong availableKilobytes(String output, int filesystems) {
        List<String> lines = output == null ? List.of() : output.lines().filter(line -> !line.isBlank()).toList();
        if (lines.size() != filesystems + 1 || !lines.getFirst().startsWith("Filesystem")) {
            return OptionalLong.empty();
        }
        long smallest = Long.MAX_VALUE;
        for (String line : lines.subList(1, lines.size())) {
            Matcher row = DF_ROW.matcher(line);
            if (!row.matches()) {
                return OptionalLong.empty();
            }
            try {
                smallest = Math.min(smallest, Long.parseLong(row.group(1)));
            } catch (NumberFormatException tooLarge) {
                return OptionalLong.empty();
            }
        }
        return OptionalLong.of(smallest);
    }

    /**
     * Slots a hosted worker of the bootstrap may run: Docker for tests serves one partition at a time, because the
     * cleanup between partitions removes every container, network, volume and image of the test Docker.
     */
    static int effectiveSlots(TestSandbox settings, int requested) {
        return settings.dockerEnabled() ? 1 : requested;
    }

    /**
     * The {@code slots} command: the slots a hosted worker of {@code bootstrap} may run when {@code requested} ("1" or
     * "2") were asked for.
     *
     * @throws IllegalArgumentException for another request or an unreadable bootstrap
     */
    static int slots(Path bootstrap, String requested) {
        if (!"1".equals(requested) && !"2".equals(requested)) {
            throw new IllegalArgumentException("Slots per worker must be 1 or 2");
        }
        return effectiveSlots(readBootstrap(bootstrap).testSandbox(), Integer.parseInt(requested));
    }

    private static void setPermissions(Path path, Set<PosixFilePermission> permissions) throws IOException {
        Files.getFileAttributeView(path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).setPermissions(permissions);
    }

    /**
     * Whether the test Docker answers on its socket and on the TCP port that test containers use. Also false when the
     * thread is interrupted, which callers must not take as a lost test Docker.
     */
    boolean testDockerHealthy() {
        if (answers()) {
            return true;
        }
        if (Thread.currentThread().isInterrupted()) {
            return false;
        }
        LOG.log(System.Logger.Level.WARNING, "Test Docker " + testDockerName() + " did not answer; checking once more");
        try {
            Thread.sleep(healthRetryPause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return answers();
    }

    private boolean answers() {
        String name = testDockerName();
        return succeeds(socketVersion(name), CHECK_TIMEOUT) && succeeds(tcpVersion(name), CHECK_TIMEOUT);
    }

    private static List<String> socketVersion(String name) {
        return List.of("docker", "exec", name, "docker", "-H", DAEMON, "version");
    }

    private static List<String> tcpVersion(String name) {
        return List.of("docker", "exec", name, "docker", "-H", "tcp://localhost:" + TEST_DOCKER_PORT, "version");
    }

    private void awaitHealthy(String name, long begun) {
        boolean imported = false;
        String state = null;
        try {
            while (true) {
                // Each budget is taken right before its command, so no command runs past the work deadline.
                if (succeeds(socketVersion(name), budget(begun, CHECK_TIMEOUT))
                        && succeeds(tcpVersion(name), budget(begun, CHECK_TIMEOUT))) {
                    // The engine answers. Proves it can also create and run a container without pulling.
                    imported = imported || succeeds(List.of("docker", "exec", name, "sh", "-c",
                            "tar -C /usr/local/bin -c docker-init | docker -H " + DAEMON + " import - " + HEALTH_IMAGE),
                            budget(begun, COMMAND_TIMEOUT));
                    if (imported && succeeds(List.of("docker", "exec", name, "docker", "-H", DAEMON, "run", "--rm",
                            "--pull=never", "--network=none", HEALTH_IMAGE, "/docker-init", "--version"),
                            budget(begun, COMMAND_TIMEOUT))) {
                        return;
                    }
                }
                // Without a restart policy a stopped test Docker never recovers. A failed inspect keeps the
                // last known state as evidence.
                Result inspected = inspect(name, budget(begun, CHECK_TIMEOUT));
                if (inspected.exitCode() == 0 || state == null) {
                    state = inspected.output().strip();
                }
                if (inspected.exitCode() == 0 && (state.startsWith("exited") || state.startsWith("dead"))) {
                    throw unhealthy(name, "stopped", state);
                }
                pause(budget(begun, pollInterval));
            }
        } catch (DeadlineExceeded e) {
            // The last known state is reused; the evidence fits in the reserved allowance.
            throw unhealthy(name, "failed its health check within " + startDeadline.toSeconds() + " s",
                    state != null ? state : inspect(name, EVIDENCE_STEP).output().strip());
        }
    }

    /** Signals that the work part of the start deadline is used up. */
    private static final class DeadlineExceeded extends RuntimeException {
        DeadlineExceeded() {
            super(null, null, false, false);
        }
    }

    /**
     * Time left for the next command until the work deadline (the start deadline minus the evidence allowance), at
     * most {@code limit}. Throws {@link DeadlineExceeded} when none is left.
     */
    private Duration budget(long begun, Duration limit) {
        Duration left = startDeadline.minus(EVIDENCE_ALLOWANCE).minusNanos(nanoTime.getAsLong() - begun);
        if (left.isZero() || left.isNegative()) {
            throw new DeadlineExceeded();
        }
        return left.compareTo(limit) < 0 ? left : limit;
    }

    private Result inspect(String name, Duration timeout) {
        return callQuietly(List.of("docker", "inspect", "-f", "{{.State.Status}} exit={{.State.ExitCode}}", name),
                timeout);
    }

    private Unavailable unhealthy(String name, String problem, String state) {
        Result logs = callQuietly(List.of("docker", "logs", "--tail", "40", name), EVIDENCE_STEP);
        return new Unavailable("Test Docker " + name + " " + problem + "; state: " + state + "; logs:\n"
                + logs.output().strip());
    }

    private void pause(Duration duration) {
        if (duration.isZero()) {
            return;
        }
        try {
            Thread.sleep(duration);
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

    /**
     * Runs a command whose failure the caller handles. An interrupt fails the command and stays set, so a shutdown
     * never reads as a lost test Docker.
     */
    private Result callQuietly(List<String> command, Duration timeout) {
        try {
            return docker.output(command, timeout);
        } catch (IOException e) {
            return new Result(-1, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(-1, "interrupted");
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
        return of(readBootstrap(bootstrap));
    }

    private static DistributionWorkerConfig.Hosted readBootstrap(Path bootstrap) {
        try {
            return DistributionJson.fromJson(Files.readString(bootstrap), DistributionWorkerConfig.Hosted.class);
        } catch (Exception invalid) {
            // The bootstrap carries credentials. Parser messages may quote it, so they are not passed on.
            throw new IllegalArgumentException("Cannot read hosted worker bootstrap");
        }
    }

    /** The sandbox of a hosted worker whose bootstrap was already read, managed through the runner's Docker CLI. */
    static HostedSandbox of(DistributionWorkerConfig.Hosted hosted) {
        return new HostedSandbox(hosted.reservationId(), hosted.image(), hosted.testSandbox(), hosted.exchange(),
                new ProcessDocker());
    }

    /** {@code start} or {@code remove} the sandbox of the bootstrap in {@code CITRUS_DIST_HOSTED_BOOTSTRAP}. */
    public static void main(String[] args) {
        String bootstrap = System.getenv("CITRUS_DIST_HOSTED_BOOTSTRAP");
        boolean slots = args.length == 2 && args[0].equals("slots");
        if (!slots && (args.length != 1 || !List.of("start", "remove").contains(args[0])) || bootstrap == null) {
            System.err.println("Usage: CITRUS_DIST_HOSTED_BOOTSTRAP=<file> HostedSandbox start|remove|slots <1|2>");
            System.exit(2);
        }
        if (slots) {
            try {
                System.out.println(slots(Path.of(bootstrap), args[1]));
                System.exit(0);
            } catch (IllegalArgumentException invalid) {
                System.err.println(invalid.getMessage());
                System.exit(2);
            }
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
