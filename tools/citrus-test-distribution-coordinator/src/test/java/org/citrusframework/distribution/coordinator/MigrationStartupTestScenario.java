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

package org.citrusframework.distribution.coordinator;

import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.http.WebSocket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.coordinator.WorkerTestClient.WsCollector;
import org.citrusframework.distribution.migration.BranchDatabaseFixture.RowKey;
import org.citrusframework.distribution.model.PartitionAssignPayload;
import org.citrusframework.distribution.model.WorkerRecord;
import org.citrusframework.distribution.model.WorkerRegisterPayload;
import org.citrusframework.distribution.model.WorkerState;
import org.citrusframework.distribution.model.WorkerWsMessage;
import org.citrusframework.distribution.store.DistributionStore.LendingPreference;
import org.flywaydb.core.api.exception.FlywayValidateException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.citrusframework.distribution.coordinator.WorkerTestClient.api;
import static org.citrusframework.distribution.coordinator.WorkerTestClient.connectWorker;
import static org.citrusframework.distribution.migration.BranchDatabaseFixture.EXTRA_PARTITION_ID;
import static org.citrusframework.distribution.migration.BranchDatabaseFixture.INITIAL_PARTITION_ID;
import static org.citrusframework.distribution.migration.BranchDatabaseFixture.LENDER_ID;
import static org.citrusframework.distribution.migration.BranchDatabaseFixture.SESSION_ID;
import static org.citrusframework.distribution.migration.BranchDatabaseFixture.migrationVersions;
import static org.citrusframework.distribution.migration.BranchDatabaseFixture.seed;
import static org.citrusframework.distribution.migration.BranchDatabaseFixture.snapshot;

/** The same public server startup scenarios run against file-backed HSQLDB and PostgreSQL. */
public final class MigrationStartupTestScenario {

    private MigrationStartupTestScenario() {
    }

    public static void assertRestoresPendingWork(DistributionCoordinatorConfig.Builder configBuilder) throws Exception {
        DistributionCoordinatorConfig config = configBuilder.host("127.0.0.1").port(0).build();
        try (Connection connection = connect(config)) {
            seed(connection);
        }

        try (var server = new DistributionCoordinatorServer(config)) {
            server.start();
            assertThat(server.store().listLendingPreferences(SESSION_ID)).containsExactly(
                    new LendingPreference(EXTRA_PARTITION_ID, SESSION_ID, List.of(INITIAL_PARTITION_ID), List.of(LENDER_ID)));

            List<WebSocket> workers = new ArrayList<>();
            try {
                var initial = assignment(register(server, workers, "initial-worker"));
                assertThat(initial.sessionId()).isEqualTo(SESSION_ID);
                assertThat(initial.partitionId()).isEqualTo(INITIAL_PARTITION_ID);
                assertThat(initial.systemProperties()).containsEntry("fixture", "enabled");

                // The initial worker still owns its batch. An eligible worker outside the preference
                // registers before the lender, who must still receive the extra batch.
                register(server, workers, "spare-worker");
                var extra = assignment(register(server, workers, LENDER_ID));
                assertThat(extra.sessionId()).isEqualTo(SESSION_ID);
                assertThat(extra.partitionId()).isEqualTo(EXTRA_PARTITION_ID);
            } finally {
                workers.forEach(WebSocket::abort);
            }
            awaitWorkerDisconnects(server);

            try (Connection connection = connect(config)) {
                assertThat(migrationVersions(connection)).containsExactly("0", "1", "2");
            }
        }

        try (var restarted = new DistributionCoordinatorServer(config)) {
            restarted.start();
            try (Connection connection = connect(config)) {
                assertThat(migrationVersions(connection)).containsExactly("0", "1", "2");
            }
        }
    }

    public static void assertRejectsInvalidHistory(DistributionCoordinatorConfig.Builder configBuilder) throws Exception {
        DistributionCoordinatorConfig bootConfig = configBuilder.host("127.0.0.1").port(0).build();
        try (Connection connection = connect(bootConfig)) {
            seed(connection);
        }

        int port;
        try (var server = new DistributionCoordinatorServer(bootConfig)) {
            server.start();
            port = server.port();
        }

        DistributionCoordinatorConfig config = configBuilder.port(port).build();
        Map<RowKey, Map<String, String>> before;
        int checksum;
        try (Connection connection = connect(config)) {
            checksum = v1Checksum(connection);
            setV1Checksum(connection, checksum ^ 1);
            // A successful restore would reset the saved BUSY worker to OFFLINE.
            try (var statement = connection.prepareStatement("UPDATE dist_workers SET state = 'BUSY' WHERE worker_id = ?")) {
                statement.setString(1, LENDER_ID);
                assertThat(statement.executeUpdate()).isEqualTo(1);
            }
            before = snapshot(connection);
        }

        try (var invalidServer = new DistributionCoordinatorServer(config); var probe = new Socket()) {
            assertThatThrownBy(invalidServer::start).isInstanceOf(FlywayValidateException.class)
                    .hasMessageContaining("Migration checksum mismatch for migration version 1");
            assertThatThrownBy(() -> probe.connect(new InetSocketAddress(config.host(), port), 2_000))
                    .isInstanceOf(ConnectException.class);
        }

        try (Connection connection = connect(config)) {
            assertThat(snapshot(connection)).isEqualTo(before);
            setV1Checksum(connection, checksum);
        }

        try (var server = new DistributionCoordinatorServer(config)) {
            server.start();
            assertThat(api("GET", server.baseUrl() + "/api/v1/sessions/" + SESSION_ID, null).statusCode()).isEqualTo(200);
            assertThat(server.store().listWorkers()).singleElement().satisfies(worker -> {
                assertThat(worker.workerId()).isEqualTo(LENDER_ID);
                assertThat(worker.state()).isEqualTo(WorkerState.OFFLINE);
            });
            try (Connection connection = connect(config)) {
                assertThat(migrationVersions(connection)).containsExactly("0", "1", "2");
            }
        }
    }

    private static Connection connect(DistributionCoordinatorConfig config) throws SQLException {
        return DriverManager.getConnection(config.jdbcUrl(), config.jdbcUsername(), config.jdbcPassword());
    }

    private static WsCollector register(DistributionCoordinatorServer server, List<WebSocket> workers, String workerId)
            throws InterruptedException {
        var collector = new WsCollector();
        workers.add(connectWorker(server.wsUrl(), collector, new WorkerRegisterPayload(workerId, "host", Map.of("jdk", "21"))));
        assertThat(collector.nextMessage().type()).isEqualTo(WorkerWsMessage.WORKER_REGISTERED);
        return collector;
    }

    private static PartitionAssignPayload assignment(WsCollector collector) throws InterruptedException {
        var message = collector.nextMessage();
        assertThat(message.type()).isEqualTo(WorkerWsMessage.PARTITION_ASSIGN);
        return DistributionJson.convert(message.payload(), PartitionAssignPayload.class);
    }

    private static void awaitWorkerDisconnects(DistributionCoordinatorServer server) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        WorkerRecord[] workers;
        do {
            var response = api("GET", server.baseUrl() + "/api/v1/workers", null);
            assertThat(response.statusCode()).isEqualTo(200);
            workers = DistributionJson.fromJson(response.body(), WorkerRecord[].class);
            if (Arrays.stream(workers).allMatch(worker -> worker.state() == WorkerState.OFFLINE)) {
                return;
            }
            Thread.sleep(15);
        } while (System.nanoTime() < deadline);
        assertThat(workers).extracting(WorkerRecord::state).containsOnly(WorkerState.OFFLINE);
    }

    private static int v1Checksum(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     SELECT "checksum" FROM "dist_schema_history" WHERE "version" = '1'
                     """)) {
            assertThat(rows.next()).isTrue();
            int checksum = rows.getInt(1);
            assertThat(rows.wasNull()).isFalse();
            return checksum;
        }
    }

    private static void setV1Checksum(Connection connection, int checksum) throws SQLException {
        try (var statement = connection.prepareStatement("""
                UPDATE "dist_schema_history" SET "checksum" = ? WHERE "version" = '1'
                """)) {
            statement.setInt(1, checksum);
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }
}
