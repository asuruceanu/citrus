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

package org.citrusframework.mvn.distribution;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.citrusframework.distribution.coordinator.AuthenticatedTestCluster;
import org.citrusframework.distribution.coordinator.DistributionCoordinatorServer;
import org.citrusframework.distribution.testsupport.PostgresTestDatabase;
import org.citrusframework.distribution.worker.DistributionWorkerClient;
import org.citrusframework.distribution.worker.DistributionWorkerConfig;

import static org.assertj.core.api.Assertions.assertThat;

/** A coordinator with its own PostgreSQL database, one worker pool and workers, for tests that start Maven. */
final class SampleCluster implements AutoCloseable {

    private final List<DistributionWorkerClient> workers = new ArrayList<>();
    private DistributionCoordinatorServer coordinator;
    private SampleMavenBuild maven;

    private SampleCluster() {
    }

    /** Starts the coordinator and one worker for each given id; both keep their files in the directory. */
    static SampleCluster start(Path directory, String... workerIds) throws Exception {
        AuthenticatedTestCluster.trustTestCoordinator();
        SampleCluster cluster = new SampleCluster();
        try {
            cluster.startCoordinator(directory);
            for (String workerId : workerIds) {
                cluster.startWorker(directory, workerId);
            }
            return cluster;
        } catch (Throwable failure) {
            try (cluster) {
                throw failure;
            }
        }
    }

    private void startCoordinator(Path directory) throws Exception {
        coordinator = new DistributionCoordinatorServer(AuthenticatedTestCluster.configuration().port(0)
                .cacheDir(directory.resolve("coordinator-cache"))
                .jdbcUrl(PostgresTestDatabase.newDatabaseUrl())
                .jdbcUsername(PostgresTestDatabase.username())
                .jdbcPassword(PostgresTestDatabase.password())
                .build());
        AuthenticatedTestCluster identity = AuthenticatedTestCluster.start(coordinator);
        maven = new SampleMavenBuild(coordinator.baseUrl(), identity,
                SampleMavenBuild.trustCoordinatorAndPublicCas(directory.resolve("trust.p12")),
                SampleMavenBuild.extensionClasspath());
    }

    private void startWorker(Path directory, String workerId) throws Exception {
        var pool = AuthenticatedTestCluster.pool(coordinator);
        var worker = new DistributionWorkerClient(DistributionWorkerConfig.builder()
                .workerId(workerId)
                .coordinatorUrl(coordinator.baseUrl())
                .poolId(pool.pool().poolId())
                .registrationKeyId(pool.generatedKey().metadata().keyId())
                .registrationKey(pool.generatedKey().secretKey())
                .cacheDir(directory.resolve(workerId + "-cache"))
                .build());
        workers.add(worker);
        worker.start();
        assertThat(worker.awaitRegistration(10, TimeUnit.SECONDS)).as("%s registered", workerId).isTrue();
    }

    DistributionCoordinatorServer coordinator() {
        return coordinator;
    }

    /** Starts Maven builds that use this coordinator. */
    SampleMavenBuild maven() {
        return maven;
    }

    @Override
    public void close() {
        // The coordinator is closed after the workers, also when closing one of them fails.
        try (var openCoordinator = coordinator) {
            workers.forEach(DistributionWorkerClient::close);
        } finally {
            AuthenticatedTestCluster.restoreTrust();
        }
    }
}
