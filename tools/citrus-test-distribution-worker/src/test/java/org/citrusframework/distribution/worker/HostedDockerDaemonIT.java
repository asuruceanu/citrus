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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.CancellationToken;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "CTD_TEST_HOSTED_DOCKER_ARCHIVE", matches = ".+")
class HostedDockerDaemonIT {

    @TempDir
    Path exchange;

    @Test
    void independentPartitionsCanPublishTheSamePortAndLeaveNoDaemonBehind() throws Exception {
        Path archive = Path.of(System.getenv("CTD_TEST_HOSTED_DOCKER_ARCHIVE"));
        HostedDockerDaemon.main(new String[] {archive.toString()});
        String prefix = "ctd-partition-" + UUID.randomUUID();
        String first = prefix + "-a-docker";
        String second = prefix + "-b-docker";
        try (var a = HostedDockerDaemon.start(first, archive, CancellationToken.create());
             var b = HostedDockerDaemon.start(second, archive, CancellationToken.create())) {
            // PostgreSQL is in the offline registry, not the preloaded BusyBox archive.
            assertThat(probe(first, "docker run --rm postgres:16-alpine postgres --version"))
                    .startsWith("postgres (PostgreSQL) 16.");
            startFixture(first, "first");
            startFixture(second, "second");
            assertThat(probe(first, "wget -qO- http://127.0.0.1:18080")).isEqualTo("first");
            assertThat(probe(second, "wget -qO- http://127.0.0.1:18080")).isEqualTo("second");
        }
        assertThat(output(List.of("docker", "ps", "-a", "--filter", "name=" + prefix, "--format", "{{.Names}}"))).isEmpty();
    }

    private void startFixture(String daemon, String message) throws Exception {
        probe(daemon, """
                set -eu
                test ! -S /var/run/docker.sock
                docker run -d --pull=never --name fixture -p 18080:80 busybox:latest \\
                  sh -c 'echo "$1" >/tmp/index.html; exec httpd -f -p 80 -h /tmp' sh %s >/dev/null
                for i in $(seq 1 30); do
                    if wget -qO /dev/null http://127.0.0.1:18080; then exit 0; fi
                    sleep 1
                done
                exit 1
                """.formatted(message));
    }

    private String probe(String daemon, String script) throws Exception {
        String client = System.getenv("CTD_TEST_HOSTED_DOCKER_CLIENT");
        var executor = HostedPartitionRunner.command(daemon + "-probe", client, exchange, exchange, daemon);
        // Exercise the production container options with a Docker CLI probe in place of the JUnit process.
        var command = new ArrayList<>(executor.subList(0, executor.indexOf("--entrypoint=java")));
        command.addAll(List.of("--entrypoint=sh", client, "-c", script));
        return output(command);
    }

    private static String output(List<String> command) throws Exception {
        var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            assertThat(process.waitFor(120, TimeUnit.SECONDS)).as("Docker command finished").isTrue();
            assertThat(process.exitValue()).as("Docker command succeeded").isZero();
            return new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip();
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor();
        }
    }
}
