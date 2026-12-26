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

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import org.citrusframework.distribution.testsupport.PostgresTestDatabase;
import org.citrusframework.distribution.config.DistributionSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class DistributionCoordinatorMainTest {

    @TempDir
    Path tempDir;

    @Test
    void shouldUseConfiguredJdbcCredentialsAndRejectLegacyAuthToken() {
        var settings = Map.of(DistributionSettings.JDBC_USER_PROPERTY, "citrus",
                DistributionSettings.JDBC_PASSWORD_PROPERTY, "db-password",
                "citrus.test.distribution.authToken", "shared-token",
                "citrus.test.distribution.coordinator.maxConcurrentTokenExchanges", "6");
        var saved = new HashMap<String, String>();
        settings.forEach((key, value) -> saved.put(key, System.setProperty(key, value)));
        try {
            String jdbcUrl = "jdbc:postgresql://postgres:5432/citrus";
            var config = DistributionCoordinatorMain.parse(new String[]{"--jdbc-url", jdbcUrl}).config();
            assertThat(config.jdbcUrl()).isEqualTo(jdbcUrl);
            assertThat(config.maxConcurrentTokenExchanges()).isEqualTo(6);
            assertThat(config.jdbcUsername()).isEqualTo("citrus");
            assertThat(config.jdbcPassword()).isEqualTo("db-password");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> DistributionCoordinatorMain.parse(
                    new String[]{"--jdbc-url", jdbcUrl, "--auth-token", "cli-token"}))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally {
            saved.forEach((key, value) -> {
                if (value == null) {
                    System.clearProperty(key);
                } else {
                    System.setProperty(key, value);
                }
            });
        }
    }

    @Test
    void shouldApplyDefaults() {
        var commandLine = DistributionCoordinatorMain.parse(new String[0]);
        var config = commandLine.config();

        assertThat(commandLine.help()).isFalse();
        assertThat(commandLine.durationSeconds()).isZero();
        assertThat(config.host()).isEqualTo("0.0.0.0");
        assertThat(config.port()).isEqualTo(8765);
        assertThat(config.defaultMaxPartitionSize()).isEqualTo(10);
        assertThat(config.defaultMaxRetries()).isEqualTo(1);
    }

    @Test
    void shouldStartWithBoundedDuration() {
        var output = new ByteArrayOutputStream();
        int exit = DistributionCoordinatorMain.run(new String[]{
                "--port", "0",
                "--jdbc-url", PostgresTestDatabase.newDatabaseUrl() + "?user=" + PostgresTestDatabase.username()
                        + "&password=" + PostgresTestDatabase.password(),
                "--cache-dir", tempDir.resolve("cache").toString(),
                "--duration-seconds", "1"}, new PrintStream(output, true, StandardCharsets.UTF_8));

        assertThat(exit).isZero();
        assertThat(output.toString(StandardCharsets.UTF_8))
                .contains("Citrus Test Distribution Coordinator listening on");
    }

    @Test
    void shouldPrintHelp() {
        var output = new ByteArrayOutputStream();
        int exit = DistributionCoordinatorMain.run(new String[]{"--help"},
                new PrintStream(output, true, StandardCharsets.UTF_8));

        assertThat(exit).isZero();
        assertThat(output.toString(StandardCharsets.UTF_8))
                .contains("--jdbc-url")
                .contains("--max-partition-size");
    }

    @Test
    void shouldRejectUnknownOption() {
        var output = new ByteArrayOutputStream();
        int exit = DistributionCoordinatorMain.run(new String[]{"--nope"},
                new PrintStream(output, true, StandardCharsets.UTF_8));

        assertThat(exit).isEqualTo(1);
        assertThat(output.toString(StandardCharsets.UTF_8))
                .contains("Invalid Citrus Test Distribution Coordinator options: Unknown option: --nope");
    }

    @Test
    void shouldReportTheRootCauseOfAStartupFailure() {
        var cause = new IllegalArgumentException("Non-loopback listeners require a TLS certificate and private key");
        var failure = new IllegalStateException("Failed to start DistributionCoordinatorServer",
                new java.util.concurrent.ExecutionException(cause));
        assertThat(DistributionCoordinatorMain.describeFailure(failure)).isEqualTo(
                "Failed to start DistributionCoordinatorServer: Non-loopback listeners require a TLS certificate and private key");
        assertThat(DistributionCoordinatorMain.describeFailure(new IllegalStateException("Port in use")))
                .isEqualTo("Port in use");
    }
}
