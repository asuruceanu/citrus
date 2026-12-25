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

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;

import io.vertx.core.Vertx;
import org.citrusframework.distribution.auth.AccountService;
import org.citrusframework.distribution.auth.ApiCredentialService;
import org.citrusframework.distribution.auth.ProviderSettingsService;
import org.citrusframework.distribution.auth.GitHubLoginService;
import org.citrusframework.distribution.store.JdbcProviderStore;
import org.citrusframework.distribution.auth.SessionService;
import org.citrusframework.distribution.cache.BlobCacheDirectory;
import org.citrusframework.distribution.model.SessionStatus;
import org.citrusframework.distribution.store.DistributionStore;
import org.citrusframework.distribution.store.JdbcBrowserSessionStore;
import org.citrusframework.distribution.store.JdbcCredentialStore;
import org.citrusframework.distribution.store.JdbcStagingStore;
import org.citrusframework.distribution.store.JdbcDistributionStore;
import org.citrusframework.distribution.store.JdbcAccountStore;
import org.citrusframework.distribution.store.StoreUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Embeddable and standalone lifecycle manager for the Citrus Test Distribution Coordinator.
 */
public final class DistributionCoordinatorServer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(DistributionCoordinatorServer.class);

    private final DistributionCoordinatorConfig config;
    private Vertx vertx;
    private DistributionStore store;
    private SessionCoordinator coordinator;
    private DistributionCoordinatorVerticle verticle;
    /** Deletes the test logs of finished sessions, off the coordinator's monitor and the event loop. */
    private ExecutorService testLogCleanup;

    private final UnaryOperator<DistributionStore> storeDecorator;
    private final GitHubLoginService.Endpoints gitHubEndpoints;
    private GitHubLoginService gitHubLogin;
    private final LongSupplier sessionClock;
    private final long maxBlobUploadBytes;

    public DistributionCoordinatorServer(DistributionCoordinatorConfig config) {
        this(config, UnaryOperator.identity());
    }

    /** Lets tests wrap the real store, for example to block a call. */
    DistributionCoordinatorServer(DistributionCoordinatorConfig config, UnaryOperator<DistributionStore> storeDecorator) {
        this(config, storeDecorator, DistributionCoordinatorVerticle.MAX_BODY_BYTES);
    }

    /** Lets tests lower the blob upload limit. */
    DistributionCoordinatorServer(DistributionCoordinatorConfig config, UnaryOperator<DistributionStore> storeDecorator,
                                  long maxBlobUploadBytes) {
        this(config, storeDecorator, maxBlobUploadBytes, config.clock());
    }

    DistributionCoordinatorServer(DistributionCoordinatorConfig config, UnaryOperator<DistributionStore> storeDecorator,
                                  long maxBlobUploadBytes, LongSupplier sessionClock) {
        this(config, storeDecorator, maxBlobUploadBytes, sessionClock, GitHubLoginService.Endpoints.GITHUB);
    }

    DistributionCoordinatorServer(DistributionCoordinatorConfig config, UnaryOperator<DistributionStore> storeDecorator,
                                 long maxBlobUploadBytes, LongSupplier sessionClock, GitHubLoginService.Endpoints gitHubEndpoints) {
        this.gitHubEndpoints = gitHubEndpoints;
        this.sessionClock = sessionClock;
        this.config = config;
        this.storeDecorator = storeDecorator;
        this.maxBlobUploadBytes = maxBlobUploadBytes;
    }

    public synchronized void start() {
        if (vertx != null) {
            return;
        }
        String jdbcUrl = config.jdbcUrl().toLowerCase(java.util.Locale.ROOT);
        if (!jdbcUrl.startsWith("jdbc:hsqldb:file:") && !jdbcUrl.startsWith("jdbc:postgresql:")) {
            throw new IllegalArgumentException("The coordinator requires file-backed HSQLDB or PostgreSQL");
        }
        BlobCacheDirectory blobCache = new BlobCacheDirectory(config.cacheDir());
        try {
            String owner = BlobCacheDirectory.recordOwnerIfAbsent(blobCache.getRootDir(), BlobCacheDirectory.OWNER_COORDINATOR);
            if (!BlobCacheDirectory.OWNER_COORDINATOR.equals(owner) && !BlobCacheDirectory.OWNER_LAUNCHER.equals(owner)) {
                throw new IllegalStateException("Coordinator cache directory " + blobCache.getRootDir()
                        + " is marked as owned by " + owner + ". Choose a separate --cache-dir.");
            }
        } catch (IOException e) {
            throw new IllegalStateException("Could not mark blob cache " + blobCache.getRootDir() + " as owned by the coordinator", e);
        }

        long retentionMs = auditRetentionMillis();
        var jdbcStore = new JdbcDistributionStore(config.jdbcUrl(), config.jdbcUsername(),
                config.jdbcPassword(), config.jdbcPool(), sessionClock);
        try {
            jdbcStore.initialize();
        } catch (RuntimeException e) {
            try {
                jdbcStore.close();
            } catch (RuntimeException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
        store = storeDecorator.apply(jdbcStore);
        CoordinatorEventStreamHub eventHub = new CoordinatorEventStreamHub(store);
        coordinator = new SessionCoordinator(config, store, eventHub);
        TestLogBlobStore testLogs = new TestLogBlobStore(
                blobCache.getRootDir().resolve(DistributionCoordinatorVerticle.TEST_LOGS_DIR));
        ExecutorService cleanup = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "coordinator-test-log-cleanup");
            thread.setDaemon(true);
            return thread;
        });
        testLogCleanup = cleanup;
        coordinator.setSessionFinishedListener(sessionId -> deleteTestLogsLater(cleanup, testLogs, sessionId));
        try {
            coordinator.restorePendingWork();
        } catch (RuntimeException e) {
            RuntimeException failure = StoreUnavailableException.isCause(e)
                    ? new IllegalStateException("Coordinator could not restore pending work: " + e.getMessage(), e)
                    : e;
            // Stops the coordinator's writer threads, which would otherwise run until close().
            try {
                close();
            } catch (RuntimeException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }

        // Before uploads are accepted, so the temporary files it removes belong to no running upload.
        DistributionStore sessions = store;
        testLogs.sweep(sessionId -> sessions.findSession(sessionId)
                .map(session -> session.status() == SessionStatus.RUNNING).orElse(false));

        vertx = Vertx.vertx();
        var providerStore = new JdbcProviderStore(jdbcStore, sessionClock);
        var providers = new ProviderSettingsService(providerStore, config.encryptionKey(), () -> config.publicOrigin(baseUrl()));
        gitHubLogin = new GitHubLoginService(vertx, providerStore, providers, gitHubEndpoints);
        var sessionsForBrowser = new SessionService(new JdbcBrowserSessionStore(jdbcStore, sessionClock));
        var credentialStore = new JdbcCredentialStore(jdbcStore, sessionClock);
        var credentials = new ApiCredentialService(credentialStore);
        var provisioners = new org.citrusframework.distribution.store.JdbcProvisionerStore(jdbcStore, credentialStore, sessionClock);
        var autoscalerKeys = new org.citrusframework.distribution.store.JdbcAutoscalerKeyStore(jdbcStore, sessionClock);
        var access = new DistributionAccess(sessionsForBrowser, credentials, new JdbcStagingStore(jdbcStore, credentialStore), provisioners,
                autoscalerKeys);
        verticle = new DistributionCoordinatorVerticle(config, blobCache, testLogs, eventHub, coordinator,
                maxBlobUploadBytes, new AccountRoutes(new AccountService(jdbcStore.accounts()), new BrowserSessionRoutes(sessionsForBrowser, config.allowInsecureHttp()),
                credentials, providers, gitHubLogin, provisioners, autoscalerKeys, config.maxConcurrentTokenExchanges()), access);
        verticle.authenticationClock(sessionClock);
        jdbcStore.onAccessChanged(() -> verticle.checkStreams(true));
        Runnable clean = authenticationCleanup(jdbcStore.accounts(), sessionClock, retentionMs);
        vertx.setPeriodic(java.time.Duration.ofDays(1).toMillis(), id ->
                vertx.executeBlocking(() -> { clean.run(); return null; }, false)
                        .onFailure(err -> LOG.warn("Authentication cleanup failed", err)));
        try {
            vertx.deployVerticle(verticle).toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            close();
            throw new IllegalStateException("Failed to start DistributionCoordinatorServer", e);
        }
    }

    static long auditRetentionMillis() {
        long retentionDays = Long.parseLong(org.citrusframework.distribution.config.DistributionSettings.getString(
                "citrus.test.distribution.auditRetentionDays", "CITRUS_DIST_AUDIT_RETENTION_DAYS", "90"));
        if (retentionDays < 1) throw new IllegalArgumentException("Audit retention must be positive");
        return java.time.Duration.ofDays(retentionDays).toMillis();
    }

    static Runnable authenticationCleanup(JdbcAccountStore accounts, LongSupplier clock, long retentionMs) {
        return () -> {
            long time = clock.getAsLong();
            while (accounts.cleanupExpired(time, time - retentionMs, 1000) >= 1000) {
                // Each bounded transaction releases its connection between batches.
            }
        };
    }

    private static void deleteTestLogsLater(ExecutorService cleanup, TestLogBlobStore testLogs, String sessionId) {
        try {
            cleanup.execute(() -> {
                try {
                    testLogs.deleteSession(sessionId);
                } catch (IOException | RuntimeException e) {
                    // The startup sweep removes them next time.
                    LOG.warn("Could not delete the test logs of session {}", sessionId, e);
                }
            });
        } catch (RejectedExecutionException e) {
            LOG.debug("Coordinator stopping; the startup sweep removes the test logs of session {}", sessionId);
        }
    }

    public int port() {
        return verticle != null ? verticle.actualPort() : config.port();
    }

    void processAuthenticationExpiry() {
        verticle.checkStreams(false).toCompletionStage().toCompletableFuture().join();
        coordinator.sweepExpiredLeases();
    }

    public String baseUrl() {
        String connectHost = "0.0.0.0".equals(config.host()) ? "127.0.0.1" : config.host();
        return (config.tlsCertificate() == null ? "http://" : "https://") + connectHost + ":" + port();
    }

    public String wsUrl() {
        String connectHost = "0.0.0.0".equals(config.host()) ? "127.0.0.1" : config.host();
        return (config.tlsCertificate() == null ? "ws://" : "wss://") + connectHost + ":" + port() + "/ws/v1/worker";
    }

    /** The running coordinator, for tests. */
    SessionCoordinator coordinator() {
        return coordinator;
    }

    public DistributionStore store() {
        return store;
    }

    @Override
    public synchronized void close() {
        if (gitHubLogin != null) {
            gitHubLogin.close();
            gitHubLogin = null;
        }
        if (vertx != null) {
            try {
                vertx.close().toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // Ignored on shutdown
            } finally {
                vertx = null;
            }
        }
        if (coordinator != null) {
            try {
                // Drains the pending worker rows and running summaries while the store is still open.
                coordinator.close();
            } catch (Exception ignored) {
                // Ignored on shutdown
            } finally {
                coordinator = null;
            }
        }
        if (testLogCleanup != null) {
            testLogCleanup.shutdown();
            try {
                testLogCleanup.awaitTermination(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                testLogCleanup = null;
            }
        }
        if (store != null) {
            try {
                store.close();
            } catch (Exception ignored) {
                // Ignored on shutdown
            } finally {
                store = null;
            }
        }
    }
}
