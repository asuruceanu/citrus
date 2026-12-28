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

package org.citrusframework.distribution.store;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.RunnerContract;
import org.citrusframework.distribution.model.AgentPoolRecord;
import org.citrusframework.distribution.model.BuildSessionRecord;
import org.citrusframework.distribution.model.CoordinatorEvent;
import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.OutputChunk;
import org.citrusframework.distribution.model.PartitionRecord;
import org.citrusframework.distribution.model.PartitionState;
import org.citrusframework.distribution.model.RegistrationKeyRecord;
import org.citrusframework.distribution.model.SessionStatus;
import org.citrusframework.distribution.model.SessionSummary;
import org.citrusframework.distribution.model.SubmitWorkRequest;
import org.citrusframework.distribution.model.SubmitWorkResponse;
import org.citrusframework.distribution.model.TestExecutionRecord;
import org.citrusframework.distribution.model.TestHistorySummary;
import org.citrusframework.distribution.model.TestLogRecord;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.TestOutputState;
import org.citrusframework.distribution.model.UsageSampleRecord;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerCacheStats;
import org.citrusframework.distribution.model.WorkerRecord;
import org.citrusframework.distribution.model.WorkerState;
import org.citrusframework.distribution.model.WorkerWarning;
import org.citrusframework.distribution.model.WorkerWarningCode;
import org.citrusframework.distribution.provisioning.WorkerReservation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.citrusframework.distribution.testsupport.PostgresTestDatabase.newDatabaseUrl;
import static org.citrusframework.distribution.testsupport.PostgresTestDatabase.username;
import static org.citrusframework.distribution.testsupport.PostgresTestDatabase.password;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

class JdbcDistributionStoreTest {


    @Test
    void storesWholeEndpointNamesAtTheColumnBoundaryForIndividualAndBatchWrites() {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            String first = "jms:\"queue\"\\path/🚀";
            String second = "a".repeat(4096 - DistributionJson.toJson(List.of(first, "")).length());
            var exact = List.of(first, second);
            assertThat(DistributionJson.toJson(exact)).hasSize(4096);

            store.saveTestExecution(localResult("individual", exact));
            var overflowing = List.of(first, second, "discarded from bounded projection");
            var event = new CoordinatorEvent(0, "test.event", "s", "local", "mac", 2, Map.of("endpoints", overflowing));
            store.appendLocalTestEvents(List.of(new DistributionStore.TestEventWrite(event, localResult("batch", overflowing))));
            store.saveTestExecution(localResult("oversized", List.of("z".repeat(4096))));

            assertThat(store.findLocalDeliveries("s", "mac", List.of("individual", "batch")))
                    .hasSize(2).allSatisfy(result -> assertThat(result.endpoints()).isEqualTo(exact));
            assertThat(store.findLocalDeliveries("s", "mac", List.of("oversized"))).singleElement()
                    .satisfies(result -> assertThat(result.endpoints()).isEmpty());
            List<CoordinatorEvent> journal = new ArrayList<>();
            store.replayEvents("s", 0, 0, journal::add);
            assertThat(journal).singleElement().satisfies(saved -> assertThat(saved.data().get("endpoints")).isEqualTo(overflowing));
        }
    }

    @Test
    void readsLegacyTruncatedEndpointArraysForSessionDetailAndLocalReceipts() throws Exception {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            store.saveTestExecution(localResult("prefix", List.of()));
            store.saveTestExecution(localResult("invalid", List.of()));
            String complete = "prefix with \"quotes\" and \\ and , and ]";
            String legacy = DistributionJson.toJson(List.of(complete, "z".repeat(4096))).substring(0, 4096);
            try (var conn = store.connection()) {
                JdbcAccountStore.update(conn, "UPDATE dist_test_executions SET endpoints_json=? WHERE id='prefix'", legacy);
                JdbcAccountStore.update(conn, "UPDATE dist_test_executions SET endpoints_json='broken' WHERE id='invalid'");
            }

            var receipts = store.findLocalDeliveries("s", "mac", List.of("prefix", "invalid"));
            assertThat(receipts).extracting(TestExecutionRecord::id, TestExecutionRecord::endpoints)
                    .containsExactlyInAnyOrder(tuple("prefix", List.of(complete)), tuple("invalid", List.of()));
            assertThat(store.listTestExecutions("s")).containsExactlyInAnyOrderElementsOf(receipts);
        }
    }

    private static TestExecutionRecord localResult(String id, List<String> endpoints) {
        return new TestExecutionRecord(id, "s", "local", "mac", id, "Test", "method", TestOutcomeStatus.PASSED,
                1, 1, false, null, null, endpoints, 2, id);
    }

    @Test
    void migratesOriginalResultIdentityOnPostgresAndHsqlWithoutGuessingUnlinkedRows() throws Exception {
        verifyResultIdentityUpgrade(newDatabaseUrl(), username(), password());
        verifyResultIdentityUpgrade("jdbc:hsqldb:mem:identity_" + UUID.randomUUID(), "SA", "");
    }

    private static void verifyResultIdentityUpgrade(String url, String username, String password) throws Exception {
        try (var store = new JdbcDistributionStore(url, username, password)) {
            boolean postgres = url.startsWith("jdbc:postgresql:");
            org.flywaydb.core.Flyway.configure().dataSource(store.dataSource()).target("17")
                    .table("dist_schema_history").locations("classpath:org/citrusframework/distribution/migration")
                    .placeholders(Map.of("longTextType", JdbcDistributionStore.resolveLongTextType(url),
                            "failureOutputType", JdbcDistributionStore.resolveBinaryType(url), "postgresOnly", postgres ? "" : "-- ", "hsqldbOnly", postgres ? "-- " : ""))
                    .load().migrate();
            String prefix = "legacy name ".repeat(60);
            String standalone = prefix + "standalone";
            String first = prefix + "first";
            String later = prefix + "later";
            try (var conn = store.connection()) {
                insertLegacyRemoteTest(conn, "single", "single", standalone);
                insertLegacyRemoteTest(conn, "batch-0", "batch", first);
                insertLegacyRemoteTest(conn, "batch-1", null, later);
            }
            store.initialize();
            store.initialize(); // An already upgraded store can open again without changing rows.

            var persisted = new TestExecutionRecord("new", "s", "p", "worker", "unit", "Test",
                    prefix + "new", TestOutcomeStatus.PASSED, 1L, 1, false, null, null, List.of(), 3L, null);
            store.saveTestExecution(persisted);
            assertThat(store.listTestExecutions("s")).hasSize(4)
                    .allSatisfy(result -> assertThat(result.testName()).isEqualTo(prefix.substring(0, 512)));
            assertThat(store.listTestExecutionsForRecovery("s")).extracting(TestExecutionRecord::id, TestExecutionRecord::testName)
                    .containsExactlyInAnyOrder(tuple("single", standalone), tuple("batch-0", first),
                            tuple("batch-1", prefix.substring(0, 512)), tuple("new", persisted.testName()));
        }
    }

    private static void insertLegacyRemoteTest(Connection conn, String id, String receipt, String name) throws Exception {
        JdbcAccountStore.update(conn, """
                INSERT INTO dist_test_executions (id, session_id, partition_id, worker_id, work_unit_key, class_name,
                    test_name, status, recorded_at)
                VALUES (?, 's', 'p', 'worker', 'unit', 'Test', ?, 'FAILED', 2)
                """, id, name.substring(0, 512));
        var event = new CoordinatorEvent(0, "test.event", "s", "p", "worker", 2L,
                Map.of("workUnitKey", "unit", "className", "Test", "testName", name));
        JdbcAccountStore.update(conn, """
                INSERT INTO dist_events (session_id, partition_id, delivery_id, event_json)
                VALUES ('s', 'p', ?, ?)
                """, receipt, DistributionJson.toJson(event));
    }

    @Test
    void upgradesVersionSevenRecordsOnHsql() throws Exception {
        verifyOldRows("jdbc:hsqldb:mem:version_seven", "SA", "");
    }

    static void verifyOldRows(String url, String username, String password) throws Exception {
        try (var store = new JdbcDistributionStore(url, username, password)) {
            boolean pg = url.startsWith("jdbc:postgresql:");
            org.flywaydb.core.Flyway.configure().dataSource(store.dataSource()).target("7")
                    .table("dist_schema_history").locations("classpath:org/citrusframework/distribution/migration")
                    .placeholders(Map.of("longTextType", JdbcDistributionStore.resolveLongTextType(url),
                            "failureOutputType", JdbcDistributionStore.resolveBinaryType(url), "postgresOnly", pg ? "" : "-- ", "hsqldbOnly", pg ? "-- " : ""))
                    .load().migrate();
            try (var conn = store.connection()) {
                JdbcAccountStore.update(conn, "INSERT INTO dist_sessions(session_id,status) VALUES ('legacy','PASSED')");
                JdbcAccountStore.update(conn, """
                        INSERT INTO dist_work_submissions(session_id, submission_id, response_json, recorded_at, request_json)
                        VALUES ('legacy','first','{}',1,'{"systemProperties":{"skipITs":"true","private.setting":"secret"}}')
                        """);
                JdbcAccountStore.update(conn, """
                        INSERT INTO dist_partitions(partition_id, session_id, attempt, state, started_at, finished_at)
                        VALUES ('old-attempt', 'legacy', 1, 'COMPLETED', 100, 140)
                        """);
                JdbcAccountStore.update(conn, """
                        INSERT INTO dist_agent_pools(pool_id,display_name,capabilities_json,priority_order,created_at,updated_at)
                        VALUES ('old-pool','Existing pool','{}',1,1,1)
                        """);
                JdbcAccountStore.update(conn, "INSERT INTO dist_usage_samples VALUES (?,?)", 10L, """
                        {"sampledAt":10,"activeJobs":[{"activePartitions":1}],"pools":[{"poolId":"old-pool"}]}
                        """);
            }
            store.initialize();
            assertThat(store.findMavenSubmission("legacy")).hasValueSatisfying(snapshot -> {
                assertThat(snapshot.workSubmissionId()).isEqualTo("first");
                assertThat(snapshot.properties()).containsEntry("skipITs", "true").containsEntry("private.setting", "[hidden]");
            });
            assertThat(store.listPartitions("legacy")).singleElement().satisfies(attempt -> {
                assertThat(attempt.finishedAt() - attempt.startedAt()).isEqualTo(40);
                assertThat(attempt.timing()).isNull();
            });
            assertThat(store.findSession("legacy").orElseThrow().submissionOrigin()).isNull();
            assertThat(store.findAgentPool("old-pool").orElseThrow().provisioningRevision()).isNull();
            var sample = store.listUsageSamples(1, 20).getFirst();
            assertThat(sample.activeJobs().getFirst().selectedPoolId()).isNull();
            assertThat(sample.pools().getFirst().eligibleForUnbound()).isNull();
            assertThat(store.workerReservations().outstanding()).isEmpty();
        }
    }

    @Test
    void limitsReservationsAndRecordsAdmissionsAtomicallyOnHsql() throws Exception {
        try (var store = new JdbcDistributionStore("jdbc:hsqldb:mem:worker_reservations", "SA", "")) {
            store.initialize();
            verifyWorkerReservations(store);
        }
    }

    static void verifyWorkerReservations(JdbcDistributionStore store) throws Exception {
        var reservations = store.workerReservations();
        store.upsertAgentPool(new AgentPoolRecord(
                "pool", "On demand", Map.of(), 1, 1, 1));
        var settings = Map.of("credential", "test-alias");
        long revision = reservations.configure("pool", 0, new JdbcWorkerReservationStore.Configuration(
                "fixture", Map.of("os", "linux"), settings, 1, 600_000));
        assertThat(revision).isEqualTo(1);
        assertThat(store.listAgentPools()).singleElement().extracting(AgentPoolRecord::providerId).isEqualTo("fixture");
        for (String id : List.of("a", "b")) {
            store.saveSession(new BuildSessionRecord(id, id, "main", "abc", SessionStatus.RUNNING,
                    1, 0, 0, 0, 0, 0, 0, 0, 0, 0));
            reservations.bindSession(id, "pool", revision, "launcher", "verifier", 1000, 1);
            store.provisioningAudit().open(id, "pool", id, "launcher", "DEMAND", 1);
        }
        var gate = new java.util.concurrent.CountDownLatch(1);
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(() -> {
                gate.await();
                return reservations.reserve("r-a", "a", "a", "ACCEPTED", Map.of(), 2);
            });
            var b = executor.submit(() -> {
                gate.await();
                return reservations.reserve("r-b", "b", "b", "ACCEPTED", Map.of(), 2);
            });
            gate.countDown();
            assertThat(List.of(a.get(), b.get())).containsExactlyInAnyOrder(true, false);
        }
        var occupied = reservations.outstanding();
        assertThat(occupied).hasSize(1);
        var first = occupied.getFirst();
        String session = first.reservation().sessionId();
        String id = first.reservation().reservationId();
        assertThat(first.reservation().settings()).isEqualTo(settings);
        assertThat(reservations.reserve(id, session, session, "ACCEPTED", Map.of(), 3)).isTrue();
        assertThat(store.provisioningAudit().events(session, 0, 20)).hasSize(1);
        var audit = store.provisioningAudit();
        assertThat(audit.operations(null, null, null, null, "PoOl", null, 0, 20)).hasSize(2);
        assertThat(audit.operations(null, null, null, null, "%", null, 0, 20)).isEmpty();
        assertThat(audit.operations(null, null, "PASSED", null, session, "WAITING", 0, 20))
                .singleElement().extracting(JdbcProvisioningAuditStore.Operation::operationOutcome).isEqualTo("WAITING");
        assertThat(reservations.claimDispatch(id, 4)).isTrue();
        assertThat(reservations.claimDispatch(id, 5)).isFalse();
        assertThat(reservations.outstanding().getFirst().dispatchClaimed()).isTrue();

        // Expansion admits the other session on its original configuration revision.
        reservations.configure("pool", revision, new JdbcWorkerReservationStore.Configuration(
                "fixture", Map.of("os", "linux"), Map.of("credential", "rotated"), 12, 600_000));
        String other = session.equals("a") ? "b" : "a";
        assertThatThrownBy(() -> reservations.reserve("rolled-back", other, "missing-operation", "ACCEPTED", Map.of(), 6))
                .isInstanceOf(IllegalStateException.class);
        assertThat(reservations.outstanding()).hasSize(1);
        // Force an audit insert failure after the business insert. The slot must roll back with it.
        store.transact("seed duplicate event ID", conn -> {
            JdbcProvisioningAuditStore.append(conn, new JdbcProvisioningAuditStore.Event(0, "conflict/RESERVED", other,
                    null, null, 1, JdbcProvisioningAuditStore.Source.COORDINATOR, JdbcProvisioningAuditStore.Step.RESERVED,
                    JdbcProvisioningAuditStore.Outcome.FAILED, null, 6));
            return null;
        });
        assertThatThrownBy(() -> reservations.reserve("conflict", other, other, "ACCEPTED", Map.of(), 6))
                .isInstanceOf(IllegalStateException.class);
        assertThat(reservations.outstanding()).hasSize(1);
        for (int i = 1; i < 12; i++) {
            assertThat(reservations.reserve("extra-" + i, other, other, "ACCEPTED", Map.of(), 6)).isTrue();
        }
        assertThat(reservations.reserve("over-cap", other, other, "ACCEPTED", Map.of(), 6)).isFalse();
        assertThat(reservations.outstanding()).hasSize(12).allSatisfy(item ->
                assertThat(item.reservation().configurationRevision()).isEqualTo(revision));

        var receipt = new WorkerReservation.Result(WorkerReservation.State.QUEUED, "job-1", "", Instant.ofEpochMilli(9));
        reservations.observe(id, "seen-queued", receipt);
        reservations.observe(id, "seen-queued", receipt);
        assertThat(store.provisioningAudit().events(session, 0, 20)).hasSize(3);
        assertThat(reservations.requestRelease(id, 10)).isTrue();
        assertThat(reservations.requestRelease(id, 11)).isFalse();
        assertOperationOutcome(audit, session, "WAITING");
        assertThat(reservations.outstanding()).filteredOn(slot -> slot.reservation().reservationId().equals(id))
                .singleElement().satisfies(slot -> {
                    assertThat(slot.handle()).isEqualTo("job-1");
                    assertThat(slot.releaseRequested()).isTrue();
                });
        assertThat(reservations.reserve("still-full", other, other, "ACCEPTED", Map.of(), 12)).isFalse();
        reservations.observe(id, "confirmed-done",
                new WorkerReservation.Result(WorkerReservation.State.TERMINAL, "job-1", "", Instant.ofEpochMilli(13)));
        assertOperationOutcome(audit, session, "PASSED");
        assertThat(reservations.reserve("replacement", other, other, "ACCEPTED", Map.of(), 14)).isTrue();
        assertOperationOutcome(audit, other, "FAILED");
        var allReservations = audit.reservations(other);
        assertThat(allReservations.size()).isGreaterThan(2);
        assertThat(audit.reservations(other, 1, 2)).containsExactlyElementsOf(allReservations.subList(1, 3));
        assertThat(audit.events(other, 0, 1, null, "FAILED")).singleElement()
                .satisfies(event -> assertThat(event.eventId()).isEqualTo("conflict/RESERVED"));
        var selected = audit.events(session, 0, 1, id, null).getFirst();
        assertThat(audit.events(session, selected.sequence(), 1, id, null)).singleElement()
                .satisfies(event -> assertThat(event.sequence()).isGreaterThan(selected.sequence()));
        assertThat(audit.events(session, 0, 10, "absent", null)).isEmpty();

        audit.open("cancel", "pool", session, "launcher", "DEMAND", 15);
        assertThat(reservations.requestRelease("replacement", 16)).isTrue();
        assertThat(reservations.reserve("before-dispatch", session, "cancel", "ACCEPTED", Map.of(), 17)).isTrue();
        assertThat(reservations.requestRelease("before-dispatch", 18)).isTrue();
        assertOperationOutcome(audit, "cancel", "PASSED");

    }

    private static void assertOperationOutcome(JdbcProvisioningAuditStore audit, String operation, String expected) {
        assertThat(audit.operations(null, null, null, operation, null, expected, 0, 20))
                .singleElement().extracting(JdbcProvisioningAuditStore.Operation::operationOutcome).isEqualTo(expected);
    }

    @Test
    void savesPoolCapabilitiesWithTheRevision() throws Exception {
        try (var store = new JdbcDistributionStore("jdbc:hsqldb:mem:pool_revision_caps_" + UUID.randomUUID(), "SA", "")) {
            store.initialize();
            var reservations = store.workerReservations();
            store.upsertAgentPool(new AgentPoolRecord("pool", "On demand", Map.of("os", "linux"), 1, 1, 1));
            long revision = reservations.configurePool("pool", 0, new JdbcWorkerReservationStore.Configuration(
                    "fixture", Map.of("os", "linux", "docker", "true"), Map.of(), 1, 600_000), 42);
            var pool = store.findAgentPool("pool").orElseThrow();
            assertThat(pool.provisioningRevision()).isEqualTo(revision);
            assertThat(pool.capabilities()).isEqualTo(Map.of("os", "linux", "docker", "true"));
            assertThat(pool.updatedAt()).isEqualTo(42);

            // A rejected revision leaves the pool's capabilities as they were.
            assertThatThrownBy(() -> reservations.configurePool("pool", 0, new JdbcWorkerReservationStore.Configuration(
                    "fixture", Map.of("team", "payments"), Map.of(), 1, 600_000), 43))
                    .isInstanceOf(JdbcAccountStore.Conflict.class);
            assertThat(store.findAgentPool("pool").orElseThrow().capabilities())
                    .isEqualTo(Map.of("os", "linux", "docker", "true"));
        }
    }

    @Test
    void copiesOnDemandRevisionCapabilitiesToPoolsOnHsql() throws Exception {
        verifyRevisionCapabilitiesCopied("jdbc:hsqldb:mem:revision_caps_" + UUID.randomUUID(), "SA", "");
    }

    static void verifyRevisionCapabilitiesCopied(String url, String username, String password) throws Exception {
        try (var store = new JdbcDistributionStore(url, username, password)) {
            org.flywaydb.core.Flyway.configure().dataSource(store.dataSource()).target("19")
                    .table("dist_schema_history").locations("classpath:org/citrusframework/distribution/migration")
                    .placeholders(Map.of("longTextType", JdbcDistributionStore.resolveLongTextType(url),
                            "failureOutputType", JdbcDistributionStore.resolveBinaryType(url),
                            "postgresOnly", url.startsWith("jdbc:postgresql:") ? "" : "-- ",
                            "hsqldbOnly", url.startsWith("jdbc:postgresql:") ? "-- " : ""))
                    .load().migrate();
            String configuration = DistributionJson.toJson(new JdbcWorkerReservationStore.Configuration("fixture",
                    Map.of("os", "linux", "jdk", "21", "citrus.workspace.v1", "true", "team", "payments"),
                    Map.of(), 1, 600_000));
            try (Connection conn = store.connection()) {
                JdbcAccountStore.update(conn, """
                        INSERT INTO dist_agent_pools(pool_id,display_name,capabilities_json,priority_order,created_at,updated_at,
                            max_concurrent_workers) VALUES ('on-demand','On demand','{}',1,1,1,1)
                        """);
                JdbcAccountStore.update(conn, """
                        INSERT INTO dist_worker_pool_revisions(pool_id,revision,provider_id,configuration_json)
                        VALUES ('on-demand',1,'fixture',?)
                        """, configuration);
                JdbcAccountStore.update(conn, "UPDATE dist_agent_pools SET provisioning_revision=1 WHERE pool_id='on-demand'");
                JdbcAccountStore.update(conn, """
                        INSERT INTO dist_agent_pools(pool_id,display_name,capabilities_json,priority_order,created_at,updated_at)
                        VALUES ('independent','Independent','{"gpu":"true"}',2,1,1)
                        """);
                // Built-ins written last, so removing them leaves a comma before the closing brace.
                var builtInsLast = new LinkedHashMap<String, String>();
                builtInsLast.put("os", "linux");
                builtInsLast.put("jdk", "21");
                builtInsLast.put("citrus.workspace.quarkus.v1", "true");
                onDemandPool(conn, "built-ins-last", 3, new JdbcWorkerReservationStore.Configuration("fixture",
                        builtInsLast, Map.of(), 1, 600_000));
                onDemandPool(conn, "only-built-ins", 4, new JdbcWorkerReservationStore.Configuration("fixture",
                        Map.of("jdk", "21"), Map.of(), 1, 600_000));
                onDemandPool(conn, "no-capabilities", 5, new JdbcWorkerReservationStore.Configuration("fixture",
                        Map.of(), Map.of(), 1, 600_000));
            }
            store.initialize();
            assertThat(store.findAgentPool("on-demand").orElseThrow().capabilities())
                    .containsExactlyInAnyOrderEntriesOf(Map.of("os", "linux", "team", "payments"));
            assertThat(store.findAgentPool("built-ins-last").orElseThrow().capabilities()).isEqualTo(Map.of("os", "linux"));
            assertThat(store.findAgentPool("only-built-ins").orElseThrow().capabilities()).isEmpty();
            assertThat(store.findAgentPool("no-capabilities").orElseThrow().capabilities()).isEmpty();
            assertThat(store.findAgentPool("independent").orElseThrow().capabilities()).isEqualTo(Map.of("gpu", "true"));
            try (Connection conn = store.connection()) {
                assertThat(JdbcBrowserSessionStore.value(conn,
                        "SELECT observed_capabilities_json FROM dist_worker_pool_revisions WHERE pool_id='on-demand'")).isNull();
                assertThat(JdbcBrowserSessionStore.value(conn,
                        "SELECT configuration_json FROM dist_worker_pool_revisions WHERE pool_id='on-demand'")).isEqualTo(configuration);
            }
        }
    }

    @Test
    void repairsPoolCapabilitiesThatV21CutAtABraceOnHsql() throws Exception {
        String url = "jdbc:hsqldb:mem:brace_caps_" + UUID.randomUUID();
        try (var store = new JdbcDistributionStore(url, "SA", "")) {
            migrateTo(store, url, "20");
            var legacy = Map.of("os", "linux", "team", "pay}ments", "quoted", "a\"b", "jdk", "21",
                    "citrus.workspace.v1", "true");
            var tokens = Map.of("os", "linux", "jdk", "21");
            try (Connection conn = store.connection()) {
                onDemandPool(conn, "braces", 1, new JdbcWorkerReservationStore.Configuration("fixture", legacy,
                        Map.of(), 1, 600_000));
                onDemandPool(conn, "tokens", 2, new JdbcWorkerReservationStore.Configuration("fixture", tokens,
                        Map.of(), 1, 600_000));
                JdbcAccountStore.update(conn, """
                        INSERT INTO dist_agent_pools(pool_id,display_name,capabilities_json,priority_order,created_at,updated_at)
                        VALUES ('independent','Independent','{"gpu":"true"}',3,1,1)
                        """);
            }
            migrateTo(store, url, "21");
            try (Connection conn = store.connection()) {
                assertThat(JdbcBrowserSessionStore.value(conn,
                        "SELECT capabilities_json FROM dist_agent_pools WHERE pool_id='braces'"))
                        .as("V21 cut the value at its brace").contains("\"team\":\"pay}").doesNotContain("ments");
            }

            store.initialize();
            assertThat(store.findAgentPool("braces").orElseThrow().capabilities()).containsExactlyInAnyOrderEntriesOf(
                    Map.of("os", "linux", "team", "pay}ments", "quoted", "a\"b"));
            assertThat(store.findAgentPool("tokens").orElseThrow().capabilities()).isEqualTo(Map.of("os", "linux"));
            assertThat(store.findAgentPool("independent").orElseThrow().capabilities()).isEqualTo(Map.of("gpu", "true"));
        }
    }

    private static void migrateTo(JdbcDistributionStore store, String url, String target) {
        org.flywaydb.core.Flyway.configure().dataSource(store.dataSource()).target(target)
                .table("dist_schema_history").locations("classpath:org/citrusframework/distribution/migration")
                .placeholders(Map.of("longTextType", JdbcDistributionStore.resolveLongTextType(url),
                        "failureOutputType", JdbcDistributionStore.resolveBinaryType(url),
                        "postgresOnly", url.startsWith("jdbc:postgresql:") ? "" : "-- ",
                        "hsqldbOnly", url.startsWith("jdbc:postgresql:") ? "-- " : ""))
                .load().migrate();
    }

    @Test
    void recordsObservedCapabilitiesOnHsql() throws Exception {
        try (var store = new JdbcDistributionStore("jdbc:hsqldb:mem:observed_" + UUID.randomUUID(), "SA", "")) {
            store.initialize();
            verifyObservedCapabilities(store);
        }
    }

    @Test
    void failsAcceptedDemandThatAnotherSessionsWorkerRulesOut() throws Exception {
        try (var store = new JdbcDistributionStore("jdbc:hsqldb:mem:ruled_out_" + UUID.randomUUID(), "SA", "")) {
            store.initialize();
            var reservations = store.workerReservations();
            store.upsertAgentPool(new AgentPoolRecord("pool", "On demand", Map.of(), 1, 1, 1));
            long revision = reservations.configure("pool", 0, new JdbcWorkerReservationStore.Configuration(
                    "fixture", Map.of("os", "linux"), Map.of(), 3, 600_000));
            for (String id : List.of("first", "waiting")) {
                store.saveSession(new BuildSessionRecord(id, id, "main", "abc", SessionStatus.RUNNING,
                        1, 0, 0, 0, 0, 0, 0, 0, 0, 0));
                reservations.bindSession(id, "pool", revision, "launcher", "verifier", 1_000_000, 1);
            }
            var partition = new PartitionRecord("needs-25", "waiting", null, PartitionState.PENDING, 0, 100, 0, 0,
                    Map.of("os", "linux", "jdk", "25"), List.of());
            store.saveWorkSubmission(new DistributionStore.RecoverableWork("waiting",
                            new SubmitWorkRequest("tests", "module", List.of(), Map.of(), List.of(), 0, 0),
                            new SubmitWorkResponse("tests", 1, List.of("needs-25"), 0, 0), 0), List.of(partition),
                    new CoordinatorEvent(0, "work.submitted", "waiting", null, null, 2, Map.of()));
            assertThat(reservations.demand(reservations.placement("waiting"), 3)).isNotEmpty();

            // Another session's worker shows the revision runs JDK 21, so the accepted JDK 25 work cannot start.
            assertThat(registerObserved(store, "first", Map.of("os", "linux", "jdk", "21"), 3)).isNotNull();
            assertThat(reservations.demand(reservations.placement("waiting"), 4)).isEmpty();
            var failed = reservations.placement("waiting");
            assertThat(failed.closed()).isTrue();
            assertThat(failed.receipt().startupState()).isEqualTo(org.citrusframework.distribution.model.WorkerStartupState.FAILED);
            assertThat(failed.receipt().failureReason()).isEqualTo("UNSATISFIABLE_POOL_CAPABILITIES");
            assertThat(reservations.placement("first").closed()).isFalse();
        }
    }

    @Test
    void acceptsWorkAConnectedWorkerOfARollingUpdateCanRun() throws Exception {
        try (var store = new JdbcDistributionStore("jdbc:hsqldb:mem:rolling_" + UUID.randomUUID(), "SA", "")) {
            store.initialize();
            var reservations = store.workerReservations();
            store.upsertAgentPool(new AgentPoolRecord("pool", "On demand", Map.of(), 1, 1, 1));
            long revision = reservations.configure("pool", 0, new JdbcWorkerReservationStore.Configuration(
                    "fixture", Map.of("os", "linux"), Map.of(), 3, 600_000));
            for (String id : List.of("upgraded", "older", "fresh")) {
                store.saveSession(new BuildSessionRecord(id, id, "main", "abc", SessionStatus.RUNNING,
                        1, 0, 0, 0, 0, 0, 0, 0, 0, 0));
                reservations.bindSession(id, "pool", revision, "launcher", "verifier", 1_000_000, 1);
            }
            // The image moves back and forth during the update: the last worker to register runs JDK 21.
            assertThat(registerObserved(store, "upgraded", Map.of("os", "linux", "jdk", "25"), 3)).isNotNull();
            assertThat(registerObserved(store, "older", Map.of("os", "linux", "jdk", "21"), 4)).isNotNull();
            assertThat(reservations.placement("fresh").observedCapabilities()).isEqualTo(Map.of("jdk", "21"));

            var partition = new PartitionRecord("needs-25", "fresh", null, PartitionState.PENDING, 0, 100, 0, 0,
                    Map.of("os", "linux", "jdk", "25"), List.of());
            store.saveWorkSubmission(new DistributionStore.RecoverableWork("fresh",
                            new SubmitWorkRequest("tests", "module", List.of(), Map.of(), List.of(), 0, 0),
                            new SubmitWorkResponse("tests", 1, List.of("needs-25"), 0, 0), 0), List.of(partition),
                    new CoordinatorEvent(0, "work.submitted", "fresh", null, null, 5, Map.of()));
            assertThat(reservations.demand(reservations.placement("fresh"), 5)).isNotEmpty();
            assertThat(reservations.placement("fresh").closed()).isFalse();
            assertThatThrownBy(() -> reservations.placement("fresh").requireCapabilities(
                    List.of(Map.of("jdk", "17"))))
                    .hasMessageContaining("UNSATISFIABLE_POOL_CAPABILITIES").hasMessageContaining("jdk=17 (advertises 21)");

            // Once the last JDK 25 worker leaves, nothing the revision runs can take the work.
            assertThat(reservations.requestRelease("r-upgraded", 6)).isTrue();
            assertThat(reservations.demand(reservations.placement("fresh"), 7)).isEmpty();
            assertThat(reservations.placement("fresh").receipt().failureReason()).isEqualTo("UNSATISFIABLE_POOL_CAPABILITIES");
        }
    }

    @Test
    void aResumedWorkerContributesItsBuiltInsToPlacement() throws Exception {
        try (var store = new JdbcDistributionStore("jdbc:hsqldb:mem:resumed_" + UUID.randomUUID(), "SA", "")) {
            store.initialize();
            var reservations = store.workerReservations();
            store.upsertAgentPool(new AgentPoolRecord("pool", "On demand", Map.of(), 1, 1, 1));
            long revision = reservations.configure("pool", 0, new JdbcWorkerReservationStore.Configuration(
                    "fixture", Map.of("os", "linux"), Map.of(), 3, 600_000));
            for (String id : List.of("kept", "older", "fresh")) {
                store.saveSession(new BuildSessionRecord(id, id, "main", "abc", SessionStatus.RUNNING,
                        1, 0, 0, 0, 0, 0, 0, 0, 0, 0));
                reservations.bindSession(id, "pool", revision, "launcher", "verifier", 1_000_000, 1);
            }
            var jdk25 = Map.of("os", "linux", "jdk", "25");
            assertThat(registerObserved(store, "kept", jdk25, 3)).isNotNull();
            // The reservation was created before its worker's built-ins were recorded per reservation.
            try (Connection conn = store.connection(); Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("UPDATE dist_worker_reservations SET observed_capabilities_json=NULL WHERE reservation_id='r-kept'");
            }
            assertThat(registerObserved(store, "older", Map.of("os", "linux", "jdk", "21"), 4)).isNotNull();
            assertThatThrownBy(() -> reservations.placement("fresh").requireCapabilities(List.of(jdk25)))
                    .hasMessageContaining("UNSATISFIABLE_POOL_CAPABILITIES");

            var resumed = new org.citrusframework.distribution.model.WorkerRegisterPayload("worker-kept", "host", "1",
                    "pool", null, jdk25, null, false, null, "r-kept", "kept", null, "a".repeat(64));
            assertThat(reservations.reconnect("pool", resumed, "a".repeat(64), 5)).isNotNull();
            assertThat(reservations.placement("fresh").connectedBuiltIns()).contains(Map.of("jdk", "25"));
            reservations.placement("fresh").requireCapabilities(List.of(jdk25));
        }
    }

    @Test
    void registrationChecksOnlyTheRequirementsOfUnfinishedWork() throws Exception {
        try (var store = new JdbcDistributionStore("jdbc:hsqldb:mem:unfinished_" + UUID.randomUUID(), "SA", "")) {
            store.initialize();
            var reservations = store.workerReservations();
            store.upsertAgentPool(new AgentPoolRecord("pool", "On demand", Map.of(), 1, 1, 1));
            long revision = reservations.configure("pool", 0, new JdbcWorkerReservationStore.Configuration(
                    "fixture", Map.of("os", "linux"), Map.of(), 3, 600_000));
            for (String id : List.of("finished", "pending")) {
                store.saveSession(new BuildSessionRecord(id, id, "main", "abc", SessionStatus.RUNNING,
                        1, 0, 0, 0, 0, 0, 0, 0, 0, 0));
                reservations.bindSession(id, "pool", revision, "launcher", "verifier", 1_000_000, 1);
                var needs25 = new PartitionRecord(id + "-needs-25", id, null, PartitionState.PENDING, 0, 100, 0, 0,
                        Map.of("os", "linux", "jdk", "25"), List.of());
                var anyJdk = new PartitionRecord(id + "-any", id, null, PartitionState.PENDING, 0, 100, 0, 0,
                        Map.of("os", "linux"), List.of());
                store.saveWorkSubmission(new DistributionStore.RecoverableWork(id,
                                new SubmitWorkRequest("tests", "module", List.of(), Map.of(), List.of(), 0, 0),
                                new SubmitWorkResponse("tests", 2, List.of(needs25.partitionId(), anyJdk.partitionId()), 0, 0), 0),
                        List.of(needs25, anyJdk), new CoordinatorEvent(0, "work.submitted", id, null, null, 2, Map.of()));
            }
            // The JDK 25 work of one build already ran; only its unconstrained work is still waiting.
            store.savePartition(new PartitionRecord("finished-needs-25", "finished", "earlier", PartitionState.COMPLETED,
                    0, 100, 2, 3, Map.of("os", "linux", "jdk", "25"), List.of()));

            assertThat(registerObserved(store, "finished", Map.of("os", "linux", "jdk", "21"), 4)).isNotNull();
            assertThat(reservations.placement("finished").closed()).isFalse();
            assertThat(reservations.placement("finished").receipt().startupState())
                    .isNotEqualTo(org.citrusframework.distribution.model.WorkerStartupState.FAILED);

            // Unfinished work that no runtime of the revision can run still fails its build.
            assertThat(registerObserved(store, "pending", Map.of("os", "linux", "jdk", "21"), 5)).isNull();
            assertThat(reservations.placement("pending").receipt().failureReason()).isEqualTo("UNSATISFIABLE_POOL_CAPABILITIES");
        }
    }

    private static final Map<String, String> NEEDS_RUNNER = Map.of("os", "linux", "jdk", "21", RunnerContract.capability(1), "true");

    /** A store with a pool revision and one running session for each ID. */
    private static JdbcDistributionStore onDemandStore(String... sessions) throws Exception {
        var store = new JdbcDistributionStore("jdbc:hsqldb:mem:runner_" + UUID.randomUUID(), "SA", "");
        store.initialize();
        store.upsertAgentPool(new AgentPoolRecord("pool", "On demand", Map.of(), 1, 1, 1));
        long revision = store.workerReservations().configure("pool", 0, new JdbcWorkerReservationStore.Configuration(
                "fixture", Map.of("os", "linux"), Map.of(), 3, 600_000));
        for (String id : sessions) {
            store.saveSession(new BuildSessionRecord(id, id, "main", "abc", SessionStatus.RUNNING,
                    1, 0, 0, 0, 0, 0, 0, 0, 0, 0));
            store.workerReservations().bindSession(id, "pool", revision, "launcher", "verifier", 1_000_000, 1);
        }
        return store;
    }

    private static void acceptWork(JdbcDistributionStore store, String session, Map<String, String> requirements) {
        var partition = new PartitionRecord("p-" + session, session, null, PartitionState.PENDING, 0, 100, 0, 0,
                requirements, List.of());
        store.saveWorkSubmission(new DistributionStore.RecoverableWork(session,
                        new SubmitWorkRequest("tests", "module", List.of(), Map.of(), List.of(), 0, 0),
                        new SubmitWorkResponse("tests", 1, List.of(partition.partitionId()), 0, 0), 0), List.of(partition),
                new CoordinatorEvent(0, "work.submitted", session, null, null, 2, Map.of()));
    }

    @Test
    void aRememberedWorkerDoesNotRuleOutTheRunnerContract() throws Exception {
        try (var store = onDemandStore("before", "after")) {
            var reservations = store.workerReservations();
            assertThat(registerObserved(store, "before", Map.of("os", "linux", "jdk", "21"), 3)).isNotNull();
            assertThat(reservations.requestRelease("r-before", 4)).isTrue();
            var placement = reservations.placement("after");
            assertThat(placement.observedCapabilities()).isEqualTo(Map.of("jdk", "21"));
            assertThat(placement.connectedBuiltIns()).isEmpty();

            acceptWork(store, "after", NEEDS_RUNNER);

            assertThat(reservations.demand(reservations.placement("after"), 5)).singleElement()
                    .satisfies(demand -> assertThat(demand.count()).isEqualTo(1));
            assertThat(reservations.placement("after").closed()).isFalse();

            // Every other remembered capability still counts, and only that one is named.
            for (var other : List.of(Map.entry("jdk", "25"), Map.entry("citrus.workspace.v1", "true"))) {
                var requirements = new java.util.HashMap<>(NEEDS_RUNNER);
                requirements.put(other.getKey(), other.getValue());
                assertThatThrownBy(() -> placement.requireCapabilities(List.of(requirements)))
                        .hasMessage("UNSATISFIABLE_POOL_CAPABILITIES: pool revision 1 cannot satisfy " + other.getKey() + "="
                                + other.getValue() + (other.getKey().equals("jdk") ? " (advertises 21)" : " (missing)"));
            }

            // The first new worker has the contract and starts the build.
            assertThat(registerObserved(store, "after", NEEDS_RUNNER, 6)).isNotNull();
        }
    }

    @Test
    void aDepartedWorkerDoesNotRuleOutTheRunnerContractWhileAnotherWorkerIsConnected() throws Exception {
        try (var store = onDemandStore("older-java", "departed", "build")) {
            var reservations = store.workerReservations();
            assertThat(registerObserved(store, "older-java",
                    Map.of("os", "linux", "jdk", "17", RunnerContract.capability(1), "true"), 3)).isNotNull();
            assertThat(registerObserved(store, "departed", Map.of("os", "linux", "jdk", "21"), 4)).isNotNull();
            // While it is connected, it is the only worker with Java 21, and it lacks the contract.
            assertThatThrownBy(() -> reservations.placement("build").requireCapabilities(List.of(NEEDS_RUNNER)))
                    .hasMessage(RunnerContract.mismatch(1, List.of()));
            assertThat(reservations.requestRelease("r-departed", 5)).isTrue();

            acceptWork(store, "build", NEEDS_RUNNER);

            assertThat(reservations.demand(reservations.placement("build"), 6)).singleElement()
                    .satisfies(demand -> assertThat(demand.count()).isEqualTo(1));
            assertThat(reservations.placement("build").closed()).isFalse();
            // Every other capability of the workers counts as before.
            var newerJava = new java.util.HashMap<>(NEEDS_RUNNER);
            newerJava.put("jdk", "25");
            assertThatThrownBy(() -> reservations.placement("build").requireCapabilities(List.of(newerJava)))
                    .hasMessage("UNSATISFIABLE_POOL_CAPABILITIES: pool revision 1 cannot satisfy jdk=25 (advertises 21)");
        }
    }

    @Test
    void aConnectedWorkerWithoutTheRunnerContractRefusesTheWork() throws Exception {
        try (var store = onDemandStore("before", "after")) {
            assertThat(registerObserved(store, "before", Map.of("os", "linux", "jdk", "21", RunnerContract.capability(2), "true"), 3))
                    .isNotNull();
            String reason = "RUNNER_CONTRACT_MISMATCH: this build's test runner needs contract 1, the workers support contract 2. "
                    + "Upgrade Test Distribution in the build.";

            assertThatThrownBy(() -> store.workerReservations().placement("after").requireCapabilities(List.of(NEEDS_RUNNER)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage(reason);
            assertThatThrownBy(() -> acceptWork(store, "after", NEEDS_RUNNER)).hasStackTraceContaining(reason);
            assertThat(store.listPartitions("after")).isEmpty();
        }
    }

    @Test
    void aConnectedWorkerWithTheRunnerContractIsEnoughDuringARollingUpdate() throws Exception {
        try (var store = onDemandStore("upgraded", "older", "fresh")) {
            assertThat(registerObserved(store, "upgraded", NEEDS_RUNNER, 3)).isNotNull();
            assertThat(registerObserved(store, "older", Map.of("os", "linux", "jdk", "21"), 4)).isNotNull();

            acceptWork(store, "fresh", NEEDS_RUNNER);

            assertThat(store.workerReservations().demand(store.workerReservations().placement("fresh"), 5)).isNotEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "2", "2, 3, 14, 159, 2653, 58979, 323846, 2643383, 27950288"})
    void aRegisteringWorkerWithoutTheRunnerContractFailsItsBuildWithTheReason(String contracts) throws Exception {
        var worker = new java.util.HashMap<>(Map.of("os", "linux", "jdk", "21"));
        var supported = java.util.Arrays.stream(contracts.split(", ")).filter(contract -> !contract.isEmpty())
                .map(Integer::valueOf).toList();
        supported.forEach(contract -> worker.put(RunnerContract.capability(contract), "true"));
        try (var store = onDemandStore("build", "bystander")) {
            acceptWork(store, "build", NEEDS_RUNNER);

            assertThat(registerObserved(store, "build", worker, 3)).isNull();

            var failed = store.workerReservations().placement("build");
            assertThat(failed.closed()).isTrue();
            assertThat(failed.receipt().failureReason()).isEqualTo(RunnerContract.mismatch(1, supported)).contains(contracts);
            assertThat(store.workerReservations().placement("bystander").closed()).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"21", "17"})
    void aWorkerOfAnotherSessionDoesNotSaveABuildWhoseOwnWorkerLacksTheRunnerContract(String jdk) throws Exception {
        try (var store = onDemandStore("other", "build")) {
            var reservations = store.workerReservations();
            acceptWork(store, "other", NEEDS_RUNNER);
            acceptWork(store, "build", NEEDS_RUNNER);
            assertThat(registerObserved(store, "other", NEEDS_RUNNER, 3)).isNotNull();

            assertThat(registerObserved(store, "build", Map.of("os", "linux", "jdk", jdk, RunnerContract.capability(2), "true"), 4))
                    .isNull();

            var failed = reservations.placement("build");
            assertThat(failed.closed()).isTrue();
            assertThat(failed.receipt().failureReason()).isEqualTo("RUNNER_CONTRACT_MISMATCH: this build's test runner "
                    + "needs contract 1, the workers support contract 2. Upgrade Test Distribution in the build.");
            assertThat(reservations.placement("other").closed()).isFalse();
            assertThat(reservations.outstanding()).filteredOn(slot -> slot.reservation().sessionId().equals("other"))
                    .singleElement().satisfies(slot -> assertThat(slot.releaseRequested()).isFalse());
        }
    }

    @Test
    void aWorkerOfAnotherSessionStillCountsForEveryOtherCapability() throws Exception {
        try (var store = onDemandStore("other", "build")) {
            acceptWork(store, "build", Map.of("os", "linux", "jdk", "25"));
            assertThat(registerObserved(store, "other", Map.of("os", "linux", "jdk", "25"), 3)).isNotNull();

            assertThat(registerObserved(store, "build", Map.of("os", "linux", "jdk", "21"), 4)).isNotNull();

            assertThat(store.workerReservations().placement("build").closed()).isFalse();
        }
    }

    @Test
    void aBuildFailsOnceItsOwnWorkerWithTheRunnerContractHasLeft() throws Exception {
        try (var store = onDemandStore("other", "build")) {
            acceptWork(store, "build", NEEDS_RUNNER);
            assertThat(registerObserved(store, "other", NEEDS_RUNNER, 3)).isNotNull();
            assertThat(registerObserved(store, "build", "first", NEEDS_RUNNER, 4)).isNotNull();
            assertThat(store.workerReservations().requestRelease("r-first", 5)).isTrue();

            assertThat(registerObserved(store, "build", "second", Map.of("os", "linux", "jdk", "21"), 6)).isNull();

            assertThat(store.workerReservations().placement("build").receipt().failureReason())
                    .isEqualTo(RunnerContract.mismatch(1, List.of()));
        }
    }

    @Test
    void aRegisteringWorkerThatAlsoLacksAnotherCapabilityFailsItsBuildAsBefore() throws Exception {
        try (var store = onDemandStore("build")) {
            acceptWork(store, "build", NEEDS_RUNNER);

            assertThat(registerObserved(store, "build", Map.of("os", "linux", "jdk", "17"), 3)).isNull();

            assertThat(store.workerReservations().placement("build").receipt().failureReason())
                    .isEqualTo("UNSATISFIABLE_POOL_CAPABILITIES");
        }
    }

    @Test
    void anotherSessionsWorkerWithoutTheRunnerContractFailsAcceptedWorkWithTheReason() throws Exception {
        try (var store = onDemandStore("other", "build")) {
            acceptWork(store, "build", NEEDS_RUNNER);
            assertThat(registerObserved(store, "other", Map.of("os", "linux", "jdk", "21"), 3)).isNotNull();

            assertThat(store.workerReservations().demand(store.workerReservations().placement("build"), 4)).isEmpty();

            assertThat(store.workerReservations().placement("build").receipt().failureReason())
                    .isEqualTo(RunnerContract.mismatch(1, List.of()));
        }
    }

    private static void onDemandPool(Connection conn, String poolId, int priority,
            JdbcWorkerReservationStore.Configuration configuration) throws Exception {
        JdbcAccountStore.update(conn, """
                INSERT INTO dist_agent_pools(pool_id,display_name,capabilities_json,priority_order,created_at,updated_at,
                    max_concurrent_workers) VALUES (?,?,'{}',?,1,1,1)
                """, poolId, poolId, priority);
        JdbcAccountStore.update(conn, """
                INSERT INTO dist_worker_pool_revisions(pool_id,revision,provider_id,configuration_json)
                VALUES (?,1,'fixture',?)
                """, poolId, DistributionJson.toJson(configuration));
        JdbcAccountStore.update(conn, "UPDATE dist_agent_pools SET provisioning_revision=1 WHERE pool_id=?", poolId);
    }

    static void verifyObservedCapabilities(JdbcDistributionStore store) throws Exception {
        var reservations = store.workerReservations();
        store.upsertAgentPool(new AgentPoolRecord("pool", "On demand", Map.of(), 1, 1, 1));
        long revision = reservations.configure("pool", 0, new JdbcWorkerReservationStore.Configuration(
                "fixture", Map.of("os", "linux"), Map.of(), 3, 600_000));
        for (String id : List.of("first", "second", "third")) {
            store.saveSession(new BuildSessionRecord(id, id, "main", "abc", SessionStatus.RUNNING,
                    1, 0, 0, 0, 0, 0, 0, 0, 0, 0));
            reservations.bindSession(id, "pool", revision, "launcher", "verifier", 1_000_000, 1);
        }
        // Accepted before any worker reported its JDK, so the built-in requirement is not checked yet.
        var partition = new PartitionRecord("needs-25", "second", null, PartitionState.PENDING, 0, 100, 0, 0,
                Map.of("os", "linux", "jdk", "25"), List.of());
        store.saveWorkSubmission(new DistributionStore.RecoverableWork("second",
                        new SubmitWorkRequest("tests", "module", List.of(), Map.of(), List.of(), 0, 0),
                        new SubmitWorkResponse("tests", 1, List.of("needs-25"), 0, 0), 0), List.of(partition),
                new CoordinatorEvent(0, "work.submitted", "second", null, null, 2, Map.of()));
        var builtIns = Map.of("jdk", "21", "citrus.workspace.v1", "true");
        var advertised = new java.util.HashMap<>(builtIns);
        advertised.put("os", "linux");

        assertThat(registerObserved(store, "first", advertised, 3)).isNotNull();
        assertThat(reservations.placement("first").observedCapabilities()).isEqualTo(builtIns);
        assertThat(reservations.placement("second").observedCapabilities()).isEqualTo(builtIns);
        // A worker that reports no built-ins registers, but does not reset what the revision learned.
        assertThat(registerObserved(store, "third", Map.of("os", "linux"), 3)).isNotNull();
        assertThat(reservations.placement("third").observedCapabilities()).isEqualTo(builtIns);

        assertThat(registerObserved(store, "second", advertised, 4)).isNull();
        var failed = reservations.placement("second");
        assertThat(failed.closed()).isTrue();
        assertThat(failed.receipt().startupState()).isEqualTo(org.citrusframework.distribution.model.WorkerStartupState.FAILED);
        assertThat(failed.receipt().failureReason()).isEqualTo("UNSATISFIABLE_POOL_CAPABILITIES");
        assertThat(reservations.placement("first").closed()).isFalse();
        assertThat(reservations.outstanding()).filteredOn(slot -> slot.reservation().sessionId().equals("second"))
                .singleElement().satisfies(slot -> {
                    assertThat(slot.releaseRequested()).isTrue();
                    assertThat(slot.registeredAt()).isNull();
                });
        assertThat(store.provisioningAudit().events("second", 0, 20)).extracting(e -> e.step().name())
                .contains("REGISTRATION_REJECTED").doesNotContain("REGISTERED");
        try (Connection conn = store.connection()) {
            assertThat(JdbcBrowserSessionStore.value(conn,
                    "SELECT pool_id FROM dist_worker_pool_revisions WHERE pool_id='pool' AND revision=? AND NOT suspended",
                    revision)).isEqualTo("pool");
        }
    }

    private static JdbcWorkerReservationStore.Admission registerObserved(JdbcDistributionStore store, String session,
                                                                         Map<String, String> capabilities, long now) {
        return registerObserved(store, session, session, capabilities, now);
    }

    /** Registers the worker {@code worker-<name>} for the session. */
    private static JdbcWorkerReservationStore.Admission registerObserved(JdbcDistributionStore store, String session,
                                                                         String name, Map<String, String> capabilities, long now) {
        var reservations = store.workerReservations();
        String reservation = "r-" + name;
        store.provisioningAudit().open(name, "pool", session, "launcher", "DEMAND", now);
        assertThat(reservations.reserve(reservation, session, name, "ACCEPTED", Map.of(), now)).isTrue();
        assertThat(reservations.claimDispatch(reservation, now)).isTrue();
        reservations.observe(reservation, "queued-" + name, new WorkerReservation.Result(WorkerReservation.State.QUEUED,
                "job-" + name, "", Instant.ofEpochMilli(now)));
        assertThat(reservations.authorizeRegistration(reservation, "pool", "job-" + name, "1",
                org.citrusframework.distribution.auth.SessionService.digest("credential"), now + 60_000, now)).isTrue();
        return reservations.register("pool", new org.citrusframework.distribution.model.WorkerRegisterPayload(
                "worker-" + name, "host", "1", "pool", null, capabilities, null, false, null, reservation, session,
                "credential", "a".repeat(64)), now);
    }

    @Test
    void shouldPoolPreparedStatements() {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            assertThat(store.dataSource().isPoolPreparedStatements()).isTrue();
            assertThat(store.dataSource().getMaxOpenPreparedStatements()).isEqualTo(128);
        }
    }

    @Test
    void calibratesWallTimeOnlyForTheSameCompleteWorkSelection() {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            store.saveSession(new BuildSessionRecord("s", "shared", "main", "abc", SessionStatus.PASSED,
                    1, 2, 2, 2, 0, 0, 0, 0, 10, 10), 0, "key:project");
            var units = List.of(new WorkUnitSpec("A", "A", null, null, Map.of(), 500L),
                    new WorkUnitSpec("B", "B", null, null, Map.of(), 500L));
            store.savePartition(new PartitionRecord("p", "s", "w", PartitionState.COMPLETED, 1, 1000,
                    1, 101, Map.of(), units, "core", true, "target", List.of(), List.of(), List.of(), null));
            assertThat(store.recentPartitionWallMs("key:project", "core", true, "target", units.reversed())).hasValue(100);
            assertThat(store.recentPartitionWallMs("key:other", "core", true, "target", units)).isEmpty();
            assertThat(store.recentPartitionWallMs("key:project", "core", true, "target",
                    List.of(unit("X", 500L), unit("Y", 500L)))).isEmpty();
        }
    }

    @Test
    void estimatesWallTimeFromPerClassHistoryWhenAClassIsAddedOrRenamed() {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            passedSession(store, "s1", 1_000);
            var previous = List.of(unit("A", 3_000L), unit("B", 1_000L), unit("C", 1_000L), unit("D", 1_000L));
            completedPartition(store, "p1", "s1", previous, 1_000, 61_000);

            // One class renamed: three of four classes keep their share, the new one counts as an average class.
            var renamed = List.of(unit("A", 3_000L), unit("B", 1_000L), unit("C", 1_000L), unit("E", 1_000L));
            assertThat(store.recentPartitionWallMs("key:project", "core", true, "target", renamed))
                    .hasValue(30_000 + 10_000 + 10_000 + 50_000 / 3);
            // One class added on top of the previous selection.
            var added = new java.util.ArrayList<>(previous);
            added.add(unit("F", 1_000L));
            assertThat(store.recentPartitionWallMs("key:project", "core", true, "target", added))
                    .hasValue(60_000 + 15_000);
            // Too little overlap to extrapolate: measure the phase in one partition again.
            assertThat(store.recentPartitionWallMs("key:project", "core", true, "target",
                    List.of(unit("A", 3_000L), unit("X", 1_000L), unit("Y", 1_000L), unit("Z", 1_000L)))).isEmpty();
        }
    }

    @Test
    void estimatesWallTimeAfterAShardFailure() {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            store.saveSession(new BuildSessionRecord("s1", "shared", "main", "abc", SessionStatus.FAILED,
                    1, 2, 2, 1, 1, 0, 0, 0, 10, 10), 0, "key:project");
            var units = List.of(unit("A", 1_000L), unit("B", 1_000L));
            store.savePartition(new PartitionRecord("p1", "s1", "w", PartitionState.FAILED, 1, 1000,
                    1_000, 41_000, Map.of(), units, "core", true, "target", List.of(), List.of(), List.of(), null));
            assertThat(store.recentPartitionWallMs("key:project", "core", true, "target", units)).hasValue(40_000);
        }
    }

    @Test
    void prefersCompletedPartitionsOverAMoreRecentFailFastPartition() {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            var units = List.of(unit("A", 1_000L), unit("B", 1_000L), unit("C", 1_000L));
            // An older split run completed A and B in 40s.
            store.saveSession(new BuildSessionRecord("old", "shared", "main", "abc", SessionStatus.FAILED,
                    1, 3, 3, 2, 1, 0, 0, 0, 10, 10), 0, "key:project");
            completedPartition(store, "old-a", "old", units.subList(0, 2), 1_000, 41_000);
            // The latest run stopped after 3s on an early failure; its share is truncated.
            store.saveSession(new BuildSessionRecord("new", "shared", "main", "abc", SessionStatus.FAILED,
                    1, 3, 3, 0, 1, 0, 0, 0, 10, 10), 0, "key:project");
            store.savePartition(new PartitionRecord("new-p", "new", "w", PartitionState.FAILED, 1, 1000,
                    100_000, 103_000, Map.of(), units, "core", true, "target", List.of(), List.of(), List.of(), null));
            // A and B come from the completed run; only C, which no completed partition ran, uses the failed share.
            assertThat(store.recentPartitionWallMs("key:project", "core", true, "target", units))
                    .hasValue(20_000 + 20_000 + 1_000);
        }
    }

    @Test
    void keepsTheSplitWidthOnceTheSerialBaselineAgesOut() {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            var units = List.of(unit("A", 1_000L), unit("B", 1_000L), unit("C", 1_000L), unit("D", 1_000L));
            // Only split runs remain: no partition holds the complete selection any more.
            for (int run = 0; run < 3; run++) {
                String session = "split" + run;
                passedSession(store, session, run * 100_000L);
                completedPartition(store, session + "-a", session, units.subList(0, 2), run * 100_000L, run * 100_000L + 21_000);
                completedPartition(store, session + "-b", session, units.subList(2, 4), run * 100_000L, run * 100_000L + 19_000);
            }
            assertThat(store.recentPartitionWallMs("key:project", "core", true, "target", units)).hasValue(40_000);
        }
    }

    @Test
    void matchesHistoryOfASubmissionWithoutModuleName() {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            passedSession(store, "s1", 1_000);
            var units = List.of(unit("A", 1_000L), unit("B", 1_000L));
            store.savePartition(new PartitionRecord("p1", "s1", "w", PartitionState.COMPLETED, 1, 1000,
                    1_000, 31_000, Map.of(), units, null, false, null, List.of(), List.of(), List.of(), null));
            assertThat(store.recentPartitionWallMs("key:project", null, false, null, units)).hasValue(30_000);
            assertThat(store.recentPartitionWallMs("key:project", "core", false, null, units)).isEmpty();
        }
    }

    @Test
    void showsRecordedWorkPropertiesWhenTheMavenSnapshotIsMissing() {
        try (var store = new JdbcDistributionStore("jdbc:hsqldb:mem:work_submission_properties", "SA", "")) {
            store.initialize();
            store.saveSession(new BuildSessionRecord("s", "core", "main", "abc", SessionStatus.RUNNING,
                    1, 0, 0, 0, 0, 0, 0, 0, 0, 0));
            var request = new org.citrusframework.distribution.model.SubmitWorkRequest("sub", "module", List.of(),
                    Map.of("skipITs", "true", "private.setting", "secret"), List.of(unit("A", 1L)), 0, 0);
            var response = new org.citrusframework.distribution.model.SubmitWorkResponse("sub", 1, List.of("p"), 0, 0);
            store.saveWorkSubmission(new DistributionStore.RecoverableWork("s", request, response, 1), List.of(),
                    List.of(), new CoordinatorEvent(0, "work.submitted", "s", null, null, 1, Map.of()));
            assertThat(store.findMavenSubmission("s")).hasValueSatisfying(snapshot ->
                    assertThat(snapshot.properties()).containsEntry("skipITs", "true")
                            .containsEntry("private.setting", "[hidden]"));
        }
    }

    @Test
    void persistsLendingPreferencesWithTheSubmissionAndDeletesThemWithTheSession() {
        String url = newDatabaseUrl();
        var request = new org.citrusframework.distribution.model.SubmitWorkRequest("sub", "core", List.of(), Map.of(),
                List.of(unit("A", 1L), unit("B", 1L)), 0, 0);
        var response = new org.citrusframework.distribution.model.SubmitWorkResponse("sub", 2, List.of("initial", "extra"), 0, 0);
        var preference = new DistributionStore.LendingPreference("extra", "s", List.of("initial"), List.of("busy-a", "busy-b"));
        try (DistributionStore store = new JdbcDistributionStore(url, username(), password())) {
            store.initialize();
            store.saveSession(new BuildSessionRecord("s", "shared", "main", "abc", SessionStatus.RUNNING,
                    1, 0, 0, 0, 0, 0, 0, 0, 0, 0), 0, "key:project");
            store.saveWorkSubmission(new DistributionStore.RecoverableWork("s", request, response, 1), List.of(),
                    List.of(preference), new CoordinatorEvent(0, "work.submitted", "s", null, null, 1, Map.of()));
        }
        try (DistributionStore store = new JdbcDistributionStore(url, username(), password())) {
            store.initialize();
            assertThat(store.firstSubmittedAt("s")).isEqualTo(1L);
            assertThat(store.listLendingPreferences("s")).containsExactly(preference);
            assertThat(store.listLendingPreferences("other")).isEmpty();
            store.updateSessionStatus("s", SessionStatus.ABORTED, 2, new SessionSummary(0, 0, 0, 0, 0, 0, 0L, 0L), "done");
            store.deleteFinishedSessions(List.of("s"));
            assertThat(store.listLendingPreferences("s")).isEmpty();
        }
    }

    @Test
    void shouldNotReopenAFinishedSession() {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            store.saveSession(new BuildSessionRecord("running", "shared", "main", "abc", SessionStatus.RUNNING,
                    1, 0, 4, 0, 0, 0, 0, 0, 0, 0), 0, "key:project");
            passedSession(store, "finished", 1);
            var summary = new SessionSummary(7, 5, 1, 1, 3, 2, 900L, 0L);

            assertThat(store.updateRunningSessionSummary("running", summary)).isTrue();
            assertThat(store.findSession("running").orElseThrow()).satisfies(session -> {
                assertThat(session.status()).isEqualTo(SessionStatus.RUNNING);
                assertThat(session.totalTests()).isEqualTo(7);
                assertThat(session.passedTests()).isEqualTo(5);
                assertThat(session.failedTests()).isEqualTo(1);
                assertThat(session.skippedTests()).isEqualTo(1);
                assertThat(session.totalBlobs()).isEqualTo(3);
                assertThat(session.cachedBlobs()).isEqualTo(2);
                assertThat(session.serialDurationMs()).isEqualTo(900L);
            });

            var before = store.findSession("finished").orElseThrow();
            assertThat(store.updateRunningSessionSummary("finished", summary)).isFalse();
            assertThat(store.findSession("finished").orElseThrow()).isEqualTo(before);
            assertThat(store.updateRunningSessionSummary("missing", summary)).isFalse();
        }
    }

    private static WorkUnitSpec unit(String key, long estimate) {
        return new WorkUnitSpec(key, key, null, null, Map.of(), estimate);
    }

    private static void passedSession(DistributionStore store, String sessionId, long startedAt) {
        store.saveSession(new BuildSessionRecord(sessionId, "shared", "main", "abc", SessionStatus.PASSED,
                startedAt, startedAt + 1, 0, 0, 0, 0, 0, 0, 0, 0), 0, "key:project");
    }

    private static void completedPartition(DistributionStore store, String partitionId, String sessionId,
                                           List<WorkUnitSpec> units, long startedAt, long finishedAt) {
        store.savePartition(new PartitionRecord(partitionId, sessionId, "w", PartitionState.COMPLETED, 1, 1000,
                startedAt, finishedAt, Map.of(), units, "core", true, "target", List.of(), List.of(), List.of(), null));
    }

    @Test
    void shouldStorePartitionIdOnEvents() {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            store.appendEvent(new CoordinatorEvent(0, "test.event", "s", "p-1", "w", 1, Map.of()));
            store.appendEvent(new CoordinatorEvent(0, "test.event", "s", "p-10", "w", 2, Map.of()));
            store.appendTestEvents(null, List.of(new DistributionStore.TestEventWrite(
                    new CoordinatorEvent(0, "test.event", "s", "p-1", "w", 3, Map.of()), null)));
            store.appendEvent(new CoordinatorEvent(0, "session.updated", "s", null, null, 4, Map.of()));

            var replayed = new java.util.ArrayList<CoordinatorEvent>();
            store.replayPartitionEvents("s", "p-1", replayed::add);

            assertThat(replayed).extracting(CoordinatorEvent::partitionId).containsExactly("p-1", "p-1");
            assertThat(replayed).extracting(CoordinatorEvent::timestamp).containsExactly(1L, 3L);
        }
    }

    @Test
    void shouldReplayEventsWithoutStoredPartitionId() throws Exception {
        String url = newDatabaseUrl();
        try (var store = new JdbcDistributionStore(url, username(), password())) {
            store.initialize();
            try (Connection conn = DriverManager.getConnection(url, username(), password());
                 Statement stmt = conn.createStatement()) {
                stmt.execute("INSERT INTO dist_events (session_id, event_json) VALUES ('s', "
                        + "'{\"sequence\":0,\"type\":\"test.event\",\"sessionId\":\"s\",\"partitionId\":\"p-1\","
                        + "\"workerId\":\"w\",\"timestamp\":1,\"data\":{}}')");
            }
            store.appendEvent(new CoordinatorEvent(0, "test.event", "s", "p-1", "w", 2, Map.of()));

            var replayed = new java.util.ArrayList<CoordinatorEvent>();
            store.replayPartitionEvents("s", "p-1", replayed::add);

            assertThat(replayed).extracting(CoordinatorEvent::timestamp).containsExactly(1L, 2L);
            assertThat(replayed).extracting(CoordinatorEvent::partitionId).containsOnly("p-1");
        }
    }

    @Test
    void shouldThrowDuplicateDeliveryForAReusedDeliveryId() {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            var first = new DistributionStore.TestEventWrite(new CoordinatorEvent(0, "test.event", "s", "p", "w", 1, Map.of()),
                    new TestExecutionRecord("first", "s", "p", "w", "key", "Test", "one",
                            TestOutcomeStatus.PASSED, 1, 1, false, null, null, List.of(), 1, "one"));
            var second = new DistributionStore.TestEventWrite(new CoordinatorEvent(0, "test.event", "s", "p", "w", 2, Map.of()),
                    new TestExecutionRecord("second", "s", "p", "w", "key", "Test", "two",
                            TestOutcomeStatus.PASSED, 1, 1, false, null, null, List.of(), 2, "two"));
            store.appendTestEvents("delivery", List.of(first));

            assertThatThrownBy(() -> store.appendTestEvents("delivery", List.of(second, first)))
                    .isInstanceOf(DuplicateDeliveryException.class);
            List<CoordinatorEvent> events = new ArrayList<>();
            store.replayEvents("s", 0, 0, events::add);
            assertThat(events).hasSize(1);
            assertThat(store.listTestExecutions("s")).extracting(TestExecutionRecord::id).containsExactly("first");

            // A clash on another key is an ordinary failure, not a duplicate delivery.
            assertThatThrownBy(() -> store.appendTestEvents("other-delivery", List.of(first)))
                    .isInstanceOf(IllegalStateException.class)
                    .isNotInstanceOf(DuplicateDeliveryException.class);
        }
    }

    @Test
    void rollsBackBatchReceiptAndEventsWhenAResultInsertFails() {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            var event = new CoordinatorEvent(0, "test.event", "s", "p", "w", 1, Map.of());
            var result = new TestExecutionRecord("id", "s", "p", "w", "key", "Test", "one",
                    TestOutcomeStatus.PASSED, 1, 1, false, null, null, List.of(), 1, "one");
            var entry = new DistributionStore.TestEventWrite(event, result);
            assertThatThrownBy(() -> store.appendTestEvents("delivery", List.of(entry, entry)))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(store.hasDelivery("delivery")).isFalse();
            assertThat(store.listTestExecutions("s")).isEmpty();
            store.replayEvents("s", 0, 0, ignored -> { throw new AssertionError("Partial event batch"); });
            assertThat(store.appendTestEvents("delivery", List.of(entry))).hasSize(1);
            assertThat(store.listTestExecutions("s")).containsExactly(result);
        }
    }

    @Test
    void persistsSplitAheadWorkersOfAPool() {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            store.insertAgentPool(new AgentPoolRecord("p1", "Local", Map.of(), 0, 1, 1, 2), null);
            assertThat(store.listAgentPools()).singleElement()
                    .extracting(AgentPoolRecord::splitAheadWorkers).isEqualTo(2);
            store.upsertAgentPool(new AgentPoolRecord("p1", "Local", Map.of(), 0, 1, 2, 5));
            assertThat(store.findAgentPool("p1")).get()
                    .extracting(AgentPoolRecord::splitAheadWorkers).isEqualTo(5);
        }
    }

    @Test
    void persistsWorkerLimitsOfAPool() {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            verifyWorkerLimits(store);
        }
    }

    static void verifyWorkerLimits(JdbcDistributionStore store) {
        store.insertAgentPool(limitedPool(1, 20), null);
        assertThat(store.listAgentPools()).singleElement()
                .extracting(AgentPoolRecord::minWorkers, AgentPoolRecord::maxWorkers).containsExactly(1, 20);
        store.upsertAgentPool(limitedPool(0, 5));
        assertThat(store.findAgentPool("p1")).get()
                .extracting(AgentPoolRecord::minWorkers, AgentPoolRecord::maxWorkers).containsExactly(0, 5);
        store.upsertAgentPool(limitedPool(null, null));
        assertThat(store.findAgentPool("p1")).get()
                .extracting(AgentPoolRecord::minWorkers, AgentPoolRecord::maxWorkers).containsExactly(null, null);
    }

    private static AgentPoolRecord limitedPool(Integer minWorkers, Integer maxWorkers) {
        return new AgentPoolRecord("p1", "Local", Map.of(), 0, 1, 1, 0, null, null, null, null, minWorkers, maxWorkers);
    }

    @Test
    void poolDemandMigrationKeepsExistingPoolsWithoutLimitsOnHsql() throws Exception {
        String url = "jdbc:hsqldb:mem:pool_demand_" + UUID.randomUUID();
        try (var store = new JdbcDistributionStore(url, "SA", "")) {
            migrateTo(store, url, "23");
            try (Connection conn = store.connection()) {
                JdbcAccountStore.update(conn, """
                        INSERT INTO dist_agent_pools(pool_id,display_name,capabilities_json,priority_order,created_at,updated_at)
                        VALUES ('existing','Existing','{}',1,1,1)
                        """);
            }

            store.initialize();

            assertThat(store.findAgentPool("existing")).get()
                    .extracting(AgentPoolRecord::minWorkers, AgentPoolRecord::maxWorkers).containsExactly(null, null);
        }
    }

    @Test
    void savesFailureOutputCompressedAndDeletesWithSession() throws Exception {
        String url = newDatabaseUrl();
        try (var store = new JdbcDistributionStore(url, username(), password())) {
            store.initialize();
            store.saveSession(new BuildSessionRecord("s", "p", "main", "abc", SessionStatus.RUNNING,
                    1, 0, 0, 0, 0, 0, 0, 0, 0, 0));
            String text = "line of output\n".repeat(700);
            var output = new FailureOutput(TestOutputState.CAPTURED,
                    List.of(OutputChunk.out(text), OutputChunk.gap(42), OutputChunk.err("boom")), 20_000, 10_546, true);
            var failed = new DistributionStore.TestEventWrite(new CoordinatorEvent(0, "test.event", "s", "p", "w", 1, Map.of()),
                    new TestExecutionRecord("exec-1", "s", "p", "w", "key", "pkg.FailingIT", "fails",
                            TestOutcomeStatus.FAILED, 1, 1, false, "boom", null, List.of(), 1, "u"), output);

            store.appendTestEvents("delivery-1", List.of(failed));
            // A duplicate delivery rolls the output insert back with the rest of the batch.
            assertThatThrownBy(() -> store.appendTestEvents("delivery-1", List.of(failed)))
                    .isInstanceOf(DuplicateDeliveryException.class);

            assertThat(store.findTestLog("s", "exec-1")).hasValueSatisfying(log -> {
                assertThat(log.executionId()).isEqualTo("exec-1");
                assertThat(log.state()).isEqualTo(TestOutputState.CAPTURED);
                assertThat(log.totalBytes()).isEqualTo(20_000);
                assertThat(log.keptBytes()).isEqualTo(10_546);
                assertThat(log.truncated()).isTrue();
                assertThat(log.reportFile()).isEqualTo("TEST-pkg.FailingIT.xml");
                assertThat(log.chunks()).containsExactlyElementsOf(output.chunks());
            });
            assertThat(store.findTestLog("other", "exec-1")).as("scoped to its session").isEmpty();
            assertThat(store.findTestLog("s", "missing")).isEmpty();
            try (Connection conn = DriverManager.getConnection(url, username(), password());
                 Statement stmt = conn.createStatement();
                 var rs = stmt.executeQuery("SELECT output_gz FROM dist_test_failure_output WHERE execution_id='exec-1'")) {
                assertThat(rs.next()).isTrue();
                byte[] stored = rs.getBytes(1);
                assertThat(stored.length).as("compressed").isLessThan(text.length() / 4);
                assertThat(new String(new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(stored))
                        .readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)).contains("line of output");
            }
            List<CoordinatorEvent> events = new ArrayList<>();
            store.replayEvents("s", 0, 0, events::add);
            assertThat(events).hasSize(1);

            store.updateSessionStatus("s", SessionStatus.FAILED, 2, new SessionSummary(1, 0, 1, 0, 0, 0, 0L, 0L), "done");
            store.deleteFinishedSessions(List.of("s"));
            assertThat(store.findTestLog("s", "exec-1")).isEmpty();
            assertThat(store.listTestLogs("s")).isEmpty();
        }
    }

    @Test
    void trimsOversizedFailureOutputFromAClientToHeadAndTail() throws Exception {
        String url = newDatabaseUrl();
        try (var store = new JdbcDistributionStore(url, username(), password())) {
            store.initialize();
            store.saveSession(new BuildSessionRecord("s", "p", "main", "abc", SessionStatus.RUNNING,
                    1, 0, 0, 0, 0, 0, 0, 0, 0, 0));
            // A misbehaving client sends 300 KiB (with its own gap) instead of at most 64 KiB.
            String head = "h".repeat(100 * 1024);
            String middle = "\u20ac".repeat(20 * 1024);
            String tail = "t".repeat(100 * 1024);
            var output = new FailureOutput(TestOutputState.CAPTURED, List.of(OutputChunk.out(head),
                    OutputChunk.gap(7), OutputChunk.err(middle), OutputChunk.out(tail)), 400_000, 260 * 1024, true);
            var failed = new DistributionStore.TestEventWrite(new CoordinatorEvent(0, "test.event", "s", "p", "w", 1, Map.of()),
                    new TestExecutionRecord("exec-1", "s", "p", "w", "key", "pkg.FailingIT", "fails",
                            TestOutcomeStatus.FAILED, 1, 1, false, "boom", null, List.of(), 1, "u"), output);

            store.appendTestEvents("delivery-1", List.of(failed));

            long dropped = 100 * 1024 - 32 * 1024 + 7 + 60 * 1024 + 100 * 1024 - 32 * 1024;
            assertThat(store.findTestLog("s", "exec-1")).hasValueSatisfying(log -> {
                assertThat(log.chunks()).containsExactly(OutputChunk.out("h".repeat(32 * 1024)),
                        OutputChunk.gap(dropped), OutputChunk.out("t".repeat(32 * 1024)));
                assertThat(log.keptBytes()).isEqualTo(64 * 1024);
                assertThat(log.totalBytes()).isEqualTo(400_000);
                assertThat(log.truncated()).isTrue();
            });
        }
    }

    @Test
    void keepsFailureOutputWithinTheLimitAsSent() {
        var output = new FailureOutput(TestOutputState.CAPTURED, List.of(OutputChunk.out("a".repeat(32 * 1024)),
                OutputChunk.gap(5), OutputChunk.err("\u00e4".repeat(16 * 1024))), 100_000, 64 * 1024, true);
        assertThat(JdbcDistributionStore.trimForStorage(output)).isSameAs(output);
        // A trimmed edge never splits a character: 3-byte characters, the head ends before the one that does not fit.
        var euros = new FailureOutput(TestOutputState.CAPTURED, List.of(OutputChunk.out("\u20ac".repeat(30_000))),
                90_000, 90_000, false);
        var trimmed = JdbcDistributionStore.trimForStorage(euros);
        assertThat(trimmed.chunks()).hasSize(3);
        assertThat(trimmed.chunks().get(0).text()).isEqualTo("\u20ac".repeat(32 * 1024 / 3));
        assertThat(trimmed.chunks().get(2).text()).isEqualTo("\u20ac".repeat(32 * 1024 / 3));
        assertThat(trimmed.chunks().get(1).droppedBytes()).isEqualTo(90_000 - 2L * 3 * (32 * 1024 / 3));
        assertThat(trimmed.keptBytes()).isEqualTo(2L * 3 * (32 * 1024 / 3));
    }

    @Test
    void listTestLogsReturnsSummariesWithoutChunks() {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            var captured = new FailureOutput(TestOutputState.CAPTURED, List.of(OutputChunk.out("hello")), 5, 5, false);
            var budget = FailureOutput.of(TestOutputState.BUDGET_EXCEEDED);
            var event = new CoordinatorEvent(0, "test.event", "s", "p", "w", 1, Map.of());
            store.appendTestEvents("delivery", List.of(
                    new DistributionStore.TestEventWrite(event, failedResult("a", "s"), captured),
                    new DistributionStore.TestEventWrite(event, failedResult("b", "s"), budget)));
            // The local-test path writes through appendEvent.
            store.appendEvent(new CoordinatorEvent(0, "test.event", "s", "local", "host", 2, Map.of()), null,
                    failedResult("c", "s"), List.of(), FailureOutput.of(TestOutputState.EMPTY));
            store.appendEvent(new CoordinatorEvent(0, "test.event", "t", "local", "host", 3, Map.of()), null,
                    failedResult("d", "t"), List.of(), captured);

            assertThat(store.listTestLogs("s"))
                    .extracting(TestLogRecord::executionId, TestLogRecord::state, TestLogRecord::totalBytes,
                            TestLogRecord::reportFile, TestLogRecord::chunks)
                    .containsExactlyInAnyOrder(
                            tuple("a", TestOutputState.CAPTURED, 5L, null, null),
                            tuple("b", TestOutputState.BUDGET_EXCEEDED, 0L, null, null),
                            tuple("c", TestOutputState.EMPTY, 0L, null, null));
            assertThat(store.listTestLogs("t")).extracting(TestLogRecord::executionId).containsExactly("d");
            assertThat(store.listTestLogs("unknown")).isEmpty();
            assertThat(store.findTestLog("s", "b")).hasValueSatisfying(log -> assertThat(log.chunks()).isEmpty());
        }
    }

    private static TestExecutionRecord failedResult(String id, String sessionId) {
        return new TestExecutionRecord(id, sessionId, "p", "w", "key-" + id, "pkg.Test", id,
                TestOutcomeStatus.FAILED, 1, 1, false, "boom", null, List.of(), 1, id);
    }

    @Test
    void shouldPersistPoolEditsAndPrioritiesAndDeleteOnlyTheOwnedKeys() {
        String url = newDatabaseUrl();
        var older = new AgentPoolRecord("pool1", "Older", Map.of("jdk", "21"), 0, 10, 10);
        var newer = new AgentPoolRecord("pool2", "Newer", Map.of(), 0, 20, 20);
        var edited = new AgentPoolRecord("pool2", "Updated", Map.of("docker", "true"), 0, 20, 30);
        var firstKey = registrationKey("key1", "pool1");
        var secondKey = registrationKey("key2", "pool2");
        try (DistributionStore store = new JdbcDistributionStore(url, username(), password())) {
            store.initialize();
            store.upsertAgentPool(newer);
            store.insertAgentPool(older, firstKey);
            store.insertRegistrationKey(secondKey);
            store.upsertAgentPool(edited);
            assertThat(store.listAgentPools()).containsExactly(older, edited);
            assertThat(store.findAgentPool("pool2")).contains(edited);
            store.updateAgentPoolPriorities(List.of("pool2", "pool1"), 40);
        }
        try (DistributionStore store = new JdbcDistributionStore(url, username(), password())) {
            store.initialize();
            assertThat(store.listAgentPools())
                    .extracting(AgentPoolRecord::poolId, AgentPoolRecord::priorityOrder, AgentPoolRecord::updatedAt)
                    .containsExactly(tuple("pool2", 0, 40L), tuple("pool1", 1, 40L));
            assertThat(store.findRegistrationKey("key1")).contains(firstKey);
            assertThat(store.deleteAgentPool("pool1")).isTrue();
            assertThat(store.deleteAgentPool("pool1")).isFalse();
            assertThat(store.findAgentPool("pool1")).isEmpty();
            assertThat(store.findRegistrationKey("key1")).isEmpty();
            assertThat(store.listRegistrationKeys("pool2")).containsExactly(secondKey);
            assertThatThrownBy(() -> store.insertRegistrationKey(firstKey)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void shouldRollBackPoolCreationIfTheInitialKeyCannotBeInserted() {
        var first = new AgentPoolRecord("pool1", "First", Map.of(), 0, 1, 1);
        var second = new AgentPoolRecord("pool2", "Second", Map.of(), 1, 2, 2);
        var originalKey = registrationKey("key1", "pool1");
        try (DistributionStore store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            store.insertAgentPool(first, originalKey);
            assertThatThrownBy(() -> store.insertAgentPool(second, registrationKey("key1", "pool2")))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> store.insertAgentPool(second, registrationKey("key2", "pool1")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(store.listAgentPools()).containsExactly(first);
            assertThat(store.listRegistrationKeys("pool1")).containsExactly(originalKey);
            assertThat(store.listRegistrationKeys("pool2")).isEmpty();
        }
    }

    @Test
    void shouldRollBackAllPriorityChangesIfReorderingFails() {
        var first = new AgentPoolRecord("pool1", "First", Map.of(), 0, 1, 1);
        var second = new AgentPoolRecord("pool2", "Second", Map.of(), 1, 2, 2);
        try (DistributionStore store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            store.insertAgentPool(first, null);
            store.insertAgentPool(second, null);
            assertThatThrownBy(() -> store.updateAgentPoolPriorities(List.of("pool2", "missing"), 40))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.updateAgentPoolPriorities(List.of("pool2", "pool2"), 40))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.updateAgentPoolPriorities(List.of("pool2"), 40))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(store.listAgentPools()).containsExactly(first, second);
        }
    }

    private static StoredRegistrationKey registrationKey(String keyId, String poolId) {
        var metadata = new RegistrationKeyRecord(keyId, poolId, "ctrk_1234abcd", "Build agents", 1, null, null, null);
        return new StoredRegistrationKey(metadata, "12".repeat(32));
    }

    @Test
    void shouldRecordUsageForActiveKeysAndPreserveTheFirstRevocation() {
        var key = registrationKey("key", "pool");
        try (DistributionStore store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            store.insertAgentPool(new AgentPoolRecord("pool", "Build agents", Map.of(), 0, 1, 1), null);
            assertThatThrownBy(() -> new StoredRegistrationKey(key.metadata(), "ctrk_" + "a".repeat(8) + "_" + "b".repeat(32)))
                    .isInstanceOf(IllegalArgumentException.class);
            store.insertRegistrationKey(key);
            assertThat(store.listRegistrationKeys("pool")).containsExactly(key);
            assertThat(store.revokeRegistrationKey("other", "key", 10)).isFalse();
            store.touchRegistrationKeyUsage("key", 20, "worker");
            store.touchRegistrationKeyUsage("key", 15, "earlier");
            assertThat(store.findRegistrationKey("key").orElseThrow().metadata())
                    .isEqualTo(new RegistrationKeyRecord("key", "pool", "ctrk_1234abcd", "Build agents",
                            1, 20L, "worker", null));
            assertThat(store.revokeRegistrationKey("pool", "key", 30)).isTrue();
            assertThat(store.revokeRegistrationKey("pool", "key", 35)).isTrue();
            store.touchRegistrationKeyUsage("key", 40, "later");
            var revoked = new RegistrationKeyRecord("key", "pool", "ctrk_1234abcd", "Build agents",
                    1, 20L, "worker", 30L);
            assertThat(store.findRegistrationKey("key")).contains(new StoredRegistrationKey(revoked, key.keyHash()));
        }
    }

    @Test
    void shouldPersistUsageSamplesAndReadInclusiveRangesInTimeOrder() {
        String url = newDatabaseUrl();
        var capabilities = Map.of("docker", "true", "jdk", "21");
        var earlier = new UsageSampleRecord(20,
                List.of(new UsageSampleRecord.JobDemandBucket(capabilities, 2, 1, 1)),
                List.of(new UsageSampleRecord.PoolSampleBucket("pool", "Original name", 0, capabilities, 2, 1)),
                List.of(new UsageSampleRecord.UnpooledWorkerBucket(Map.of(), 1, 1)));
        var later = new UsageSampleRecord(30, List.of(), List.of(), List.of());
        try (DistributionStore store = new JdbcDistributionStore(url, username(), password())) {
            store.initialize();
            store.recordUsageSample(new UsageSampleRecord(10, List.of(), List.of(), List.of()), 0);
            store.recordUsageSample(later, 0);
            store.recordUsageSample(earlier, 20);
            store.recordUsageSample(earlier, 20);
        }
        try (DistributionStore store = new JdbcDistributionStore(url, username(), password())) {
            store.initialize();
            assertThat(store.listUsageSamples(0, 19)).isEmpty();
            assertThat(store.listUsageSamples(20, 30)).containsExactly(earlier, later);
            assertThat(store.listUsageSamples(20, 20)).containsExactly(earlier);
            assertThat(store.listUsageSamples(21, 29)).isEmpty();
        }
    }

    @Test
    void shouldRollBackUsageSampleIfPruningFails() throws Exception {
        String url = newDatabaseUrl();
        var earlier = new UsageSampleRecord(1, List.of(), List.of(), List.of());
        try (DistributionStore store = new JdbcDistributionStore(url, username(), password())) {
            store.initialize();
            store.recordUsageSample(earlier, 0);
            try (Connection conn = DriverManager.getConnection(url, username(), password()); Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE pinned_sample (sampled_at BIGINT REFERENCES dist_usage_samples(sampled_at))");
                stmt.execute("INSERT INTO pinned_sample VALUES (1)");
            }
            var later = new UsageSampleRecord(10, List.of(), List.of(), List.of());
            assertThatThrownBy(() -> store.recordUsageSample(later, 5)).isInstanceOf(IllegalStateException.class);
            assertThat(store.listUsageSamples(0, 10)).containsExactly(earlier);
        }
    }

    @Test
    void readsWorkerStateWhenReservationDataIsUnavailable() throws Exception {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            var worker = new WorkerRecord("worker", "host", "1", "pool", "Hosted", Map.of(),
                    WorkerState.OFFLINE, null, null, 1, 1, 1, null, List.of(), 0, null, "github-actions");
            store.upsertWorker(worker);
            try (var conn = store.connection(); var stmt = conn.createStatement()) {
                stmt.executeUpdate("ALTER TABLE dist_worker_reservations RENAME TO unavailable_reservations");
            }
            assertThat(store.listWorkers()).containsExactly(worker);
            assertThat(store.withReservationStatus(store.listWorkers())).containsExactly(worker);
        }
    }

    @Test
    void reportsHostedWorkerTerminationOnlyAfterReservationEnds() throws Exception {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            store.upsertAgentPool(new AgentPoolRecord("pool", "Hosted", Map.of(), 1, 1, 1));
            store.workerReservations().configure("pool", 0, new JdbcWorkerReservationStore.Configuration(
                    "github-actions", Map.of(), Map.of(), 1, 600_000));
            store.upsertWorker(new WorkerRecord("hosted", "host", "1", "pool", "Hosted", Map.of(),
                    WorkerState.OFFLINE, null, null, 1, 1, 1, null, List.of(), 0, null, "github-actions"));
            try (var conn = store.connection(); var stmt = conn.createStatement()) {
                stmt.executeUpdate("""
                        INSERT INTO dist_worker_reservations (reservation_id, pool_id, session_id, configuration_revision,
                            provider_id, requirements_json, demand_tier, created_at, provider_state, worker_id, cancel_requested_at)
                        VALUES ('r', 'pool', 's', 1, 'github-actions', '{}', 'ACCEPTED', 1, 'UNKNOWN', 'hosted', 2)
                        """);
                assertThat(store.withReservationStatus(store.listWorkers()).getFirst().reservationTerminated()).isFalse();
                stmt.executeUpdate("UPDATE dist_worker_reservations SET terminated_at=3 WHERE reservation_id='r'");
                assertThat(store.withReservationStatus(store.listWorkers()).getFirst().reservationTerminated()).isTrue();
            }
            assertThat(store.deleteAgentPool("pool")).isTrue();
            assertThat(store.withReservationStatus(store.listWorkers()).getFirst().reservationTerminated()).isTrue();
        }
    }

    @Test
    void shouldPersistAndClearWorkerPoolMetadataAndWarnings() {
        var warnings = List.of(new WorkerWarning(WorkerWarningCode.KEY_REVOKED, "Key revoked", 2, 8),
                new WorkerWarning(WorkerWarningCode.POOL_DELETED, "Pool deleted", 3, 9));
        var pooled = new WorkerRecord("worker", "host", "1.0", "pool", "Build agents", Map.of("jdk", "21"),
                WorkerState.BUSY, "part", "OrderTest > create", 3, 4, 1, null, warnings);
        var unpooled = new WorkerRecord("worker", "host", "1.1", null, null, Map.of(), WorkerState.IDLE,
                null, null, 5, 6, 1, null, List.of());
        try (DistributionStore store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            store.upsertWorker(pooled);
            assertThat(store.listWorkers()).containsExactly(pooled);
            store.upsertWorker(unpooled);
            assertThat(store.listWorkers()).containsExactly(unpooled);
        }
    }

    @Test
    void shouldKeepSessionSettingsButOverwriteOtherColumnsWithNull() {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            store.saveSession(new BuildSessionRecord("s", "shared", "main", "abc", SessionStatus.FAILED,
                    1, 2, 1, 0, 1, 0, 0, 0, 5, 5, "boom", List.of(), "g"), 5, "git:x", 2);
            store.saveSession(new BuildSessionRecord("s", "shared", "main", "abc", SessionStatus.RUNNING,
                    1, 0, 0, 0, 0, 0, 0, 0, 0, 0, null, List.of(), null));
            assertThat(store.findRequestedMaxPartitionSize("s")).hasValue(5);
            assertThat(store.findSessionHistoryScope("s")).hasValue("git:x");
            assertThat(store.findSessionMaxRetries("s")).hasValue(2);
            var session = store.findSession("s").orElseThrow();
            assertThat(session.runGroup()).isEqualTo("g");
            assertThat(session.failureReason()).isNull();
            assertThat(session.status()).isEqualTo(SessionStatus.RUNNING);
        }
    }

    @Test
    void shouldUpsertTheSameNewWorkerConcurrently() throws Exception {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            int threads = 8;
            var ready = new java.util.concurrent.CountDownLatch(1);
            var executor = java.util.concurrent.Executors.newFixedThreadPool(threads);
            try {
                var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
                for (int t = 0; t < threads; t++) {
                    futures.add(executor.submit(() -> {
                        ready.await();
                        for (int i = 0; i < 50; i++) {
                            store.upsertWorker(new WorkerRecord("same-worker", "host", Map.of(), WorkerState.IDLE,
                                    null, i, i));
                        }
                        return null;
                    }));
                }
                ready.countDown();
                for (var future : futures) {
                    future.get(60, java.util.concurrent.TimeUnit.SECONDS);
                }
            } finally {
                executor.shutdownNow();
            }
            assertThat(store.listWorkers()).extracting(WorkerRecord::workerId).containsExactly("same-worker");
        }
    }

    @Test
    void shouldSaveDistinctPartitionsAndResultsConcurrently() throws Exception {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            passedSession(store, "concurrent", 1L);
            int threads = 8;
            var ready = new java.util.concurrent.CountDownLatch(1);
            var executor = java.util.concurrent.Executors.newFixedThreadPool(threads);
            try {
                var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
                for (int t = 0; t < threads; t++) {
                    int thread = t;
                    futures.add(executor.submit(() -> {
                        ready.await();
                        for (int i = 0; i < 100; i++) {
                            String id = "t" + thread + "-" + i;
                            for (int attempt = 1; attempt <= 2; attempt++) {
                                store.savePartition(new PartitionRecord(id, "concurrent", "w", PartitionState.COMPLETED,
                                        attempt, 1000, 1, 2, Map.of(), List.of(unit(id, 1)), "core", true, "target",
                                        List.of(), List.of(), List.of(), null));
                            }
                            store.saveTestExecution(new TestExecutionRecord("e-" + id, "concurrent", id, "w", id,
                                    "a.T", "t()", TestOutcomeStatus.PASSED, 1, 1, false, null, null, List.of(), 1, id));
                        }
                        return null;
                    }));
                }
                ready.countDown();
                for (var future : futures) {
                    future.get(120, java.util.concurrent.TimeUnit.SECONDS);
                }
            } finally {
                executor.shutdownNow();
            }
            assertThat(store.listPartitions("concurrent")).hasSize(1600);
            assertThat(store.listTestExecutions("concurrent")).hasSize(800);
        }
    }

    @Test
    void shouldBoundWorkerVersionOnInsert() {
        String prefix = "v".repeat(64);
        try (DistributionStore store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            store.upsertWorker(workerWithTelemetry(prefix + "-snapshot", "Suite > test"));
            assertThat(store.listWorkers()).containsExactly(workerWithTelemetry(prefix, "Suite > test"));
        }
    }

    @Test
    void shouldBoundWorkerTestDisplayOnUpdateWithoutSplittingACharacter() {
        String prefix = "t".repeat(511);
        try (DistributionStore store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            store.upsertWorker(new WorkerRecord("worker", "host", Map.of(), WorkerState.IDLE, null, 1, 1));
            store.upsertWorker(workerWithTelemetry("2.0", prefix + "🧪 parameterized case"));
            assertThat(store.listWorkers()).containsExactly(workerWithTelemetry("2.0", prefix));
        }
    }

    private static WorkerRecord workerWithTelemetry(String version, String display) {
        var warning = new WorkerWarning(WorkerWarningCode.POOL_CAPABILITY_MISMATCH, "Missing docker", 2, 10);
        return new WorkerRecord("worker", "host", version, "pool", "Build agents", Map.of("jdk", "21"), WorkerState.BUSY,
                "part", display, 3, 4, 1, new WorkerCacheStats(true, 1, 2, 3, 4, 5, false), List.of(warning));
    }

    @Test
    void keepsTimingHistorySeparateForProjectsWithTheSameDisplayNameAndTestClass() {
        String key = "pkg.SharedTest";
        String jdbcUrl = newDatabaseUrl();
        try (JdbcDistributionStore store = new JdbcDistributionStore(jdbcUrl, username(), password())) {
            store.initialize();
            store.saveSession(new BuildSessionRecord("first", "shared", "main", "abc123", SessionStatus.PASSED,
                    1, 2, 1, 1, 0, 0, 0, 0, 8, 8), 0, "key:example.first:shared");
            store.saveSession(new BuildSessionRecord("second", "shared", "main", "def456", SessionStatus.PASSED,
                    1, 2, 1, 1, 0, 0, 0, 0, 4000, 4000), 0, "key:example.second:shared");
            saveDuration(store, key, "first", 1, TestOutcomeStatus.PASSED, 8, 1);
            saveDuration(store, key, "second", 1, TestOutcomeStatus.PASSED, 4000, 2);
        }
        try (JdbcDistributionStore store = new JdbcDistributionStore(jdbcUrl, username(), password())) {
            store.initialize();
            assertThat(store.findSessionHistoryScope("first")).contains("key:example.first:shared");
            assertThat(store.findHistoricalDurationsMs(List.of(key), 10, "key:example.first:shared"))
                    .containsEntry(key, 8L);
            assertThat(store.findHistoricalDurationsMs(List.of(key), 10, "key:example.second:shared"))
                    .containsEntry(key, 4000L);
            assertThat(store.findHistoricalDurationsMs(List.of(key), 10, "name:shared")).isEmpty();
            assertThat(store.listTestHistoryRuns("key:example.first:shared", key, key, "test", 30))
                    .singleElement().satisfies(run -> {
                        assertThat(run.sessionId()).isEqualTo("first");
                        assertThat(run.gitCommit()).isEqualTo("abc123");
                        assertThat(run.durationMs()).isEqualTo(8);
                    });
            assertThat(store.listTestHistory(10)).extracting(h -> h.projectScope(), h -> h.avgDurationMs(), h -> h.totalRuns())
                    .containsExactly(tuple("key:example.second:shared", 4000L, 1),
                            tuple("key:example.first:shared", 8L, 1));
        }
    }

    @Test
    void rerunsBelongToTheTestHistoryButNotToTheExpectedDuration() {
        String key = "pkg.RepeatedTest";
        try (JdbcDistributionStore store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            for (String partition : List.of("local", "partition")) {
                String session = "sess-" + partition;
                store.saveTestExecution(new TestExecutionRecord(session + "-1", session, partition, "worker", key, key, "test",
                        TestOutcomeStatus.FAILED, 1_000L, 1, false, "boom", null, List.of(), 5L, "uid"));
                store.saveTestExecution(new TestExecutionRecord(session + "-0", session, partition, "worker", key, key, "test",
                        TestOutcomeStatus.PASSED, 10L, 1, true, null, null, List.of(), 5L, "uid", 1));
            }

            assertThat(store.findHistoricalDurationsMs(List.of(key), 10)).containsEntry(key, 1_000L);
            assertThat(store.listTestExecutions("sess-local")).extracting(TestExecutionRecord::rerun)
                    .containsExactlyInAnyOrder(0, 1);
            assertThat(store.listTestHistory(10)).singleElement().satisfies(test -> {
                assertThat(test.totalRuns()).isEqualTo(4);
                assertThat(test.flakyRuns()).isEqualTo(2);
                assertThat(test.lastStatus()).isEqualTo(TestOutcomeStatus.PASSED);
            });
            assertThat(store.listTestHistoryRuns("name:", key, key, "test", 10)).hasSize(4)
                    .extracting(run -> run.rerun()).startsWith(1);
        }
    }

    @Test
    void shouldSumMethodDurationsPerSessionAndKeepOnlyLatestAttemptWhenComputingHistoricalDurations() {
        String key = "pkg.MultiMethodTest";
        try (JdbcDistributionStore store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            saveDuration(store, key, "sess-1", 1, TestOutcomeStatus.FAILED, 100L, 1L);
            saveDuration(store, key, "sess-1", 2, TestOutcomeStatus.PASSED, 400L, 2L);
            saveDuration(store, key, "sess-1", 2, TestOutcomeStatus.PASSED, 600L, 3L);
            saveDuration(store, key, "sess-2", 1, TestOutcomeStatus.PASSED, 700L, 4L);
            saveDuration(store, key, "sess-2", 1, TestOutcomeStatus.PASSED, 800L, 5L);
            saveDuration(store, key, "sess-2", 1, TestOutcomeStatus.SKIPPED, 0L, 6L);

            assertThat(store.findHistoricalDurationsMs(List.of(key), 10)).containsEntry(key, 1_250L);
            assertThat(store.findHistoricalDurationsMs(List.of(key), 1)).containsEntry(key, 1_500L);

            // More attempts in the most recent session must not consume the sample limit.
            saveDuration(store, key, "sess-2", 2, TestOutcomeStatus.PASSED, 3_000L, 5L);
            assertThat(store.findHistoricalDurationsMs(List.of(key), 2)).containsEntry(key, 2_000L);
        }
    }

    @Test
    void shouldKeepHighestRemoteAttemptAndRankSessionsBySelectedRunRecency() {
        String key = "pkg.RetryTest";
        try (JdbcDistributionStore store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            saveDuration(store, key, "sess-retry", 2, TestOutcomeStatus.PASSED, 600L, 2L);
            saveDuration(store, key, "sess-new", 1, TestOutcomeStatus.PASSED, 800L, 3L);
            saveDuration(store, key, "sess-retry", 1, TestOutcomeStatus.FAILED, 10L, 4L);
            assertThat(store.findHistoricalDurationsMs(List.of(key), 1)).containsEntry(key, 800L);
            assertThat(store.findHistoricalDurationsMs(List.of(key), 2)).containsEntry(key, 700L);
        }
    }

    @Test
    void shouldFindRecentTimedSessionsBeyondTheFirstCandidatePageIncludingTies() {
        String key = "pkg.PagedHistoryTest";
        try (JdbcDistributionStore store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            // The stale attempts fill two pages with the same raw timestamp, but never enter the average.
            for (int i = 0; i < 64; i++) {
                String session = "sess-stale-" + i;
                saveDuration(store, key, session, 2, TestOutcomeStatus.PASSED, 600L, 50L);
                saveDuration(store, key, session, 1, TestOutcomeStatus.FAILED, 10L, 100L);
            }
            // This session's selected run ties on timestamp and wins on session ID.
            saveDuration(store, key, "sess-first", 1, TestOutcomeStatus.PASSED, 800L, 50L);
            saveDuration(store, key, null, 1, TestOutcomeStatus.PASSED, 80L, 49L);
            assertThat(store.findHistoricalDurationsMs(List.of(key), 1)).containsEntry(key, 800L);
            assertThat(store.findHistoricalDurationsMs(List.of(key), 2)).containsEntry(key, 700L);
        }
    }

    @Test
    void shouldOnlySumLatestLocalResultsForDistinctTestIdentities() {
        String key = "pkg.LocalHistoryTest";
        try (JdbcDistributionStore store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            saveLocalDuration(store, key, "same-name", null, 1, TestOutcomeStatus.FAILED, 20L, 1L);
            saveLocalDuration(store, key, "same-name", "first-id", 2, TestOutcomeStatus.PASSED, 100L, 2L);
            saveLocalDuration(store, key, "same-name", "second-id", 1, TestOutcomeStatus.PASSED, 200L, 3L);
            saveLocalDuration(store, key, "skipped-later", null, 1, TestOutcomeStatus.PASSED, 30L, 4L);
            saveLocalDuration(store, key, "skipped-later", null, 2, TestOutcomeStatus.SKIPPED, 0L, 5L);
            saveDuration(store, key, "sess-local", 1, TestOutcomeStatus.PASSED, 500L, 4L);
            assertThat(store.findHistoricalDurationsMs(List.of(key), 10)).containsEntry(key, 300L);

            saveDuration(store, key, "sess-local", 2, TestOutcomeStatus.PASSED, 800L, 6L);
            assertThat(store.findHistoricalDurationsMs(List.of(key), 10)).containsEntry(key, 800L);
        }
    }

    private static void saveLocalDuration(JdbcDistributionStore store, String key, String test, String uniqueId,
                                          int attempt, TestOutcomeStatus status, long duration, long recordedAt) {
        store.saveTestExecution(new TestExecutionRecord(UUID.randomUUID().toString(), "sess-local", "local",
                "local-host", key, key, test, status, duration, attempt, false, null, null, List.of(), recordedAt,
                uniqueId));
    }

    @Test
    void shouldKeepLegacyRowsSeparateAndAverageLargeDurationsWithoutOverflow() {
        String key = "pkg.LegacyTest";
        try (JdbcDistributionStore store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            saveDuration(store, key, null, 1, TestOutcomeStatus.PASSED, Long.MAX_VALUE, 1L);
            saveDuration(store, key, "", 1, TestOutcomeStatus.PASSED, Long.MAX_VALUE - 2, 2L);
            saveDuration(store, key, " ", 1, TestOutcomeStatus.PASSED, Long.MAX_VALUE - 4, 3L);
            assertThat(store.findHistoricalDurationsMs(List.of(key), 2)).containsEntry(key, Long.MAX_VALUE - 3);

            String sessionKey = "pkg.LargeTest";
            saveDuration(store, sessionKey, "sess-1", 1, TestOutcomeStatus.PASSED, Long.MAX_VALUE, 1L);
            saveDuration(store, sessionKey, "sess-1", 1, TestOutcomeStatus.PASSED, Long.MAX_VALUE, 2L);
            saveDuration(store, sessionKey, "sess-2", 1, TestOutcomeStatus.PASSED, 3L, 3L);
            assertThat(store.findHistoricalDurationsMs(List.of(sessionKey), 2)).containsEntry(sessionKey, Long.MAX_VALUE);
        }
    }

    private static void saveDuration(JdbcDistributionStore store, String key, String session, int attempt,
                                     TestOutcomeStatus status, long duration, long recordedAt) {
        store.saveTestExecution(new TestExecutionRecord(UUID.randomUUID().toString(), session, "part",
                "worker", key, key, "test", status, duration, attempt, false, null, null, List.of(), recordedAt));
    }

    @Test
    void shouldPersistSessionsWorkersPartitionsAndTestDurationsAcrossRestart() {
        String jdbcUrl = newDatabaseUrl();

        try (JdbcDistributionStore store = new JdbcDistributionStore(jdbcUrl, username(), password())) {
            store.initialize();

            store.saveSession(new BuildSessionRecord(
                    "sess-100",
                    "citrus-demo",
                    "main",
                    "abc1234",
                    SessionStatus.RUNNING,
                    1_000L,
                    0L,
                    2, 0, 0, 0,
                    5, 4,
                    0L, 0L
            ));
            store.saveChangedFiles("sess-100", List.of("src/main/java/App.java", "pom.xml"));

            store.upsertWorker(new WorkerRecord(
                    "worker-1",
                    "node-a",
                    Map.of("docker", "true", "os", "linux"),
                    WorkerState.IDLE,
                    null,
                    1_500L,
                    1_000L
            ));

            store.savePartition(new PartitionRecord(
                    "part-1",
                    "sess-100",
                    "worker-1",
                    PartitionState.COMPLETED,
                    1,
                    1_200L,
                    1_100L,
                    2_300L,
                    Map.of("docker", "true"),
                    List.of(new WorkUnitSpec("OrderIT#createOrder", "com.acme.OrderIT", "createOrder", null, Map.of("docker", "true"), 1_200L))
            ));

            store.saveTestExecution(new TestExecutionRecord(
                    "exec-1",
                    "sess-100",
                    "part-1",
                    "worker-1",
                    "OrderIT#createOrder",
                    "com.acme.OrderIT",
                    "createOrder",
                    TestOutcomeStatus.PASSED,
                    1_450L,
                    1,
                    false,
                    null,
                    null,
                    List.of("ordersHttpClient", "ordersKafkaEndpoint"),
                    2_300L
            ));

            store.updateSessionStatus("sess-100", SessionStatus.PASSED, 2_500L,
                    new SessionSummary(1, 1, 0, 0, 5, 4, 1_450L, 1_500L));
        }

        // Reopen store from disk to verify persistence across coordinator restart
        try (JdbcDistributionStore reopened = new JdbcDistributionStore(jdbcUrl, username(), password())) {
            reopened.initialize();

            BuildSessionRecord session = reopened.findSession("sess-100").orElseThrow();
            assertThat(session.status()).isEqualTo(SessionStatus.PASSED);
            assertThat(session.cachedBlobs()).isEqualTo(4);
            assertThat(reopened.findChangedFiles("sess-100"))
                    .containsExactlyInAnyOrder("src/main/java/App.java", "pom.xml");

            assertThat(reopened.listWorkers()).hasSize(1);
            assertThat(reopened.listWorkers().get(0).capabilities()).containsEntry("docker", "true");

            assertThat(reopened.listPartitions("sess-100")).hasSize(1);
            List<TestExecutionRecord> executions = reopened.listTestExecutions("sess-100");
            assertThat(executions).hasSize(1);
            assertThat(executions.get(0).endpoints()).containsExactly("ordersHttpClient", "ordersKafkaEndpoint");

            Map<String, Long> durations = reopened.findHistoricalDurationsMs(List.of("OrderIT#createOrder"), 5);
            assertThat(durations).containsEntry("OrderIT#createOrder", 1_450L);
        }
    }

    @Test
    void shouldPersistSessionFailureReasonAcrossRestartAndClearItWhenUnset() {
        String jdbcUrl = newDatabaseUrl();
        SessionSummary summary = new SessionSummary(0, 0, 0, 0, 0, 0, 0L, 926L);

        try (JdbcDistributionStore store = new JdbcDistributionStore(jdbcUrl, username(), password())) {
            store.initialize();
            store.saveSession(new BuildSessionRecord("sess-fail", "citrus-api", "main", "abc", SessionStatus.RUNNING,
                    1_000L, 0L, 0, 0, 0, 0, 0, 0, 0L, 0L));
            store.saveSession(new BuildSessionRecord("sess-ok", "citrus-api", "main", "abc", SessionStatus.RUNNING,
                    2_000L, 0L, 0, 0, 0, 0, 0, 0, 0L, 0L));

            store.updateSessionStatus("sess-fail", SessionStatus.FAILED, 1_926L, summary,
                    "orders: NoClassDefFoundError: com/acme/Orders");
            store.updateSessionStatus("sess-ok", SessionStatus.PASSED, 2_926L, summary);
        }

        try (JdbcDistributionStore reopened = new JdbcDistributionStore(jdbcUrl, username(), password())) {
            reopened.initialize();
            assertThat(reopened.findSession("sess-fail").orElseThrow().failureReason())
                    .isEqualTo("orders: NoClassDefFoundError: com/acme/Orders");
            assertThat(reopened.findSession("sess-ok").orElseThrow().failureReason()).isNull();
            assertThat(reopened.listSessions(10))
                    .extracting(BuildSessionRecord::sessionId, BuildSessionRecord::failureReason)
                    .contains(org.assertj.core.groups.Tuple.tuple("sess-fail",
                            "orders: NoClassDefFoundError: com/acme/Orders"));
        }
    }

    @Test
    void shouldRoundTripNullAndNonNullWorkerCacheStats() {
        WorkerCacheStats stats = new WorkerCacheStats(true, 2_048L, 7, 4_096L, 9_999L, 3L, true);
        try (JdbcDistributionStore store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            store.upsertWorker(new WorkerRecord("w-old", "h", Map.of(), WorkerState.IDLE, null, 1L, 1L));
            store.upsertWorker(new WorkerRecord("w-new", "h", Map.of(), WorkerState.IDLE, null, 1L, 2L, stats));

            assertThat(store.listWorkers()).extracting(WorkerRecord::workerId, WorkerRecord::cacheStats)
                    .containsExactly(tuple("w-old", null), tuple("w-new", stats));

            WorkerCacheStats updated = new WorkerCacheStats(false, 0L, 1, 2L, -1L, 0L, false);
            store.upsertWorker(new WorkerRecord("w-new", "h", Map.of(), WorkerState.IDLE, null, 2L, 2L, updated));
            store.upsertWorker(new WorkerRecord("w-old", "h", Map.of(), WorkerState.IDLE, null, 2L, 1L, stats));
            assertThat(store.listWorkers()).extracting(WorkerRecord::workerId, WorkerRecord::cacheStats)
                    .containsExactly(tuple("w-old", stats), tuple("w-new", updated));
        }
    }

    @Test
    void shouldListWorkersWhenOneRowContainsMalformedTelemetry() throws Exception {
        String jdbcUrl = newDatabaseUrl();
        WorkerCacheStats stats = new WorkerCacheStats(true, 1L, 2, 3L, 4L, 5L, false);
        Map<String, String> capabilities = Map.of("os", "linux");
        try (JdbcDistributionStore store = new JdbcDistributionStore(jdbcUrl, username(), password())) {
            store.initialize();
            store.upsertWorker(new WorkerRecord("broken", "h", capabilities, WorkerState.IDLE, null, 1L, 1L, stats));
            store.upsertWorker(new WorkerRecord("healthy", "h", capabilities, WorkerState.IDLE, null, 1L, 2L, stats));
            try (Connection conn = DriverManager.getConnection(jdbcUrl, username(), password());
                 Statement stmt = conn.createStatement()) {
                assertThat(stmt.executeUpdate("UPDATE dist_workers SET capabilities_json='{', cache_stats_json='[', "
                        + "warnings_json='[null]' WHERE worker_id='broken'")).isEqualTo(1);
            }

            assertThat(store.listWorkers())
                    .extracting(WorkerRecord::workerId, WorkerRecord::capabilities, WorkerRecord::cacheStats, WorkerRecord::warnings)
                    .containsExactly(tuple("broken", Map.of(), null, List.of()), tuple("healthy", capabilities, stats, List.of()));
        }
    }

    @Test
    void shouldKeepWorkerTelemetryAfterRestart() {
        String jdbcUrl = newDatabaseUrl();
        WorkerCacheStats stats = new WorkerCacheStats(true, 1L, 2, 3L, 4L, 5L, false);
        try (JdbcDistributionStore store = new JdbcDistributionStore(jdbcUrl, username(), password())) {
            store.initialize();
            var capabilities = Map.of("large", "x".repeat(5000), "tail", "exact");
            var migrated = new WorkerRecord("w1", "h", "2.0", "pool", "Linux", capabilities, WorkerState.BUSY,
                    "part", "Test > method", 2, 3, 1, stats,
                    List.of(new WorkerWarning(WorkerWarningCode.POOL_CAPABILITY_MISMATCH, "Missing docker", 2, 10)));
            store.upsertWorker(migrated);
            store.initialize();
            assertThat(store.listWorkers()).containsExactly(migrated);
        }
    }

    @Test
    void shouldStoreTheJUnitUniqueIdOfEachExecution() {
        String jdbcUrl = newDatabaseUrl();
        String uid = "[engine:junit-jupiter]/[class:a.A]/[test-template:p(int)]/[test-template-invocation:#2]";
        try (JdbcDistributionStore store = new JdbcDistributionStore(jdbcUrl, username(), password())) {
            store.initialize();
            store.saveTestExecution(new org.citrusframework.distribution.model.TestExecutionRecord("e1", "s1", "p1",
                    "worker-1", "a.A", "a.A", "[2] 2", org.citrusframework.distribution.model.TestOutcomeStatus.PASSED,
                    5L, 1, false, null, null, List.of(), 10L, uid));
            assertThat(store.listTestExecutions("s1")).singleElement()
                    .satisfies(e -> assertThat(e.uniqueId()).isEqualTo(uid));
        }
    }

    @Test
    void shouldCountDistinctTestsNotRetriedAttemptsAndIncludeOlderSiblingsWhenListingCompleteGroups() {
        try (JdbcDistributionStore store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            for (int i = 1; i <= 3; i++) {
                store.saveSession(new BuildSessionRecord("s" + i, "demo", "main", "abc", SessionStatus.RUNNING,
                        i, 0, 0, 0, 0, 0, 0, 0, 0, 0, null, List.of(), i == 2 ? null : "group"));
            }
            saveDuration(store, "test", "s1", 1, TestOutcomeStatus.PASSED, 10, 20);
            store.saveTestExecution(new TestExecutionRecord("local-id", "s1", "local", null, "unit", "Test",
                    "local", TestOutcomeStatus.PASSED, 1, 1, false, null, null, List.of(), 20));
            store.saveTestExecution(new TestExecutionRecord("retry-id", "s1", "p1", "w1", "unit", "Test",
                    "retried", TestOutcomeStatus.FAILED, 1, 1, false, null, null, List.of(), 21));
            store.saveTestExecution(new TestExecutionRecord("retry-id-2", "s1", "p1", "w1", "unit", "Test",
                    "retried", TestOutcomeStatus.PASSED, 1, 2, true, null, null, List.of(), 22));
            // The same test also ran on a worker: it counts once per location, as in the session detail.
            store.saveTestExecution(new TestExecutionRecord("both-id", "s1", "p1", "w1", "unit", "Test",
                    "local", TestOutcomeStatus.PASSED, 1, 1, false, null, null, List.of(), 23));
            assertThat(store.listSessions(1)).extracting(BuildSessionRecord::sessionId).containsExactly("s3");
            List<BuildSessionRecord> group = store.listSessions(1, true);
            assertThat(group).extracting(BuildSessionRecord::sessionId).containsExactly("s3", "s1");
            assertThat(group).extracting(BuildSessionRecord::executionCounts).containsExactly(
                    new BuildSessionRecord.ExecutionCounts(0, 0), new BuildSessionRecord.ExecutionCounts(1, 3));
        }
    }

    @Test
    void shouldListTheStoredCountsOfAFinishedSessionUntilALateResultArrives() throws Exception {
        try (JdbcDistributionStore store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            store.saveSession(new BuildSessionRecord("done", "demo", "main", "abc", SessionStatus.RUNNING,
                    1, 0, 0, 0, 0, 0, 0, 0, 0, 0, null, List.of(), null));
            store.saveTestExecution(new TestExecutionRecord("l1", "done", "local", null, "unit", "Test",
                    "a", TestOutcomeStatus.PASSED, 1, 1, false, null, null, List.of(), 20));
            store.saveTestExecution(new TestExecutionRecord("w1", "done", "p1", "w1", "unit", "Test",
                    "b", TestOutcomeStatus.PASSED, 1, 1, false, null, null, List.of(), 21));
            store.updateSessionStatus("done", SessionStatus.PASSED, 2, new SessionSummary(2, 2, 0, 0, 0, 0, 0L, 0L));
            assertThat(storedCounts(store, "done")).containsExactly(1L, 1L);

            // The list reads the stored counts of a finished session instead of counting its results again.
            try (Connection conn = store.connection()) {
                JdbcAccountStore.update(conn, "UPDATE dist_sessions SET local_count=7, worker_count=8 WHERE session_id='done'");
            }
            assertThat(store.listSessions(10)).singleElement().extracting(BuildSessionRecord::executionCounts)
                    .isEqualTo(new BuildSessionRecord.ExecutionCounts(7, 8));

            // A result recorded after the session finished clears the stored counts, so the list counts again.
            store.saveTestExecution(new TestExecutionRecord("w2", "done", "p1", "w1", "unit", "Test",
                    "c", TestOutcomeStatus.PASSED, 1, 1, false, null, null, List.of(), 22));
            assertThat(storedCounts(store, "done")).containsExactly(null, null);
            assertThat(store.listSessions(10)).singleElement().extracting(BuildSessionRecord::executionCounts)
                    .isEqualTo(new BuildSessionRecord.ExecutionCounts(1, 2));
        }
    }

    @Test
    void shouldStoreTheCountsOfFinishedSessionsWhenUpgradingPostgresAndHsql() throws Exception {
        verifyStoredCountsUpgrade(newDatabaseUrl(), username(), password());
        verifyStoredCountsUpgrade("jdbc:hsqldb:mem:counts_" + UUID.randomUUID(), "SA", "");
    }

    private static void verifyStoredCountsUpgrade(String url, String username, String password) throws Exception {
        try (var store = new JdbcDistributionStore(url, username, password)) {
            org.flywaydb.core.Flyway.configure().dataSource(store.dataSource()).target("18")
                    .table("dist_schema_history").locations("classpath:org/citrusframework/distribution/migration")
                    .placeholders(Map.of("longTextType", JdbcDistributionStore.resolveLongTextType(url),
                            "failureOutputType", JdbcDistributionStore.resolveBinaryType(url),
                            "postgresOnly", url.startsWith("jdbc:postgresql:") ? "" : "-- ",
                            "hsqldbOnly", url.startsWith("jdbc:postgresql:") ? "-- " : ""))
                    .load().migrate();
            try (Connection conn = store.connection()) {
                JdbcAccountStore.update(conn, """
                        INSERT INTO dist_sessions (session_id, status, started_at, finished_at)
                        VALUES ('finished', 'PASSED', 1, 2), ('running', 'RUNNING', 1, 0)
                        """);
                for (String session : List.of("finished", "running")) {
                    for (String[] row : List.of(new String[] {"l", "local", "a"}, new String[] {"w", "p1", "a"},
                            new String[] {"r", "p1", "a"}, new String[] {"x", "p1", "b"})) {
                        JdbcAccountStore.update(conn, """
                                INSERT INTO dist_test_executions (id, session_id, partition_id, work_unit_key,
                                    class_name, test_name, status, recorded_at)
                                VALUES (?, ?, ?, 'unit', 'Test', ?, 'PASSED', 2)
                                """, session + "-" + row[0], session, row[1], row[2]);
                    }
                }
            }
            store.initialize();
            assertThat(storedCounts(store, "finished")).containsExactly(1L, 2L);
            assertThat(storedCounts(store, "running")).containsExactly(null, null);
        }
    }

    private static List<Long> storedCounts(JdbcDistributionStore store, String sessionId) throws Exception {
        try (Connection conn = store.connection();
             var query = conn.prepareStatement("SELECT local_count, worker_count FROM dist_sessions WHERE session_id=?")) {
            query.setString(1, sessionId);
            try (var rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                var counts = new ArrayList<Long>();
                counts.add(rows.getObject(1) == null ? null : rows.getLong(1));
                counts.add(rows.getObject(2) == null ? null : rows.getLong(2));
                return counts;
            }
        }
    }

    @Test
    void shouldListTheModulesOfEachSessionInTheOrderTheyStarted() {
        String jdbcUrl = newDatabaseUrl();
        try (JdbcDistributionStore store = new JdbcDistributionStore(jdbcUrl, username(), password())) {
            store.initialize();
            store.saveSession(new BuildSessionRecord("sess-m", "citrus", "main", "abc", SessionStatus.RUNNING,
                    1_000L, 0L, 0, 0, 0, 0, 0, 0, 0L, 0L));
            store.savePartition(partition("p-base-1", "citrus-base", 3_000L));
            store.savePartition(partition("p-api", "citrus-api", 1_000L));
            store.savePartition(partition("p-base-2", "citrus-base", 3_500L));
            store.savePartition(partition("p-spring", "citrus-spring", 9_000L));

            assertThat(store.findSession("sess-m").orElseThrow().modules())
                    .containsExactly("citrus-api", "citrus-base", "citrus-spring");
            assertThat(store.listSessions(5).getFirst().modules())
                    .containsExactly("citrus-api", "citrus-base", "citrus-spring");
        }
    }

    private static PartitionRecord partition(String id, String module, long startedAt) {
        return new PartitionRecord(id, "sess-m", "worker-1", PartitionState.COMPLETED, 1, 100L, startedAt,
                startedAt + 100L, Map.of(), List.of(new WorkUnitSpec(id, "a.A", null, null, Map.of(), 100L)), module,
                true, "target", List.of(), List.of(), List.of(), null);
    }

    @Test
    void shouldSummarizeLargeTestHistoriesQuicklyWithTheLatestOutcomePerTest() {
        try (JdbcDistributionStore store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            int tests = 800;
            int runs = 50;
            for (int run = 0; run < runs; run++) {
                for (int t = 0; t < tests; t++) {
                    // The last run of every 10th test failed; all other runs passed.
                    boolean failed = run == runs - 1 && t % 10 == 0;
                    store.saveTestExecution(new org.citrusframework.distribution.model.TestExecutionRecord(
                            "e-" + run + "-" + t, "s-" + run, "p", "worker-1", "u" + t, "a.T" + t, "t()",
                            failed ? TestOutcomeStatus.FAILED : TestOutcomeStatus.PASSED,
                            t, 1, false, null, null, List.of(), 1_000L * run + t, null));
                }
            }

            List<org.citrusframework.distribution.model.TestHistorySummary> history =
                    org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(2),
                            () -> store.listTestHistory(tests));

            assertThat(history).hasSize(tests);
            assertThat(history).filteredOn(h -> h.workUnitKey().equals("u10")).singleElement()
                    .satisfies(h -> assertThat(h.lastStatus()).isEqualTo(TestOutcomeStatus.FAILED));
            assertThat(history).filteredOn(h -> h.workUnitKey().equals("u11")).singleElement()
                    .satisfies(h -> assertThat(h.lastStatus()).isEqualTo(TestOutcomeStatus.PASSED));

            long startedAt = System.nanoTime();
            List<TestHistorySummary> slowest = store.listTestHistory(10);
            long elapsedMs = java.time.Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
            assertThat(slowest).hasSize(10);
            assertThat(elapsedMs).isLessThan(2_000L);
        }
    }

    @Test
    void shouldPickLatestStatusByAttemptThenIdOnRecordedAtTies() {
        try (JdbcDistributionStore store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            // Same recorded_at: the higher attempt wins.
            store.saveTestExecution(new TestExecutionRecord("x-1", "s", "p", "w", "byAttempt", "a.T", "t()",
                    TestOutcomeStatus.FAILED, 10L, 1, false, null, null, List.of(), 5_000L));
            store.saveTestExecution(new TestExecutionRecord("x-2", "s", "p", "w", "byAttempt", "a.T", "t()",
                    TestOutcomeStatus.PASSED, 10L, 2, false, null, null, List.of(), 5_000L));
            // Same recorded_at and attempt: the higher id wins.
            store.saveTestExecution(new TestExecutionRecord("a", "s", "p", "w", "byId", "a.T", "t()",
                    TestOutcomeStatus.FAILED, 10L, 1, false, null, null, List.of(), 5_000L));
            store.saveTestExecution(new TestExecutionRecord("b", "s", "p", "w", "byId", "a.T", "t()",
                    TestOutcomeStatus.PASSED, 10L, 1, false, null, null, List.of(), 5_000L));

            List<TestHistorySummary> history = store.listTestHistory(10);

            assertThat(history).hasSize(2);
            assertThat(history).extracting(TestHistorySummary::lastStatus)
                    .containsOnly(TestOutcomeStatus.PASSED);
        }
    }

    @Test
    void shouldKeepTestsWhoseRunsHaveNoRecordedTime() throws Exception {
        String jdbcUrl = newDatabaseUrl();
        try (JdbcDistributionStore store = new JdbcDistributionStore(jdbcUrl, username(), password())) {
            store.initialize();
            // Legacy rows without a recorded_at, inserted directly so that the store's binding is bypassed.
            try (Connection conn = DriverManager.getConnection(jdbcUrl, username(), password());
                 Statement stmt = conn.createStatement()) {
                stmt.execute("INSERT INTO dist_test_executions (id, session_id, partition_id, worker_id, work_unit_key, "
                        + "class_name, test_name, status, duration_ms, attempt, flaky) VALUES "
                        + "('n-1', 's', 'p', 'w', 'legacy', 'a.Legacy', 't()', 'FAILED', 100, 1, FALSE), "
                        + "('n-2', 's', 'p', 'w', 'legacy', 'a.Legacy', 't()', 'FAILED', 300, 2, FALSE)");
            }
            store.saveTestExecution(new TestExecutionRecord("r-1", "s", "p", "w", "recent", "a.Recent", "t()",
                    TestOutcomeStatus.FAILED, 50L, 1, false, null, null, List.of(), 5_000L));

            List<TestHistorySummary> history = store.listTestHistory(10);

            assertThat(history).extracting(TestHistorySummary::workUnitKey).containsExactly("legacy", "recent");
            assertThat(history.get(0)).satisfies(h -> {
                assertThat(h.lastStatus()).isEqualTo(TestOutcomeStatus.PASSED);
                assertThat(h.totalRuns()).isEqualTo(2);
                assertThat(h.failedRuns()).isEqualTo(2);
                assertThat(h.avgDurationMs()).isEqualTo(200L);
                assertThat(h.maxDurationMs()).isEqualTo(300L);
            });
            assertThat(history.get(1).lastStatus()).isEqualTo(TestOutcomeStatus.FAILED);
        }
    }

    @Test
    void shouldReturnOnlyTheSlowestTestsWithTheirLatestStatus() {
        try (JdbcDistributionStore store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            store.initialize();
            for (int t = 0; t < 50; t++) {
                // Average duration is 100 + t; the first run fails, the last run passes, except for every 5th test.
                store.saveTestExecution(new TestExecutionRecord("e1-" + t, "s", "p", "w", "u" + t, "a.T" + t, "t()",
                        t % 5 == 0 ? TestOutcomeStatus.PASSED : TestOutcomeStatus.FAILED, 90L + t, 1, false,
                        null, null, List.of(), 1_000L));
                store.saveTestExecution(new TestExecutionRecord("e2-" + t, "s", "p", "w", "u" + t, "a.T" + t, "t()",
                        t % 5 == 0 ? TestOutcomeStatus.FAILED : TestOutcomeStatus.PASSED, 110L + t, 1, false,
                        null, null, List.of(), 2_000L));
            }

            List<TestHistorySummary> history = store.listTestHistory(5);

            assertThat(history).extracting(TestHistorySummary::workUnitKey)
                    .containsExactly("u49", "u48", "u47", "u46", "u45");
            assertThat(history).extracting(TestHistorySummary::lastStatus)
                    .containsExactly(TestOutcomeStatus.PASSED, TestOutcomeStatus.PASSED, TestOutcomeStatus.PASSED,
                            TestOutcomeStatus.PASSED, TestOutcomeStatus.FAILED);
        }
    }

    @Test
    void shouldResolveDialectLongTextTypeForPostgres() {
        assertThat(JdbcDistributionStore.resolveLongTextType("jdbc:postgresql://localhost:5432/citrus"))
                .isEqualTo("TEXT");
    }

    @Test
    void shouldPersistMultiplePartitionAttemptsWithExternalResourceMetadataAndComputeRichTestHistory() {
        String jdbcUrl = newDatabaseUrl();

        try (JdbcDistributionStore store = new JdbcDistributionStore(jdbcUrl, username(), password())) {
            store.initialize();

            WorkUnitSpec unit = new WorkUnitSpec(
                    "OrderIT#createOrder", "com.acme.OrderIT", "createOrder", null, Map.of("docker", "true"), 500L);

            store.savePartition(new PartitionRecord(
                    "part-retry",
                    "sess-200",
                    "worker-1",
                    PartitionState.LOST,
                    1,
                    500L,
                    1_000L,
                    1_400L,
                    Map.of("docker", "true"),
                    List.of(unit),
                    "citrus-http",
                    true,
                    "sub-module",
                    List.of("src/test/resources/payload.json"),
                    List.of("target/generated-reports"),
                    List.of(),
                    "Worker heartbeat lease expired"
            ));

            store.savePartition(new PartitionRecord(
                    "part-retry",
                    "sess-200",
                    "worker-2",
                    PartitionState.COMPLETED,
                    2,
                    500L,
                    1_450L,
                    1_950L,
                    Map.of("docker", "true"),
                    List.of(unit),
                    "citrus-http",
                    true,
                    "sub-module",
                    List.of("src/test/resources/payload.json"),
                    List.of("target/generated-reports"),
                    List.of("target/generated-reports/summary.xml"),
                    null
            ));

            // Attempt 1 failed, Attempt 2 passed (flaky), and another test skipped
            store.saveTestExecution(new TestExecutionRecord(
                    "z-exec-1", "sess-200", "part-retry", "worker-1",
                    "OrderIT#createOrder", "com.acme.OrderIT", "createOrder",
                    TestOutcomeStatus.FAILED, 300L, 1, false,
                    "Connection reset", "trace", List.of("httpOrderClient"), 1_350L
            ));
            store.saveTestExecution(new TestExecutionRecord(
                    "a-exec-2", "sess-200", "part-retry", "worker-2",
                    "OrderIT#createOrder", "com.acme.OrderIT", "createOrder",
                    TestOutcomeStatus.PASSED, 900L, 2, true,
                    null, null, List.of("httpOrderClient"), 1_900L
            ));
            store.saveTestExecution(new TestExecutionRecord(
                    "exec-skip", "sess-200", "part-retry", "worker-2",
                    "OrderIT#skipOrder", "com.acme.OrderIT", "skipOrder",
                    TestOutcomeStatus.SKIPPED, 5L, 1, false,
                    null, null, List.of(), 1_910L
            ));

            List<PartitionRecord> partitions = store.listPartitions("sess-200");
            assertThat(partitions).hasSize(2);
            assertThat(partitions.get(0).attempt()).isEqualTo(1);
            assertThat(partitions.get(0).state()).isEqualTo(PartitionState.LOST);
            assertThat(partitions.get(0).workerId()).isEqualTo("worker-1");
            assertThat(partitions.get(0).errorMessage()).isEqualTo("Worker heartbeat lease expired");
            assertThat(partitions.get(0).moduleName()).isEqualTo("citrus-http");
            assertThat(partitions.get(0).forkWorkspace()).isTrue();
            assertThat(partitions.get(0).workingDirectory()).isEqualTo("sub-module");
            assertThat(partitions.get(0).inputPaths()).containsExactly("src/test/resources/payload.json");
            assertThat(partitions.get(0).outputPaths()).containsExactly("target/generated-reports");

            assertThat(partitions.get(1).attempt()).isEqualTo(2);
            assertThat(partitions.get(1).state()).isEqualTo(PartitionState.COMPLETED);
            assertThat(partitions.get(1).workerId()).isEqualTo("worker-2");
            assertThat(partitions.get(1).producedOutputs()).containsExactly("target/generated-reports/summary.xml");
            assertThat(partitions.get(1).errorMessage()).isNull();

            List<TestHistorySummary> history = store.listTestHistory(10);
            assertThat(history).hasSize(2);

            TestHistorySummary createHistory = history.stream()
                    .filter(h -> h.workUnitKey().equals("OrderIT#createOrder"))
                    .findFirst()
                    .orElseThrow();
            assertThat(createHistory.totalRuns()).isEqualTo(2);
            assertThat(createHistory.passedRuns()).isEqualTo(1);
            assertThat(createHistory.failedRuns()).isEqualTo(1);
            assertThat(createHistory.flakyRuns()).isEqualTo(1);
            assertThat(createHistory.avgDurationMs()).isEqualTo(600L);
            assertThat(createHistory.maxDurationMs()).isEqualTo(900L);
            // Note: latest recorded_at is 1_900L (id "a-exec-2", alphabetically before "z-exec-1"), status must be PASSED
            assertThat(createHistory.lastStatus()).isEqualTo(TestOutcomeStatus.PASSED);

            TestHistorySummary skipHistory = history.stream()
                    .filter(h -> h.workUnitKey().equals("OrderIT#skipOrder"))
                    .findFirst()
                    .orElseThrow();
            assertThat(skipHistory.totalRuns()).isEqualTo(1);
            assertThat(skipHistory.passedRuns()).isEqualTo(0);
            assertThat(skipHistory.failedRuns()).isEqualTo(0);
            assertThat(skipHistory.lastStatus()).isEqualTo(TestOutcomeStatus.SKIPPED);
        }
    }

    @Test
    void shouldStorePartitionAttemptsAndSeparateClassLevelWorkUnitHistory() {
        String jdbcUrl = newDatabaseUrl();
        try (JdbcDistributionStore store = new JdbcDistributionStore(jdbcUrl, username(), password())) {
            store.initialize();

            WorkUnitSpec suiteUnit = new WorkUnitSpec("com.acme.SuiteIT", "com.acme.SuiteIT", null, null, Map.of(), 400L);
            store.savePartition(new PartitionRecord(
                    "part-legacy", "sess-legacy", "w1", PartitionState.LOST, 1,
                    400L, 1_000L, 1_200L, Map.of(), List.of(suiteUnit)));
            store.savePartition(new PartitionRecord(
                    "part-legacy", "sess-legacy", "w2", PartitionState.COMPLETED, 2,
                    400L, 1_250L, 1_650L, Map.of(), List.of(suiteUnit)));

            assertThat(store.listPartitions("sess-legacy")).hasSize(2);

            store.saveTestExecution(new TestExecutionRecord(
                    "suite-1", "sess-legacy", "part-legacy", "w2",
                    "com.acme.SuiteIT", "com.acme.SuiteIT", "first()",
                    TestOutcomeStatus.PASSED, 150L, 2, false,
                    null, null, List.of(), 1_500L));
            store.saveTestExecution(new TestExecutionRecord(
                    "suite-2", "sess-legacy", "part-legacy", "w2",
                    "com.acme.SuiteIT", "com.acme.SuiteIT", "second()",
                    TestOutcomeStatus.FAILED, 250L, 2, false,
                    "boom", "trace", List.of(), 1_600L));

            List<TestHistorySummary> history = store.listTestHistory(10);
            assertThat(history).hasSize(2);
            assertThat(history)
                    .filteredOn(h -> "first()".equals(h.testName()))
                    .singleElement()
                    .satisfies(h -> assertThat(h.lastStatus()).isEqualTo(TestOutcomeStatus.PASSED));
            assertThat(history)
                    .filteredOn(h -> "second()".equals(h.testName()))
                    .singleElement()
                    .satisfies(h -> assertThat(h.lastStatus()).isEqualTo(TestOutcomeStatus.FAILED));
        }
    }
}
