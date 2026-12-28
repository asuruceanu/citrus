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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.config.JacocoAgent;
import org.citrusframework.distribution.config.QuarkusWorkspace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DistributionWorkerConfigTest {

    private static final String[] CACHE_PROPERTIES = {
            DistributionSettings.WORKER_CACHE_DIR_PROPERTY,
            DistributionSettings.WORKER_CACHE_CLEANUP_PROPERTY,
            DistributionSettings.WORKER_CACHE_FREE_SPACE_BUFFER_SIZE_PROPERTY
    };

    private final Map<String, String> savedProperties = new HashMap<>();

    @BeforeEach
    void saveProperties() {
        for (String key : CACHE_PROPERTIES) {
            savedProperties.put(key, System.getProperty(key));
        }
    }

    @AfterEach
    void restoreProperties() {
        savedProperties.forEach((key, value) -> {
            if (value == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, value);
            }
        });
    }

    @Test
    void resolvesRegistrationKeyIdFromTheSameCredentialSourceAsTheSecret() {
        var properties = new Properties();
        String property = "citrus.test.distribution.worker.registrationKeyId";
        String env = "CITRUS_DIST_WORKER_REGISTRATION_KEY_ID";
        properties.setProperty(property, "old-key");
        assertThat(new DistributionWorkerConfig.Builder(properties, Map.of(env, "rotated-key")).build().registrationKeyId()).isEqualTo("rotated-key");
        assertThat(new DistributionWorkerConfig.Builder(properties, Map.of(env, " ")).build().registrationKeyId()).isEqualTo("old-key");
    }

    @ParameterizedTest
    @CsvSource({"10m,600000", "90s,90000", "1h30m,5400000", "10m30s,630000", "500ms,500", "0,0"})
    void parsesComposeDurations(String value, long millis) {
        assertThat(DistributionSettings.parseComposeDuration(value, "CITRUS_DIST_WORKER_DRAIN_TIMEOUT").toMillis())
                .isEqualTo(millis);
    }

    @ParameterizedTest
    @CsvSource({"1.5m,90000000000", "2h45m30.5s,9930500000000", ".5s,500000000", "300us,300000", "300µs,300000",
            "10ns,10", "1m500ms,60500000000", "0.000000001s,1"})
    void parsesDecimalAndSubMillisecondDurationsLikeCompose(String value, long nanos) {
        assertThat(DistributionSettings.parseComposeDuration(value, "CITRUS_DIST_WORKER_DRAIN_TIMEOUT").toNanos())
                .isEqualTo(nanos);
    }

    @ParameterizedTest
    @ValueSource(strings = {"10", "ten minutes", "-5m", "", "5x", "1.5", "1..5s", "+5m", ".s", "5 m"})
    void rejectsDrainTimeoutWithoutUnit(String value) {
        assertThatThrownBy(() -> DistributionSettings.parseComposeDuration(value, "CITRUS_DIST_WORKER_DRAIN_TIMEOUT"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("CITRUS_DIST_WORKER_DRAIN_TIMEOUT");
    }

    @Test
    void drainTimeoutDefaultsToTenMinutesAndKeepsATwentySecondMargin() {
        var config = DistributionWorkerConfig.builder().coordinatorUrl("http://localhost:8765").build();
        assertThat(config.drainTimeout()).isEqualTo(Duration.ofMinutes(10));
        assertThat(config.effectiveDrainWait()).isEqualTo(Duration.ofSeconds(580));
    }

    @Test
    void effectiveDrainWaitKeepsAQuarterForShortTimeouts() {
        var config = DistributionWorkerConfig.builder().coordinatorUrl("http://localhost:8765")
                .drainTimeout(Duration.ofSeconds(20)).build();
        assertThat(config.effectiveDrainWait()).isEqualTo(Duration.ofSeconds(15));
    }

    @Test
    void exposesForkJvmArgsAndAdvertisesTheWorkspaceCapability(@TempDir Path cacheDir) {
        DistributionWorkerConfig defaults = DistributionWorkerConfig.builder().cacheDir(cacheDir).build();
        // The worker can supply child JVM options through its launch environment.
        String configuredArgs = DistributionSettings.getString(DistributionSettings.WORKER_FORK_JVM_ARGS_PROPERTY,
                DistributionSettings.WORKER_FORK_JVM_ARGS_ENV, null);
        assertThat(defaults.forkJvmArgs()).isEqualTo(DistributionSettings.parseForkJvmArgs(configuredArgs));
        assertThat(defaults.capabilities()).containsEntry(DistributionSettings.WORKSPACE_CAPABILITY_KEY, "true");

        DistributionWorkerConfig custom = DistributionWorkerConfig.builder().cacheDir(cacheDir)
                .forkJvmArgs(List.of("-Xmx1g"))
                .addCapabilitiesCsv(DistributionSettings.WORKSPACE_CAPABILITY_KEY + "=false")
                .build();
        assertThat(custom.forkJvmArgs()).containsExactly("-Xmx1g");
        assertThat(custom.capabilities()).as("explicit opt-out is kept")
                .containsEntry(DistributionSettings.WORKSPACE_CAPABILITY_KEY, "false");
    }

    @Test
    void hostedWorkerDeclaresConfiguredCapabilities(@TempDir Path directory) throws Exception {
        var bootstrap = Files.writeString(directory.resolve("bootstrap.json"), bootstrapJson(directory, ""));
        var config = new DistributionWorkerConfig.Builder(new Properties(), Map.of(
                "CITRUS_DIST_HOSTED_BOOTSTRAP", bootstrap.toString(),
                "CITRUS_DIST_WORKER_CAPABILITIES", "docker,team=payments,memoryMb=99999,jdk=17,os=windows")).build();
        var detected = DistributionSettings.detectHostCapabilities("");
        assertThat(config.capabilities())
                .containsEntry("docker", "true").containsEntry("team", "payments")
                .containsEntry("memoryMb", "4096")
                .containsEntry("jdk", String.valueOf(Runtime.version().feature()))
                .containsEntry("os", detected.get("os")).containsEntry("arch", detected.get("arch"))
                .containsEntry("cpuCores", detected.get("cpuCores"))
                .containsEntry(DistributionSettings.WORKSPACE_CAPABILITY_KEY, "true")
                .containsEntry(QuarkusWorkspace.CAPABILITY, "true")
                .containsEntry(JacocoAgent.CAPABILITY, "true");
    }

    @Test
    void hostedCapabilitiesReportTheExecutorMemoryAndKeepWorkerReportedValues() {
        var caps = DistributionWorkerConfig.hostedCapabilities(Map.of("cpuCores", "512", "arch", "sparc",
                "citrus.workspace.v1", "false", "gpu", "true"), 8192);
        var detected = DistributionSettings.detectHostCapabilities("");
        assertThat(caps).containsEntry("memoryMb", "8192").containsEntry("gpu", "true")
                .containsEntry("cpuCores", detected.get("cpuCores")).containsEntry("arch", detected.get("arch"))
                .containsEntry(DistributionSettings.WORKSPACE_CAPABILITY_KEY, "true");
    }

    @Test
    void hostedWorkerReportsTheConfiguredExecutorMemory(@TempDir Path directory) throws Exception {
        var bootstrap = Files.writeString(directory.resolve("bootstrap.json"), bootstrapJson(directory, ""));
        var config = new DistributionWorkerConfig.Builder(new Properties(), Map.of(
                "CITRUS_DIST_HOSTED_BOOTSTRAP", bootstrap.toString(),
                DistributionSettings.EXECUTOR_MEMORY_MB_ENV, "8192")).build();
        assertThat(config.executorOptions().memoryMb()).isEqualTo(8192);
        assertThat(config.capabilities()).containsEntry("memoryMb", "8192");
    }

    @Test
    void hostedBootstrapWithoutSandboxOrLabelsIsRead(@TempDir Path directory) throws Exception {
        var bootstrap = Files.writeString(directory.resolve("bootstrap.json"), bootstrapJson(directory, ""));
        var config = new DistributionWorkerConfig.Builder(new Properties(), Map.of(
                "CITRUS_DIST_HOSTED_BOOTSTRAP", bootstrap.toString())).build();
        assertThat(config.hosted().poolId()).isEqualTo("pool");
        assertThat(config.hosted().exchange()).isEqualTo(directory);
        assertThat(config.workerId()).isEqualTo("worker-reservation");
        assertThat(config.executorOptions()).isEqualTo(ExecutorOptions.DEFAULT);
        assertThat(config.capabilities()).doesNotContainKey("docker").containsEntry("memoryMb", "4096");
    }

    @Test
    void hostedWorkerRejectsInvalidExecutorOptions(@TempDir Path directory) throws Exception {
        var bootstrap = Files.writeString(directory.resolve("bootstrap.json"), bootstrapJson(directory, ""));
        assertThatThrownBy(() -> new DistributionWorkerConfig.Builder(new Properties(), Map.of(
                "CITRUS_DIST_HOSTED_BOOTSTRAP", bootstrap.toString(),
                DistributionSettings.EXECUTOR_NETWORK_ENV, "host")).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(DistributionSettings.EXECUTOR_NETWORK_ENV);
    }

    @Test
    void independentWorkerIgnoresExecutorOptions() {
        var config = new DistributionWorkerConfig.Builder(new Properties(), Map.of(
                DistributionSettings.EXECUTOR_NETWORK_ENV, "host",
                DistributionSettings.EXECUTOR_MEMORY_MB_ENV, "8192")).build();
        assertThat(config.hosted()).isNull();
        assertThat(config.executorOptions()).isNull();
    }

    private static String bootstrapJson(Path exchange, String extra) {
        return "{\"reservationId\":\"reservation\",\"sessionId\":\"session\",\"registrationCredential\":\"registration\","
                + "\"reconnectSecret\":\"reconnect\",\"poolId\":\"pool\",\"keyId\":\"key\",\"poolSecret\":\"secret\","
                + "\"image\":\"image\",\"exchange\":\"" + exchange + "\",\"unknownField\":1" + extra + "}";
    }

    @Test
    void shouldResolvePoolIdentityAndCapabilitiesFromEnvironmentAliases() {
        var builder = new DistributionWorkerConfig.Builder(new Properties(), Map.of(
                "CITRUS_DIST_WORKER_REGISTRATION_KEY_ID", "key-id",
                "TEST_DISTRIBUTION_AGENT_POOL", "pool1", "TEST_DISTRIBUTION_AGENT_REGISTRATION_KEY", "test-key",
                "TEST_DISTRIBUTION_AGENT_NAME", "build-agent", "TEST_DISTRIBUTION_AGENT_CAPABILITIES", "docker,zone=eu"));
        var config = builder.build();
        assertThat(config.poolId()).isEqualTo("pool1");
        assertThat(config.registrationKey()).isEqualTo("test-key");
        assertThat(config.registrationKeyId()).isEqualTo("key-id");
        assertThat(config.workerId()).isEqualTo("build-agent");
        assertThat(config.capabilities()).containsEntry("docker", "true").containsEntry("zone", "eu");
        assertThat(config.version()).isNotBlank();
        assertThat(config.registrationRenewalIntervalMs()).isEqualTo(3_600_000L);

        var override = builder.poolId("other").registrationKey("other-key").workerId("explicit").version("5.1").build();
        assertThat(override.poolId()).isEqualTo("other");
        assertThat(override.registrationKey()).isEqualTo("other-key");
        assertThat(override.workerId()).isEqualTo("explicit");
        assertThat(override.version()).isEqualTo("5.1");
    }

    @Test
    void shouldLetExplicitCacheCleanupOverrideAnInvalidSystemProperty() {
        System.setProperty(DistributionSettings.WORKER_CACHE_CLEANUP_PROPERTY, "yes");

        DistributionWorkerConfig config = DistributionWorkerConfig.builder().cacheCleanup(true).build();

        assertThat(config.cacheCleanup()).isTrue();
    }

    @Test
    void shouldLetExplicitFreeSpaceBufferOverrideAnInvalidSystemProperty() {
        System.setProperty(DistributionSettings.WORKER_CACHE_FREE_SPACE_BUFFER_SIZE_PROPERTY, "2GB");

        DistributionWorkerConfig config = DistributionWorkerConfig.builder()
                .cacheFreeSpaceBufferBytes(67_108_864L).build();

        assertThat(config.cacheFreeSpaceBufferBytes()).isEqualTo(67_108_864L);
    }

    @Test
    void shouldRejectAnInvalidSystemPropertyThatIsNotOverridden() {
        System.setProperty(DistributionSettings.WORKER_CACHE_CLEANUP_PROPERTY, "yes");
        DistributionWorkerConfig.Builder cleanupBuilder = DistributionWorkerConfig.builder();
        assertThatThrownBy(cleanupBuilder::build)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(DistributionSettings.WORKER_CACHE_CLEANUP_PROPERTY)
                .hasMessageContaining("yes");

        System.clearProperty(DistributionSettings.WORKER_CACHE_CLEANUP_PROPERTY);
        System.setProperty(DistributionSettings.WORKER_CACHE_FREE_SPACE_BUFFER_SIZE_PROPERTY, "2GB");
        DistributionWorkerConfig.Builder bufferBuilder = DistributionWorkerConfig.builder().cacheCleanup(false);
        assertThatThrownBy(bufferBuilder::build)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(DistributionSettings.WORKER_CACHE_FREE_SPACE_BUFFER_SIZE_PROPERTY);
    }

    @Test
    void shouldResolveUnsetCacheSettingsFromSystemPropertiesAtBuildTime() {
        DistributionWorkerConfig.Builder builder = DistributionWorkerConfig.builder();
        System.setProperty(DistributionSettings.WORKER_CACHE_DIR_PROPERTY, "/tmp/late-cache");
        System.setProperty(DistributionSettings.WORKER_CACHE_CLEANUP_PROPERTY, "false");
        System.setProperty(DistributionSettings.WORKER_CACHE_FREE_SPACE_BUFFER_SIZE_PROPERTY, "1KiB");

        DistributionWorkerConfig config = builder.build();

        assertThat(config.cacheDir()).isEqualTo(Path.of("/tmp/late-cache"));
        assertThat(config.cacheCleanup()).isFalse();
        assertThat(config.cacheFreeSpaceBufferBytes()).isEqualTo(1024L);
    }

    @Test
    void shouldPreferExplicitCacheDirAndRejectNull() {
        System.setProperty(DistributionSettings.WORKER_CACHE_DIR_PROPERTY, "/tmp/from-property");

        assertThat(DistributionWorkerConfig.builder().cacheDir(Path.of("/tmp/explicit")).build().cacheDir())
                .isEqualTo(Path.of("/tmp/explicit"));
        DistributionWorkerConfig.Builder builder = DistributionWorkerConfig.builder();
        assertThatThrownBy(() -> builder.cacheDir(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("cacheDir");
    }

    @Test
    void shouldParseExplicitFreeSpaceBufferSizeExpression() {
        System.setProperty(DistributionSettings.WORKER_CACHE_FREE_SPACE_BUFFER_SIZE_PROPERTY, "2GB");

        assertThat(DistributionWorkerConfig.builder().cacheFreeSpaceBufferSize("64MiB").build()
                .cacheFreeSpaceBufferBytes()).isEqualTo(67_108_864L);
        assertThat(DistributionWorkerConfig.builder().cacheFreeSpaceBufferSize(" 1 KiB ").build()
                .cacheFreeSpaceBufferBytes()).isEqualTo(1024L);
        assertThat(DistributionWorkerConfig.builder().cacheFreeSpaceBufferSize("0").build()
                .cacheFreeSpaceBufferBytes()).isZero();
    }

    @Test
    void shouldRejectMissingOrInvalidFreeSpaceBufferSizeExpression() {
        DistributionWorkerConfig.Builder builder = DistributionWorkerConfig.builder();
        for (String invalid : new String[] {null, "", "  ", "2GB", "-1", "1.5GiB"}) {
            assertThatThrownBy(() -> builder.cacheFreeSpaceBufferSize(invalid))
                    .as("cacheFreeSpaceBufferSize(%s)", invalid)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("cacheFreeSpaceBufferSize");
        }
    }
}
