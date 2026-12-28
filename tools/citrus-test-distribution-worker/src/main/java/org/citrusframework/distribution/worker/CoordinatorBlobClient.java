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
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.citrusframework.distribution.cache.BlobCacheDirectory;
import org.citrusframework.distribution.cache.ClasspathPackager;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.ArtifactKind;
import org.citrusframework.distribution.model.ArtifactRef;
import org.citrusframework.distribution.model.MissingDigestsRequest;
import org.citrusframework.distribution.model.MissingDigestsResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Moves content-addressed blobs between the worker's {@link WorkerFileCache} and the coordinator's blob store.
 * <p>
 * Downloads stream in {@value #CHUNK_BYTES}-byte chunks into a temporary file under the cache's {@code tmp/}, never
 * exceed {@link ClasspathPackager#MAX_BLOB_BYTES}, make room on the cache volume first (from the declared artifact
 * size, and again from a larger {@code Content-Length}), and are verified while promoted into the blob store. A
 * download that fails verification is retried once. Reads time out after a period without data, and temporary files
 * are removed on every outcome.
 */
final class CoordinatorBlobClient implements AutoCloseable, PartitionBlobs {

    private static final Logger LOG = LoggerFactory.getLogger(CoordinatorBlobClient.class);

    static final int CHUNK_BYTES = 64 * 1024;
    static final Duration RUN_BLOB_UPLOAD_TIMEOUT = Duration.ofSeconds(30);

    private volatile String connectionCredential;

    void connectionCredential(String value) {
        connectionCredential = value;
    }

    private final DistributionWorkerConfig config;
    private final WorkerFileCache cache;
    private final HttpClient httpClient;
    private final long maxBlobBytes;
    private final ScheduledThreadPoolExecutor readWatchdog;
    private final Set<InputStream> openBodies = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicLong downloadRequests = new AtomicLong();
    private volatile WorkerFileCache.DownloadFileOpener tempFileOpener = Files::newOutputStream;

    CoordinatorBlobClient(DistributionWorkerConfig config, WorkerFileCache cache) {
        this(config, cache, ClasspathPackager.MAX_BLOB_BYTES);
    }

    CoordinatorBlobClient(DistributionWorkerConfig config, WorkerFileCache cache, long maxBlobBytes) {
        this.config = config;
        this.maxBlobBytes = maxBlobBytes;
        this.cache = Objects.requireNonNull(cache, "cache");
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        readWatchdog = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "citrus-dist-blob-watchdog-" + config.workerId());
            thread.setDaemon(true);
            return thread;
        });
        readWatchdog.setRemoveOnCancelPolicy(true);
    }

    /**
     * Makes sure the blob of {@code artifact} is in the local cache with verified content and returns its path.
     *
     * @throws IOException if the declared size exceeds {@link ClasspathPackager#MAX_BLOB_BYTES}, or the blob cannot be
     *                     downloaded, stored or verified
     */
    Path ensureCached(ArtifactRef artifact) throws IOException, InterruptedException {
        return ensureCached(artifact, new WorkerInputMetrics());
    }

    @Override
    public Path ensureCached(ArtifactRef artifact, WorkerInputMetrics metrics) throws IOException, InterruptedException {
        return ensureCached(artifact.sha256(), artifact.sizeBytes(), metrics);
    }

    /**
     * Makes sure {@code sha256} is in the local cache with verified content and returns its path. The size is taken
     * from the response.
     */
    Path ensureCached(String sha256) throws IOException, InterruptedException {
        return ensureCached(sha256, 0L, new WorkerInputMetrics());
    }

    private Path ensureCached(String sha256, long sizeBytes, WorkerInputMetrics metrics) throws IOException, InterruptedException {
        BlobCacheDirectory.validateDigest(sha256);
        if (sizeBytes > maxBlobBytes) {
            throw new IOException("Blob " + sha256 + " declares " + sizeBytes + " bytes, more than the maximum of "
                    + maxBlobBytes);
        }
        Path cached = cache.verifyOrInvalidate(sha256);
        if (cached != null) {
            metrics.cacheHits(1);
            return cached;
        }
        long expectedBytes = Math.clamp(sizeBytes, 0L, maxBlobBytes);
        cache.ensureFreeSpaceForDownload(expectedBytes);
        try {
            return download(sha256, expectedBytes, metrics);
        } catch (DigestMismatchException first) {
            LOG.warn("Blob {} failed verification after download, retrying once", sha256);
            try {
                return download(sha256, expectedBytes, metrics);
            } catch (DigestMismatchException second) {
                second.addSuppressed(first);
                throw new UnusableBlobException("Blob " + sha256 + " failed verification twice after download", second);
            }
        }
    }

    /**
     * Uploads the cached blobs among {@code digests} that the coordinator does not have yet.
     */
    @Override
    public void uploadMissing(List<String> digests) throws IOException, InterruptedException {
        if (digests.isEmpty()) {
            return;
        }
        HttpResponse<String> missingResponse = httpClient.send(request("/api/v1/cache/missing")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(DistributionJson.toJson(
                                new MissingDigestsRequest(List.copyOf(new LinkedHashSet<>(digests))))))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (missingResponse.statusCode() != 200) {
            throw new IOException("Failed to query missing blobs from coordinator: HTTP " + missingResponse.statusCode());
        }
        MissingDigestsResponse missing = DistributionJson.fromJson(missingResponse.body(), MissingDigestsResponse.class);
        for (String sha256 : missing.missing() != null ? missing.missing() : List.<String>of()) {
            Path blob = cache.verifyOrInvalidate(sha256);
            if (blob == null) {
                throw new IOException("Output blob " + sha256 + " is missing from the worker cache");
            }
            HttpResponse<String> put = httpClient.send(request("/api/v1/cache/blobs/" + sha256)
                            .timeout(Duration.ofMinutes(5))
                            .PUT(HttpRequest.BodyPublishers.ofFile(blob))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            if (put.statusCode() != 200 && put.statusCode() != 201) {
                throw new IOException("Failed to upload blob " + sha256 + " to coordinator: HTTP " + put.statusCode());
            }
        }
    }

    /**
     * Uploads to {@code PUT /api/v1/sessions/{sessionId}/test-log-blobs/{sha256}}, streamed from {@code file}. The path
     * dates from when only test logs were sent; coordinators and workers of other versions rely on it.
     * The whole exchange is bounded by {@link #RUN_BLOB_UPLOAD_TIMEOUT}.
     *
     * @throws IOException when the coordinator does not answer 200/201 in time
     */
    @Override
    public ArtifactRef uploadRunBlob(String sessionId, String name, Path file) throws IOException, InterruptedException {
        String sha256 = ClasspathPackager.sha256Hex(file);
        long size = Files.size(file);
        HttpRequest put = request("/api/v1/sessions/" + URLEncoder.encode(sessionId, StandardCharsets.UTF_8)
                + "/test-log-blobs/" + sha256)
                .timeout(RUN_BLOB_UPLOAD_TIMEOUT)
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofFile(file))
                .build();
        CompletableFuture<HttpResponse<Void>> exchange = httpClient.sendAsync(put, HttpResponse.BodyHandlers.discarding());
        HttpResponse<Void> response;
        try {
            response = exchange.get(RUN_BLOB_UPLOAD_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            exchange.cancel(true);
            throw new IOException("Upload of " + name + " timed out after " + RUN_BLOB_UPLOAD_TIMEOUT, e);
        } catch (InterruptedException e) {
            exchange.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            throw new IOException("Upload of " + name + " failed: " + e.getCause(), e.getCause());
        }
        if (response.statusCode() != 200 && response.statusCode() != 201) {
            throw new IOException("Failed to upload " + name + " " + sha256 + " to coordinator: HTTP " + response.statusCode());
        }
        return new ArtifactRef(name, sha256, ArtifactKind.REGULAR_FILE, size);
    }

    /**
     * Streams the blob into a temporary file and promotes it into the cache.
     *
     * @throws DigestMismatchException if the downloaded content does not match {@code sha256}
     */
    private Path download(String sha256, long expectedBytes, WorkerInputMetrics metrics) throws IOException, InterruptedException {
        metrics.beginDownload();
        try {
            return receiveBlob(sha256, expectedBytes, metrics);
        } finally {
            metrics.finishDownload();
        }
    }

    private Path receiveBlob(String sha256, long expectedBytes, WorkerInputMetrics metrics)
            throws IOException, InterruptedException {
        downloadRequests.incrementAndGet();
        HttpRequest.Builder download = request("/api/v1/cache/blobs/" + sha256);
        // Avoid h2c upgrades for streamed blobs on cleartext coordinator connections.
        if ("http".equalsIgnoreCase(URI.create(config.coordinatorUrl()).getScheme())) {
            download.version(HttpClient.Version.HTTP_1_1);
        }
        HttpResponse<InputStream> response = httpClient.send(download.timeout(Duration.ofSeconds(60)).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            openBodies.add(body);
            try {
                if (closed.get()) {
                    throw new IOException("Blob client closed during download of " + sha256);
                }
                return storeResponse(response, body, sha256, expectedBytes, metrics);
            } finally {
                openBodies.remove(body);
            }
        }
    }

    private Path storeResponse(HttpResponse<InputStream> response, InputStream body, String sha256, long expectedBytes,
                               WorkerInputMetrics metrics) throws IOException {
        if (response.statusCode() != 200) {
            String message = "Failed to download blob " + sha256 + " from coordinator: HTTP " + response.statusCode();
            throw response.statusCode() == 404 ? new UnusableBlobException(message) : new IOException(message);
        }
        OptionalLong contentLength = response.headers().firstValueAsLong("Content-Length");
        if (contentLength.isPresent()) {
            long declared = contentLength.getAsLong();
            if (declared > maxBlobBytes) {
                throw new IOException("Blob " + sha256 + " has a Content-Length of " + declared
                        + " bytes, more than the maximum of " + maxBlobBytes);
            }
            if (declared > expectedBytes) {
                cache.ensureFreeSpaceForDownload(declared);
            }
        }

        try (WorkerFileCache.DownloadStaging staging = cache.openDownloadStaging(tempFileOpener)) {
            long total = 0;
            byte[] buffer = new byte[CHUNK_BYTES];
            int read;
            while ((read = readWithIdleTimeout(body, buffer, sha256)) != -1) {
                total += read;
                metrics.received(read);
                if (total > maxBlobBytes) {
                    throw new IOException("Blob " + sha256 + " exceeds the maximum of " + maxBlobBytes + " bytes");
                }
                staging.write(buffer, read);
            }
            metrics.finishDownload();
            try {
                return staging.promote(sha256);
            } catch (IllegalArgumentException e) {
                throw new DigestMismatchException(e);
            }
        }
    }

    private int readWithIdleTimeout(InputStream body, byte[] buffer, String sha256) throws IOException {
        AtomicBoolean reading = new AtomicBoolean(true);
        ScheduledFuture<?> timeout;
        try {
            timeout = readWatchdog.schedule(() -> {
                if (reading.getAndSet(false)) {
                    closeBody(body);
                }
            }, config.blobReadIdleTimeout().toNanos(), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException e) {
            throw new IOException("Blob client closed during download of " + sha256, e);
        }

        try {
            int count = body.read(buffer);
            if (reading.getAndSet(false)) {
                return count;
            }
        } catch (IOException e) {
            if (reading.getAndSet(false)) {
                throw e;
            }
            throw stalledDownload(sha256, e);
        } finally {
            timeout.cancel(false);
        }
        throw stalledDownload(sha256, null);
    }

    private IOException stalledDownload(String sha256, IOException cause) {
        return new IOException("Blob download stalled for " + config.blobReadIdleTimeout() + " while reading " + sha256,
                cause);
    }

    private static void closeBody(InputStream body) {
        try {
            body.close();
        } catch (IOException e) {
            LOG.debug("Could not close blob response body", e);
        }
    }

    private HttpRequest.Builder request(String path) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(config.coordinatorUrl() + path));
        String secret = connectionCredential;
        if (secret != null) {
            builder.header("Authorization", "Bearer " + secret);
        }
        return builder;
    }

    /** Blob download requests sent to the coordinator by this client. */
    long downloadRequests() {
        return downloadRequests.get();
    }

    void tempFileOpener(WorkerFileCache.DownloadFileOpener opener) {
        this.tempFileOpener = Objects.requireNonNull(opener);
    }

    /** Aborts outstanding exchanges and releases the HTTP client. Idempotent. */
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            openBodies.forEach(CoordinatorBlobClient::closeBody);
            httpClient.shutdownNow();
            readWatchdog.shutdownNow();
        }
    }

    /** A downloaded blob whose content does not match its digest. */
    private static final class DigestMismatchException extends IOException {
        DigestMismatchException(IllegalArgumentException cause) {
            super(cause.getMessage(), cause);
        }
    }
}
