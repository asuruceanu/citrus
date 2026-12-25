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

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.Callable;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.file.AsyncFile;
import io.vertx.core.file.OpenOptions;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.ext.web.RoutingContext;
import org.citrusframework.distribution.cache.BlobCacheDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Streams a request body into a temporary file while computing its SHA-256, so an upload never sits in memory.
 * The body is written with back-pressure: the request is paused while the file's write queue is full.
 */
final class StreamingBlobUpload {

    private static final Logger LOG = LoggerFactory.getLogger(StreamingBlobUpload.class);

    /**
     * After a refusal, up to this many further body bytes are read and dropped so the client gets the response on a
     * reusable connection; past it the connection is closed.
     */
    static final long DISCARD_LIMIT_BYTES = 16L * 1024L * 1024L;

    /** The body exceeded the allowed size; answered with 413. */
    static final class BlobTooLargeException extends RuntimeException {
        BlobTooLargeException(String message) {
            super(message);
        }
    }

    private final Vertx vertx;
    private final RoutingContext ctx;
    private final HttpServerRequest request;
    private final String expectedSha256;
    private final long maxBytes;
    private final Promise<Path> result = Promise.promise();
    private final MessageDigest digest = newSha256();

    private Path tempFile;
    private AsyncFile file;
    private long received;
    private boolean requestEnded;
    private boolean finished;
    private long discarded;

    private StreamingBlobUpload(Vertx vertx, RoutingContext ctx, String expectedSha256, long maxBytes) {
        this.vertx = vertx;
        this.ctx = ctx;
        this.request = ctx.request();
        this.expectedSha256 = expectedSha256;
        this.maxBytes = maxBytes;
    }

    /**
     * Receives the request body of {@code ctx} into the file {@code tempFile} creates (called off the event loop)
     * and verifies it against {@code expectedSha256}. Must be called on the event loop before any asynchronous step,
     * so no body chunk is missed.
     *
     * @return the verified temporary file, which the caller owns; fails with {@link BlobTooLargeException} when the
     *         body exceeds {@code maxBytes}, with {@link IllegalArgumentException} on an invalid or mismatching
     *         digest, or with the I/O or connection failure. The temporary file is deleted on every failure.
     */
    static Future<Path> receive(Vertx vertx, RoutingContext ctx, String expectedSha256, long maxBytes,
                                Callable<Path> tempFile) {
        StreamingBlobUpload upload = new StreamingBlobUpload(vertx, ctx, expectedSha256, maxBytes);
        upload.start(tempFile);
        return upload.result.future();
    }

    private void start(Callable<Path> tempFileSupplier) {
        request.pause();
        request.exceptionHandler(this::fail);
        request.handler(this::onChunk);
        request.endHandler(v -> onEnd());
        try {
            BlobCacheDirectory.validateDigest(expectedSha256);
        } catch (IllegalArgumentException e) {
            fail(e);
            return;
        }
        long declared = declaredLength();
        if (declared > maxBytes) {
            fail(tooLarge(declared));
            return;
        }
        vertx.executeBlocking(tempFileSupplier, false)
                .compose(tmp -> {
                    tempFile = tmp;
                    return vertx.fileSystem().open(tmp.toString(),
                            new OpenOptions().setWrite(true).setCreate(false).setTruncateExisting(true));
                })
                .onSuccess(opened -> {
                    file = opened;
                    if (finished) {
                        // The client went away while the file was being created.
                        cleanUp();
                        return;
                    }
                    file.exceptionHandler(this::fail);
                    request.resume();
                })
                .onFailure(err -> {
                    if (finished) {
                        // Already failed, possibly before the temporary file existed: remove it now.
                        cleanUp();
                    } else {
                        fail(err);
                    }
                });
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private long declaredLength() {
        String header = request.getHeader(HttpHeaders.CONTENT_LENGTH);
        if (header == null) {
            return -1L;
        }
        try {
            return Long.parseLong(header.trim());
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private BlobTooLargeException tooLarge(long size) {
        return new BlobTooLargeException("Blob " + expectedSha256 + " has more than " + maxBytes
                + " bytes" + (size > maxBytes ? " (" + size + " declared)" : ""));
    }

    private void onChunk(Buffer chunk) {
        if (finished) {
            discard(chunk);
            return;
        }
        received += chunk.length();
        if (received > maxBytes) {
            fail(tooLarge(-1L));
            return;
        }
        digest.update(chunk.getBytes());
        AsyncFile out = file;
        out.write(chunk).onFailure(this::fail);
        if (!finished && out.writeQueueFull()) {
            request.pause();
            out.drainHandler(v -> {
                if (!finished) {
                    request.resume();
                }
            });
        }
    }

    private void onEnd() {
        requestEnded = true;
        if (finished) {
            return;
        }
        String actual = HexFormat.of().formatHex(digest.digest());
        file.end().onComplete(closed -> {
            // end() closed the file; closing it again would throw.
            file = null;
            if (closed.failed()) {
                fail(closed.cause());
            } else if (!expectedSha256.equals(actual)) {
                fail(new IllegalArgumentException("SHA-256 mismatch: expected " + expectedSha256 + " but got " + actual));
            } else if (!finished) {
                finished = true;
                result.complete(tempFile);
            }
        });
    }

    /** Stops writing, deletes the temporary file, then fails the result; an unread body is dropped or cut off. */
    private void fail(Throwable cause) {
        if (finished) {
            return;
        }
        finished = true;
        if (!requestEnded) {
            dropRemainingBody();
        }
        cleanUp().onComplete(cleaned -> result.fail(cause));
    }

    private Future<Void> cleanUp() {
        Future<Void> closed = Future.succeededFuture();
        if (file != null) {
            AsyncFile open = file;
            file = null;
            try {
                closed = open.close().recover(err -> Future.succeededFuture());
            } catch (IllegalStateException alreadyClosed) {
                // ignored: nothing left to close
            }
        }
        Path tmp = tempFile;
        if (tmp == null) {
            return closed;
        }
        return closed.compose(v -> vertx.<Void>executeBlocking(() -> {
            Files.deleteIfExists(tmp);
            return null;
        }, false)).recover(err -> {
            LOG.warn("Could not delete temporary upload file {}", tmp, err);
            return Future.succeededFuture();
        });
    }

    /**
     * Reads and drops the rest of the body after the response so the client sees the response; a body longer than
     * {@link #DISCARD_LIMIT_BYTES} is cut off by closing the connection once the response is written.
     */
    private void dropRemainingBody() {
        if (declaredLength() - received > DISCARD_LIMIT_BYTES) {
            closeAfterResponse();
            return;
        }
        request.resume();
    }

    private void discard(Buffer chunk) {
        discarded += chunk.length();
        if (discarded > DISCARD_LIMIT_BYTES) {
            request.pause();
            closeAfterResponse();
        }
    }

    private void closeAfterResponse() {
        if (ctx.response().ended()) {
            closeConnection();
        } else {
            ctx.addEndHandler(ended -> closeConnection());
        }
    }

    private void closeConnection() {
        if (request.version() == HttpVersion.HTTP_2) {
            ctx.response().reset();
        } else {
            request.connection().close();
        }
    }
}
