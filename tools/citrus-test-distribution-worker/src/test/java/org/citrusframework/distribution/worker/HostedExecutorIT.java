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
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the executor command the worker builds against a real Docker engine, with a probe in place of the partition
 * runner. Needs a Docker engine and an image providing {@code bash} and a JDK, such as the worker image:
 * {@code CTD_EXECUTOR_IT_IMAGE=ctd-worker:local}.
 */
@EnabledIfEnvironmentVariable(named = "CTD_EXECUTOR_IT_IMAGE", matches = ".+")
class HostedExecutorIT {

    private static final String IMAGE = System.getenv("CTD_EXECUTOR_IT_IMAGE");
    /** The resolved path: macOS engines share /private/tmp and do not follow the /tmp link. */
    private static final Path SHORT_ROOT = realTmp();

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String network = "ctd-it-net-" + suffix;
    private final String service = "ctd-it-svc-" + suffix;
    private final List<Path> folders = new ArrayList<>();
    private Path input;
    private Path output;

    @BeforeEach
    void prepare() throws IOException {
        input = folder("in");
        output = folder("out");
    }

    @AfterEach
    void cleanUp() throws Exception {
        docker(List.of("rm", "-f", service));
        docker(List.of("network", "rm", network));
        for (Path folder : folders) {
            try (Stream<Path> walk = Files.walk(folder)) {
                walk.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            }
        }
    }

    @Test
    void attachedExecutorReachesTheServiceByAlias() throws Exception {
        assertEquals(0, docker(List.of("network", "create", network)).exit());
        assertEquals(0, docker(List.of("run", "-d", "--name", service, "--network", network,
                "--network-alias", "svc", "--entrypoint", "jwebserver", IMAGE, "-b", "0.0.0.0", "-p", "8000")).exit());
        ExecutorOptions options = new ExecutorOptions(network, Map.of(), null, 1024, 128, 256);

        Result result = probe(options, null, """
                for attempt in $(seq 1 30); do
                    if exec 3<>/dev/tcp/svc/8000 2>/dev/null; then
                        printf 'GET / HTTP/1.0\\r\\n\\r\\n' >&3
                        head -n 1 <&3
                        exit 0
                    fi
                    sleep 1
                done
                echo unreachable
                exit 1
                """);

        assertEquals(0, result.exit(), result.output());
        assertTrue(result.output().contains(" 200 "), result.output());
    }

    @Test
    void attachedExecutorSeesTheLauncherEnvironment() throws Exception {
        ExecutorOptions options = new ExecutorOptions(null, Map.of("PROBE_VALUE", "ok"), null, 1024, 128, 256);

        Result result = probe(options, null, "printenv PROBE_VALUE");

        assertEquals(0, result.exit(), result.output());
        assertEquals("ok", result.output().strip());
    }

    @Test
    void workFolderHasTheSameAbsolutePathInside() throws Exception {
        Path workDir = folder("work");
        ExecutorOptions options = new ExecutorOptions(null, Map.of(), workDir, 1024, 128, 256);
        Path partitionWork = HostedPartitionRunner.createPartitionWork(workDir);

        Result result = probe(options, partitionWork, "pwd; echo inside > probe.txt");

        assertEquals(0, result.exit(), result.output());
        assertEquals(partitionWork.toString(), result.output().strip());
        assertEquals("inside", Files.readString(partitionWork.resolve("probe.txt")).strip());
    }

    @Test
    void executorKeepsTheSafetyFloor() throws Exception {
        Result result = probe(ExecutorOptions.DEFAULT, null, """
                echo "uid=$(id -u)"
                if touch /etc/probe 2>/dev/null; then echo root-writable; else echo root-read-only; fi
                echo "$(grep CapEff /proc/self/status)"
                if [ -e /var/run/docker.sock ]; then echo docker-socket; else echo no-docker-socket; fi
                """);

        assertEquals(0, result.exit(), result.output());
        List<String> lines = result.output().lines().map(String::strip).toList();
        assertTrue(lines.contains("uid=10002"), result.output());
        assertTrue(lines.contains("root-read-only"), result.output());
        assertTrue(lines.stream().anyMatch(line -> line.matches("CapEff:\\s+0000000000000000")), result.output());
        assertTrue(lines.contains("no-docker-socket"), result.output());
    }

    @Test
    void defaultExecutorHasOnlyLoopback() throws Exception {
        Result result = probe(ExecutorOptions.DEFAULT, null, "ls /sys/class/net");

        assertEquals(0, result.exit(), result.output());
        assertEquals("lo", result.output().strip());
    }

    /** Runs the product command with the partition runner replaced by a bash script. */
    private Result probe(ExecutorOptions options, Path partitionWork, String script) throws Exception {
        List<String> command = new ArrayList<>(HostedPartitionRunner.command("ctd-it-exec-" + suffix, IMAGE, input,
                output, options, partitionWork));
        int entrypoint = command.indexOf("--entrypoint=java");
        assertTrue(entrypoint > 0, "The command no longer ends with the java entrypoint");
        List<String> probe = new ArrayList<>(command.subList(0, entrypoint));
        probe.addAll(List.of("--entrypoint=bash", IMAGE, "-c", script));
        return run(probe);
    }

    private Path folder(String prefix) throws IOException {
        // The work folder length is capped, so the name stays short: <tmp>/<letter><8 hex>.
        Path folder = Files.createDirectory(SHORT_ROOT.resolve(prefix.charAt(0) + suffix));
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwxrwxrwx"));
        folders.add(folder);
        return folder;
    }

    private static Path realTmp() {
        try {
            return Path.of("/tmp").toRealPath();
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static Result docker(List<String> arguments) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("docker");
        command.addAll(arguments);
        return run(command);
    }

    private static Result run(List<String> command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(120, TimeUnit.SECONDS), "Timed out: " + command);
        return new Result(process.exitValue(), output);
    }

    private record Result(int exit, String output) {
    }
}
