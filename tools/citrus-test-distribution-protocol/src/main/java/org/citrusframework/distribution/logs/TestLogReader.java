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
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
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

        /**
         * Streams the entry's output in order as text; gap notes go to {@code out}. Each stream is decoded as UTF-8 by
         * one decoder that keeps its state across reads and segments, so a character split between two writes is
         * printed whole, and a {@link java.io.PrintStream} target encodes it with its own charset. A character cut by
         * a gap or by the end of the entry becomes U+FFFD.
         */
        public void copyTo(Appendable out, Appendable err) throws IOException {
            copy(out, err);
        }

        /** One stream as a String; the stdout text includes the gap notes. */
        public String text(boolean stderr) throws IOException {
            StringBuilder target = new StringBuilder();
            if (stderr) {
                copy(null, target);
            } else {
                copy(target, null);
            }
            return target.toString();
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

        private void copy(Appendable out, Appendable err) throws IOException {
            if (segments.isEmpty()) {
                return;
            }
            Utf8Text outText = out != null ? new Utf8Text(out) : null;
            Utf8Text errText = err != null ? new Utf8Text(err) : null;
            try (FileChannel channel = FileChannel.open(reader.spool, StandardOpenOption.READ)) {
                ByteBuffer buffer = ByteBuffer.allocate(BUFFER);
                for (Segment segment : segments) {
                    if (segment.gap > 0) {
                        // the bytes around a gap do not belong together
                        if (outText != null) {
                            outText.end();
                            out.append(TestLogFormat.gapNote(segment.gap));
                        }
                        if (errText != null) {
                            errText.end();
                        }
                        continue;
                    }
                    Utf8Text target = segment.stderr ? errText : outText;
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
                        target.write(buffer.array(), n);
                        position += n;
                        remaining -= n;
                    }
                }
            }
            if (outText != null) {
                outText.end();
            }
            if (errText != null) {
                errText.end();
            }
        }
    }

    /** Streaming UTF-8 decoder for one output stream; an incomplete character waits for the next write. */
    private static final class Utf8Text {
        private final Appendable target;
        private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        private final ByteBuffer bytes = ByteBuffer.allocate(BUFFER + 4);
        private final CharBuffer chars = CharBuffer.allocate(BUFFER);

        private Utf8Text(Appendable target) {
            this.target = target;
        }

        void write(byte[] b, int len) throws IOException {
            int off = 0;
            while (off < len) {
                int n = Math.min(bytes.remaining(), len - off);
                bytes.put(b, off, n);
                off += n;
                bytes.flip();
                decode(false);
                bytes.compact();
            }
        }

        /** Emits what is pending, an incomplete character as U+FFFD, and starts over. */
        void end() throws IOException {
            bytes.flip();
            decode(true);
            while (decoder.flush(chars).isOverflow()) {
                drain();
            }
            drain();
            decoder.reset();
            bytes.clear();
        }

        private void decode(boolean endOfInput) throws IOException {
            while (decoder.decode(bytes, chars, endOfInput).isOverflow()) {
                drain();
            }
            drain();
        }

        private void drain() throws IOException {
            chars.flip();
            if (chars.hasRemaining()) {
                target.append(chars);
            }
            chars.clear();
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
