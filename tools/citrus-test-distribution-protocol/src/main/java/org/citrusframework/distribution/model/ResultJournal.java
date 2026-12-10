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

package org.citrusframework.distribution.model;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import org.citrusframework.distribution.config.DistributionJson;

/** Test results remain on disk until the coordinator acknowledges their database transaction. */
public final class ResultJournal {
    private final Path directory;
    private long lastOrder;

    public ResultJournal(Path directory) {
        this.directory = directory;
        try {
            Files.createDirectories(directory);
            try (var files = Files.list(directory)) {
                lastOrder = files.map(path -> path.getFileName().toString()).filter(ResultJournal::isMessage)
                        .mapToLong(name -> Long.parseLong(name.substring(0, 19))).max().orElse(0);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot open the test result journal", e);
        }
    }

    public synchronized WorkerWsMessage persist(String type, Map<String, Object> payload) {
        lastOrder = Math.max(lastOrder + 1, System.currentTimeMillis() * 1_000L);
        String id = String.format(Locale.ROOT, "%019d-%s", lastOrder, UUID.randomUUID());
        var data = new LinkedHashMap<>(payload);
        data.put(WorkerWsMessage.DELIVERY_ID, id);
        WorkerWsMessage message = new WorkerWsMessage(type, data);
        write(id, message);
        return message;
    }

    private void write(String id, WorkerWsMessage message) {
        Path temporary = directory.resolve(id + ".tmp");
        try {
            ByteBuffer bytes = ByteBuffer.wrap(DistributionJson.toJson(message).getBytes(StandardCharsets.UTF_8));
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                while (bytes.hasRemaining()) {
                    channel.write(bytes);
                }
                channel.force(true);
            }
            Files.move(temporary, directory.resolve(id + ".json"), StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot persist a test result", e);
        }
    }

    public void replay(Consumer<WorkerWsMessage> sender) {
        replay(sender, true);
    }

    /**
     * Replays unacknowledged messages in order. A coordinator that does not advertise {@code test.events} ignores
     * batches, so for it every journaled batch is first rewritten into single {@code test.event} entries that keep the
     * batch's position and that it acknowledges one by one.
     */
    public void replay(Consumer<WorkerWsMessage> sender, boolean batchesSupported) {
        replay(sender, batchesSupported, true);
    }

    /**
     * Replays unacknowledged messages in order, as {@link #replay(Consumer, boolean)}. A coordinator that does not
     * advertise {@link WorkerWsMessage#TEST_OUTPUT} gets every test event without its captured {@code output}: the
     * journal keeps it, only the replayed copy drops it, so the message stays small enough for that coordinator.
     */
    public void replay(Consumer<WorkerWsMessage> sender, boolean batchesSupported, boolean outputSupported) {
        Consumer<WorkerWsMessage> target = outputSupported ? sender : message -> sender.accept(withoutOutput(message));
        replayTo(target, batchesSupported);
    }

    private void replayTo(Consumer<WorkerWsMessage> sender, boolean batchesSupported) {
        try (var files = Files.list(directory)) {
            for (Path path : files.filter(file -> isMessage(file.getFileName().toString())).sorted().toList()) {
                try {
                    WorkerWsMessage message = DistributionJson.fromJson(Files.readString(path), WorkerWsMessage.class);
                    if (!batchesSupported && WorkerWsMessage.TEST_EVENTS.equals(message.type())) {
                        var singles = splitBatch(path, message);
                        if (singles != null) {
                            singles.forEach(sender);
                            continue;
                        }
                    }
                    sender.accept(message);
                } catch (java.nio.file.NoSuchFileException ignored) {
                    // The coordinator acknowledged it while replay was starting.
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot replay the test result journal", e);
        }
    }

    /** Copy of a test event or batch without captured output; any other message is returned unchanged. */
    static WorkerWsMessage withoutOutput(WorkerWsMessage message) {
        if (message.payload() == null) {
            return message;
        }
        if (WorkerWsMessage.TEST_EVENT.equals(message.type()) && message.payload().containsKey("output")) {
            var data = new LinkedHashMap<>(message.payload());
            data.remove("output");
            return new WorkerWsMessage(message.type(), data);
        }
        if (WorkerWsMessage.TEST_EVENTS.equals(message.type())
                && message.payload().get("events") instanceof java.util.List<?> events) {
            var stripped = new java.util.ArrayList<Object>(events.size());
            for (Object event : events) {
                if (event instanceof Map<?, ?> fields && fields.containsKey("output")) {
                    var copy = new LinkedHashMap<Object, Object>(fields);
                    copy.remove("output");
                    stripped.add(copy);
                } else {
                    stripped.add(event);
                }
            }
            var data = new LinkedHashMap<>(message.payload());
            data.put("events", stripped);
            return new WorkerWsMessage(message.type(), data);
        }
        return message;
    }

    /** Returns the single-event replacements of a batch, or {@code null} if the batch is malformed and stays as is. */
    private synchronized java.util.List<WorkerWsMessage> splitBatch(Path batchPath, WorkerWsMessage batch) throws IOException {
        // A concurrent ACK may have removed the batch after replay read it.
        if (Files.notExists(batchPath)) return java.util.List.of();
        if (!(batch.payload() != null && batch.payload().get("events") instanceof java.util.List<?> events)
                || events.isEmpty() || !events.stream().allMatch(Map.class::isInstance)) {
            return null;
        }
        String prefix = batchPath.getFileName().toString().substring(0, 19);
        var singles = new java.util.ArrayList<WorkerWsMessage>();
        int index = 0;
        for (Object event : events) {
            // Same order prefix as the batch plus an ascending suffix keeps the singles in place among later entries.
            String id = String.format(Locale.ROOT, "%s-00000000-0000-0000-0000-%012x", prefix, index++);
            var data = new LinkedHashMap<String, Object>();
            ((Map<?, ?>) event).forEach((key, value) -> data.put(String.valueOf(key), value));
            data.put(WorkerWsMessage.DELIVERY_ID, id);
            WorkerWsMessage single = new WorkerWsMessage(WorkerWsMessage.TEST_EVENT, data);
            write(id, single);
            singles.add(single);
        }
        // Singles are durable before the batch goes; a crash in between only replays duplicates.
        Files.deleteIfExists(batchPath);
        return singles;
    }

    /** True once every durable delivery, including any single-event replacements for a batch, has been acknowledged. */
    public synchronized boolean isEmpty() {
        try (var files = Files.list(directory)) {
            return files.noneMatch(path -> isMessage(path.getFileName().toString()));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot check pending test results", e);
        }
    }

    public synchronized void acknowledge(String id) {
        if (id == null || !isMessage(id + ".json")) {
            return;
        }
        try {
            Files.deleteIfExists(directory.resolve(id + ".json"));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot acknowledge a test result", e);
        }
    }

    private static boolean isMessage(String name) {
        return name.matches("[0-9]{19}-[a-f0-9-]{36}[.]json");
    }
}
