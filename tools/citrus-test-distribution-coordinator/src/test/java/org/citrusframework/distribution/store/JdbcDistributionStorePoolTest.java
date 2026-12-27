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

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.citrusframework.distribution.model.CoordinatorEvent;
import org.junit.jupiter.api.Test;

import static org.citrusframework.distribution.testsupport.PostgresTestDatabase.newDatabaseUrl;
import static org.citrusframework.distribution.testsupport.PostgresTestDatabase.username;
import static org.citrusframework.distribution.testsupport.PostgresTestDatabase.password;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcDistributionStorePoolTest {

    private static final Duration SHORT_WAIT = Duration.ofMillis(200);

    @Test
    void shouldBoundTheDefaultPool() {
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password())) {
            var dataSource = store.dataSource();
            assertThat(dataSource.getMaxTotal()).isEqualTo(ConnectionPoolSettings.DEFAULT_MAX_TOTAL);
            // Idle connections above maxIdle would be closed on return, losing their statement caches.
            assertThat(dataSource.getMaxIdle()).isEqualTo(dataSource.getMaxTotal());
            assertThat(dataSource.getMinIdle()).isEqualTo(ConnectionPoolSettings.DEFAULT_MIN_IDLE);
            assertThat(dataSource.getMaxWaitDuration()).isEqualTo(ConnectionPoolSettings.DEFAULT_MAX_WAIT);
            assertThat(dataSource.getMaxWaitDuration()).isPositive();
            assertThat(dataSource.isPoolPreparedStatements()).isTrue();
            assertThat(dataSource.getMaxOpenPreparedStatements()).isEqualTo(128);
        }
    }

    @Test
    void shouldApplyConfiguredPoolSettings() {
        var settings = new ConnectionPoolSettings(5, 2, Duration.ofSeconds(3));
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password(), settings)) {
            var dataSource = store.dataSource();
            assertThat(dataSource.getMaxTotal()).isEqualTo(5);
            assertThat(dataSource.getMaxIdle()).isEqualTo(5);
            assertThat(dataSource.getMinIdle()).isEqualTo(2);
            assertThat(dataSource.getMaxWaitDuration()).isEqualTo(Duration.ofSeconds(3));
        }
    }

    @Test
    void shouldRejectPoolSettingsThatCouldWaitForever() {
        assertThatThrownBy(() -> new ConnectionPoolSettings(0, 0, SHORT_WAIT))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("maxTotal");
        assertThatThrownBy(() -> new ConnectionPoolSettings(2, 3, SHORT_WAIT))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("minIdle");
        assertThatThrownBy(() -> new ConnectionPoolSettings(2, -1, SHORT_WAIT))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("minIdle");
        assertThatThrownBy(() -> new ConnectionPoolSettings(2, 1, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("maxWait");
        assertThatThrownBy(() -> new ConnectionPoolSettings(2, 1, Duration.ofMillis(-1)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("maxWait");
        assertThatThrownBy(() -> new ConnectionPoolSettings(2, 1, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("maxWait");
    }

    @Test
    void shouldFailWithStoreUnavailableWhenAReplayHoldsTheOnlyConnection() throws Exception {
        var settings = new ConnectionPoolSettings(1, 0, SHORT_WAIT);
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password(), settings)) {
            store.initialize();
            store.appendEvent(new CoordinatorEvent(0, "session.created", "s1", null, null, 1L, Map.of()));
            var replaying = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            // An SSE replay keeps its cursor, and so its connection, until the last event is consumed.
            var replay = CompletableFuture.runAsync(() -> store.replayEvents("s1", 0, 0, event -> {
                replaying.countDown();
                await(release);
            }));
            try {
                assertThat(replaying.await(10, TimeUnit.SECONDS)).isTrue();

                long started = System.nanoTime();
                assertThatThrownBy(() -> store.appendEvent(
                        new CoordinatorEvent(0, "worker.updated", null, null, "w1", 2L, Map.of())))
                        .isInstanceOf(StoreUnavailableException.class)
                        .hasMessageContaining("active=1")
                        .hasMessageContaining("idle=0")
                        .hasMessageContaining("maxTotal=1")
                        .hasMessageContaining("200 ms");
                assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
            } finally {
                release.countDown();
            }
            replay.get(10, TimeUnit.SECONDS);
            assertThat(store.appendEvent(new CoordinatorEvent(0, "worker.updated", null, null, "w1", 3L, Map.of())))
                    .isPositive();
        }
    }

    @Test
    void shouldReportEveryStoreCallThatCannotGetAConnection() throws Exception {
        var settings = new ConnectionPoolSettings(2, 0, SHORT_WAIT);
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password(), settings)) {
            store.initialize();
            try (var held = ConnectionHold.all(store)) {
                assertThatThrownBy(() -> store.listSessions(10)).isInstanceOf(StoreUnavailableException.class);
                assertThatThrownBy(() -> store.appendTestEvents("0000000000000000001-" + java.util.UUID.randomUUID(),
                        List.of())).isInstanceOf(StoreUnavailableException.class);
                assertThatThrownBy(store::listWorkers).isInstanceOf(StoreUnavailableException.class);
                // Startup reports the pool, not a generic schema failure.
                assertThatThrownBy(store::initialize).isInstanceOf(StoreUnavailableException.class);
            }
            assertThat(store.listSessions(10)).isEmpty();
        }
    }

    @Test
    void shouldKeepMinIdleConnectionsOpen() throws Exception {
        var settings = new ConnectionPoolSettings(4, 3, SHORT_WAIT);
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password(), settings)) {
            store.initialize();
            var dataSource = store.dataSource();
            // The pool opens minIdle connections when it starts...
            assertThat(dataSource.getNumIdle()).isGreaterThanOrEqualTo(3);
            // ...and only the evictor tops them up again after DBCP dropped one.
            assertThat(dataSource.getDurationBetweenEvictionRuns()).isPositive();
        }
    }

    @Test
    void shouldOnlyCallATimedOutBorrowAnExhaustedPool() {
        assertThat(JdbcDistributionStore.isPoolExhausted(new SQLException("Cannot get a connection",
                new NoSuchElementException("Timeout waiting for idle object, maxWaitDuration=PT0.2S")))).isTrue();
        assertThat(JdbcDistributionStore.isPoolExhausted(new SQLException("Cannot get a connection",
                new NoSuchElementException("Pool exhausted")))).isTrue();
        // A connection that could not be activated or validated is a database problem, not a full pool.
        assertThat(JdbcDistributionStore.isPoolExhausted(new SQLException("Cannot get a connection",
                new NoSuchElementException("Unable to validate object")))).isFalse();
        assertThat(JdbcDistributionStore.isPoolExhausted(new SQLException("Cannot get a connection",
                new NoSuchElementException("Unable to activate object")))).isFalse();
        assertThat(JdbcDistributionStore.isPoolExhausted(new SQLException("Connection refused"))).isFalse();
    }

    @Test
    void shouldFailFastWhileThePoolStaysExhausted() throws Exception {
        var settings = new ConnectionPoolSettings(1, 0, Duration.ofSeconds(3));
        try (var store = new JdbcDistributionStore(newDatabaseUrl(), username(), password(), settings)) {
            store.initialize();
            try (var held = ConnectionHold.all(store)) {
                assertThatThrownBy(store::listWorkers).isInstanceOf(StoreUnavailableException.class);
                // Callers queued behind the first timeout do not each wait out maxWait again.
                long started = System.nanoTime();
                for (int i = 0; i < 5; i++) {
                    assertThatThrownBy(store::listWorkers).isInstanceOf(StoreUnavailableException.class)
                            .hasMessageContaining("exhausted");
                }
                assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(settings.maxWait());
            }
            // Once a connection is free again, borrowing waits normally.
            assertThat(store.listWorkers()).isEmpty();
        }
    }

    @Test
    void shouldStopWalkingACyclicCauseChain() {
        var first = new IllegalStateException("first");
        var second = new IllegalStateException("second", first);
        first.initCause(second);
        assertThat(StoreUnavailableException.isCause(first)).isFalse();
        assertThat(StoreUnavailableException.isCause(new RuntimeException(
                new StoreUnavailableException("pool", null)))).isTrue();
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for the test to release the connection");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
