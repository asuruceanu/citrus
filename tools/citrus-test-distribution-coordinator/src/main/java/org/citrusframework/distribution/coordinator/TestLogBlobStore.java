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
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import org.citrusframework.distribution.cache.BlobCacheDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stores the gzip test logs and the JaCoCo coverage data workers upload, one directory per session:
 * {@code <root>/<sessionId>/<sha256>.gz}.
 * The {@code .gz} ending is kept for coverage data too, so that a new version finds the files of running sessions.
 * The blobs live apart from the {@link BlobCacheDirectory}, which never sees or evicts them. They are deleted when
 * the build downloads them, when their session finishes or is deleted, and on startup for sessions that are no
 * longer running. Every method does disk IO, so none may run on an event loop or under the coordinator's monitor.
 */
final class TestLogBlobStore {

    private static final Logger LOG = LoggerFactory.getLogger(TestLogBlobStore.class);

    private static final Pattern SESSION_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final String TEMP_PREFIX = ".upload-";
    private static final String TEMP_SUFFIX = ".tmp";
    private static final String BLOB_SUFFIX = ".gz";

    private final Path root;

    TestLogBlobStore(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    Path root() {
        return root;
    }

    /** Rejects session ids that are not a single safe path segment. */
    static void validateSessionId(String sessionId) {
        if (sessionId == null || !SESSION_ID_PATTERN.matcher(sessionId).matches()
                || ".".equals(sessionId) || "..".equals(sessionId)) {
            throw new IllegalArgumentException("Invalid session id: " + sessionId);
        }
    }

    /** Creates an empty temporary file in the session's directory for an upload to stream into. */
    Path newTempFile(String sessionId) throws IOException {
        Path dir = Files.createDirectories(sessionDir(sessionId));
        return Files.createTempFile(dir, TEMP_PREFIX, TEMP_SUFFIX);
    }

    /**
     * Moves a verified temporary file of {@code sessionId}, made by {@link #newTempFile}, into place as the blob
     * {@code sha256}. Storing a blob that is already there keeps one copy.
     */
    Path store(String sessionId, String sha256, Path verifiedTemp) throws IOException {
        Path target = blobPath(sessionId, sha256);
        Path source = verifiedTemp.toAbsolutePath().normalize();
        String name = source.getFileName().toString();
        if (!target.getParent().equals(source.getParent()) || !name.startsWith(TEMP_PREFIX) || !name.endsWith(TEMP_SUFFIX)
                || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Not a temporary upload of session " + sessionId + ": " + verifiedTemp);
        }
        // Same digest, same bytes: replacing an existing copy is harmless.
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        return target;
    }

    Optional<Path> find(String sessionId, String sha256) {
        Path blob = blobPath(sessionId, sha256);
        return Files.isRegularFile(blob, LinkOption.NOFOLLOW_LINKS) ? Optional.of(blob) : Optional.empty();
    }

    /** @return whether the blob existed */
    boolean delete(String sessionId, String sha256) throws IOException {
        return Files.deleteIfExists(blobPath(sessionId, sha256));
    }

    /** Deletes the session's blobs and temporary uploads; nothing happens when there are none. */
    void deleteSession(String sessionId) throws IOException {
        deleteRecursively(sessionDir(sessionId));
    }

    /**
     * Deletes the directories of sessions that are not running, stray files, and temporary uploads left by an
     * earlier process. Call before uploads are accepted, as it removes every temporary upload. A session whose state
     * cannot be read is kept.
     */
    void sweep(Predicate<String> sessionRunning) {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (DirectoryStream<Path> children = Files.newDirectoryStream(root)) {
            for (Path child : children) {
                sweepEntry(child, sessionRunning);
            }
        } catch (IOException | UncheckedIOException e) {
            LOG.warn("Could not sweep test log blobs in {}", root, e);
        }
    }

    private void sweepEntry(Path child, Predicate<String> sessionRunning) {
        String name = child.getFileName().toString();
        try {
            if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) || !isValidSessionId(name)) {
                deleteRecursively(child);
                return;
            }
            boolean running;
            try {
                running = sessionRunning.test(name);
            } catch (RuntimeException e) {
                LOG.warn("Keeping the test logs of session {}: its state could not be read: {}", name, e.getMessage());
                return;
            }
            if (!running) {
                deleteRecursively(child);
                return;
            }
            try (DirectoryStream<Path> temps = Files.newDirectoryStream(child, TEMP_PREFIX + "*" + TEMP_SUFFIX)) {
                for (Path temp : temps) {
                    Files.deleteIfExists(temp);
                }
            }
        } catch (IOException e) {
            LOG.warn("Could not sweep test logs at {}", child, e);
        }
    }

    private static boolean isValidSessionId(String name) {
        try {
            validateSessionId(name);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private Path sessionDir(String sessionId) {
        validateSessionId(sessionId);
        Path dir = root.resolve(sessionId).normalize();
        if (!root.equals(dir.getParent())) {
            throw new IllegalArgumentException("Invalid session id: " + sessionId);
        }
        return dir;
    }

    private Path blobPath(String sessionId, String sha256) {
        BlobCacheDirectory.validateDigest(sha256);
        return sessionDir(sessionId).resolve(sha256 + BLOB_SUFFIX);
    }

    /** Deletes {@code path} and, for a directory, its contents; links are removed, never followed. */
    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) throws IOException {
                if (exc instanceof NoSuchFileException) {
                    // Removed concurrently, for example by an upload's own clean-up.
                    return FileVisitResult.CONTINUE;
                }
                throw exc;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null && !(exc instanceof NoSuchFileException)) {
                    throw exc;
                }
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
