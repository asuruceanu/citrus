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
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.platform.engine.CancellationToken;

/** A private user-namespaced engine and a read-only fixture registry on one loopback-only network. */
final class HostedDockerDaemon implements AutoCloseable {
    private static final String ENGINE = "docker.io/library/docker@sha256:9e79b879b177fbd72c34376a3dd3d91747da5db49e1f560f76aea59561471977";
    private static final String REGISTRY = "docker.io/library/registry@sha256:a3d8aaa63ed8681a604f1dea0aa03f100d5895b6a58ace528858a7b332415373";
    private final String name;

    private HostedDockerDaemon(String name) {
        this.name = name;
    }

    String name() {
        return name;
    }

    static List<String> command(String name) {
        return List.of("docker", "run", "-d", "--rm", "--pull=never", "--name", name, "--runtime=sysbox-runc",
                "--network=none", "--memory=4g", "--pids-limit=2048", "--entrypoint=dockerd", ENGINE,
                "--host=unix:///var/run/docker.sock", "--host=tcp://127.0.0.1:2375", "--tls=false",
                "--registry-mirror=http://127.0.0.1:5000");
    }

    static HostedDockerDaemon start(String name, Path archive, CancellationToken cancel) throws IOException, InterruptedException {
        if (!name.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,100}")) throw new IllegalArgumentException("Invalid Docker daemon name");
        Path registry = archive.toAbsolutePath().resolveSibling("registry");
        if (!Files.isRegularFile(archive) || !Files.isDirectory(registry)) throw new StartFailure("Docker fixture archive or registry is missing");
        var daemon = new HostedDockerDaemon(name);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        try {
            require(command(name), null, cancel, deadline, "Could not start the isolated Docker engine");
            var registryCommand = List.of("docker", "run", "-d", "--rm", "--pull=never", "--name", name + "-registry",
                    "--network=container:" + name, "--read-only", "--user=65534:65534", "--cap-drop=ALL",
                    "--security-opt=no-new-privileges", "--pids-limit=64", "--memory=192m",
                    "--mount", "type=bind,src=" + registry + ",dst=/var/lib/registry,readonly",
                    "--mount", "type=bind,src=" + registry.resolveSibling("registry.yml") + ",dst=/etc/docker/registry/config.yml,readonly",
                    REGISTRY);
            require(registryCommand, null, cancel, deadline, "Could not start the isolated Docker fixture registry");
            waitUntil(List.of("docker", "exec", name, "docker", "info"), cancel, deadline);
            waitUntil(List.of("docker", "exec", name, "wget", "-qO", "/dev/null", "http://127.0.0.1:5000/v2/"), cancel, deadline);
            require(List.of("docker", "exec", "-i", name, "docker", "load"), archive, cancel, deadline,
                    "Could not load the offline Docker probe image");
            return daemon;
        } catch (IOException | RuntimeException | InterruptedException e) {
            daemon.close();
            throw e;
        }
    }

    static Path verifyProfile() {
        String archiveSetting = System.getenv("CITRUS_DIST_HOSTED_DOCKER_ARCHIVE");
        if (archiveSetting == null || archiveSetting.isBlank()) {
            throw new IllegalStateException("Docker-enabled reservation is missing its hosted fixture archive");
        }
        Path archive = Path.of(archiveSetting);
        var cancel = CancellationToken.disabled();
        try (var probe = start("ctd-probe-" + UUID.randomUUID(), archive, cancel)) {
            require(List.of("docker", "exec", probe.name, "docker", "run", "--rm", "--pull=never", "busybox:latest", "true"),
                    null, cancel, System.nanoTime() + TimeUnit.SECONDS.toNanos(10), "Isolated Docker fixture probe failed");
            return archive;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while checking isolated Docker", e);
        } catch (IOException e) {
            throw new IllegalStateException("Could not verify the isolated Docker runtime", e);
        }
    }

    private static void waitUntil(List<String> command, CancellationToken cancel, long deadline) throws IOException, InterruptedException {
        while (!run(command, null, cancel, deadline)) Thread.sleep(200);
    }

    private static void require(List<String> command, Path stdin, CancellationToken cancel, long deadline, String failure)
            throws IOException, InterruptedException {
        if (!run(command, stdin, cancel, deadline)) throw new StartFailure(failure);
    }

    private static boolean run(List<String> command, Path stdin, CancellationToken cancel, long deadline)
            throws IOException, InterruptedException {
        checkDeadline(cancel, deadline);
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD);
        if (stdin != null) builder.redirectInput(stdin.toFile());
        Process process = builder.start();
        try {
            while (!process.waitFor(100, TimeUnit.MILLISECONDS)) checkDeadline(cancel, deadline);
            return process.exitValue() == 0;
        } finally {
            if (process.isAlive()) process.destroyForcibly().onExit().join();
        }
    }

    private static void checkDeadline(CancellationToken cancel, long deadline) throws StartFailure {
        if (cancel.isCancellationRequested()) throw new StartFailure("Isolated Docker preparation cancelled");
        if (System.nanoTime() - deadline >= 0) throw new StartFailure("Isolated Docker preparation timed out");
    }

    static final class StartFailure extends IOException {
        StartFailure(String message) { super(message); }
    }

    @Override public void close() {
        HostedPartitionRunner.removeContainer(name + "-registry");
        HostedPartitionRunner.removeContainer(name);
    }
}
