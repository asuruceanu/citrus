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

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.PartitionAssignPayload;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.citrusframework.distribution.model.WorkerWsMessage;
import tools.jackson.databind.DeserializationFeature;

/** Reads complete JSON lines from one append-only workload file across successive supervisor polls. */
final class HostedEventStream implements Closeable {
    private static final long MAX_FILE_BYTES = 256L << 20;
    private static final int MAX_FRAME_BYTES = 64 << 20;

    private final Path file;
    private final Object fileKey;
    private final FileChannel channel;
    private final PartitionAssignPayload assignment;
    private final Consumer<WorkerTestEventPayload> sink;
    private final ByteBuffer buffer = ByteBuffer.allocate(8192);
    private final ByteArrayOutputStream frame = new ByteArrayOutputStream();
    private final List<WorkerTestEventPayload> batch = new ArrayList<>();
    private int batchBytes;
    private boolean missingStatus;

    HostedEventStream(Path file, PartitionAssignPayload assignment, Consumer<WorkerTestEventPayload> sink) throws IOException {
        this.file = file;
        this.assignment = assignment;
        this.sink = sink;
        // Create and pin the regular file before the untrusted writer starts. Never reopen its pathname.
        Files.createFile(file);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-rw-rw-"));
        fileKey = attributes().fileKey();
        channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
    }

    void drain(boolean finished) throws IOException {
        long size = channel.size();
        if (size > MAX_FILE_BYTES || size < channel.position()) throw new IOException("Invalid partition event file size");
        if (finished) {
            var attributes = attributes();
            if (!attributes.isRegularFile() || !Objects.equals(fileKey, attributes.fileKey())) {
                throw new IOException("Partition event file was replaced");
            }
        }
        // Use a fixed snapshot so a busy writer cannot indefinitely delay cancellation checks.
        try {
            while (channel.position() < size) {
                buffer.clear().limit((int) Math.min(buffer.capacity(), size - channel.position()));
                int count = channel.read(buffer);
                if (count <= 0) throw new IOException("Partition event file was truncated");
                consume(buffer.array(), count);
            }
        } finally {
            flush();
        }
        if (finished && frame.size() != 0) throw new IOException("Incomplete partition event frame");
        if (finished && missingStatus) throw new IOException("Partition returned a test event without a status");
    }

    private BasicFileAttributes attributes() throws IOException {
        return Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private void consume(byte[] bytes, int count) throws IOException {
        int start = 0;
        for (int i = 0; i < count; i++) {
            if (bytes[i] == '\n') {
                append(bytes, start, i - start);
                acceptFrame();
                frame.reset();
                start = i + 1;
            }
        }
        append(bytes, start, count - start);
    }

    private void append(byte[] bytes, int start, int length) throws IOException {
        if (frame.size() + length > MAX_FRAME_BYTES) throw new IOException("Partition event frame too large");
        frame.write(bytes, start, length);
    }

    private void acceptFrame() throws IOException {
        WorkerTestEventPayload event = DistributionJson.mapper().readerFor(WorkerTestEventPayload.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(frame.toString(StandardCharsets.UTF_8));
        if (event == null || !assignment.sessionId().equals(event.sessionId())
                || !assignment.partitionId().equals(event.partitionId()) || assignment.attempt() != event.attempt()) {
            throw new IOException("Unrelated partition result");
        }
        if (event.status() == null) {
            missingStatus = true;
        } else if (sink instanceof ForkedPartitionRunner.BatchSink) {
            if (batch.size() == WorkerWsMessage.MAX_BATCH_EVENTS || batchBytes + frame.size() > ForkedPartitionRunner.EVENT_BATCH_BYTES) {
                flush();
            }
            batch.add(event);
            batchBytes += frame.size();
        } else {
            sink.accept(event);
        }
    }

    private void flush() {
        if (!batch.isEmpty()) {
            var ready = List.copyOf(batch);
            batch.clear();
            batchBytes = 0;
            ((ForkedPartitionRunner.BatchSink) sink).send(ready);
        }
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
