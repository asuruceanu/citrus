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

import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.function.LongSupplier;

import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.store.ConnectionPoolSettings;

/**
 * Configuration for {@link DistributionCoordinatorServer}.
 */
public final class DistributionCoordinatorConfig {

    public static final String MIN_PARTITION_DURATION_MS_PROPERTY =
            DistributionSettings.COORDINATOR_MIN_PARTITION_DURATION_MS_PROPERTY;
    public static final String MIN_PARTITION_DURATION_MS_ENV = DistributionSettings.COORDINATOR_MIN_PARTITION_DURATION_MS_ENV;
    public static final String MAX_WAVES_PER_WORKER_PROPERTY = DistributionSettings.COORDINATOR_MAX_WAVES_PER_WORKER_PROPERTY;

    public static final String MAX_WAVES_PER_WORKER_ENV = DistributionSettings.COORDINATOR_MAX_WAVES_PER_WORKER_ENV;

    private final String host;
    private final int port;
    private final Path tlsCertificate;
    private final Path tlsPrivateKey;
    private final Path cacheDir;
    private final String jdbcUrl;
    private final String jdbcUsername;
    private final String jdbcPassword;
    private final ConnectionPoolSettings jdbcPool;
    private final int defaultMaxPartitionSize;
    private final int defaultMaxRetries;
    private final long defaultDurationMs;
    private final long minPartitionDurationMs;
    private final int maxWavesPerWorker;
    private final long leaseTimeoutMs;
    private final boolean requireAgentPool;
    private final boolean allowInsecureHttp;
    private final long keyRevocationGraceMs;
    private final long poolDriftGraceMs;
    private final long testDockerRegistrationWindowMs;
    private final long usageSampleIntervalMs;
    private final long usageRetentionMs;
    private final LongSupplier clock;
    private final PoolUsePolicy poolUsePolicy;
    private final long sessionLeaseMs;
    private final long sessionAbandonmentGraceMs;
    private final int maxConcurrentTokenExchanges = readMaxConcurrentTokenExchanges();

    private static int readMaxConcurrentTokenExchanges() {
        String env = "CITRUS_DIST_MAX_CONCURRENT_TOKEN_EXCHANGES";
        String value = DistributionSettings.getString("citrus.test.distribution.coordinator.maxConcurrentTokenExchanges", env, "4");
        try {
            int limit = Integer.parseInt(value);
            if (limit > 0) return limit;
        } catch (NumberFormatException ignored) {
            // Report the setting name for malformed and out-of-range values.
        }
        throw new IllegalArgumentException(env + " must be a positive integer, got '" + value + "'");
    }

    int maxConcurrentTokenExchanges() {
        return maxConcurrentTokenExchanges;
    }

    private DistributionCoordinatorConfig(Builder builder) {
        if ((builder.tlsCertificate == null) != (builder.tlsPrivateKey == null)) {
            throw new IllegalArgumentException("TLS requires both the server certificate and its private key");
        }
        tlsCertificate = builder.tlsCertificate;
        tlsPrivateKey = builder.tlsPrivateKey;
        this.host = builder.host;
        this.port = builder.port;
        this.cacheDir = builder.cacheDir;
        this.jdbcUrl = builder.jdbcUrl;
        this.jdbcUsername = builder.jdbcUsername;
        this.jdbcPassword = builder.jdbcPassword;
        this.jdbcPool = new ConnectionPoolSettings(builder.jdbcPoolMaxTotal, builder.jdbcPoolMinIdle,
                Duration.ofMillis(builder.jdbcPoolMaxWaitMs));
        this.defaultMaxPartitionSize = builder.defaultMaxPartitionSize;
        this.defaultMaxRetries = builder.defaultMaxRetries;
        this.defaultDurationMs = builder.defaultDurationMs;
        this.minPartitionDurationMs = Math.max(0L, builder.minPartitionDurationMs);
        this.maxWavesPerWorker = Math.max(0, builder.maxWavesPerWorker);
        this.leaseTimeoutMs = builder.leaseTimeoutMs;
        this.requireAgentPool = builder.requireAgentPool;
        this.allowInsecureHttp = builder.allowInsecureHttp;
        this.keyRevocationGraceMs = builder.keyRevocationGraceMs;
        this.poolDriftGraceMs = builder.poolDriftGraceMs;
        this.testDockerRegistrationWindowMs = builder.testDockerRegistrationWindowMs;
        this.usageSampleIntervalMs = builder.usageSampleIntervalMs;
        this.usageRetentionMs = builder.usageRetentionMs;
        this.clock = builder.clock;
        this.poolUsePolicy = builder.poolUsePolicy;
        this.sessionLeaseMs = builder.sessionLeaseMs;
        this.sessionAbandonmentGraceMs = builder.sessionAbandonmentGraceMs;
        if (sessionLeaseMs < 1 || sessionAbandonmentGraceMs < 1) {
            throw new IllegalArgumentException("Session lease and abandonment grace must be positive");
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static DistributionCoordinatorConfig fromSettings() {
        return builder()
                .cacheDir(Path.of(DistributionSettings.getCacheDir()))
                .jdbcUrl(DistributionSettings.getJdbcUrl())
                .jdbcUsername(DistributionSettings.getJdbcUser())
                .jdbcPassword(DistributionSettings.getJdbcPassword())
                .defaultMaxPartitionSize(DistributionSettings.getMaxPartitionSize())
                .defaultMaxRetries(DistributionSettings.getMaxRetries())
                .defaultDurationMs(DistributionSettings.getDefaultTestDurationMs())
                .build();
    }

    public String host() {
        return host;
    }

    public Path tlsCertificate() { return tlsCertificate; }

    public Path tlsPrivateKey() { return tlsPrivateKey; }

    public int port() {
        return port;
    }


    public Path cacheDir() {
        return cacheDir;
    }

    public String jdbcUrl() {
        return jdbcUrl;
    }

    public String jdbcUsername() {
        return jdbcUsername;
    }

    public String jdbcPassword() {
        return jdbcPassword;
    }

    /** Size and connection wait of the store's connection pool. */
    public ConnectionPoolSettings jdbcPool() {
        return jdbcPool;
    }

    public int defaultMaxPartitionSize() {
        return defaultMaxPartitionSize;
    }

    public int defaultMaxRetries() {
        return defaultMaxRetries;
    }

    public long defaultDurationMs() {
        return defaultDurationMs;
    }

    public long minPartitionDurationMs() {
        return minPartitionDurationMs;
    }

    public int maxWavesPerWorker() {
        return maxWavesPerWorker;
    }

    public long leaseTimeoutMs() {
        return leaseTimeoutMs;
    }

    public boolean requireAgentPool() {
        return requireAgentPool;
    }

    /**
     * Whether the coordinator may listen on a non-loopback address without a TLS certificate, serving plain HTTP.
     * Off by default.
     */
    public boolean allowInsecureHttp() {
        return allowInsecureHttp;
    }

    public long keyRevocationGraceMs() {
        return keyRevocationGraceMs;
    }

    public long poolDriftGraceMs() {
        return poolDriftGraceMs;
    }

    /** Registration window for hosted workers whose revision enables Docker for tests. */
    public long testDockerRegistrationWindowMs() {
        return testDockerRegistrationWindowMs;
    }

    public long usageSampleIntervalMs() {
        return usageSampleIntervalMs;
    }

    public long usageRetentionMs() {
        return usageRetentionMs;
    }

    public String encryptionKey() {
        return DistributionSettings.getString("citrus.test.distribution.encryptionKey", "CITRUS_DIST_ENCRYPTION_KEY", null);
    }

    public String publicOrigin(String fallback) {
        return DistributionSettings.getString("citrus.test.distribution.publicOrigin", "CITRUS_DIST_PUBLIC_ORIGIN", fallback);
    }

    public LongSupplier clock() {
        return clock;
    }

    PoolUsePolicy poolUsePolicy() {
        return poolUsePolicy;
    }

    long sessionLeaseMs() {
        return sessionLeaseMs;
    }

    long sessionAbandonmentGraceMs() {
        return sessionAbandonmentGraceMs;
    }

    public static final class Builder {
        private PoolUsePolicy poolUsePolicy = PoolUsePolicy.configured();
        private long sessionLeaseMs = DistributionSettings.getLong("citrus.test.distribution.coordinator.sessionLeaseMs",
                "CITRUS_DIST_SESSION_LEASE_MS", 90_000L);
        private long sessionAbandonmentGraceMs = DistributionSettings.getLong("citrus.test.distribution.coordinator.sessionAbandonmentGraceMs",
                "CITRUS_DIST_SESSION_ABANDONMENT_GRACE_MS", 300_000L);

        public Builder poolUseGrants(java.util.Map<String, java.util.Set<String>> grants) {
            poolUsePolicy = new PoolUsePolicy(grants);
            return this;
        }

        private String host = "0.0.0.0";
        private int port = 8084;
        private Path cacheDir = Path.of(System.getProperty("user.home"), ".citrus", "dist-coordinator-cache");
        private String jdbcUrl = "jdbc:hsqldb:file:" + Path.of(System.getProperty("user.home"), ".citrus", "dist-db", "citrus_dist");
        private String jdbcUsername = "SA";
        private String jdbcPassword = "";
        private int jdbcPoolMaxTotal = DistributionSettings.getCoordinatorJdbcPoolMaxTotal();
        private int jdbcPoolMinIdle = DistributionSettings.getCoordinatorJdbcPoolMinIdle();
        private long jdbcPoolMaxWaitMs = DistributionSettings.getCoordinatorJdbcPoolMaxWaitMs();
        private int defaultMaxPartitionSize = 10;
        private int defaultMaxRetries = 1;
        private long defaultDurationMs = 5_000L;
        private long minPartitionDurationMs = DistributionSettings.getCoordinatorMinPartitionDurationMs();
        private int maxWavesPerWorker = DistributionSettings.getCoordinatorMaxWavesPerWorker();
        private long leaseTimeoutMs = 60_000L;
        private boolean requireAgentPool = DistributionSettings.isCoordinatorRequireAgentPool();
        private boolean allowInsecureHttp = DistributionSettings.isAllowInsecureHttp();
        private long keyRevocationGraceMs = 3_600_000L;
        private long poolDriftGraceMs = 14_400_000L;
        private long testDockerRegistrationWindowMs = DistributionSettings.getLong(
                DistributionSettings.COORDINATOR_TEST_DOCKER_REGISTRATION_WINDOW_MS_PROPERTY,
                DistributionSettings.COORDINATOR_TEST_DOCKER_REGISTRATION_WINDOW_MS_ENV,
                DistributionSettings.DEFAULT_COORDINATOR_TEST_DOCKER_REGISTRATION_WINDOW_MS);
        private long usageSampleIntervalMs = 15_000L;
        private long usageRetentionMs = 604_800_000L;
        private LongSupplier clock = System::currentTimeMillis;

        public Builder host(String host) {
            this.host = host;
            return this;
        }

        public Builder port(int port) {
            this.port = port;
            return this;
        }


        public Builder cacheDir(Path cacheDir) {
            this.cacheDir = cacheDir;
            return this;
        }

        public Builder jdbcUrl(String jdbcUrl) {
            this.jdbcUrl = jdbcUrl;
            return this;
        }

        public Builder jdbcUsername(String jdbcUsername) {
            this.jdbcUsername = jdbcUsername;
            return this;
        }

        public Builder jdbcPassword(String jdbcPassword) {
            this.jdbcPassword = jdbcPassword;
            return this;
        }

        /** Most open database connections; also the number of idle connections kept. */
        public Builder jdbcPoolMaxTotal(int jdbcPoolMaxTotal) {
            this.jdbcPoolMaxTotal = jdbcPoolMaxTotal;
            return this;
        }

        public Builder jdbcPoolMinIdle(int jdbcPoolMinIdle) {
            this.jdbcPoolMinIdle = jdbcPoolMinIdle;
            return this;
        }

        /** How long a store call waits for a free connection before it fails. Must be positive. */
        public Builder jdbcPoolMaxWaitMs(long jdbcPoolMaxWaitMs) {
            this.jdbcPoolMaxWaitMs = jdbcPoolMaxWaitMs;
            return this;
        }

        public Builder defaultMaxPartitionSize(int defaultMaxPartitionSize) {
            this.defaultMaxPartitionSize = defaultMaxPartitionSize;
            return this;
        }

        public Builder defaultMaxRetries(int defaultMaxRetries) {
            this.defaultMaxRetries = defaultMaxRetries;
            return this;
        }

        public Builder defaultDurationMs(long defaultDurationMs) {
            this.defaultDurationMs = defaultDurationMs;
            return this;
        }

        public Builder minPartitionDurationMs(long minPartitionDurationMs) {
            this.minPartitionDurationMs = minPartitionDurationMs;
            return this;
        }

        public Builder maxWavesPerWorker(int maxWavesPerWorker) {
            this.maxWavesPerWorker = maxWavesPerWorker;
            return this;
        }

        public Builder leaseTimeoutMs(long leaseTimeoutMs) {
            this.leaseTimeoutMs = leaseTimeoutMs;
            return this;
        }

        public Builder requireAgentPool(boolean requireAgentPool) {
            this.requireAgentPool = requireAgentPool;
            return this;
        }

        public Builder allowInsecureHttp(boolean allowInsecureHttp) {
            this.allowInsecureHttp = allowInsecureHttp;
            return this;
        }

        public Builder keyRevocationGraceMs(long keyRevocationGraceMs) {
            if (keyRevocationGraceMs < 0) {
                throw new IllegalArgumentException("Invalid keyRevocationGraceMs");
            }
            this.keyRevocationGraceMs = keyRevocationGraceMs;
            return this;
        }

        public Builder poolDriftGraceMs(long poolDriftGraceMs) {
            if (poolDriftGraceMs < 0) {
                throw new IllegalArgumentException("Invalid poolDriftGraceMs");
            }
            this.poolDriftGraceMs = poolDriftGraceMs;
            return this;
        }

        public Builder testDockerRegistrationWindowMs(long testDockerRegistrationWindowMs) {
            if (testDockerRegistrationWindowMs <= 0) {
                throw new IllegalArgumentException("Invalid testDockerRegistrationWindowMs");
            }
            this.testDockerRegistrationWindowMs = testDockerRegistrationWindowMs;
            return this;
        }

        public Builder usageSampleIntervalMs(long usageSampleIntervalMs) {
            if (usageSampleIntervalMs <= 0) {
                throw new IllegalArgumentException("Invalid usageSampleIntervalMs");
            }
            this.usageSampleIntervalMs = usageSampleIntervalMs;
            return this;
        }

        public Builder usageRetentionMs(long usageRetentionMs) {
            if (usageRetentionMs < 0) {
                throw new IllegalArgumentException("Invalid usageRetentionMs");
            }
            this.usageRetentionMs = usageRetentionMs;
            return this;
        }

        private Path tlsCertificate = tlsPath("tlsCertificate", "CITRUS_DIST_TLS_CERTIFICATE");
        private Path tlsPrivateKey = tlsPath("tlsPrivateKey", "CITRUS_DIST_TLS_PRIVATE_KEY");

        private static Path tlsPath(String property, String env) {
            String value = DistributionSettings.getString("citrus.test.distribution." + property, env, "");
            return value.isBlank() ? null : Path.of(value);
        }

        public Builder tls(Path certificate, Path key) {
            tlsCertificate = certificate;
            tlsPrivateKey = key;
            return this;
        }

        public Builder clock(LongSupplier clock) {
            this.clock = Objects.requireNonNull(clock);
            return this;
        }

        public DistributionCoordinatorConfig build() {
            return new DistributionCoordinatorConfig(this);
        }
    }
}
