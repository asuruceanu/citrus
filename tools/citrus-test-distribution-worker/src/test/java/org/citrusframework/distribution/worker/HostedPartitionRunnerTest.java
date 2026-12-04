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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.citrusframework.distribution.cache.BlobCacheDirectory;
import org.citrusframework.distribution.model.ArtifactRef;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.CancellationToken;

import static org.assertj.core.api.Assertions.assertThat;

class HostedPartitionRunnerTest {
    @TempDir Path work;

    public static class Workload {
        @Test
        void writesReport() throws Exception {
            for (String name : List.of("GITHUB_TOKEN", "GITHUB_ENV", "ACTIONS_ID_TOKEN_REQUEST_TOKEN",
                    "ACTIONS_ID_TOKEN_REQUEST_URL", "CITRUS_DIST_HOSTED_BOOTSTRAP", "CITRUS_DIST_WORKER_REGISTRATION_KEY")) {
                if (System.getenv(name) != null) throw new AssertionError("Workload inherited " + name);
            }
            if (Files.exists(Path.of("/var/run/docker.sock")) || Files.exists(Path.of("/run/ctd/bootstrap.json"))) {
                throw new AssertionError("Supervisor resources visible in workload");
            }
            if (Files.exists(Path.of("/sys/class/net/eth0"))) throw new AssertionError("Unexpected external network");
            Files.createDirectories(Path.of("target/report"));
            Files.writeString(Path.of("target/report/passed"), "passed");
        }
    }

    @Test
    void executorHasTwoScopedMountsAndAnUnprivilegedIdentity() {
        var command = HostedPartitionRunner.command("fixture","image",work.resolve("in"),work.resolve("out"));
        assertThat(command).contains("--network=none","--read-only","--cap-drop=ALL","--user=10002:10002");
        assertThat(command.stream().filter("--mount"::equals)).hasSize(2);
        assertThat(command.toString()).doesNotContain("docker.sock", "ctd-supervisor", "GITHUB_", "--privileged");
    }

    @Test
    @EnabledIfEnvironmentVariable(named="CTD_TEST_WORKER_IMAGE", matches=".+")
    void executesPlainAndWorkspacePartitionsThroughThePackagedImage() throws Exception {
        var seeded = new BlobCacheDirectory(work.resolve("cache"));
        for (var outputs : List.of(List.<String>of(), List.of("target/report"))) {
            var assignment = ForkedPartitionRunnerTest.assignment(seeded, Map.of(), List.of(), outputs,
                    ForkedPartitionRunnerTest.unit(Workload.class, "writesReport"));
            try (var cache = WorkerFileCache.open(work.resolve("cache"), false, 0)) {
                PartitionBlobs blobs = new PartitionBlobs() {
                    public Path ensureCached(ArtifactRef ref) throws java.io.IOException { return cache.verifyOrInvalidate(ref.sha256()); }
                    public void uploadMissing(List<String> digests) throws java.io.IOException {
                        for (String id : digests) assertThat(cache.verifyOrInvalidate(id)).isRegularFile();
                    }
                    public ArtifactRef uploadTestLog(String session, Path file) { throw new AssertionError("Unexpected log upload"); }
                };
                var runner = new HostedPartitionRunner(work, System.getenv("CTD_TEST_WORKER_IMAGE"), cache, blobs);
                var events = new ArrayList<WorkerTestEventPayload>();
                var result = runner.execute(assignment, CancellationToken.disabled(), events::add);
                assertThat(result.success()).as(result.errorMessage()).isTrue();
                assertThat(events).anyMatch(e -> e.status().name().equals("PASSED"));
                assertThat(result.outputArtifacts()).hasSize(outputs.size());
            }
        }
    }
}
