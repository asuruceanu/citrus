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

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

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

    /** Records every command and answers with the scripted result, or success with no output. */
    static final class RecordingDocker implements HostedSandbox.Docker {
        final List<List<String>> commands = Collections.synchronizedList(new ArrayList<>());
        final AtomicLong clock = new AtomicLong();
        Function<List<String>, HostedSandbox.Result> answer = command -> new HostedSandbox.Result(0, "");

        @Override
        public int run(List<String> command, Duration timeout) {
            return output(command, timeout).exitCode();
        }

        @Override
        public HostedSandbox.Result output(List<String> command, Duration timeout) {
            commands.add(List.copyOf(command));
            clock.addAndGet(Duration.ofSeconds(1).toNanos());
            return answer.apply(command);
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
        assertThat(run.subList(0, 9)).containsExactly("docker", "run", "-d", "--name", "ctd-test-docker-" + ID,
                "--network", "ctd-" + ID, "--network-alias", "test-docker");
        assertThat(run).containsAll(HostedSandbox.ENGINE_FLAGS)
                .contains("--memory=2048m", "--user=10003:10003")
                .containsSubsequence("--mount", "type=bind,src=" + exchange.resolve("test-work") + ",dst=/ctd-work")
                .doesNotContain("--privileged", "-p", "--publish")
                .noneMatch(arg -> arg.startsWith("--cap-add") || arg.startsWith("--publish") || arg.startsWith("-p=")
                        || arg.contains("/var/run/docker.sock"));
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

        assertThat(docker.commands).anyMatch(HostedSandboxTest::isHealthCheck);
        assertThat(String.join(" ", docker.commands.get(docker.commands.size() - 1))).contains("ctd-health /docker-init --version");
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
            if (command.get(1).equals("inspect")) return new HostedSandbox.Result(0, "exited exit=1");
            if (command.get(1).equals("logs")) return new HostedSandbox.Result(0, "newuidmap: write to uid_map failed");
            return new HostedSandbox.Result(isHealthCheck(command) ? 1 : 0, "");
        };
        var sandbox = sandbox(ISOLATED, docker);

        assertThatThrownBy(sandbox::start).isInstanceOf(HostedSandbox.Unavailable.class)
                .hasMessageContaining("ctd-test-docker-" + ID)
                .hasMessageContaining("exited exit=1")
                .hasMessageContaining("newuidmap: write to uid_map failed");
        assertThat(docker.clock.get()).isGreaterThanOrEqualTo(Duration.ofSeconds(150).toNanos());
        assertThat(docker.commands.stream().filter(HostedSandboxTest::isHealthCheck).count()).isGreaterThan(1);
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
