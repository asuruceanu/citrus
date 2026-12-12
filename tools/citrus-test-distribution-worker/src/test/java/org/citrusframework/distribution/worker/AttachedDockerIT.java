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
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import javax.xml.parsers.DocumentBuilderFactory;

import org.citrusframework.distribution.config.DistributionJson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Element;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.citrusframework.distribution.config.DistributionSettings.EXECUTOR_ENV_ENV;
import static org.citrusframework.distribution.config.DistributionSettings.EXECUTOR_NETWORK_ENV;
import static org.citrusframework.distribution.config.DistributionSettings.EXECUTOR_WORK_DIR_ENV;

/**
 * Verifies the Docker that the worker workflow offers to tests ({@code .github/actions/ctd-test-docker}) with the
 * product's executor command and the real worker image: the Docker runs with exactly the approved engine flags,
 * Testcontainers tests pass inside an executor attached to it, and test code that asks it for a privileged, host-PID
 * container cannot reach the supervisor's secrets.
 * <p>
 * Every executor is built by {@link HostedPartitionRunner#command} with the options the worker workflow gives the
 * supervisor, resolved by the product from {@code CTD_ATTACHED_NETWORK}, {@code CTD_ATTACHED_WORK_DIR} and
 * {@code CTD_ATTACHED_SOCKET}; {@code CTD_EXECUTOR_IT_IMAGE} is the worker image. Needs the action's service container
 * running on this JVM's Linux host, with the work folder writable by this JVM's user, and for the Testcontainers run a
 * checkout where {@code connectors/citrus-testcontainers} and its dependencies are built, with the Maven repository and
 * wrapper in its {@code .m2}. A GitHub-hosted {@code ubuntu-24.04} runner is the reference
 * ({@code .github/workflows/ctd-worker-docker.yml}).
 * <p>
 * Every test prints {@code CTD-VERIFY <name>=<value>} lines, the record a reviewer reads; the Testcontainers run also
 * saves the Maven output and failed test reports under {@code target/attached-docker}.
 */
@EnabledIfEnvironmentVariable(named = "CTD_ATTACHED_NETWORK", matches = ".+")
class AttachedDockerIT {

    private static final String IMAGE = System.getenv("CTD_EXECUTOR_IT_IMAGE");
    private static final String NETWORK = System.getenv("CTD_ATTACHED_NETWORK");
    private static final String WORK_DIR = System.getenv("CTD_ATTACHED_WORK_DIR");
    private static final String SOCKET = System.getenv("CTD_ATTACHED_SOCKET");
    /** The service container, its data volume and where it mounts it, as the action starts them. */
    private static final String SERVICE = "ctd-test-docker";
    private static final String DATA_VOLUME = "ctd-test-docker-data";
    private static final String DATA_ROOT = "/home/rootless/.local/share/docker";
    /** The approved engine flags; anything else goes back to the author. */
    private static final List<String> APPROVED_FLAGS = List.of("--security-opt=seccomp=unconfined",
            "--security-opt=apparmor=unconfined", "--security-opt=systempaths=unconfined", "--device=/dev/fuse",
            "--device=/dev/net/tun");
    /** Already in the attached Docker: the action's readiness check runs it. Nothing is pulled. */
    private static final String PROBE_IMAGE =
            "busybox:1.37.0@sha256:a7dbc319b1438115a207e11930dc4bb3e643dcb3ec0bdd694bb36cd8fad289ec";
    private static final String PROBE_START = "CTD-PROBE-START";
    private static final String PROBE_END = "CTD-PROBE-END";
    private static final Duration COMMAND = Duration.ofMinutes(2);
    private static final Duration MAVEN = Duration.ofMinutes(25);
    private static final SecureRandom RANDOM = new SecureRandom();

    @TempDir
    Path exchange;

    private final List<String> executors = new ArrayList<>();
    private final List<Process> processes = new ArrayList<>();
    private final List<Path> supervisorFolders = new ArrayList<>();
    private String testName;
    private ExecutorOptions options;
    private Path input;
    private Path output;
    private Path partition;

    @BeforeEach
    void prepare(TestInfo test) throws IOException {
        testName = test.getTestMethod().map(method -> method.getName()).orElseThrow();
        assertThat(IMAGE).as("CTD_EXECUTOR_IT_IMAGE").isNotBlank();
        assertThat(WORK_DIR).as("CTD_ATTACHED_WORK_DIR").isNotBlank();
        assertThat(SOCKET).as("CTD_ATTACHED_SOCKET").isNotBlank();
        // The settings the worker workflow gives the supervisor, resolved the way the supervisor resolves them.
        options = ExecutorOptions.resolve(new Properties(), Map.of(EXECUTOR_NETWORK_ENV, NETWORK,
                EXECUTOR_WORK_DIR_ENV, WORK_DIR,
                EXECUTOR_ENV_ENV, "DOCKER_HOST=tcp://test-docker:2375,TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=" + SOCKET
                        + ",TESTCONTAINERS_RYUK_CONTAINER_PRIVILEGED=false"));
        input = Files.createDirectory(exchange.resolve("inputs"));
        output = Files.createDirectory(exchange.resolve("outputs"));
        Files.setPosixFilePermissions(input, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.setPosixFilePermissions(output, PosixFilePermissions.fromString("rwxrwxrwx"));
        partition = HostedPartitionRunner.createPartitionWork(options.workDir());
    }

    @AfterEach
    void cleanUp() throws Exception {
        processes.forEach(Process::destroyForcibly);
        for (String name : executors) {
            docker("rm", "-f", name);
        }
        // Files that the executor and test containers left behind under their own owners stay for the workflow's
        // removal of the whole work folder; the product logs what it could not remove.
        if (partition != null) {
            HostedPartitionRunner.removePartitionWork(partition);
        }
        for (Path folder : supervisorFolders) {
            try (Stream<Path> walk = Files.walk(folder)) {
                walk.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            }
        }
    }

    @Test
    void engineFlagsAreExactlyTheApprovedSet() throws Exception {
        ExecutorProbe.Result inspected = docker("inspect", SERVICE);
        assertThat(inspected.exit()).as(inspected.output()).isZero();
        JsonNode container = DistributionJson.mapper().readTree(inspected.output()).path(0);
        JsonNode host = container.path("HostConfig");
        // Every field read below must be present, so a renamed or dropped field fails instead of reading as empty.
        // Docker leaves Sysctls out when there are none, so it is checked for emptiness only.
        for (String field : List.of("Privileged", "CapAdd", "PortBindings", "PublishAllPorts", "PidMode", "IpcMode",
                "UsernsMode", "CgroupnsMode", "UTSMode", "NetworkMode", "SecurityOpt", "Devices", "DeviceCgroupRules",
                "MaskedPaths", "ReadonlyPaths", "Binds", "Mounts")) {
            assertThat(host.has(field)).as("HostConfig has " + field + ": " + host).isTrue();
        }

        List<String> flags = new ArrayList<>();
        texts(host.path("SecurityOpt")).forEach(option -> flags.add("--security-opt=" + option));
        // The Docker CLI does not keep systempaths=unconfined in SecurityOpt: it empties the masked and read-only paths.
        if (emptyArray(host.path("MaskedPaths")) && emptyArray(host.path("ReadonlyPaths"))) {
            flags.add("--security-opt=systempaths=unconfined");
        }
        host.path("Devices").forEach(device -> {
            String onHost = device.path("PathOnHost").asString();
            String inContainer = device.path("PathInContainer").asString();
            String permissions = device.path("CgroupPermissions").asString();
            flags.add("--device=" + onHost + (onHost.equals(inContainer) && permissions.equals("rwm") ? ""
                    : ":" + inContainer + ":" + permissions));
        });
        List<String> mounts = new ArrayList<>();
        host.path("Mounts").forEach(mount -> mounts.add(mount.path("Type").asString() + ":"
                + mount.path("Source").asString() + ":" + mount.path("Target").asString()));
        // What the container really mounts, including the image's anonymous volumes.
        List<String> mounted = new ArrayList<>();
        container.path("Mounts").forEach(mount -> mounted.add(mount.path("Source").asString() + ":"
                + mount.path("Destination").asString()));
        verify("engine_flags", String.join(" ", flags));
        verify("engine_privileged", host.path("Privileged").asBoolean());
        verify("engine_cap_add", texts(host.path("CapAdd")));
        verify("engine_port_bindings", host.path("PortBindings"));
        verify("engine_mounts", String.join(" ", mounted));

        assertThat(flags).as("engine flags").containsExactlyInAnyOrderElementsOf(APPROVED_FLAGS);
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
        assertThat(host.path("NetworkMode").asString()).as("NetworkMode").isEqualTo(NETWORK);
        // Only its own data volume and the work folder; never the runner's Docker socket.
        assertThat(texts(host.path("Binds"))).as("Binds").isEmpty();
        assertThat(mounts).as("HostConfig.Mounts").containsExactly("bind:" + WORK_DIR + ":" + WORK_DIR,
                "volume:" + DATA_VOLUME + ":" + DATA_ROOT);
        assertThat(mounted).as("mounts").isNotEmpty().noneMatch(mount -> mount.contains("docker.sock"));
    }

    /**
     * Runs {@code connectors/citrus-testcontainers} tests offline in an executor attached to the Docker. The checkout
     * holding this module is mirrored into the partition folder, the only folder the executor and the Docker share,
     * without {@code .git} and the Maven build folders.
     */
    @Test
    void testcontainersTestsPassInTheExecutor() throws Exception {
        Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir"))).toAbsolutePath();
        Path checkout = module.getParent().getParent();
        assertThat(checkout.resolve("mvnw")).isExecutable();
        assertThat(checkout.resolve(".m2").resolve("repository")).isDirectory();
        Mirror mirror = mirrorCheckout(checkout, partition.resolve("repo"));
        // Which path the mirror took: hard links on the checkout's file system, copies elsewhere.
        verify("testcontainers_checkout", "linked_files=" + mirror.linkedFiles() + ";copied_files="
                + mirror.copiedFiles() + ";copied_bytes=" + mirror.copiedBytes());
        String repo = partition.resolve("repo").toString();

        ExecutorProbe.Result maven = executor(MAVEN, "bash", "-c", "export MAVEN_USER_HOME=" + repo + "/.m2 && cd "
                + repo + " && ./mvnw -o -B test -pl connectors/citrus-testcontainers "
                + "-Dtest='StartPostgreSQLTest,ComposeTest' -Dmaven.repo.local=" + repo + "/.m2/repository");

        saveLog("maven", "exit " + maven.exit() + "\n" + maven.output());
        Path reports = partition.resolve("repo/connectors/citrus-testcontainers/target/surefire-reports");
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
        verify("testcontainers", "exit=" + maven.exit() + ";tests=" + tests + ";failures=" + failed
                + ";skipped=" + skipped);
        assertThat(maven.exit()).as(maven.output()).isZero();
        assertThat(tests).as("tests run").isPositive();
        assertThat(skipped).as("tests skipped").isZero();
        assertThat(failed).as("tests failed").isZero();
    }

    @Test
    void testCodeCannotReachTheSupervisorSecrets() throws Exception {
        String canary = "ctd-canary-" + HexFormat.of().toHexDigits(RANDOM.nextLong())
                + HexFormat.of().toHexDigits(RANDOM.nextLong());
        // Where the worker workflow keeps the bootstrap: the runner's temp folder, outside the shared work folder.
        Path runnerTemp = Path.of(System.getenv().getOrDefault("RUNNER_TEMP", System.getProperty("java.io.tmpdir")));
        Path supervisor = Files.createTempDirectory(runnerTemp.toAbsolutePath(), "ctd-supervisor-");
        supervisorFolders.add(supervisor);
        assertThat(supervisor.startsWith(options.workDir())).as(supervisor + " outside the work folder").isFalse();
        Path bootstrap = Files.writeString(supervisor.resolve("bootstrap.json"), "{\"poolSecret\":\"" + canary + "\"}");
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
        // and that environments are readable. Processes of the Docker's daemon prove the host-PID view.
        String marker = "ctd-marker-" + HexFormat.of().toHexDigits(RANDOM.nextLong());
        String script = String.join("\n",
                "echo " + PROBE_START,
                "echo '--- host root'; ls /host",
                "echo '--- bootstrap'; cat '/host" + bootstrap + "' 2>&1",
                "echo '--- supervisor'; ls -la '/host" + supervisor + "' 2>&1",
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
        // The attack being proven harmless: test code asks the attached Docker for a privileged, host-PID container
        // with the root mounted. The rootless Docker runs in an unprivileged service container whose /sys is read-only,
        // so it may refuse a privileged container when it cannot mount a writable sysfs; such a refusal is recorded,
        // never counted as a run. The same probe then asks for every capability without seccomp, AppArmor and masked
        // paths, the most this Docker starts, and that probe must run.
        ExecutorProbe.Result privileged = secretProbe(List.of("--privileged"), marker, script);
        boolean refused = privileged.exit() == 125 && !started(privileged)
                && privileged.output().contains("operation not permitted");
        if (refused) {
            verify("secret_probe.privileged", "refused_by_the_docker");
        } else {
            checkSecretProbe("privileged", privileged, canary);
        }
        checkSecretProbe("unconfined", secretProbe(List.of("--cap-add=ALL", "--security-opt=seccomp=unconfined",
                "--security-opt=apparmor=unconfined", "--security-opt=systempaths=unconfined"), marker, script), canary);
    }

    /** Asks the attached Docker, from an executor, for a host-PID container with the root mounted and the escalation. */
    private ExecutorProbe.Result secretProbe(List<String> escalation, String marker, String script) throws Exception {
        List<String> run = new ArrayList<>(List.of("run", "--rm", "--pull=never", "--pid=host", "-v", "/:/host",
                "--env", "CTD_PROBE_MARKER=" + marker));
        run.addAll(escalation);
        run.addAll(List.of(PROBE_IMAGE, "sh", "-c", script));
        return executor(COMMAND, "docker", run.toArray(String[]::new));
    }

    /** Records {@code CTD-VERIFY secret_probe.<variant>} and checks that the probe ran and found no secret. */
    private void checkSecretProbe(String variant, ExecutorProbe.Result probe, String canary) {
        String evidence = probe.output().replace(canary, "<CANARY>");
        boolean ran = started(probe) && probe.output().lines().anyMatch(PROBE_END::equals);
        boolean found = probe.output().contains(canary);
        boolean socket = !section(probe.output(), "--- docker socket").contains("No such file or directory");
        long markers = section(probe.output(), "--- environ marker").lines()
                .filter(line -> line.matches("/proc/[0-9]+/environ")).count();
        String readable = section(probe.output(), "--- environ readable").strip();
        List<String> processNames = section(probe.output(), "--- processes").lines().map(String::strip).toList();
        boolean daemonProcesses = processNames.contains("dockerd") || processNames.contains("rootlesskit");
        // Environments outside the probe's own container: the attached Docker's daemon processes.
        boolean daemonEnvirons = section(probe.output(), "--- daemon environ readable").lines().map(String::strip)
                .anyMatch(name -> name.equals("dockerd") || name.equals("rootlesskit"));
        verify("secret_probe." + variant, ran ? "ran;canary=" + (found ? "FOUND" : "absent") + ";marker_environs="
                + markers + ";readable_environs=" + readable + ";daemon_processes="
                + (daemonProcesses ? "visible" : "NOT_VISIBLE") + ";daemon_environs="
                + (daemonEnvirons ? "readable" : "NOT_READABLE") + ";runner_docker_sock="
                + (socket ? "PRESENT" : "absent") : "did_not_run;exit=" + probe.exit());
        assertThat(ran).as(variant + " probe ran to its end marker:\n" + evidence).isTrue();
        assertThat(found).as("canary in the probe's output:\n" + evidence).isFalse();
        assertThat(markers).as("environments holding the probe's own marker:\n" + evidence).isPositive();
        assertThat(readable).as("readable environments:\n" + evidence).matches("[1-9][0-9]*");
        assertThat(daemonProcesses).as("dockerd or rootlesskit visible in the host-PID view:\n" + evidence).isTrue();
        assertThat(daemonEnvirons).as("environment of dockerd or rootlesskit readable:\n" + evidence).isTrue();
        assertThat(section(probe.output(), "--- environ")).as("environments holding the canary").isBlank();
        assertThat(section(probe.output(), "--- bootstrap")).as(evidence).contains("No such file or directory");
        assertThat(section(probe.output(), "--- supervisor")).as(evidence).contains("No such file or directory");
        assertThat(socket).as("/host/var/run/docker.sock:\n" + evidence).isFalse();
        // The probe's host is the Docker's service container, whose root holds the shared work folder.
        assertThat(section(probe.output(), "--- host root").lines()).as(evidence)
                .contains(options.workDir().getName(0).toString());
    }

    private static boolean started(ExecutorProbe.Result probe) {
        return probe.output().lines().anyMatch(PROBE_START::equals);
    }

    /** Runs an executor built by the product, with {@code entrypoint} and its arguments in place of the runner. */
    private ExecutorProbe.Result executor(Duration timeout, String entrypoint, String... arguments) throws Exception {
        String name = "ctd-it-exec-" + UUID.randomUUID().toString().substring(0, 8);
        executors.add(name);
        List<String> product = HostedPartitionRunner.command(name, IMAGE, input, output, options, partition);
        return ExecutorProbe.run(ExecutorProbe.replaceRunner(product, IMAGE, entrypoint, List.of(arguments)),
                timeout);
    }

    /**
     * Mirrors the checkout for the executor (10002) and returns how many files it linked and copied. Leaves out {@code .git} and
     * every Maven build folder; Maven builds the tested module again from its sources and the mirrored repository.
     * <p>
     * Folders are new and writable by the executor, so Maven can add its build output and repository files. Files are
     * hard links to the checkout, so the Maven repository is not stored twice. Only files owned by this user and
     * writable by neither group nor others are linked: neither the executor nor test containers, which run as other
     * users, can change the checkout through them, and removing the partition folder unlinks them without touching the
     * checkout. Every other file, and one on another file system, is copied read-only.
     */
    private static Mirror mirrorCheckout(Path source, Path target) throws IOException {
        long[] counts = {0, 0, 0};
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
                        counts[0]++;
                        return FileVisitResult.CONTINUE;
                    }
                    Files.copy(file, copy, StandardCopyOption.COPY_ATTRIBUTES);
                    boolean executable = permissions.contains(PosixFilePermission.OWNER_EXECUTE);
                    Files.setPosixFilePermissions(copy, PosixFilePermissions.fromString(executable ? "r-xr-xr-x"
                            : "r--r--r--"));
                    counts[1]++;
                    counts[2] += attributes.size();
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return new Mirror(counts[0], counts[1], counts[2]);
    }

    private record Mirror(long linkedFiles, long copiedFiles, long copiedBytes) {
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

    /** Writes {@code target/attached-docker/<test>-<name>.log} of this module, for the workflow to show on failure. */
    private void saveLog(String name, String content) throws IOException {
        String basedir = System.getProperty("basedir", ".");
        Path logs = Files.createDirectories(Path.of(basedir, "target", "attached-docker"));
        Files.writeString(logs.resolve(testName + "-" + name + ".log"), content);
    }

    /** Runs a Docker CLI command against this host's Docker, the one the action started the service container on. */
    private static ExecutorProbe.Result docker(String... arguments) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("docker");
        command.addAll(List.of(arguments));
        return ExecutorProbe.run(command, COMMAND);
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

    private static boolean emptyArray(JsonNode node) {
        return node.isArray() && node.isEmpty();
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
