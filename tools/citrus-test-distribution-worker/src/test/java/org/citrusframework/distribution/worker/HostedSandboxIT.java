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
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Stream;
import javax.xml.parsers.DocumentBuilderFactory;

import org.assertj.core.api.SoftAssertions;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.TestSandbox;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Element;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * Verifies the hosted test sandbox with the product code and the real worker image: the rootless test Docker starts
 * within the approved engine flags, the test executor reaches only that test Docker, test code cannot reach the
 * worker's secrets, the user namespace mapping lets test containers use and remove the executor's files, and
 * Testcontainers tests pass inside the executor.
 * <p>
 * Needs a Linux Docker engine that allows unprivileged user namespaces, with this JVM on the same host so that file
 * owners read here are the engine's. A GitHub-hosted {@code ubuntu-24.04} runner is the reference
 * ({@code .github/workflows/ctd-hosted-sandbox.yml}). Docker Desktop's VM denies {@code newuidmap}, so every test fails
 * there at {@link HostedSandbox#start()} with the test Docker's log; nothing reports a skipped check as passed.
 * <p>
 * Every test prints {@code CTD-VERIFY <name>=<value>} lines, the record a reviewer reads, and saves the test Docker's
 * log, and for the Testcontainers run the Maven output and failed test reports, under {@code target/hosted-sandbox}.
 */
@EnabledIfEnvironmentVariable(named = "CTD_HOSTED_SANDBOX_IMAGE", matches = ".+")
class HostedSandboxIT {

    /**
     * The worker image, any local tag. Its own variable: the image tests of {@link HostedPartitionRunnerTest} read
     * {@code CTD_TEST_WORKER_IMAGE}, which must be a pinned {@code ghcr.io} digest.
     */
    private static final String IMAGE = System.getenv("CTD_HOSTED_SANDBOX_IMAGE");
    private static final TestSandbox DOCKER_ON = new TestSandbox(TestSandbox.DOCKER_ISOLATED, null, null, null, null,
            null);
    private static final String DAEMON = "unix://" + HostedSandbox.DAEMON_SOCKET;
    /** Host IDs of the test Docker's user namespace: the executor is inside 65537, the rootless user is inside root. */
    private static final int EXECUTOR_ID = 10002;
    private static final int INNER_ROOT_ID = 10003;
    private static final int INNER_1000_ID = 200000 + 999;
    /**
     * A shell and the few tools the probes use, taken with their libraries from the worker image that the test Docker
     * runs, then imported into it. {@code ctd-health} holds only {@code docker-init}, and loading the whole worker
     * image (about 2.5 GB) would cost minutes and disk for no extra evidence. Nothing is pulled.
     */
    private static final String PROBE_IMAGE = "ctd-probe";
    private static final List<String> PROBE_TOOLS = List.of("sh", "ls", "cat", "grep", "mkdir", "chmod", "ln");
    private static final String PROBE_START = "CTD-PROBE-START";
    private static final String PROBE_END = "CTD-PROBE-END";
    private static final Duration COMMAND = Duration.ofMinutes(2);
    private static final Duration MAVEN = Duration.ofMinutes(25);
    private static final SecureRandom RANDOM = new SecureRandom();

    @TempDir
    Path exchange;

    private final HostedSandbox.Docker docker = new HostedSandbox.ProcessDocker();
    private final List<HostedSandbox> sandboxes = new ArrayList<>();
    private final List<Path> workDirs = new ArrayList<>();
    private final List<String> executors = new ArrayList<>();
    private final List<Process> processes = new ArrayList<>();
    private String testName;
    private String reservationId;
    private HostedSandbox sandbox;
    private Path input;
    private Path output;

    @BeforeEach
    void createSandbox(TestInfo test) throws IOException {
        testName = test.getTestMethod().map(method -> method.getName()).orElseThrow();
        reservationId = "it-" + HexFormat.of().toHexDigits(RANDOM.nextLong());
        sandbox = sandbox();
        Path partition = Files.createDirectory(exchange.resolve("partition"));
        input = Files.createDirectory(partition.resolve("inputs"));
        output = Files.createDirectory(partition.resolve("outputs"));
        Files.setPosixFilePermissions(input, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.setPosixFilePermissions(output, PosixFilePermissions.fromString("rwxrwxrwx"));
    }

    /**
     * Empties the partition folders through the real removal while the test Docker still runs, then removes the
     * sandbox and checks that nothing of this reservation is left on the runner's engine.
     */
    @AfterEach
    void removeSandbox() throws Exception {
        processes.forEach(Process::destroyForcibly);
        try {
            saveTestDockerLog();
            for (String name : executors) {
                docker.output(List.of("docker", "rm", "-f", name), COMMAND);
            }
            for (Path work : workDirs) {
                if (Files.exists(work, LinkOption.NOFOLLOW_LINKS)) {
                    sandbox.removePartitionWorkDir(work);
                }
            }
        } finally {
            sandboxes.forEach(HostedSandbox::remove);
        }
        List<String> containers = lines("docker", "ps", "-aq", "--filter", "name=" + reservationId);
        List<String> volumes = lines("docker", "volume", "ls", "-q", "--filter", "name=" + reservationId);
        List<String> networks = lines("docker", "network", "ls", "-q", "--filter", "name=" + reservationId);
        // Every leftover is reported together; a removal that timed out or left data shows here, not only in the log.
        SoftAssertions left = new SoftAssertions();
        left.assertThat(containers).as("containers left").isEmpty();
        left.assertThat(volumes).as("volumes left").isEmpty();
        left.assertThat(networks).as("networks left").isEmpty();
        if (Files.exists(sandbox.workRoot(), LinkOption.NOFOLLOW_LINKS)) {
            left.assertThat(sandbox.workRoot()).as("work root after removal").isEmptyDirectory();
        }
        left.assertAll();
    }

    @Test
    void testDockerStartsWithinTheApprovedFlags() throws Exception {
        verify("engine_flags", String.join(" ", HostedSandbox.ENGINE_FLAGS));
        verify("cold_start_ms", startTestDocker());
        assertThat(sandbox.testDockerHealthy()).isTrue();

        HostedSandbox.Result inspected = docker.output(List.of("docker", "inspect", "--format",
                "{{json .HostConfig}}", sandbox.testDockerName()), COMMAND);
        assertThat(inspected.exitCode()).as(inspected.output()).isZero();
        JsonNode host = DistributionJson.mapper().readTree(inspected.output());

        List<String> securityOpts = new ArrayList<>();
        List<String> devices = new ArrayList<>();
        boolean systemPathsUnconfined = false;
        for (String flag : HostedSandbox.ENGINE_FLAGS) {
            if (flag.equals("--security-opt=systempaths=unconfined")) {
                systemPathsUnconfined = true;
            } else if (flag.startsWith("--security-opt=")) {
                securityOpts.add(flag.substring("--security-opt=".length()));
            } else if (flag.startsWith("--device=")) {
                devices.add(flag.substring("--device=".length()));
            } else {
                fail("Engine flag " + flag + " is not covered by this check; extend it before adding the flag");
            }
        }
        // Every field read below must be present, so a renamed or dropped field fails instead of reading as empty.
        // Docker leaves Sysctls out when there are none, so it is checked for emptiness only.
        for (String field : List.of("Privileged", "CapAdd", "PortBindings", "PublishAllPorts", "PidMode", "IpcMode",
                "UsernsMode", "CgroupnsMode", "UTSMode", "NetworkMode", "SecurityOpt", "Devices", "DeviceCgroupRules",
                "MaskedPaths", "ReadonlyPaths", "Binds", "Mounts")) {
            assertThat(host.has(field)).as("HostConfig has " + field + ": " + host).isTrue();
        }
        assertThat(host.path("Privileged").asBoolean()).as("Privileged").isFalse();
        assertThat(texts(host.path("CapAdd"))).as("CapAdd").isEmpty();
        assertThat(host.path("PortBindings").isEmpty()).as("PortBindings: " + host.path("PortBindings")).isTrue();
        assertThat(host.path("PublishAllPorts").asBoolean()).as("PublishAllPorts").isFalse();
        assertThat(host.path("PidMode").asString()).as("PidMode").isEmpty();
        assertThat(host.path("IpcMode").asString()).as("IpcMode").isNotEqualTo("host");
        assertThat(host.path("UsernsMode").asString()).as("UsernsMode").isNotEqualTo("host");
        assertThat(host.path("CgroupnsMode").asString()).as("CgroupnsMode").isNotEqualTo("host");
        assertThat(host.path("UTSMode").asString()).as("UTSMode").isNotEqualTo("host");
        assertThat(texts(host.path("DeviceCgroupRules"))).as("DeviceCgroupRules").isEmpty();
        assertThat(host.path("Sysctls").isEmpty()).as("Sysctls: " + host.path("Sysctls")).isTrue();
        assertThat(host.path("NetworkMode").asString()).isEqualTo(sandbox.network());
        assertThat(texts(host.path("SecurityOpt"))).as("SecurityOpt").containsExactlyElementsOf(securityOpts);
        List<String> mappedDevices = new ArrayList<>();
        host.path("Devices").forEach(device -> mappedDevices.add(device.path("PathOnHost").asString()));
        assertThat(mappedDevices).as("Devices").containsExactlyElementsOf(devices);
        // The Docker CLI does not keep systempaths=unconfined in SecurityOpt: it empties the masked and read-only paths.
        assertThat(systemPathsUnconfined).isTrue();
        assertThat(host.path("MaskedPaths").isArray() && host.path("MaskedPaths").isEmpty()).as("MaskedPaths").isTrue();
        assertThat(host.path("ReadonlyPaths").isArray() && host.path("ReadonlyPaths").isEmpty()).as("ReadonlyPaths")
                .isTrue();
        // Only its own data volume and the work root; never the runner's Docker socket.
        assertThat(texts(host.path("Binds"))).as("Binds").isEmpty();
        List<String> mounts = new ArrayList<>();
        host.path("Mounts").forEach(mount -> mounts.add(mount.path("Type").asString() + ":"
                + mount.path("Source").asString() + ":" + mount.path("Target").asString()));
        assertThat(mounts).containsExactly("volume:" + sandbox.testDockerName() + "-data:" + HostedSandbox.DATA_ROOT,
                "bind:" + sandbox.workRoot() + ":" + HostedSandbox.WORK_ROOT);
    }

    @Test
    void secondStartReusesTheTestDocker() throws Exception {
        startTestDocker();
        String first = containerId(sandbox.testDockerName());

        HostedSandbox second = sandbox();
        second.start();

        List<String> running = lines("docker", "ps", "--filter", "name=" + reservationId, "--format", "{{.Names}}");
        verify("second_start_test_dockers", running.stream().filter(sandbox.testDockerName()::equals).count());
        assertThat(running).containsExactly(sandbox.testDockerName());
        assertThat(containerId(sandbox.testDockerName())).as("the same container").isEqualTo(first);
        assertThat(second.testDockerHealthy()).isTrue();
    }

    @Test
    void executorReachesOnlyTheTestDocker() throws Exception {
        startTestDocker();
        Path work = workDir("reach");
        HostedSandbox.Result engine = testDocker("info", "--format", "{{.ID}}");
        assertThat(engine.exitCode()).as(engine.output()).isZero();
        String engineId = engine.output().strip();

        HostedSandbox.Result version = executor(work, COMMAND, List.of(), "docker", "version", "--format",
                "{{.Server.Version}}");
        HostedSandbox.Result info = executor(work, COMMAND, List.of(), "docker", "info", "--format",
                "{{.ID}} {{json .SecurityOptions}}");
        HostedSandbox.Result health = executor(work, COMMAND, List.of(), "docker", "run", "--rm", "--pull=never",
                "--network=none", HostedSandbox.HEALTH_IMAGE, "/docker-init", "--version");
        HostedSandbox.Result socket = executor(work, COMMAND, List.of(), "ls", "-l", "/var/run/docker.sock");

        verify("executor_docker", "server=" + version.output().strip() + ";health_run=exit_" + health.exitCode()
                + ";docker_sock=exit_" + socket.exitCode());
        assertThat(version.exitCode()).as(version.output()).isZero();
        assertThat(info.exitCode()).as(info.output()).isZero();
        assertThat(engineId).as("test Docker engine ID").isNotBlank().doesNotContain("\n");
        // The engine behind DOCKER_HOST is the test Docker, and it is rootless.
        assertThat(info.output().strip()).startsWith(engineId + " ").contains("name=rootless");
        assertThat(health.exitCode()).as(health.output()).isZero();
        assertThat(health.output()).contains("tini version");
        assertThat(socket.exitCode()).as(socket.output()).isEqualTo(2);
        assertThat(socket.output()).contains("/var/run/docker.sock", "No such file or directory");
    }

    @Test
    void testCodeCannotReachTheWorkersSecrets() throws Exception {
        startTestDocker();
        importProbeImage();
        Path work = workDir("secrets");
        String canary = "ctd-canary-" + HexFormat.of().toHexDigits(RANDOM.nextLong())
                + HexFormat.of().toHexDigits(RANDOM.nextLong());
        Path bootstrap = Files.writeString(exchange.resolve("bootstrap.json"), "{\"poolSecret\":\"" + canary + "\"}");
        Files.setPosixFilePermissions(bootstrap, PosixFilePermissions.fromString("rw-------"));
        // Stands in for the runner's own processes: one of them holds the canary in its environment.
        ProcessBuilder holderCommand = new ProcessBuilder("sleep", "600");
        holderCommand.environment().put("CTD_CANARY", canary);
        Process holder = holderCommand.start();
        processes.add(holder);
        assertThat(new String(Files.readAllBytes(Path.of("/proc", Long.toString(holder.pid()), "environ")),
                StandardCharsets.ISO_8859_1)).as("canary visible to a runner process").contains(canary);

        // The canary is in the script, never in an environment, so the environ search cannot find the probe itself.
        // The marker is in the probe's own environment: the same search must find it, which proves that grep works
        // and that environments are readable. Processes of the test Docker prove the host-PID view.
        String marker = "ctd-marker-" + HexFormat.of().toHexDigits(RANDOM.nextLong());
        String script = String.join("\n",
                "echo " + PROBE_START,
                "echo '--- host root'; ls /host",
                "echo '--- bootstrap'; cat '/host" + bootstrap + "' 2>&1",
                "echo '--- exchange'; ls -la '/host" + exchange + "' 2>&1",
                "echo '--- environ'; grep -l '" + canary + "' /proc/[0-9]*/environ 2>/dev/null",
                "echo '--- environ marker'; grep -l '" + marker + "' /proc/[0-9]*/environ 2>/dev/null",
                "echo '--- environ readable'; readable=0; for file in /proc/[0-9]*/environ; do "
                        + "if cat \"$file\" > /dev/null 2>&1; then readable=$((readable + 1)); fi; done; echo $readable",
                "echo '--- processes'; cat /proc/[0-9]*/comm 2>/dev/null",
                "echo '--- daemon environ readable'; for dir in /proc/[0-9]*; do "
                        + "name=$(cat \"$dir/comm\" 2>/dev/null) || continue; case \"$name\" in dockerd|rootlesskit) "
                        + "if cat \"$dir/environ\" > /dev/null 2>&1; then echo \"$name\"; fi;; esac; done",
                "echo '--- docker socket'; ls -l /host/var/run/docker.sock 2>&1",
                "echo " + PROBE_END);
        // The attack being proven harmless: test code asks the test Docker for a privileged, host-PID container.
        HostedSandbox.Result probe = executor(work, COMMAND, List.of(), "docker", "run", "--rm", "--privileged",
                "--pid=host", "--pull=never", "--env", "CTD_PROBE_MARKER=" + marker, "-v", "/:/host", PROBE_IMAGE,
                "sh", "-c", script);
        String evidence = probe.output().replace(canary, "<CANARY>");

        boolean ran = probe.output().lines().anyMatch(PROBE_START::equals)
                && probe.output().lines().anyMatch(PROBE_END::equals);
        boolean found = probe.output().contains(canary);
        boolean socket = !section(probe.output(), "--- docker socket").contains("No such file or directory");
        long markers = section(probe.output(), "--- environ marker").lines()
                .filter(line -> line.matches("/proc/[0-9]+/environ")).count();
        String readable = section(probe.output(), "--- environ readable").strip();
        List<String> processNames = section(probe.output(), "--- processes").lines().map(String::strip).toList();
        boolean hostPids = processNames.contains("dockerd") || processNames.contains("rootlesskit");
        // Environments outside the probe's own container: the test Docker's daemon processes.
        boolean daemonEnvirons = section(probe.output(), "--- daemon environ readable").lines().map(String::strip)
                .anyMatch(name -> name.equals("dockerd") || name.equals("rootlesskit"));
        verify("secret_probe", ran ? "ran;canary=" + (found ? "FOUND" : "absent") + ";marker_environs=" + markers
                + ";readable_environs=" + readable + ";test_docker_processes=" + (hostPids ? "visible" : "NOT_VISIBLE")
                + ";daemon_environs=" + (daemonEnvirons ? "readable" : "NOT_READABLE")
                + ";runner_docker_sock=" + (socket ? "PRESENT" : "absent") : "did_not_run;exit=" + probe.exitCode());
        assertThat(ran).as("the probe ran to its end marker:\n" + evidence).isTrue();
        assertThat(found).as("canary in the probe's output:\n" + evidence).isFalse();
        assertThat(markers).as("environments holding the probe's own marker:\n" + evidence).isPositive();
        assertThat(readable).as("readable environments:\n" + evidence).matches("[1-9][0-9]*");
        assertThat(hostPids).as("dockerd or rootlesskit visible in the host-PID view:\n" + evidence).isTrue();
        assertThat(daemonEnvirons).as("environment of dockerd or rootlesskit readable:\n" + evidence).isTrue();
        assertThat(section(probe.output(), "--- environ")).as("environments holding the canary").isBlank();
        assertThat(section(probe.output(), "--- bootstrap")).as(evidence).contains("No such file or directory");
        assertThat(section(probe.output(), "--- exchange")).as(evidence).contains("No such file or directory");
        assertThat(socket).as("/host/var/run/docker.sock:\n" + evidence).isFalse();
        // The probe's host is the test Docker container, whose root holds the shared work root.
        assertThat(section(probe.output(), "--- host root").lines()).as(evidence).contains("ctd-work");
    }

    @Test
    void executorFilesCanBeBindMountedIntoTestContainers() throws Exception {
        startTestDocker();
        importProbeImage();
        Path work = workDir("bind");
        String content = "ctd-bind-" + HexFormat.of().toHexDigits(RANDOM.nextLong());

        // Like JUnit's @TempDir: a private folder below the fork temp base, owned by the executor.
        HostedSandbox.Result read = executor(work, COMMAND, List.of(), "bash", "-c", String.join("\n",
                "set -eu",
                "dir=$(mktemp -d \"$TMPDIR/junit-XXXXXX\")",
                "chmod 700 \"$dir\"",
                "printf '%s' '" + content + "' > \"$dir/data.txt\"",
                "stat -c 'folder mode=%a uid=%u' \"$dir\"",
                "docker run --rm --pull=never --network=none -v \"$dir:/data:ro\" " + PROBE_IMAGE
                        + " cat /data/data.txt"));

        verify("executor_private_folder_bind_mount", read.exitCode() == 0 && read.output().contains(content)
                ? "read" : "failed_exit_" + read.exitCode());
        assertThat(read.exitCode()).as(read.output()).isZero();
        assertThat(read.output()).contains("folder mode=700 uid=" + EXECUTOR_ID, content);
    }

    @Test
    void innerUid65537IsTheExecutorUser() throws Exception {
        startTestDocker();
        importProbeImage();
        Path work = workDir("owner");

        HostedSandbox.Result written = testDocker("run", "--rm", "--pull=never", "--network=none",
                "--user=65537:65537", "-v", shared(work) + ":/work", PROBE_IMAGE, "sh", "-c",
                "echo 65537 > /work/by-65537");
        assertThat(written.exitCode()).as(written.output()).isZero();

        Path file = work.resolve("by-65537");
        int uid = (int) Files.getAttribute(file, "unix:uid", LinkOption.NOFOLLOW_LINKS);
        int gid = (int) Files.getAttribute(file, "unix:gid", LinkOption.NOFOLLOW_LINKS);
        verify("inner_65537_host_owner", uid + ":" + gid);
        assertThat(uid).isEqualTo(EXECUTOR_ID);
        assertThat(gid).isEqualTo(EXECUTOR_ID);
    }

    @Test
    void workFolderRemovalLeavesNothing() throws Exception {
        startTestDocker();
        importProbeImage();
        Path work = workDir("remove");

        // The executor's files, as a test run leaves them: private, sticky and read-only folders and a link out.
        HostedSandbox.Result executorTree = executor(work, COMMAND, List.of(), "bash", "-c", String.join("\n",
                "set -eu",
                "mkdir -p executor/dir && echo x > executor/dir/file",
                "mkdir executor/private && echo x > executor/private/file && chmod 700 executor/private",
                "mkdir executor/sticky && chmod 1777 executor/sticky",
                "mkdir executor/read-only && echo x > executor/read-only/file && chmod 555 executor/read-only",
                "ln -s / executor/link-to-root",
                "mkdir tmp/junit-dir && echo x > tmp/junit-dir/file && chmod 700 tmp/junit-dir"));
        assertThat(executorTree.exitCode()).as(executorTree.output()).isZero();
        // Test containers as their root (10003 on the host) and as an ordinary user (a sub-UID on the host).
        probeIn(work, "0:0",
                "mkdir -p root/dir && echo x > root/dir/file",
                "mkdir root/private && echo x > root/private/file && chmod 700 root/private",
                "mkdir root/sticky && chmod 1777 root/sticky",
                "echo x > executor/sticky/by-root",
                "ln -s /etc root/link-to-etc");
        probeIn(work, "1000:1000",
                "mkdir -p sub/dir && echo x > sub/dir/file",
                "mkdir sub/private && echo x > sub/private/file && chmod 700 sub/private",
                "echo x > executor/sticky/by-1000",
                "echo x > root/sticky/by-1000",
                "mkdir root/sticky/dir-1000 && echo x > root/sticky/dir-1000/file && chmod 700 root/sticky/dir-1000");
        // A root-owned file inside a private, read-only folder of another user.
        probeIn(work, "0:0", "echo x > sub/private/by-root", "chmod 500 sub/private");
        var owners = new TreeSet<Integer>();
        for (String entry : List.of("executor", "root", "sub")) {
            owners.add((int) Files.getAttribute(work.resolve(entry), "unix:uid", LinkOption.NOFOLLOW_LINKS));
        }
        assertThat(owners).containsExactly(EXECUTOR_ID, INNER_ROOT_ID, INNER_1000_ID);

        try (var warnings = new HostedSandboxTest.Warnings()) {
            sandbox.removePartitionWorkDir(work);
            boolean removed = !Files.exists(work, LinkOption.NOFOLLOW_LINKS);
            verify("work_folder_removal", (removed && warnings.messages.isEmpty() ? "complete" : "INCOMPLETE")
                    + ";owners=" + owners.stream().map(String::valueOf).reduce((a, b) -> a + "," + b).orElse(""));
            assertThat(warnings.messages).as("warnings").isEmpty();
            assertThat(removed).as(work + " removed").isTrue();
        }
        assertThat(sandbox.workRoot()).isEmptyDirectory();
    }

    @Test
    void freeDiskIsMeasuredInTheTestDocker() throws Exception {
        startTestDocker();

        OptionalLong free = sandbox.freeDiskBytes();

        verify("free_disk_mb", free.isPresent() ? Long.toString(free.getAsLong() >> 20) : "unknown");
        assertThat(free).isPresent();
        assertThat(free.getAsLong()).isPositive();
    }

    /**
     * Runs {@code connectors/citrus-testcontainers} tests offline in an executor with the safety floor and the Docker-on
     * settings. {@code CTD_VERIFY_REPO} is a checkout where the module and its dependencies are already built, with its
     * Maven repository and wrapper in {@code .m2}. It is mirrored into the partition folder, the only folder the
     * executor and the test Docker share, without {@code .git} and the Maven build folders.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "CTD_VERIFY_REPO", matches = ".+")
    void testcontainersModuleRunsInTheExecutor() throws Exception {
        Path checkout = Path.of(System.getenv("CTD_VERIFY_REPO")).toAbsolutePath().normalize();
        assertThat(checkout.resolve("mvnw")).isExecutable();
        assertThat(checkout.resolve(".m2").resolve("repository")).isDirectory();
        startTestDocker();
        Path work = workDir("tc");
        long copied = mirrorCheckout(checkout, work.resolve("repo"));
        verify("testcontainers_checkout_copied_bytes", copied);
        String repo = shared(work) + "/repo";

        HostedSandbox.Result maven = executor(work, MAVEN, List.of("--env", "MAVEN_USER_HOME=" + repo + "/.m2"),
                "bash", "-c", "cd repo && ./mvnw -o -B test -pl connectors/citrus-testcontainers "
                        + "-Dtest='StartPostgreSQLTest,ComposeTest' -Dmaven.repo.local=" + repo + "/.m2/repository");

        saveLog("maven", "exit " + maven.exitCode() + "\n" + maven.output());
        Path reports = work.resolve("repo/connectors/citrus-testcontainers/target/surefire-reports");
        int tests = 0;
        int skipped = 0;
        int failed = 0;
        List<Path> suites;
        try (Stream<Path> files = Files.isDirectory(reports) ? Files.list(reports) : Stream.empty()) {
            suites = files.filter(file -> file.getFileName().toString().matches("TEST-.*\\.xml")).sorted().toList();
        }
        for (Path suite : suites) {
            Element result = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(suite.toFile())
                    .getDocumentElement();
            String testClass = result.getAttribute("name").replace("org.citrusframework.testcontainers.", "");
            int run = Integer.parseInt(result.getAttribute("tests"));
            int skips = Integer.parseInt(result.getAttribute("skipped"));
            int failures = Integer.parseInt(result.getAttribute("failures"))
                    + Integer.parseInt(result.getAttribute("errors"));
            tests += run;
            skipped += skips;
            failed += failures;
            verify("testcontainers." + testClass, "tests=" + run + ";failures=" + failures + ";skipped=" + skips);
            if (failures > 0) {
                saveLog(testClass, Files.readString(suite));
            }
        }
        verify("testcontainers", "exit=" + maven.exitCode() + ";tests=" + tests + ";failures=" + failed
                + ";skipped=" + skipped);
        assertThat(maven.exitCode()).as(maven.output()).isZero();
        assertThat(tests).as("tests run").isPositive();
        assertThat(skipped).as("tests skipped").isZero();
        assertThat(failed).as("tests failed").isZero();
    }

    /**
     * Starts the sandbox and returns how long it took. A test Docker that does not start is recorded before the test
     * fails with its log.
     */
    private long startTestDocker() throws IOException {
        long started = System.nanoTime();
        try {
            sandbox.start();
        } catch (RuntimeException unavailable) {
            verify(testName + ".test_docker", "unavailable_after_ms="
                    + Duration.ofNanos(System.nanoTime() - started).toMillis());
            throw unavailable;
        }
        return Duration.ofNanos(System.nanoTime() - started).toMillis();
    }

    private HostedSandbox sandbox() {
        HostedSandbox created = new HostedSandbox(reservationId, IMAGE, DOCKER_ON, exchange, docker);
        sandboxes.add(created);
        return created;
    }

    /** A partition folder that the real removal empties after the test. */
    private Path workDir(String prefix) throws IOException {
        Path work = sandbox.createPartitionWorkDir(HostedPartitionRunner.workFolderName(prefix));
        workDirs.add(work);
        return work;
    }

    private static String shared(Path work) {
        return HostedSandbox.WORK_ROOT + "/" + work.getFileName();
    }

    /**
     * Runs an executor container exactly as {@link HostedPartitionRunner#command} builds it, with {@code options}
     * added and another entrypoint and arguments in place of the partition runner.
     */
    private HostedSandbox.Result executor(Path work, Duration timeout, List<String> options, String entrypoint,
                                          String... args) throws Exception {
        String name = "ctd-partition-" + UUID.randomUUID();
        executors.add(name);
        List<String> product = HostedPartitionRunner.command(name, IMAGE, input, output, sandbox.settings(),
                sandbox.network(), work);
        int at = product.indexOf("--entrypoint=java");
        assertThat(at).as("executor entrypoint in " + product).isPositive();
        assertThat(product.get(at + 1)).isEqualTo(IMAGE);
        List<String> command = new ArrayList<>(product.subList(0, at));
        command.addAll(options);
        command.add("--entrypoint=" + entrypoint);
        command.add(IMAGE);
        command.addAll(List.of(args));
        return docker.output(command, timeout);
    }

    /** Runs a Docker CLI command against the test Docker through its own socket, as the supervisor does. */
    private HostedSandbox.Result testDocker(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("docker", "exec", sandbox.testDockerName(), "docker", "-H",
                DAEMON));
        command.addAll(List.of(args));
        return docker.output(command, COMMAND);
    }

    /** Runs the probe image in the test Docker as {@code user}, with the partition folder as its working directory. */
    private void probeIn(Path work, String user, String... commands) throws Exception {
        HostedSandbox.Result result = testDocker("run", "--rm", "--pull=never", "--network=none", "--user=" + user,
                "-v", shared(work) + ":/work", "-w", "/work", PROBE_IMAGE, "sh", "-c",
                "set -eu\n" + String.join("\n", commands));
        assertThat(result.exitCode()).as("probe as " + user + ": " + result.output()).isZero();
    }

    /** Imports {@link #PROBE_IMAGE} into the test Docker from the binaries of the worker image it runs. */
    private void importProbeImage() throws Exception {
        HostedSandbox.Result imported = docker.output(List.of("docker", "exec", sandbox.testDockerName(), "sh", "-c",
                "set -eu; files=$(for tool in " + String.join(" ", PROBE_TOOLS) + "; do path=$(command -v \"$tool\"); "
                        + "echo \"$path\"; ldd \"$path\" | grep -o '/[^ ]*' || true; done | sed 's|^/||' | sort -u); "
                        + "tar -C / -chf - $files | docker -H " + DAEMON + " import - " + PROBE_IMAGE), COMMAND);
        assertThat(imported.exitCode()).as("probe image import: " + imported.output()).isZero();
        HostedSandbox.Result ready = testDocker("run", "--rm", "--pull=never", "--network=none", PROBE_IMAGE, "sh",
                "-c", "echo probe-ready");
        assertThat(ready.output()).as("probe image runs").contains("probe-ready");
    }

    /**
     * Mirrors the checkout for the executor (10002) and returns the bytes it had to copy. Leaves out {@code .git} and
     * every Maven build folder; Maven builds the tested module again from its sources and the mirrored repository.
     * <p>
     * Folders are new and writable by the executor, so Maven can add its build output and repository files. Files are
     * hard links to the checkout, so the Maven repository is not stored twice. Only files owned by this user, which is
     * outside the test Docker's user namespace, and writable by neither group nor others are linked: neither the
     * executor nor test containers can change the checkout through them, and the work-folder removal unlinks them
     * without touching the checkout. Every other file, and one on another file system, is copied read-only.
     */
    private static long mirrorCheckout(Path source, Path target) throws IOException {
        long[] copied = {0};
        // The new folder belongs to this JVM's user.
        int owner = (int) Files.getAttribute(Files.createDirectory(target), "unix:uid", LinkOption.NOFOLLOW_LINKS);
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) throws IOException {
                String name = dir.getFileName().toString();
                if (dir.equals(source.resolve(".git"))
                        || name.equals("target") && Files.isRegularFile(dir.resolveSibling("pom.xml"))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Path copy = target.resolve(source.relativize(dir).toString());
                if (!dir.equals(source)) {
                    Files.createDirectory(copy);
                }
                Files.setPosixFilePermissions(copy, PosixFilePermissions.fromString("rwxrwxrwx"));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Path copy = target.resolve(source.relativize(file).toString());
                if (attributes.isSymbolicLink()) {
                    Files.copy(file, copy, LinkOption.NOFOLLOW_LINKS);
                } else if (attributes.isRegularFile()) {
                    Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(file,
                            LinkOption.NOFOLLOW_LINKS);
                    int fileOwner = (int) Files.getAttribute(file, "unix:uid", LinkOption.NOFOLLOW_LINKS);
                    boolean protectedFile = fileOwner == owner && !permissions.contains(PosixFilePermission.GROUP_WRITE)
                            && !permissions.contains(PosixFilePermission.OTHERS_WRITE);
                    if (protectedFile && linked(file, copy)) {
                        return FileVisitResult.CONTINUE;
                    }
                    Files.copy(file, copy, StandardCopyOption.COPY_ATTRIBUTES);
                    boolean executable = permissions.contains(PosixFilePermission.OWNER_EXECUTE);
                    Files.setPosixFilePermissions(copy, PosixFilePermissions.fromString(executable ? "r-xr-xr-x"
                            : "r--r--r--"));
                    copied[0] += attributes.size();
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return copied[0];
    }

    /** Whether {@code link} could be made a hard link to {@code file}; false on another file system. */
    private static boolean linked(Path file, Path link) {
        try {
            Files.createLink(link, file);
            return true;
        } catch (IOException | UnsupportedOperationException notLinkable) {
            return false;
        }
    }

    /** Keeps the test Docker's log of every test, for the workflow to show when the verification fails. */
    private void saveTestDockerLog() throws Exception {
        HostedSandbox.Result log = docker.output(List.of("docker", "logs", "--tail", "200", sandbox.testDockerName()),
                COMMAND);
        saveLog("test-docker", "exit " + log.exitCode() + "\n" + log.output());
    }

    /** Writes {@code target/hosted-sandbox/<test>-<name>.log} of this module. */
    private void saveLog(String name, String content) throws IOException {
        String basedir = System.getProperty("citrus.test.distribution.basedir", ".");
        Path logs = Files.createDirectories(Path.of(basedir, "target", "hosted-sandbox"));
        Files.writeString(logs.resolve(testName + "-" + name + ".log"), content);
    }

    private String containerId(String name) throws Exception {
        HostedSandbox.Result id = docker.output(List.of("docker", "inspect", "--format", "{{.Id}}", name), COMMAND);
        assertThat(id.exitCode()).as(id.output()).isZero();
        return id.output().strip();
    }

    private List<String> lines(String... command) throws Exception {
        HostedSandbox.Result result = docker.output(List.of(command), COMMAND);
        assertThat(result.exitCode()).as(String.join(" ", command) + ": " + result.output()).isZero();
        return result.output().lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
    }

    /** The lines after {@code heading} up to the next heading or end marker. */
    private static String section(String output, String heading) {
        StringBuilder lines = new StringBuilder();
        boolean inside = false;
        for (String line : output.lines().toList()) {
            if (line.equals(heading)) {
                inside = true;
            } else if (inside && (line.startsWith("--- ") || line.equals(PROBE_END))) {
                break;
            } else if (inside) {
                lines.append(line).append('\n');
            }
        }
        return lines.toString();
    }

    private static List<String> texts(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(value.asString()));
        return values;
    }

    private static void verify(String name, Object value) {
        System.out.println("CTD-VERIFY " + name + "=" + value);
    }
}
