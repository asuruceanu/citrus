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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.function.Consumer;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.model.ReportLocalTestsRequest;
import org.citrusframework.distribution.model.ResultJournal;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.citrusframework.distribution.model.WorkerWsMessage;

public final class LocalResultDelivery implements Consumer<WorkerTestEventPayload> {
    private static final System.Logger LOG = System.getLogger(LocalResultDelivery.class.getName());
    private static final String LOCAL_WORKER_ID = "localWorkerId";
    private final CoordinatorHttpClient client;
    private final String sessionId;
    private final String workerId;
    private final int rerun;
    private final ResultJournal journal;

    /** @param rerun how often the build has repeated the reported tests after a failure; 0 is the first run */
    LocalResultDelivery(CoordinatorHttpClient client, String sessionId, String workerId, int rerun) {
        this.client = client;
        this.sessionId = sessionId;
        this.workerId = workerId;
        this.rerun = rerun;
        String execution = System.getProperty(DistributionSettings.MAVEN_TEST_EXECUTION_PROPERTY, System.getProperty("user.dir"));
        this.journal = sessionId == null || sessionId.isBlank() ? null : new ResultJournal(
                sessionDirectory(client, sessionId).resolve(key(workerId + "\n" + execution)));
    }

    @jdk.jfr.Name("org.citrusframework.distribution.LocalTestStart")
    @jdk.jfr.Label("Local JUnit test started")
    @jdk.jfr.StackTrace(false)
    static final class LocalTestStart extends jdk.jfr.Event {
        String sessionId;
        String uniqueId;
        String workUnitKey;
    }

    private final String auditDirectory = System.getenv("CITRUS_DIST_LOCAL_START_AUDIT_DIR");
    private Path auditFile;

    private synchronized void auditStart(String uniqueId, String workUnitKey) {
        try {
            if (auditFile == null) {
                auditFile = Files.createTempFile(Path.of(auditDirectory), "local-", ".jsonl");
            }
            Files.writeString(auditFile, DistributionJson.toJson(Map.of("sessionId", sessionId, "uniqueId", uniqueId,
                    "workUnitKey", workUnitKey == null ? "" : workUnitKey)) + System.lineSeparator(), StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot record local test start", e);
        }
    }

    void traceStart(String uniqueId, String workUnitKey) {
        if (auditDirectory != null && !auditDirectory.isBlank() && sessionId != null) {
            auditStart(uniqueId, workUnitKey);
        }
        LocalTestStart start = new LocalTestStart();
        if (start.isEnabled()) {
            start.sessionId = sessionId;
            start.uniqueId = uniqueId;
            start.workUnitKey = workUnitKey;
            start.commit();
        }
    }

    @Override
    public void accept(WorkerTestEventPayload event) {
        if (journal != null) {
            @SuppressWarnings("unchecked")
            Map<String, Object> data = DistributionJson.convert(event.withRerun(rerun), Map.class);
            data.put(LOCAL_WORKER_ID, workerId);
            journal.persist(WorkerWsMessage.TEST_EVENT, data);
        }
    }

    void flush() {
        if (journal == null) {
            return;
        }
        try {
            deliver(client, sessionId, journal);
        } catch (UncheckedIOException e) {
            // Keep the existing local fallback policy. Maven will retry the journal before closing the session.
            LOG.log(System.Logger.Level.WARNING, "Local results for session {0} are on disk awaiting delivery: {1}",
                    sessionId, e.getCause().getMessage());
        }
    }

    /** Delivers all Maven-side results before the lifecycle participant marks the session terminal. */
    public static void flushSession(CoordinatorHttpClient client, String sessionId) throws IOException {
        Path parent = sessionDirectory(client, sessionId);
        if (!Files.isDirectory(parent)) {
            return;
        }
        try (var children = Files.list(parent)) {
            RuntimeException failure = null;
            for (Path path : children.filter(Files::isDirectory).toList()) {
                try {
                    deliver(client, sessionId, new ResultJournal(path));
                } catch (RuntimeException e) {
                    // Fork journals have independent delivery IDs. A failed fork keeps its pending entries on disk.
                    if (failure == null) failure = e;
                    else failure.addSuppressed(e);
                    if (Thread.currentThread().isInterrupted()) break;
                }
            }
            if (failure != null) throw failure;
        }
    }

    private static void deliver(CoordinatorHttpClient client, String sessionId, ResultJournal journal) {
        var batch = new LocalResultBatch(client, sessionId, journal);
        journal.replay(batch::add);
        batch.send();
    }

    /** Groups existing journal entries in order, without changing their identities or on-disk format. */
    private static final class LocalResultBatch {
        private final CoordinatorHttpClient client;
        private final String sessionId;
        private final ResultJournal journal;
        private final List<ReportLocalTestsRequest.Delivery> entries = new ArrayList<>();
        private String worker;
        private int bytes;
        private boolean supported = true;

        LocalResultBatch(CoordinatorHttpClient client, String sessionId, ResultJournal journal) {
            this.client = client;
            this.sessionId = sessionId;
            this.journal = journal;
        }

        void add(WorkerWsMessage message) {
            String id = (String) message.payload().get(WorkerWsMessage.DELIVERY_ID);
            String source = (String) message.payload().get(LOCAL_WORKER_ID);
            var event = DistributionJson.convert(message.payload(), WorkerTestEventPayload.class);
            if (!supported) {
                sendSingle(source, id, event);
                return;
            }
            var entry = new ReportLocalTestsRequest.Delivery(id, event);
            // Reserve an additional byte for the separator in the JSON array.
            int size = DistributionJson.mapper().writeValueAsBytes(entry).length + 1;
            if (!Objects.equals(worker, source) || entries.size() == ReportLocalTestsRequest.MAX_BATCH_EVENTS
                    || size > ReportLocalTestsRequest.MAX_BATCH_BYTES - bytes) {
                send();
            }
            if (entries.isEmpty()) {
                worker = source;
                bytes = DistributionJson.mapper().writeValueAsBytes(ReportLocalTestsRequest.batch(source, List.of())).length;
            }
            if (!supported || size > ReportLocalTestsRequest.MAX_BATCH_BYTES - bytes) {
                sendSingle(source, id, event);
                return;
            }
            entries.add(entry);
            bytes += size;
        }

        void send() {
            if (entries.isEmpty()) return;
            try {
                // A singleton uses the original wire format and can be delivered by any coordinator version.
                if (entries.size() > 1 && supported) {
                    supported = client.tryReportLocalTestBatch(sessionId, ReportLocalTestsRequest.batch(worker, entries));
                    if (supported) {
                        entries.forEach(entry -> journal.acknowledge(entry.id()));
                        return;
                    }
                }
                entries.forEach(entry -> sendSingle(worker, entry.id(), entry.execution()));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while sending recorded local results", e);
            } finally {
                entries.clear();
                bytes = 0;
            }
        }

        private void sendSingle(String source, String id, WorkerTestEventPayload event) {
            try {
                client.reportLocalTestsWithDeadline(sessionId, new ReportLocalTestsRequest(source, List.of(event), id));
                journal.acknowledge(id);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while sending recorded local results", e);
            }
        }
    }

    /** Publish the first placement before executing or submitting work. Concurrent forks read the same decision. */
    static Set<String> rememberPlacement(CoordinatorHttpClient client, String sessionId, String submission,
                                         Supplier<Set<String>> chooseLocal) {
        Path directory = sessionDirectory(client, sessionId);
        Path receipt = directory.resolve("placement-" + submission + ".json");
        try {
            if (!Files.exists(receipt)) {
                Set<String> local = chooseLocal.get();
                if (Thread.currentThread().isInterrupted()) {
                    throw new IllegalStateException("Interrupted before saving test placement");
                }
                Files.createDirectories(directory);
                Path staged = Files.createTempFile(directory, "placement-", ".tmp");
                try {
                    Files.writeString(staged, DistributionJson.toJson(local));
                    try {
                        Files.createLink(receipt, staged);
                        return local;
                    } catch (FileAlreadyExistsException concurrentFork) {
                        // Another fork published the original decision.
                    }
                } finally {
                    Files.deleteIfExists(staged);
                }
            }
            return Set.of(DistributionJson.fromJson(Files.readString(receipt), String[].class));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot retain placement for submission " + submission, e);
        }
    }

    static void clearPlacement(CoordinatorHttpClient client, String sessionId) {
        Path directory = sessionDirectory(client, sessionId);
        if (Files.isDirectory(directory)) {
            try (var receipts = Files.newDirectoryStream(directory, "placement-*")) {
                for (Path receipt : receipts) {
                    Files.deleteIfExists(receipt);
                }
            } catch (IOException e) {
                LOG.log(System.Logger.Level.WARNING, "Failed to remove placement records for session " + sessionId, e);
            }
        }
    }

    private static Path sessionDirectory(CoordinatorHttpClient client, String sessionId) {
        return Path.of(System.getProperty("user.home"), ".citrus", "distribution-local-results",
                key(client.baseUrl() + "\n" + sessionId));
    }

    private static String key(String value) {
        return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8)).toString();
    }
}
