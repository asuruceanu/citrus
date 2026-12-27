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

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class LatestValueWriterTest {

    @Test
    void writesOnlyTheLatestValuePerKey() throws Exception {
        var firstCall = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        List<Integer> written = new CopyOnWriteArrayList<>();
        try (var writer = new LatestValueWriter<Integer>("latest-test", (key, value) -> {
            if (written.isEmpty()) {
                firstCall.countDown();
                await(release);
            }
            written.add(value);
        })) {
            writer.submit("key", 1);
            assertThat(firstCall.await(10, TimeUnit.SECONDS)).isTrue();
            for (int value = 2; value <= 1_000; value++) {
                writer.submit("key", value);
            }
            release.countDown();
            writer.flush();

            assertThat(written).hasSizeLessThanOrEqualTo(2).last().isEqualTo(1_000);
            assertThat(writer.pending()).isEmpty();
        }
    }

    @Test
    void retriesAFailedWriteUnlessReplaced() throws Exception {
        // A failed value is retried in the background.
        var retried = new CountDownLatch(2);
        List<Integer> attempts = new CopyOnWriteArrayList<>();
        try (var writer = new LatestValueWriter<Integer>("retry-test", (key, value) -> {
            attempts.add(value);
            retried.countDown();
            if (attempts.size() == 1) {
                throw new IllegalStateException("Simulated failure");
            }
        })) {
            writer.submit("key", 1);
            assertThat(retried.await(10, TimeUnit.SECONDS)).isTrue();
            writer.flush();
            assertThat(attempts).containsExactly(1, 1);
            assertThat(writer.pending()).isEmpty();
        }

        // A failed value that was replaced meanwhile is dropped; only the newer one is written.
        var firstCall = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        List<Integer> replaced = new CopyOnWriteArrayList<>();
        try (var writer = new LatestValueWriter<Integer>("replace-test", (key, value) -> {
            replaced.add(value);
            if (replaced.size() == 1) {
                firstCall.countDown();
                await(release);
                throw new IllegalStateException("Simulated failure");
            }
        })) {
            writer.submit("key", 1);
            assertThat(firstCall.await(10, TimeUnit.SECONDS)).isTrue();
            writer.submit("key", 2);
            release.countDown();
            writer.flush();
            assertThat(replaced).containsExactly(1, 2);
        }
    }

    @Test
    void flushWaitsForEarlierSubmissions() throws Exception {
        var release = new CountDownLatch(1);
        List<String> written = new CopyOnWriteArrayList<>();
        try (var writer = new LatestValueWriter<String>("flush-test", (key, value) -> {
            await(release);
            written.add(key + "=" + value);
        })) {
            writer.submit("a", "1");
            writer.submit("b", "2");
            assertThat(writer.pending()).containsEntry("a", "1").containsEntry("b", "2");
            var flushed = new CountDownLatch(1);
            Thread flusher = Thread.ofPlatform().start(() -> {
                writer.flush();
                flushed.countDown();
            });
            assertThat(flushed.await(200, TimeUnit.MILLISECONDS)).as("flush returns before the writes").isFalse();
            release.countDown();
            assertThat(flushed.await(10, TimeUnit.SECONDS)).isTrue();
            flusher.join();
            assertThat(written).containsExactlyInAnyOrder("a=1", "b=2");
            assertThat(writer.pending()).isEmpty();
        }
    }

    @Test
    void flushFailsWhenAValueCannotBeWritten() {
        var attempts = new AtomicInteger();
        try (var writer = new LatestValueWriter<String>("failing-test", (key, value) -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("Simulated failure");
        })) {
            writer.submit("key", "value");
            assertThatThrownBy(writer::flush).isInstanceOf(IllegalStateException.class).hasMessageContaining("key");
            assertThat(writer.pending()).containsEntry("key", "value");
            writer.discard("key");
            writer.flush();
            assertThat(writer.pending()).isEmpty();
        }
        assertThat(attempts.get()).isGreaterThanOrEqualTo(LatestValueWriter.FLUSH_ATTEMPTS);
    }

    @Test
    void mergesAPendingValueWithTheNewerOne() throws Exception {
        var firstCall = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        List<String> written = new CopyOnWriteArrayList<>();
        try (var writer = new LatestValueWriter<String>("merge-test", (key, value) -> {
            if (written.isEmpty() && firstCall.getCount() > 0) {
                firstCall.countDown();
                await(release);
            }
            written.add(value);
        }, (older, newer) -> older + "+" + newer)) {
            writer.submit("blocker", "x");
            assertThat(firstCall.await(10, TimeUnit.SECONDS)).isTrue();
            writer.submit("key", "a");
            writer.submit("key", "b");
            assertThat(writer.pending()).containsEntry("key", "a+b");
            release.countDown();
            writer.flush();
            assertThat(written).containsExactly("x", "a+b");
        }
    }

    @Test
    void closeWritesPendingValuesAndIgnoresLaterSubmissions() {
        List<String> written = new CopyOnWriteArrayList<>();
        var writer = new LatestValueWriter<String>("close-test", (key, value) -> written.add(value));
        writer.submit("key", "last");
        writer.close();
        assertThat(written).containsExactly("last");
        writer.submit("key", "late");
        writer.close();
        assertThat(written).containsExactly("last");
        assertThat(writer.pending()).isEmpty();
    }

    @Test
    void survivesAnErrorThrownByTheWriteFunction() {
        List<String> attempts = new CopyOnWriteArrayList<>();
        List<String> written = new CopyOnWriteArrayList<>();
        try (var writer = new LatestValueWriter<String>("error-test", (key, value) -> {
            attempts.add(value);
            if (attempts.size() == 1) {
                throw new AssertionError("Simulated error");
            }
            written.add(value);
        })) {
            writer.submit("key", "value");
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> { writer.flush(); });
            assertThat(written).containsExactly("value");
            writer.submit("key", "next");
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> { writer.flush(); });
            assertThat(written).containsExactly("value", "next");
        }
    }

    @Test
    void flushOnAStoppedWriterThrowsInsteadOfWaiting() {
        var writer = new LatestValueWriter<String>("stopped-test", (key, value) -> {
            throw new IllegalStateException("Simulated failure");
        });
        writer.submit("key", "value");
        writer.close();
        assertThat(writer.pending()).containsEntry("key", "value");
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            assertThatThrownBy(writer::flush).isInstanceOf(IllegalStateException.class).hasMessageContaining("stopped");
        });
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            assertThatThrownBy(() -> writer.flush("key")).isInstanceOf(IllegalStateException.class);
        });
    }

    @Test
    void flushOfOneKeyIgnoresAnotherKeyThatKeepsFailing() {
        List<String> written = new CopyOnWriteArrayList<>();
        try (var writer = new LatestValueWriter<String>("key-flush-test", (key, value) -> {
            if (key.equals("bad")) {
                throw new IllegalStateException("Simulated failure");
            }
            written.add(key + "=" + value);
        })) {
            writer.submit("bad", "x");
            writer.submit("good", "y");
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> { writer.flush("good"); });
            assertThat(written).containsExactly("good=y");
            assertThat(writer.pending()).containsOnlyKeys("bad");
            assertThatThrownBy(writer::flush).isInstanceOf(IllegalStateException.class).hasMessageContaining("bad");
            writer.discard("bad");
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
