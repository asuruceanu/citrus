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

package org.citrusframework.distribution.junit;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

import org.citrusframework.distribution.config.ProtocolVersion;
import org.citrusframework.distribution.cache.ClasspathPackager;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.CoordinatorEvent;
import org.citrusframework.distribution.model.BuildSessionRecord;
import org.citrusframework.distribution.model.BuildSessionResponse;
import org.citrusframework.distribution.model.CompleteSessionRequest;
import org.citrusframework.distribution.model.CreateSessionRequest;
import org.citrusframework.distribution.model.HistoricalDurationsRequest;
import org.citrusframework.distribution.model.HistoricalDurationsResponse;
import org.citrusframework.distribution.model.ManagedSessionReceipt;
import org.citrusframework.distribution.model.MissingDigestsRequest;
import org.citrusframework.distribution.model.MissingDigestsResponse;
import org.citrusframework.distribution.model.ReportLocalTestsRequest;
import org.citrusframework.distribution.model.SessionDetailResponse;
import org.citrusframework.distribution.model.SubmitWorkRequest;
import org.citrusframework.distribution.model.SubmitWorkResponse;
import tools.jackson.core.JacksonException;

/**
 * HTTP/SSE client used by the JUnit Platform launcher and Maven extension to communicate with the coordinator.
 */
public class CoordinatorHttpClient {

    private static final System.Logger LOG = System.getLogger(CoordinatorHttpClient.class.getName());
    /** The coordinator refuses test logs and coverage data above this size, so a larger download is neither. */
    static final long MAX_RUN_BLOB_BYTES = 64L * 1024L * 1024L;

    private static final int MAX_TOKEN_EXCHANGE_ATTEMPTS = 4;
    private static final Duration COMMITTED_RESULT_REPLAY_TIMEOUT = Duration.ofSeconds(30);

    private final String baseUrl;
    private final String clientId;
    private final String clientSecret;
    private final java.util.concurrent.locks.ReentrantLock exchangeLock = new java.util.concurrent.locks.ReentrantLock();
    private String bearer;
    private String ownerToken;
    private volatile long ownerGeneration;

    /** The local file keeps owner authority out of Maven reports and uploaded test settings. */
    public static final String OWNER_FILE_PROPERTY = "citrus.test.distribution.ownerFile";
    public static final String OWNER_GENERATION_PROPERTY = "citrus.test.distribution.ownerGeneration";

    public void owner(String token, long generation) {
        ownerToken = token;
        ownerGeneration = generation;
    }

    public void useForkOwner() throws IOException {
        String file = System.getProperty(OWNER_FILE_PROPERTY);
        if (file == null) throw new IOException("Missing Maven ownership credential for selected worker pool");
        owner(java.nio.file.Files.readString(java.nio.file.Path.of(file)),
                Long.parseLong(System.getProperty(OWNER_GENERATION_PROPERTY)));
    }
    private long refreshAt;
    private final HttpClient httpClient;
    private final Duration optionalRequestTimeout;

    public CoordinatorHttpClient(String baseUrl, String authToken, long connectTimeoutMs) {
        this(baseUrl, null, null, connectTimeoutMs);
        this.bearer = authToken;
    }

    public CoordinatorHttpClient(String baseUrl, String clientId, String clientSecret, long connectTimeoutMs) {
        this(baseUrl, clientId, clientSecret, connectTimeoutMs, DistributionSettings.isAllowInsecureHttp());
    }

    /**
     * @param allowInsecureHttp whether CI credentials may be sent to an {@code http://} coordinator URL
     * @throws IllegalArgumentException if CI credentials are set and the URL is not {@code https://} (or
     *                                  {@code http://} with {@code allowInsecureHttp}), or has no host, user info, a
     *                                  query or a fragment
     */
    public CoordinatorHttpClient(String baseUrl, String clientId, String clientSecret, long connectTimeoutMs,
                                 boolean allowInsecureHttp) {
        URI origin = URI.create(baseUrl);
        if (clientId != null || clientSecret != null) {
            boolean plainHttp = "http".equals(origin.getScheme());
            if (!("https".equals(origin.getScheme()) || plainHttp && allowInsecureHttp) || origin.getHost() == null
                    || origin.getUserInfo() != null || origin.getQuery() != null || origin.getFragment() != null) {
                throw new IllegalArgumentException("CI credentials require an HTTPS coordinator URL" + (plainHttp
                        ? "; set " + DistributionSettings.ALLOW_INSECURE_HTTP_ENV + "=true to allow plain HTTP" : ""));
            }
            if (plainHttp) {
                LOG.log(System.Logger.Level.WARNING, "Sending CI credentials to " + baseUrl
                        + " over plain HTTP: they are not encrypted");
            }
        }
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.optionalRequestTimeout = Duration.ofMillis(Math.max(500L, connectTimeoutMs));
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(optionalRequestTimeout)
                .build();
    }

    String baseUrl() {
        return baseUrl;
    }

    public BuildSessionResponse createSession(CreateSessionRequest request) throws IOException, InterruptedException {
        return createSession(request, System.getenv("CTD_SHARD_BUILD_SECRET"));
    }

    BuildSessionResponse createSession(CreateSessionRequest request, String buildSecret) throws IOException, InterruptedException {
        var builder = requestBuilder("/api/v1/sessions").header("Content-Type", "application/json");
        if (request.poolId() != null && request.runGroup() != null && buildSecret != null) {
            builder.header("X-CTD-Build", buildSecret);
        }
        var resp = httpClient.send(builder.POST(HttpRequest.BodyPublishers.ofString(DistributionJson.toJson(request))).build(),
                HttpResponse.BodyHandlers.ofString());
        rejectRefusal(resp);
        ensureSuccess(resp, "createSession");
        BuildSessionResponse created = DistributionJson.fromJson(resp.body(), BuildSessionResponse.class);
        try {
            requireSameProtocol(resp);
        } catch (ProtocolMismatchException mismatch) {
            // An older coordinator created the session before this build could tell.
            if (created.placement() != null) {
                // Only the owner of a managed session may abort it.
                ownerGeneration = created.placement().ownershipGeneration();
            }
            try {
                abortSession(created.sessionId(), mismatch.getMessage());
            } catch (IOException cleanup) {
                mismatch.addSuppressed(cleanup);
            }
            throw mismatch;
        }
        return created;
    }

    public BuildSessionRecord getSession(String sessionId) throws IOException, InterruptedException {
        return getSessionDetail(sessionId).session();
    }

    public SessionDetailResponse getSessionDetail(String sessionId) throws IOException, InterruptedException {
        if (!sessionId.matches("sess-[A-Za-z0-9-]+")) {
            throw new IllegalArgumentException("Invalid distribution session ID");
        }
        long deadline = deadlineAfter(optionalRequestTimeout.toMillis());
        HttpResponse<String> response = sendBefore(requestBuilder("/api/v1/sessions/" + sessionId, deadline).GET().build(), deadline);
        ensureSuccess(response, "getSession");
        return DistributionJson.fromJson(response.body(), SessionDetailResponse.class);
    }

    ManagedSessionReceipt getPlacement(String id) throws IOException, InterruptedException {
        if (!id.matches("sess-[A-Za-z0-9-]+")) throw new IllegalArgumentException("Invalid distribution session ID");
        long deadline = deadlineAfter(optionalRequestTimeout.toMillis());
        var reply = sendBefore(requestBuilder("/api/v1/sessions/" + id + "/placement", deadline).GET().build(), deadline);
        if (reply.statusCode() == 401 || reply.statusCode() == 403) throw new CredentialRejected("Coordinator denied placement access");
        ensureSuccess(reply, "get placement");
        return DistributionJson.fromJson(reply.body(), ManagedSessionReceipt.class);
    }

    long awaitWorkerStartup(String id, String pool, long acceptedAt, long executionMs) throws IOException, InterruptedException {
        long retryUntil = System.currentTimeMillis() + optionalRequestTimeout.toMillis();
        while (true) {
            ManagedSessionReceipt placement;
            try {
                placement = getPlacement(id);
            } catch (CredentialRejected denied) {
                throw denied;
            } catch (IOException transientFailure) {
                if (System.currentTimeMillis() >= retryUntil) throw transientFailure;
                Thread.sleep(200);
                continue;
            }
            if (placement == null || !pool.equals(placement.poolId())) throw new IOException("Strict worker placement was lost");
            switch (placement.startupState()) {
                case READY -> {
                    return Math.max(1, Math.max(acceptedAt, placement.startupChangedAt()) + executionMs - System.currentTimeMillis());
                }
                case FAILED -> throw new IOException("Distributed tests could not start on pool " + pool + ": " + placement.failureReason());
                case WAITING -> {
                    if (placement.registrationDeadline() == null ||
                            System.currentTimeMillis() > placement.registrationDeadline() + optionalRequestTimeout.toMillis()) {
                        throw new IOException("Distributed tests could not start on pool " + pool + ": registration deadline expired");
                    }
                }
                default -> throw new IOException("Coordinator did not record acceptance of remote work");
            }
            retryUntil = placement.registrationDeadline() + optionalRequestTimeout.toMillis();
            long wait = Math.clamp(placement.registrationDeadline() - System.currentTimeMillis(), 100L, 5_000L);
            try {
                streamSessionEvents(id, placement.eventHighWaterMark(), wait,
                        event -> CoordinatorEvent.WORKER_STARTUP.equals(event.type()));
            } catch (CredentialRejected denied) {
                throw denied;
            } catch (IOException disconnected) {
                // A new snapshot includes transitions committed across a disconnect or timeout.
            }
        }
    }

    public BuildSessionResponse resume(String id, String project, String commit, String pool) throws IOException, InterruptedException {
        var body = new java.util.LinkedHashMap<String, String>();
        body.put("projectName", project);
        body.put("gitCommit", commit);
        body.put("poolId", pool);
        long deadline = deadlineAfter(optionalRequestTimeout.toMillis());
        var builder = requestBuilder("/api/v1/sessions/" + id + "/resume", deadline)
                .header("Content-Type", "application/json");
        String secret = System.getenv("CTD_SHARD_BUILD_SECRET");
        if (secret != null) builder.header("X-CTD-Build", secret);
        var response = sendBefore(builder.POST(HttpRequest.BodyPublishers.ofString(DistributionJson.toJson(body))).build(), deadline);
        rejectRefusal(response);
        ensureSuccess(response, "claim managed session");
        requireSameProtocol(response);
        return DistributionJson.fromJson(response.body(), BuildSessionResponse.class);
    }

    public void renew(String id) throws IOException, InterruptedException {
        ensureSuccess(sendJsonPostWithDeadline("/api/v1/sessions/" + id + "/lease", Map.of()), "renew session lease");
    }

    public void demand(String session, String id, org.citrusframework.distribution.model.WorkerDemandRequest request)
            throws IOException, InterruptedException {
        var path = "/api/v1/sessions/" + session + "/worker-demand/" + id;
        var builder = requestBuilder(path).timeout(optionalRequestTimeout);
        if (request == null) builder.DELETE();
        else builder.header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(DistributionJson.toJson(request)));
        ensureSuccess(httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString()), "update worker demand");
    }

    public static void confirmPlacement(BuildSessionResponse response, String pool) throws IOException {
        if (response.placement() == null || !pool.equals(response.placement().poolId()) || response.placement().ownershipGeneration() < 1) {
            throw new IOException("Coordinator did not acknowledge strict placement on worker pool " + pool);
        }
    }

    public Optional<Map<String, Long>> findHistoricalDurations(List<String> workUnitKeys, int recentLimit) {
        return findHistoricalDurations(workUnitKeys, recentLimit, null);
    }

    public Optional<Map<String, Long>> findHistoricalDurations(List<String> workUnitKeys, int recentLimit,
                                                                String historyScope) {
        if (workUnitKeys == null || workUnitKeys.isEmpty()) {
            return Optional.of(Map.of());
        }
        try {
            var response = sendJsonPostWithDeadline("/api/v1/history/durations",
                    new HistoricalDurationsRequest(workUnitKeys, recentLimit, historyScope));
            if (response.statusCode() == 200) {
                var history = DistributionJson.fromJson(response.body(), HistoricalDurationsResponse.class);
                if (history != null) {
                    return Optional.of(history.durationsMs());
                }
                LOG.log(System.Logger.Level.DEBUG, "Historical test durations unavailable (empty coordinator response)");
            } else {
                LOG.log(System.Logger.Level.DEBUG, "Historical test durations unavailable (coordinator HTTP {0})", response.statusCode());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.log(System.Logger.Level.DEBUG, "Historical test duration lookup interrupted", e);
        } catch (IOException | JacksonException | IllegalArgumentException e) {
            LOG.log(System.Logger.Level.DEBUG, "Historical test durations unavailable", e);
        }
        return Optional.empty();
    }

    public List<String> findMissingDigests(String sessionId, List<String> digests) throws IOException, InterruptedException {
        if (digests.isEmpty()) {
            return List.of();
        }
        HttpResponse<String> resp = sendJsonPost("/api/v1/sessions/" + sessionId + "/cache/missing", new MissingDigestsRequest(digests));
        ensureSuccess(resp, "findMissingDigests");
        MissingDigestsResponse body = DistributionJson.fromJson(resp.body(), MissingDigestsResponse.class);
        return body.missing() != null ? body.missing() : List.of();
    }

    public void uploadArtifact(String sessionId, ClasspathPackager.PackagedArtifact artifact) throws IOException, InterruptedException {
        HttpRequest.BodyPublisher publisher = artifact.sourceFile() != null
                ? HttpRequest.BodyPublishers.ofFile(artifact.sourceFile())
                : HttpRequest.BodyPublishers.ofByteArray(artifact.bytes());
        HttpRequest.Builder req = requestBuilder("/api/v1/sessions/" + sessionId + "/cache/blobs/" + artifact.ref().sha256())
                .header("Content-Type", "application/octet-stream")
                .PUT(publisher);
        HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
        ensureSuccess(resp, "uploadBlob(" + artifact.ref().sha256() + ")");
    }

    /**
     * Streams a blob from the coordinator into {@code target} (created or truncated), without holding it in memory.
     */
    public void downloadBlobToFile(String sessionId, String sha256, Path target) throws IOException, InterruptedException {
        HttpResponse<InputStream> resp = httpClient.send(requestBuilder("/api/v1/sessions/" + sessionId + "/output-blobs/" + sha256)
                        .timeout(Duration.ofMinutes(5))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = resp.body()) {
            if (resp.statusCode() != 200) {
                throw new IOException("Coordinator HTTP " + resp.statusCode() + " during downloadBlob " + sha256);
            }
            long limit = ClasspathPackager.MAX_BLOB_BYTES;
            if (resp.headers().firstValueAsLong("Content-Length").orElse(0L) > limit) {
                throw new IOException("Blob " + sha256 + " exceeds the maximum of " + limit + " bytes");
            }
            // Bounded while streaming: a misbehaving coordinator cannot fill the disk.
            try (java.io.OutputStream out = Files.newOutputStream(target)) {
                byte[] buffer = new byte[64 * 1024];
                long total = 0;
                int read;
                while ((read = body.read(buffer)) != -1) {
                    total += read;
                    if (total > limit) {
                        throw new IOException("Blob " + sha256 + " exceeds the maximum of " + limit + " bytes");
                    }
                    out.write(buffer, 0, read);
                }
            }
        }
    }

    /**
     * Streams a file about a session's run, a test log or coverage data, into {@code target} (created or truncated).
     *
     * @return {@code false} when the coordinator no longer (or never) had the blob (HTTP 404)
     */
    public boolean downloadRunBlob(String sessionId, String sha256, Path target) throws IOException, InterruptedException {
        HttpResponse<InputStream> resp = httpClient.send(requestBuilder(testLogPath(sessionId, sha256))
                        .timeout(Duration.ofMinutes(2))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = resp.body()) {
            if (resp.statusCode() == 404) {
                return false;
            }
            if (resp.statusCode() != 200) {
                throw new IOException("Coordinator HTTP " + resp.statusCode() + " during downloadRunBlob " + sha256);
            }
            // Bounded while streaming, like the coordinator's own upload limit for log blobs.
            try (java.io.OutputStream out = Files.newOutputStream(target)) {
                byte[] buffer = new byte[64 * 1024];
                long total = 0;
                int read;
                while ((read = body.read(buffer)) != -1) {
                    total += read;
                    if (total > MAX_RUN_BLOB_BYTES) {
                        throw new IOException("Run blob " + sha256 + " exceeds the maximum of " + MAX_RUN_BLOB_BYTES + " bytes");
                    }
                    out.write(buffer, 0, read);
                }
            }
            return true;
        }
    }

    /** Deletes a test log or coverage data of a session on the coordinator; best effort, a failure is only logged. */
    public void deleteRunBlob(String sessionId, String sha256) {
        try {
            HttpResponse<Void> resp = httpClient.send(requestBuilder(testLogPath(sessionId, sha256))
                            .timeout(optionalRequestTimeout)
                            .DELETE()
                            .build(),
                    HttpResponse.BodyHandlers.discarding());
            if (resp.statusCode() >= 300 && resp.statusCode() != 404) {
                LOG.log(System.Logger.Level.DEBUG, "Coordinator HTTP {0} deleting run blob {1}", resp.statusCode(), sha256);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "Could not delete run blob {0}: {1}", sha256, e.toString());
        }
    }

    private static String testLogPath(String sessionId, String sha256) {
        return "/api/v1/sessions/" + sessionId + "/test-log-blobs/" + sha256;
    }

    public SubmitWorkResponse submitWork(String sessionId, SubmitWorkRequest request)
            throws IOException, InterruptedException {
        String path = "/api/v1/sessions/" + sessionId + "/work";
        HttpResponse<String> resp;
        try {
            resp = sendJsonPostWithDeadline(path, request);
            if (request.submissionId() != null && resp.statusCode() >= 500) {
                throw new IOException("Uncertain submission response");
            }
        } catch (IOException lostReply) {
            if (request.submissionId() == null || lostReply instanceof CredentialRejected) throw lostReply;
            // Both shared and managed sessions persist the receipt under this ID before dispatch.
            resp = sendJsonPostWithDeadline(path, request);
        }
        rejectRefusal(resp);
        ensureSuccess(resp, "submitWork");
        requireSameProtocol(resp);
        return DistributionJson.fromJson(resp.body(), SubmitWorkResponse.class);
    }

    public BuildSessionResponse completeSession(String sessionId, CompleteSessionRequest request)
            throws IOException, InterruptedException {
        HttpResponse<String> resp = sendJsonPost("/api/v1/sessions/" + sessionId + "/complete", request);
        ensureSuccess(resp, "completeSession");
        LocalResultDelivery.clearPlacement(this, sessionId);
        return DistributionJson.fromJson(resp.body(), BuildSessionResponse.class);
    }

    public void reportLocalTests(String sessionId, ReportLocalTestsRequest request)
            throws IOException, InterruptedException {
        reportLocalTests(sessionId, request, false);
    }

    void reportLocalTestsWithDeadline(String sessionId, ReportLocalTestsRequest request)
            throws IOException, InterruptedException {
        reportLocalTests(sessionId, request, true);
    }

    boolean tryReportLocalTestBatch(String sessionId, ReportLocalTestsRequest request)
            throws IOException, InterruptedException {
        String path = "/api/v1/sessions/" + sessionId + "/local-tests";
        HttpResponse<String> response = sendJsonPostWithDeadline(path, request);
        ensureSuccess(response, "reportLocalTests");
        try {
            var receipt = DistributionJson.mapper().readTree(response.body());
            if (receipt.path(ReportLocalTestsRequest.BATCH_ACCEPTED).asBoolean(false)) {
                return true;
            }
            if (!receipt.has(ReportLocalTestsRequest.BATCH_ACCEPTED) && receipt.path("recorded").asInt(-1) == 0) {
                return false;
            }
        } catch (JacksonException e) {
            throw new IOException("Invalid local result batch acknowledgement", e);
        }
        throw new IOException("Coordinator did not acknowledge the local result batch");
    }

    private void reportLocalTests(String sessionId, ReportLocalTestsRequest request, boolean useDeadline)
            throws IOException, InterruptedException {
        if (request == null || request.executions() == null || request.executions().isEmpty()) {
            return;
        }
        String path = "/api/v1/sessions/" + sessionId + "/local-tests";
        HttpResponse<String> resp = useDeadline ? sendJsonPostWithDeadline(path, request) : sendJsonPost(path, request);
        ensureSuccess(resp, "reportLocalTests");
    }

    public void abortSession(String sessionId, String reason) throws IOException, InterruptedException {
        HttpResponse<String> resp = sendJsonPost(
                "/api/v1/sessions/" + sessionId + "/abort",
                java.util.Map.of("reason", reason != null ? reason : "Aborted"));
        ensureSuccess(resp, "abortSession");
        LocalResultDelivery.clearPlacement(this, sessionId);
    }

    /**
     * Streams SSE events from {@code /api/v1/sessions/:sessionId/events}, reconnecting with
     * {@code Last-Event-ID} on transient drop until {@code shouldStop} returns {@code true} or timeout expires.
     */
    public long streamSessionEvents(String sessionId,
                                    long initialAfterSeq,
                                    long timeoutMs,
                                    Predicate<CoordinatorEvent> shouldStop) throws IOException, InterruptedException {
        return streamEvents(sessionId, initialAfterSeq, null, timeoutMs, shouldStop);
    }

    long streamSubmissionEvents(String sessionId, SubmitWorkResponse submission, long timeoutMs,
                                Predicate<CoordinatorEvent> shouldStop) throws IOException, InterruptedException {
        return streamEvents(sessionId, submission.afterSequence(), submission.submissionId(), timeoutMs, shouldStop);
    }

    private long streamEvents(String sessionId, long initialAfterSeq, String submissionId, long timeoutMs,
                              Predicate<CoordinatorEvent> shouldStop) throws IOException, InterruptedException {
        String scope = submissionId == null ? "" : "&submissionId=" + URLEncoder.encode(submissionId, StandardCharsets.UTF_8);
        String path = "/api/v1/sessions/" + sessionId + "/events?afterSeq=";
        long lastSeq = initialAfterSeq;
        long deadline = deadlineAfter(Math.max(1, timeoutMs));
        boolean replayOnly = false;
        IOException lastFailure = null;
        while (true) {
            if (deadline <= System.nanoTime()) {
                if (ownerGeneration == 0 || replayOnly) break;
                // A late fork may have spent its execution budget running local tests. Drain committed results
                // with a separate bounded budget. Its recorded work can be complete before it even subscribes.
                replayOnly = true;
                deadline = deadlineAfter(submissionId == null ? optionalRequestTimeout.toMillis()
                        : COMMITTED_RESULT_REPLAY_TIMEOUT.toMillis());
            }
            long previousSeq = lastSeq;
            long remainingMs = Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
            try {
                long exchangeDeadline = deadlineAfter(Math.min(remainingMs, optionalRequestTimeout.toMillis()));
                HttpRequest.Builder req = requestBuilder(path + lastSeq + scope + (replayOnly ? "&replayOnly=true" : ""), exchangeDeadline)
                        .header("Accept", "text/event-stream")
                        .header("Last-Event-ID", Long.toString(lastSeq))
                        .timeout(Duration.ofNanos(Math.max(1, deadline - System.nanoTime())))
                        .GET();
                HttpResponse<InputStream> resp = httpClient.send(
                        req.build(), HttpResponse.BodyHandlers.ofInputStream());
                if (resp.statusCode() >= 400) {
                    resp.body().close();
                    if (resp.statusCode() == 401 || resp.statusCode() == 403) {
                        throw new CredentialRejected("Coordinator denied stream access");
                    }
                }
                ensureSuccess(resp, "streamSessionEvents");
                long bodyDeadline = deadline;
                Thread timeout = Thread.startVirtualThread(() -> {
                    try {
                        TimeUnit.NANOSECONDS.sleep(bodyDeadline - System.nanoTime());
                        resp.body().close();
                    } catch (InterruptedException done) {
                        Thread.currentThread().interrupt();
                    } catch (IOException ignored) {
                        // A concurrent disconnect already closed the body.
                    }
                });
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                    StringBuilder dataLines = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.startsWith("data:")) {
                            if (!dataLines.isEmpty()) {
                                dataLines.append('\n');
                            }
                            dataLines.append(line.substring(5).trim());
                        } else if (line.isEmpty() && !dataLines.isEmpty()) {
                            String json = dataLines.toString();
                            dataLines.setLength(0);
                            CoordinatorEvent event = DistributionJson.fromJson(json, CoordinatorEvent.class);
                            if (event.sequence() <= lastSeq) {
                                continue;
                            }
                            lastSeq = event.sequence();
                            if (shouldStop.test(event)) {
                                return lastSeq;
                            }
                        }
                    }
                    if (!dataLines.isEmpty()) throw new IOException("Coordinator disconnected during an event frame");
                } finally {
                    timeout.interrupt();
                }
                // A finite committed replay with no further events cannot satisfy the request. If it made
                // progress, resume after the last event in case backpressure closed the response early.
                if (replayOnly && previousSeq == lastSeq) break;
            } catch (CredentialRejected e) {
                throw e;
            } catch (IOException e) {
                lastFailure = e;
            }
            long backoff = Math.min(TimeUnit.MILLISECONDS.toNanos(200), deadline - System.nanoTime());
            TimeUnit.NANOSECONDS.sleep(backoff);
        }
        throw new IOException("Timed out waiting for distributed partitions in session " + sessionId
                + " after event sequence " + lastSeq, lastFailure);
    }

    private HttpResponse<String> sendJsonPostWithDeadline(String path, Object body)
            throws IOException, InterruptedException {
        long deadline = deadlineAfter(optionalRequestTimeout.toMillis());
        return sendBefore(jsonPost(path, body, deadline), deadline);
    }

    private static long deadlineAfter(long milliseconds) {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(milliseconds);
    }

    private HttpResponse<String> sendBefore(HttpRequest request, long deadline) throws IOException, InterruptedException {
        if (deadline - System.nanoTime() <= 0) throw new HttpTimeoutException("Coordinator request deadline expired");
        var pending = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return pending.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (ExecutionException e) {
            throw new IOException(e.getCause());
        } catch (TimeoutException e) {
            throw new HttpTimeoutException("Timed out waiting for coordinator response");
        } finally {
            if (!pending.isDone()) pending.cancel(true);
        }
    }

    private HttpResponse<String> sendJsonPost(String path, Object body) throws IOException, InterruptedException {
        return httpClient.send(jsonPost(path, body, deadlineAfter(optionalRequestTimeout.toMillis())), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest jsonPost(String path, Object body, long deadline) throws IOException, InterruptedException {
        return requestBuilder(path, deadline)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(DistributionJson.toJson(body)))
                .build();
    }

    private HttpRequest.Builder requestBuilder(String path) throws IOException, InterruptedException {
        return requestBuilder(path, deadlineAfter(optionalRequestTimeout.toMillis()));
    }

    private HttpRequest.Builder requestBuilder(String path, long deadline) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path));
        builder.header(ProtocolVersion.PROTOCOL_HEADER, Integer.toString(ProtocolVersion.CURRENT));
        builder.header(ProtocolVersion.VERSION_HEADER, ProtocolVersion.releaseVersion());
        if (ownerToken != null) builder.header("X-CTD-Owner", ownerToken);
        if (ownerGeneration > 0) builder.header("X-CTD-Owner-Generation", Long.toString(ownerGeneration));
        if (!exchangeLock.tryLock(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
            throw new HttpTimeoutException("Timed out waiting for credential exchange");
        }
        try {
            String token = bearer(deadline);
            if (token != null && !token.isBlank()) builder.header("Authorization", "Bearer " + token);
        } finally {
            exchangeLock.unlock();
        }
        return builder;
    }

    private static final class CredentialRejected extends IOException {
        CredentialRejected(String message) { super(message); }
    }

    private String bearer(long deadline) throws IOException, InterruptedException {
        if (clientId == null && clientSecret == null) return bearer;
        if (clientId == null || clientSecret == null || clientId.isBlank() || clientSecret.isBlank()) {
            throw new CredentialRejected("Supply the CI client ID and secret");
        }
        if (bearer != null && System.nanoTime() < refreshAt) return bearer;
        String basic = java.util.Base64.getEncoder().encodeToString((clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(URI.create(baseUrl + "/token")).timeout(optionalRequestTimeout)
                .header("Authorization", "Basic " + basic).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials")).build();
        var response = sendBefore(request, deadline);
        for (int attempt = 1; response.statusCode() == 503 && attempt < MAX_TOKEN_EXCHANGE_ATTEMPTS; attempt++) {
            long delayMs = tokenRetryDelayMs(response.headers().firstValue("Retry-After").orElse("1"));
            if (TimeUnit.MILLISECONDS.toNanos(delayMs) >= deadline - System.nanoTime()) {
                break;
            }
            Thread.sleep(delayMs);
            response = sendBefore(request, deadline);
        }
        if (response.statusCode() >= 400 && response.statusCode() < 500 && response.statusCode() != 429 && response.statusCode() != 408) {
            throw new CredentialRejected("Credential exchange returned HTTP " + response.statusCode());
        }
        if (response.statusCode() != 200) throw new IOException("Credential exchange returned HTTP " + response.statusCode());
        var body = DistributionJson.mapper().readTree(response.body());
        bearer = body.path("access_token").asString("");
        if (bearer.isBlank()) throw new IOException("Credential exchange did not return a bearer token");
        refreshAt = System.nanoTime() + Duration.ofSeconds(Math.max(0, body.path("expires_in").asInt() - 60)).toNanos();
        return bearer;
    }

    private static long tokenRetryDelayMs(String retryAfter) {
        try {
            return Math.max(100L, TimeUnit.SECONDS.toMillis(Long.parseLong(retryAfter)));
        } catch (NumberFormatException ignored) {
            try {
                Instant retryAt = ZonedDateTime.parse(retryAfter, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                return Math.max(100L, Duration.between(Instant.now(), retryAt).toMillis());
            } catch (DateTimeParseException invalidDate) {
                return 1000L;
            }
        }
    }

    private static void rejectRefusal(HttpResponse<String> resp) throws ProtocolMismatchException {
        if (resp.statusCode() == 409 && resp.body().contains(ProtocolVersion.MISMATCH_CODE)) {
            throw new ProtocolMismatchException(DistributionJson.mapper().readTree(resp.body()).path("error").asString());
        }
    }

    private static void requireSameProtocol(HttpResponse<?> resp) throws ProtocolMismatchException {
        String protocol = resp.headers().firstValue(ProtocolVersion.PROTOCOL_HEADER).orElse(null);
        if (!ProtocolVersion.matches(protocol)) {
            throw new ProtocolMismatchException(ProtocolVersion.mismatch(protocol,
                    resp.headers().firstValue(ProtocolVersion.VERSION_HEADER).orElse(null), "build",
                    Integer.toString(ProtocolVersion.CURRENT), ProtocolVersion.releaseVersion()));
        }
    }

    private static void ensureSuccess(HttpResponse<?> resp, String op) throws IOException {
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("Coordinator HTTP " + resp.statusCode() + " during " + op + ": " + resp.body());
        }
    }
}
