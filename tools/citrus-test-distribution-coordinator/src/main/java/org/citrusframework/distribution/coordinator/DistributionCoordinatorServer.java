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
import java.util.function.UnaryOperator;

import io.vertx.core.Vertx;
import org.citrusframework.distribution.cache.BlobCacheDirectory;
import org.citrusframework.distribution.model.SessionStatus;
import org.citrusframework.distribution.store.DistributionStore;
import org.citrusframework.distribution.store.JdbcDistributionStore;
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

        DistributionStore jdbcStore = new JdbcDistributionStore(config.jdbcUrl(), config.jdbcUsername(),
                config.jdbcPassword(), config.jdbcPool());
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
        verticle = new DistributionCoordinatorVerticle(config, blobCache, testLogs, eventHub, coordinator,
                maxBlobUploadBytes);
        try {
            vertx.deployVerticle(verticle).toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            close();
            throw new IllegalStateException("Failed to start DistributionCoordinatorServer", e);
        }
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

    public String baseUrl() {
        String connectHost = "0.0.0.0".equals(config.host()) ? "127.0.0.1" : config.host();
        return "http://" + connectHost + ":" + port();
    }

    public String wsUrl() {
        String connectHost = "0.0.0.0".equals(config.host()) ? "127.0.0.1" : config.host();
        return "ws://" + connectHost + ":" + port() + "/ws/v1/worker";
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
