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
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;

import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.config.ForkedJvmOptions;
import org.citrusframework.distribution.config.QuarkusWorkspace;
import org.citrusframework.distribution.config.DistributionSettings.WorkerCwdCheckMode;
import org.citrusframework.distribution.config.DistributionSettings.WorkerForkMode;
import org.citrusframework.distribution.model.TestSandbox;
import org.citrusframework.distribution.scheduler.CapabilityMatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Configuration for a Citrus Test Distribution worker node.
 */
public final class DistributionWorkerConfig {

    private static final String DEFAULT_VERSION = resolveVersion();
    private static final Logger LOG = LoggerFactory.getLogger(DistributionWorkerConfig.class);

    record Hosted(String reservationId, String sessionId, String registrationCredential, String reconnectSecret,
                  String poolId, String keyId, String poolSecret, String image, Path exchange,
                  TestSandbox testSandbox, Map<String, String> labels) {
        Hosted {
            testSandbox = testSandbox == null ? TestSandbox.DEFAULT : testSandbox;
            labels = labels == null ? Map.of() : Map.copyOf(labels);
            if (java.util.stream.Stream.of(reservationId, sessionId, registrationCredential, reconnectSecret, poolId,
                    keyId, poolSecret, image).anyMatch(v -> v == null || v.isBlank()) || exchange == null || !exchange.isAbsolute()) {
                throw new IllegalArgumentException("Incomplete hosted worker bootstrap");
            }
        }
        @Override public String toString() { return "Hosted worker bootstrap"; }
    }

    private final Hosted hosted;
    Hosted hosted() { return hosted; }

    private final String workerId;
    private final String hostName;
    private final String coordinatorUrl;
    private final boolean allowInsecureHttp;
    private final String poolId;
    private final String registrationKey;
    private final String registrationKeyId;
    private final String version;
    private final long registrationRenewalIntervalMs;
    private final Path cacheDir;
    private final boolean cacheCleanup;
    private final long cacheFreeSpaceBufferBytes;
    private final Map<String, String> capabilities;
    private final long heartbeatIntervalMs;
    private final long reconnectDelayMs;
    private final Duration blobReadIdleTimeout;
    private final WorkerForkMode forkMode;
    private final Duration drainTimeout;
    private final List<String> forkJvmArgs;
    private final WorkerCwdCheckMode cwdCheckMode;
    private final Path forkTempDir;

    private DistributionWorkerConfig(Builder builder) {
        this.hosted = builder.hosted;
        this.hostName = builder.hostName;
        this.coordinatorUrl = builder.coordinatorUrl;
        this.allowInsecureHttp = builder.allowInsecureHttp;
        this.poolId = builder.poolId;
        this.registrationKey = builder.registrationKey;
        this.registrationKeyId = builder.registrationKeyId;
        this.version = builder.version;
        this.registrationRenewalIntervalMs = builder.registrationRenewalIntervalMs;
        // Cache settings fall back to system property / environment / default only when not set explicitly, so an
        // invalid lower-tier value cannot break a configuration whose explicit option overrides it.
        this.cacheDir = builder.cacheDir != null ? builder.cacheDir : DistributionSettings.getWorkerCacheDir();
        String identity = hostName + ":" + cacheDir.toAbsolutePath().normalize();
        this.workerId = builder.workerId != null ? builder.workerId
                : "worker-" + UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
        this.cacheCleanup = builder.cacheCleanup != null ? builder.cacheCleanup
                : DistributionSettings.isWorkerCacheCleanupEnabled();
        this.cacheFreeSpaceBufferBytes = builder.cacheFreeSpaceBufferBytes != null
                ? builder.cacheFreeSpaceBufferBytes : DistributionSettings.getWorkerCacheFreeSpaceBufferBytes();
        Map<String, String> caps = new LinkedHashMap<>(builder.capabilities);
        caps.put("jdk", Integer.toString(Runtime.version().feature()));
        caps.putIfAbsent(DistributionSettings.WORKSPACE_CAPABILITY_KEY, "true");
        caps.putIfAbsent(QuarkusWorkspace.CAPABILITY, "true");
        caps.putIfAbsent(ForkedJvmOptions.CAPABILITY, "true");
        caps.putIfAbsent(ForkedJvmOptions.LAYOUT_CAPABILITY, "true");
        this.capabilities = hosted == null ? Collections.unmodifiableMap(caps) : hostedCapabilities(hosted);
        this.heartbeatIntervalMs = builder.heartbeatIntervalMs;
        this.reconnectDelayMs = builder.reconnectDelayMs;
        this.blobReadIdleTimeout = builder.blobReadIdleTimeout;
        this.forkMode = builder.forkMode;
        this.drainTimeout = builder.drainTimeout != null ? builder.drainTimeout
                : DistributionSettings.getWorkerDrainTimeout();
        this.forkJvmArgs = List.copyOf(builder.forkJvmArgs);
        this.cwdCheckMode = builder.cwdCheckMode;
        this.forkTempDir = builder.forkTempDir;
    }

    /**
     * Capabilities of a hosted worker: the measured host values with the sandbox memory limit, the workspace
     * capabilities and the pool labels. {@code docker} is never advertised here; it is added only once the test Docker
     * has passed its health check.
     */
    static Map<String, String> hostedCapabilities(Hosted hosted) {
        Map<String, String> caps = new LinkedHashMap<>(DistributionSettings.detectHostCapabilities(""));
        caps.put("memoryMb", String.valueOf(hosted.testSandbox().memoryMb()));
        caps.put(DistributionSettings.WORKSPACE_CAPABILITY_KEY, "true");
        caps.put(QuarkusWorkspace.CAPABILITY, "true");
        caps.put(ForkedJvmOptions.CAPABILITY, "true");
        caps.put(ForkedJvmOptions.LAYOUT_CAPABILITY, "true");
        Map<String, String> ignored = new LinkedHashMap<>();
        hosted.labels().forEach((key, value) -> {
            if (CapabilityMatcher.MEASURED_KEYS.contains(key) || CapabilityMatcher.isWorkerReported(key)) {
                ignored.put(key, value);
            } else {
                caps.put(key, value);
            }
        });
        if (!ignored.isEmpty()) {
            LOG.warn("Ignoring pool labels that collide with measured or worker-reported capabilities: {}",
                    ignored.keySet());
        }
        return Collections.unmodifiableMap(caps);
    }

    private static String resolveVersion() {
        String implementationVersion = DistributionWorkerConfig.class.getPackage().getImplementationVersion();
        if (implementationVersion != null && !implementationVersion.isBlank()) {
            return implementationVersion;
        }
        try (InputStream resource = DistributionWorkerConfig.class.getResourceAsStream(
                "/META-INF/maven/org.citrusframework/citrus-test-distribution-worker/pom.properties")) {
            if (resource != null) {
                Properties properties = new Properties();
                properties.load(resource);
                String mavenVersion = properties.getProperty("version");
                if (mavenVersion != null && !mavenVersion.isBlank()) {
                    return mavenVersion;
                }
            }
        } catch (IOException ignored) {
            // Development builds may have no readable Maven metadata.
        }
        return "dev";
    }

    public static Builder builder() {
        return new Builder(System.getProperties(), System.getenv());
    }

    public static DistributionWorkerConfig fromSettings() {
        return builder().build();
    }

    public String workerId() {
        return workerId;
    }

    public String hostName() {
        return hostName;
    }

    public String coordinatorUrl() {
        return coordinatorUrl;
    }


    public String poolId() {
        return poolId;
    }

    public String registrationKeyId() {
        return registrationKeyId;
    }

    public String registrationKey() {
        return registrationKey;
    }

    public String version() {
        return version;
    }

    public long registrationRenewalIntervalMs() {
        return registrationRenewalIntervalMs;
    }

    public Path cacheDir() {
        return cacheDir;
    }

    /**
     * Whether the worker evicts least recently used blobs to keep the free space buffer on the cache volume.
     */
    /**
     * Whether the worker may connect to an {@code http://} coordinator URL over plain HTTP and WebSocket
     * ({@code ws://}). Off by default.
     */
    public boolean allowInsecureHttp() {
        return allowInsecureHttp;
    }

    public boolean cacheCleanup() {
        return cacheCleanup;
    }

    /**
     * Free disk space, in bytes, the worker tries to keep on the cache volume when cache cleanup is enabled.
     */
    public long cacheFreeSpaceBufferBytes() {
        return cacheFreeSpaceBufferBytes;
    }

    public Map<String, String> capabilities() {
        return capabilities;
    }

    public long heartbeatIntervalMs() {
        return heartbeatIntervalMs;
    }

    Duration blobReadIdleTimeout() {
        return blobReadIdleTimeout;
    }

    public long reconnectDelayMs() {
        return reconnectDelayMs;
    }

    /**
     * Whether partitions always run in a forked child JVM ({@link WorkerForkMode#ALWAYS}) or only when they need a
     * workspace ({@link WorkerForkMode#AUTO}, default).
     */
    public WorkerForkMode forkMode() {
        return forkMode;
    }

    /** How long a stopped worker waits for its running batch to finish before cancelling it. */
    public Duration drainTimeout() {
        return drainTimeout;
    }

    /** The drain timeout minus a safety margin (20 s, or a quarter of the timeout if smaller) for closing up. */
    public Duration effectiveDrainWait() {
        Duration margin = drainTimeout.dividedBy(4);
        if (margin.compareTo(Duration.ofSeconds(20)) > 0) {
            margin = Duration.ofSeconds(20);
        }
        return drainTimeout.minus(margin);
    }

    /**
     * JVM arguments for forked partition JVMs.
     */
    public List<String> forkJvmArgs() {
        return forkJvmArgs;
    }

    /**
     * How in-process partitions react to writes into the worker's working directory.
     */
    public WorkerCwdCheckMode cwdCheckMode() {
        return cwdCheckMode;
    }

    /**
     * Directory in which forked partition JVMs get their {@code java.io.tmpdir}, or {@code null} for the short system
     * temp directory. A hosted executor with Docker for tests uses the directory it shares with the test Docker.
     */
    Path forkTempDir() {
        return forkTempDir;
    }

    public static final class Builder {
        private Hosted hosted;
        private String workerId;
        private String hostName = resolveHostName();
        private String coordinatorUrl = normalizeCoordinatorBaseUrl(DistributionSettings.getCoordinatorUrl());
        private String poolId;
        private String registrationKey;
        private String registrationKeyId;
        private boolean allowInsecureHttp;
        private String version = DEFAULT_VERSION;
        private long registrationRenewalIntervalMs = Duration.ofHours(1).toMillis();
        /** Explicit cache settings; {@code null} means "resolve from settings in {@link #build()}". */
        private Path cacheDir;
        private Boolean cacheCleanup;
        private Long cacheFreeSpaceBufferBytes;
        private Map<String, String> capabilities;
        private long heartbeatIntervalMs = 5_000L;
        private long reconnectDelayMs = 1_000L;
        private Duration blobReadIdleTimeout = Duration.ofSeconds(60);
        /** {@code null} means "resolve from settings when the config is built". */
        private Duration drainTimeout;
        private WorkerForkMode forkMode = DistributionSettings.parseWorkerForkMode(DistributionSettings.getString(
                DistributionSettings.WORKER_FORK_MODE_PROPERTY, DistributionSettings.WORKER_FORK_MODE_ENV, null));
        private List<String> forkJvmArgs = DistributionSettings.parseForkJvmArgs(DistributionSettings.getString(
                DistributionSettings.WORKER_FORK_JVM_ARGS_PROPERTY, DistributionSettings.WORKER_FORK_JVM_ARGS_ENV, null));
        private Path forkTempDir;
        private WorkerCwdCheckMode cwdCheckMode = DistributionSettings.parseWorkerCwdCheckMode(DistributionSettings.getString(
                DistributionSettings.WORKER_CWD_CHECK_PROPERTY, DistributionSettings.WORKER_CWD_CHECK_ENV, null));

        Builder(Properties properties, Map<String, String> environment) {
            workerId = DistributionSettings.resolveWorkerId(properties, environment);
            poolId = DistributionSettings.resolveWorkerPool(properties, environment);
            registrationKeyId = DistributionSettings.resolveWorkerRegistrationKeyId(properties, environment);
            registrationKey = DistributionSettings.resolveWorkerRegistrationKey(properties, environment);
            allowInsecureHttp = DistributionSettings.isAllowInsecureHttp(properties, environment);
            String bootstrap = environment.get("CITRUS_DIST_HOSTED_BOOTSTRAP");
            if (bootstrap != null) {
                try {
                    hosted = org.citrusframework.distribution.config.DistributionJson.fromJson(
                            java.nio.file.Files.readString(Path.of(bootstrap)), Hosted.class);
                    workerId = "worker-" + hosted.reservationId();
                    poolId = hosted.poolId();
                    registrationKeyId = hosted.keyId();
                    registrationKey = hosted.poolSecret();
                } catch (Exception invalid) {
                    throw new IllegalArgumentException("Cannot read hosted worker bootstrap");
                }
            }
            capabilities = DistributionSettings.detectHostCapabilities(
                    DistributionSettings.resolveWorkerCapabilitiesCsv(properties, environment));
        }

        public Builder poolId(String poolId) {
            if (poolId != null && !poolId.isBlank()) {
                this.poolId = poolId;
            }
            return this;
        }

        public Builder registrationKeyId(String value) {
            if (value != null) registrationKeyId = value;
            return this;
        }

        public Builder registrationKey(String registrationKey) {
            if (registrationKey != null && !registrationKey.isBlank()) {
                this.registrationKey = registrationKey;
            }
            return this;
        }

        public Builder version(String version) {
            if (version != null && !version.isBlank()) {
                this.version = version;
            }
            return this;
        }

        public Builder registrationRenewalIntervalMs(long intervalMs) {
            if (intervalMs <= 0) {
                throw new IllegalArgumentException("Registration renewal interval must be positive");
            }
            registrationRenewalIntervalMs = intervalMs;
            return this;
        }

        public Builder workerId(String workerId) {
            if (workerId != null && !workerId.isBlank()) {
                this.workerId = workerId;
            }
            return this;
        }

        public Builder hostName(String hostName) {
            if (hostName != null && !hostName.isBlank()) {
                this.hostName = hostName;
            }
            return this;
        }

        public Builder coordinatorUrl(String coordinatorUrl) {
            if (coordinatorUrl != null && !coordinatorUrl.isBlank()) {
                this.coordinatorUrl = normalizeCoordinatorBaseUrl(coordinatorUrl);
            }
            return this;
        }

        private static String normalizeCoordinatorBaseUrl(String rawUrl) {
            if (rawUrl == null || rawUrl.isBlank()) {
                return DistributionSettings.DEFAULT_COORDINATOR_URL;
            }
            String normalized = rawUrl.trim().replaceAll("/+$", "");
            if (normalized.startsWith("wss://")) {
                normalized = "https://" + normalized.substring("wss://".length());
            } else if (normalized.startsWith("ws://")) {
                normalized = "http://" + normalized.substring("ws://".length());
            }
            if (normalized.endsWith("/ws/v1/worker")) {
                normalized = normalized.substring(0, normalized.length() - "/ws/v1/worker".length());
            }
            return normalized;
        }


        /**
         * @throws NullPointerException if {@code cacheDir} is {@code null}
         */
        public Builder cacheDir(Path cacheDir) {
            this.cacheDir = Objects.requireNonNull(cacheDir, "cacheDir must not be null");
            return this;
        }

        public Builder allowInsecureHttp(boolean allowInsecureHttp) {
            this.allowInsecureHttp = allowInsecureHttp;
            return this;
        }

        public Builder cacheCleanup(boolean cacheCleanup) {
            this.cacheCleanup = cacheCleanup;
            return this;
        }

        /**
         * @throws IllegalArgumentException if {@code cacheFreeSpaceBufferBytes} is negative
         */
        public Builder cacheFreeSpaceBufferBytes(long cacheFreeSpaceBufferBytes) {
            if (cacheFreeSpaceBufferBytes < 0) {
                throw new IllegalArgumentException("Worker cache free space buffer must not be negative: "
                        + cacheFreeSpaceBufferBytes);
            }
            this.cacheFreeSpaceBufferBytes = cacheFreeSpaceBufferBytes;
            return this;
        }

        /**
         * Sets the free space buffer from a byte size expression such as {@code 2GiB}, {@code 512MiB} or a plain
         * number of bytes, parsed with {@link DistributionSettings#parseByteSize(String, String)}.
         *
         * @throws IllegalArgumentException if {@code size} is {@code null}, blank or not a valid byte size
         */
        public Builder cacheFreeSpaceBufferSize(String size) {
            return cacheFreeSpaceBufferBytes(DistributionSettings.parseByteSize(size, "cacheFreeSpaceBufferSize"));
        }

        public Builder capabilities(Map<String, String> capabilities) {
            if (capabilities != null) {
                this.capabilities = new LinkedHashMap<>(capabilities);
            }
            return this;
        }

        public Builder addCapabilitiesCsv(String csv) {
            this.capabilities.putAll(DistributionSettings.parseCapabilitiesCsv(csv));
            return this;
        }

        public Builder heartbeatIntervalMs(long heartbeatIntervalMs) {
            this.heartbeatIntervalMs = heartbeatIntervalMs;
            return this;
        }

        Builder blobReadIdleTimeout(Duration timeout) {
            Objects.requireNonNull(timeout, "blobReadIdleTimeout");
            if (timeout.isZero() || timeout.isNegative()) {
                throw new IllegalArgumentException("Blob read idle timeout must be positive");
            }
            this.blobReadIdleTimeout = timeout;
            return this;
        }

        public Builder reconnectDelayMs(long reconnectDelayMs) {
            this.reconnectDelayMs = reconnectDelayMs;
            return this;
        }

        public Builder drainTimeout(Duration drainTimeout) {
            this.drainTimeout = drainTimeout;
            return this;
        }

        public Builder forkMode(WorkerForkMode forkMode) {
            if (forkMode != null) {
                this.forkMode = forkMode;
            }
            return this;
        }

        public Builder forkJvmArgs(List<String> forkJvmArgs) {
            if (forkJvmArgs != null) {
                this.forkJvmArgs = List.copyOf(forkJvmArgs);
            }
            return this;
        }

        Builder forkTempDir(Path forkTempDir) {
            this.forkTempDir = forkTempDir;
            return this;
        }

        public Builder cwdCheckMode(WorkerCwdCheckMode cwdCheckMode) {
            if (cwdCheckMode != null) {
                this.cwdCheckMode = cwdCheckMode;
            }
            return this;
        }

        /**
         * Builds the configuration. Cache settings not set on this builder are resolved now from system properties,
         * environment variables and defaults; an invalid value in the tier that is used throws
         * {@link IllegalArgumentException}. Workers advertise {@code citrus.workspace.v1=true} unless the capabilities
         * explicitly set it (for example to {@code false}).
         */
        public DistributionWorkerConfig build() {
            return new DistributionWorkerConfig(this);
        }

        private static String resolveHostName() {
            try {
                return java.net.InetAddress.getLocalHost().getHostName();
            } catch (Exception ignored) {
                return "localhost";
            }
        }
    }
}
