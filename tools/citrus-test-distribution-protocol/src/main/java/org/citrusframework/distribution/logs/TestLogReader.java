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

package org.citrusframework.distribution.logs;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;

import org.citrusframework.distribution.logs.TestLogFormat.EntryKind;

/**
 * Reads a per-batch test log written by {@link TestLogWriter}. {@link #index} makes one pass over the gzip
 * file, copies the chunk bytes to an uncompressed spool file and keeps only an index of segments in memory.
 * A log cut short (crashed worker, partial upload) is read up to its last complete record.
 * Closing the reader deletes the spool file.
 */
public final class TestLogReader implements Closeable {

    private static final int BUFFER = 8 * 1024;

    private final Path spool;
    private final Map<String, Entry> tests = new HashMap<>();
    private final Map<String, Entry> classes = new HashMap<>();
    private Entry partition;
    private boolean batchLimitReached;

    private TestLogReader(Path spool) {
        this.spool = spool;
    }

    public static TestLogReader index(Path gzFile, Path spoolDir) throws IOException {
        Path spool = Files.createTempFile(spoolDir, "test-log-", ".spool");
        TestLogReader reader = new TestLogReader(spool);
        try (InputStream raw = Files.newInputStream(gzFile);
             OutputStream spoolOut = new BufferedOutputStream(Files.newOutputStream(spool), BUFFER)) {
            reader.read(raw, spoolOut);
        } catch (IOException | RuntimeException e) {
            reader.close();
            throw e;
        }
        return reader;
    }

    public Optional<Entry> test(String uniqueId) {
        return Optional.ofNullable(tests.get(uniqueId));
    }

    public Optional<Entry> classEntry(String className) {
        return Optional.ofNullable(classes.get(className));
    }

    public Optional<Entry> partitionEntry() {
        return Optional.ofNullable(partition);
    }

    public boolean batchLimitReached() {
        return batchLimitReached;
    }

    @Override
    public void close() throws IOException {
        Files.deleteIfExists(spool);
    }

    private void read(InputStream raw, OutputStream spoolOut) throws IOException {
        Map<Integer, Entry> byId = new HashMap<>();
        byte[] buf = new byte[TestLogFormat.MAX_CHUNK];
        long spoolPos = 0;
        try {
            DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(raw, BUFFER), BUFFER));
            byte[] magic = new byte[TestLogFormat.MAGIC.length];
            in.readFully(magic);
            if (!Arrays.equals(magic, TestLogFormat.MAGIC)) {
                throw new IOException("Not a test log: bad magic");
            }
            while (true) {
                int tag = in.read();
                switch (tag) {
                    case TestLogFormat.ENTRY -> {
                        int id = in.readInt();
                        EntryKind kind = EntryKind.fromCode(in.readByte());
                        String key = in.readUTF();
                        String className = in.readUTF();
                        String name = in.readUTF();
                        Entry entry = new Entry(this, kind, key, className, name);
                        byId.put(id, entry);
                        switch (kind) {
                            case TEST -> tests.put(key, entry);
                            case CLASS -> classes.put(key, entry);
                            case PARTITION -> partition = entry;
                        }
                    }
                    case TestLogFormat.STDOUT, TestLogFormat.STDERR -> {
                        int id = in.readInt();
                        int len = in.readInt();
                        if (len < 0 || len > TestLogFormat.MAX_CHUNK) {
                            return; // corrupt record: keep what was read so far
                        }
                        in.readFully(buf, 0, len);
                        spoolOut.write(buf, 0, len);
                        Entry entry = byId.get(id);
                        if (entry != null) {
                            entry.addChunk(tag == TestLogFormat.STDERR, spoolPos, len);
                        }
                        spoolPos += len;
                    }
                    case TestLogFormat.GAP -> {
                        int id = in.readInt();
                        long dropped = in.readLong();
                        Entry entry = byId.get(id);
                        if (entry != null) {
                            entry.segments.add(new Segment(false, 0, 0, dropped));
                        }
                    }
                    case TestLogFormat.FINISHED -> {
                        int id = in.readInt();
                        long total = in.readLong();
                        Entry entry = byId.get(id);
                        if (entry != null) {
                            entry.finished = true;
                            entry.totalBytes = total;
                        }
                    }
                    case TestLogFormat.BATCH_LIMIT -> {
                        in.readLong();
                        batchLimitReached = true;
                    }
                    default -> {
                        return; // end of stream (-1) or unknown tag
                    }
                }
            }
        } catch (EOFException | ZipException | IllegalArgumentException truncated) {
            // log cut short or damaged at the end: keep every complete record read so far
        }
    }

    /** Output of one test, class or partition, in the order it was written. */
    public static final class Entry {
        private final TestLogReader reader;
        private final EntryKind kind;
        private final String key;
        private final String className;
        private final String name;
        private final List<Segment> segments = new ArrayList<>();
        private boolean finished;
        private long totalBytes = -1;

        private Entry(TestLogReader reader, EntryKind kind, String key, String className, String name) {
            this.reader = reader;
            this.kind = kind;
            this.key = key;
            this.className = className;
            this.name = name;
        }

        public EntryKind kind() {
            return kind;
        }

        public String key() {
            return key;
        }

        public String className() {
            return className;
        }

        public String name() {
            return name;
        }

        /** False when the worker stopped before the entry finished (its tail may be missing). */
        public boolean finished() {
            return finished;
        }

        /** Total bytes the test printed, or -1 when the entry did not finish. */
        public long totalBytes() {
            return totalBytes;
        }

        /** Streams the entry's output in order; gap notes go to {@code out}. */
        public void copyTo(OutputStream out, OutputStream err) throws IOException {
            copy(out, err);
        }

        /** One stream as a String; the stdout text includes the gap notes. */
        public String text(boolean stderr) throws IOException {
            ByteArrayOutputStream target = new ByteArrayOutputStream();
            if (stderr) {
                copy(null, target);
            } else {
                copy(target, null);
            }
            return target.toString(StandardCharsets.UTF_8);
        }

        private void addChunk(boolean stderr, long offset, int length) {
            if (!segments.isEmpty()) {
                Segment last = segments.get(segments.size() - 1);
                if (last.gap == 0 && last.stderr == stderr && last.offset + last.length == offset) {
                    last.length += length;
                    return;
                }
            }
            segments.add(new Segment(stderr, offset, length, 0));
        }

        private void copy(OutputStream out, OutputStream err) throws IOException {
            if (segments.isEmpty()) {
                return;
            }
            try (FileChannel channel = FileChannel.open(reader.spool, StandardOpenOption.READ)) {
                ByteBuffer buffer = ByteBuffer.allocate(BUFFER);
                for (Segment segment : segments) {
                    if (segment.gap > 0) {
                        if (out != null) {
                            out.write(TestLogFormat.gapNote(segment.gap).getBytes(StandardCharsets.UTF_8));
                        }
                        continue;
                    }
                    OutputStream target = segment.stderr ? err : out;
                    if (target == null) {
                        continue;
                    }
                    long position = segment.offset;
                    long remaining = segment.length;
                    while (remaining > 0) {
                        buffer.clear().limit((int) Math.min(BUFFER, remaining));
                        int n = channel.read(buffer, position);
                        if (n < 0) {
                            throw new EOFException("Test log spool ended early");
                        }
                        target.write(buffer.array(), 0, n);
                        position += n;
                        remaining -= n;
                    }
                }
            }
        }
    }

    private static final class Segment {
        private final boolean stderr;
        private final long offset;
        private long length;
        private final long gap;

        private Segment(boolean stderr, long offset, long length, long gap) {
            this.stderr = stderr;
            this.offset = offset;
            this.length = length;
            this.gap = gap;
        }
    }
}
