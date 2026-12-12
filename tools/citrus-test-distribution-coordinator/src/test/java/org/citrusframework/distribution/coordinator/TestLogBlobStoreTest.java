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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestLogBlobStoreTest {

    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_B = "b".repeat(64);

    @TempDir
    Path tempDir;

    @Test
    void storesFindsAndDeletes() throws Exception {
        Path root = tempDir.resolve("test-logs");
        TestLogBlobStore store = new TestLogBlobStore(root);

        Path stored = store.store("sess-1", SHA_A, tempWith(store, "sess-1", "log a"));
        assertThat(stored).isEqualTo(root.resolve("sess-1").resolve(SHA_A + ".gz"));
        assertThat(store.find("sess-1", SHA_A)).contains(stored);
        assertThat(Files.readString(stored)).isEqualTo("log a");
        assertThat(store.find("sess-1", SHA_B)).isEmpty();
        assertThat(store.find("sess-2", SHA_A)).as("blobs are scoped to their session").isEmpty();

        // Storing the same blob again keeps one copy and consumes the temporary file.
        Path again = tempWith(store, "sess-1", "log a");
        store.store("sess-1", SHA_A, again);
        assertThat(again).doesNotExist();

        assertThat(store.delete("sess-1", SHA_A)).isTrue();
        assertThat(store.delete("sess-1", SHA_A)).as("already gone").isFalse();
        assertThat(store.find("sess-1", SHA_A)).isEmpty();

        store.store("sess-1", SHA_B, tempWith(store, "sess-1", "log b"));
        Path pending = store.newTempFile("sess-1");
        store.deleteSession("sess-1");
        assertThat(root.resolve("sess-1")).doesNotExist();
        assertThat(pending).doesNotExist();
        store.deleteSession("sess-1");
        store.deleteSession("never-existed");

        // A file from outside the session directory is never moved in.
        Path foreign = Files.writeString(tempDir.resolve("foreign.tmp"), "x");
        assertThatThrownBy(() -> store.store("sess-1", SHA_A, foreign)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.find("sess-1", "not-a-digest")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsPathTraversalSessionId() {
        TestLogBlobStore store = new TestLogBlobStore(tempDir.resolve("test-logs"));
        for (String bad : new String[] {"../x", "..", ".", "a/b", "a\\b", "", "x".repeat(65), "sess 1"}) {
            assertThatThrownBy(() -> store.newTempFile(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.find(bad, SHA_A)).as(bad).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.delete(bad, SHA_A)).as(bad).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.deleteSession(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> store.newTempFile(null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(tempDir.resolve("x")).doesNotExist();
    }

    @Test
    void sweepKeepsRunningSessions() throws Exception {
        Path root = tempDir.resolve("test-logs");
        TestLogBlobStore store = new TestLogBlobStore(root);
        store.store("running", SHA_A, tempWith(store, "running", "kept"));
        Path strayTemp = store.newTempFile("running");
        store.store("finished", SHA_A, tempWith(store, "finished", "dropped"));
        store.store("unknown", SHA_B, tempWith(store, "unknown", "dropped"));
        Path strayRootFile = Files.writeString(root.resolve("stray.txt"), "x");

        store.sweep("running"::equals);

        assertThat(store.find("running", SHA_A)).isPresent();
        assertThat(strayTemp).as("an interrupted upload's temporary file").doesNotExist();
        assertThat(root.resolve("finished")).doesNotExist();
        assertThat(root.resolve("unknown")).doesNotExist();
        assertThat(strayRootFile).doesNotExist();

        // A session whose state cannot be read is kept for the next sweep.
        store.sweep(id -> {
            throw new IllegalStateException("store down");
        });
        assertThat(store.find("running", SHA_A)).isPresent();

        new TestLogBlobStore(tempDir.resolve("absent")).sweep(id -> false);
    }

    private static Path tempWith(TestLogBlobStore store, String sessionId, String content) throws Exception {
        Path tmp = store.newTempFile(sessionId);
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        return tmp;
    }
}
