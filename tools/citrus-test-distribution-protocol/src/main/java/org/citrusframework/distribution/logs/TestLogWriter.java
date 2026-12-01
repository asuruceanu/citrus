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
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;

import org.citrusframework.distribution.config.DistributionSettings.OutputCaptureMode;
import org.citrusframework.distribution.logs.TestLogFormat.EntryKind;

/**
 * Writes the captured output of one batch into a single gzip log (see {@link TestLogFormat}).
 * <p>
 * Each entry keeps its first {@code perEntryCap - tailBytes} bytes (written through) and its last
 * {@code tailBytes} bytes (kept in a ring until {@link #finish}), with one gap record in between.
 * Once the compressed log reaches {@code batchCap} no more output is written and one batch-limit
 * record is added. In {@link OutputCaptureMode#FAILED} mode each entry is spooled to a temp file next
 * to the log and appended only when it finishes as failed.
 * <p>
 * All methods are thread-safe. I/O errors never propagate from {@link #open}, {@link #write} or
 * {@link #finish}: the writer stops capturing, and {@link #close()} deletes the log and rethrows the error.
 * <p>
 * The file is created only once the first output chunk is written, so a JVM that dies without printing anything
 * leaves no log. Files are written with {@link FileOutputStream}, which ignores thread interrupts: a test thread
 * interrupted by a timeout can still print without breaking the log.
 */
public final class TestLogWriter implements Closeable {

    public static final long PER_ENTRY_CAP = 1024L * 1024L;
    public static final long TAIL_BYTES = 256L * 1024L;
    public static final long BATCH_CAP = 50L * 1024L * 1024L;

    private static final int CHUNK = TestLogFormat.MAX_CHUNK;
    private static final int MAX_UTF_CHARS = 16 * 1024;

    private final Path file;
    private final OutputCaptureMode mode;
    private final long headBytes;
    private final long tailBytes;
    private final int maxTailSegments;
    private final long batchCap;

    private final DeferredFileOutputStream fileOut;
    private final CountingOutputStream compressed;
    private final CountingOutputStream uncompressed;
    private final DataOutputStream main;
    private long uncompressedAtFlush;

    private final Map<Integer, Entry> entries = new HashMap<>();
    private int nextId;

    private final byte[] pending = new byte[CHUNK];
    private int pendingLen;
    private Entry pendingEntry;
    private boolean pendingStderr;

    private boolean limitReached;
    private long batchDropped;
    private boolean hasOutput;
    private boolean closed;
    private IOException failure;

    public TestLogWriter(Path file, OutputCaptureMode mode, long perEntryCap, long batchCap) throws IOException {
        this(file, mode, perEntryCap, TAIL_BYTES, batchCap);
    }

    public TestLogWriter(Path file, OutputCaptureMode mode, long perEntryCap, long tailBytes, long batchCap)
            throws IOException {
        this.file = Objects.requireNonNull(file, "file");
        this.mode = Objects.requireNonNull(mode, "mode");
        if (mode == OutputCaptureMode.NONE) {
            throw new IllegalArgumentException("Output capture mode NONE does not write a log");
        }
        if (tailBytes < 0 || perEntryCap < tailBytes || batchCap <= 0) {
            throw new IllegalArgumentException("Invalid log caps: perEntryCap=" + perEntryCap
                    + ", tailBytes=" + tailBytes + ", batchCap=" + batchCap);
        }
        this.headBytes = perEntryCap - tailBytes;
        this.tailBytes = tailBytes;
        this.maxTailSegments = (int) Math.max(1, Math.min(Integer.MAX_VALUE, tailBytes / 64));
        this.batchCap = batchCap;

        DeferredFileOutputStream fileOut = new DeferredFileOutputStream(file);
        this.fileOut = fileOut;
        try {
            this.compressed = new CountingOutputStream(fileOut);
            GZIPOutputStream gzip = new GZIPOutputStream(compressed, CHUNK, true) {
                {
                    def.setLevel(Deflater.BEST_SPEED);
                }
            };
            this.uncompressed = new CountingOutputStream(new BufferedOutputStream(gzip, CHUNK));
            this.main = new DataOutputStream(uncompressed);
            main.write(TestLogFormat.MAGIC);
        } catch (IOException | RuntimeException e) {
            closeQuietly(fileOut);
            Files.deleteIfExists(file);
            throw e;
        }
    }

    /**
     * Opens a new entry and returns its id; the entry appears in the log only once it has output.
     */
    public synchronized int open(EntryKind kind, String key, String className, String name) {
        int id = nextId++;
        if (!closed) {
            entries.put(id, new Entry(id, Objects.requireNonNull(kind, "kind"), key, className, name));
        }
        return id;
    }

    /**
     * Appends output to an open entry; unknown or finished entries are ignored.
     */
    public synchronized void write(int entry, boolean stderr, byte[] b, int off, int len) {
        Objects.checkFromIndexSize(off, len, b.length);
        Entry e = entries.get(entry);
        if (e == null || failure != null || len == 0) {
            return;
        }
        try {
            e.totalBytes += len;
            int head = (int) Math.min(len, Math.max(0, headBytes - e.headWritten));
            if (head > 0) {
                e.headWritten += head;
                appendPending(e, stderr, b, off, head);
            }
            if (len > head) {
                appendTail(e, stderr, b, off + head, len - head);
            }
        } catch (IOException ex) {
            fail(ex);
        }
    }

    /**
     * Finishes an entry: writes its gap and tail. In {@code FAILED} mode the entry is appended to the log
     * only when {@code failed} is true and discarded otherwise.
     */
    public synchronized void finish(int entry, boolean failed) {
        Entry e = entries.remove(entry);
        if (e == null) {
            return;
        }
        try {
            if (failure == null) {
                finishEntry(e, failed);
            }
        } catch (IOException ex) {
            fail(ex);
        } finally {
            discardSpool(e);
        }
    }

    /**
     * Writes everything buffered so far through to the file (a deflater sync flush), so a JVM that dies before
     * {@link #close()} leaves a log readable up to this point. Errors are latched like those of {@link #write}.
     */
    public synchronized void flush() {
        if (closed || failure != null || !hasOutput && pendingLen == 0
                || pendingLen == 0 && uncompressed.count == uncompressedAtFlush) {
            return;
        }
        try {
            flushPending();
            main.flush();
            uncompressedAtFlush = uncompressed.count;
        } catch (IOException ex) {
            fail(ex);
        }
    }

    /** True once any output chunk was written to the log; false after a failed or empty {@link #close()}. */
    public synchronized boolean hasOutput() {
        return hasOutput;
    }

    /**
     * Finishes all open entries (as not failed) and completes the log. Deletes the file when nothing was
     * written or when an I/O error occurred; the error is rethrown.
     */
    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            for (Entry e : new ArrayList<>(entries.values())) {
                finish(e.id, false);
            }
            if (failure == null) {
                flushPending();
            }
        } catch (IOException ex) {
            fail(ex);
        }
        try {
            main.close();
        } catch (IOException ex) {
            fail(ex);
        }
        if (failure != null || !hasOutput) {
            hasOutput = false;
            try {
                Files.deleteIfExists(file);
            } catch (IOException ex) {
                fail(ex);
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private void finishEntry(Entry e, boolean failed) throws IOException {
        if (pendingEntry == e) {
            if (mode == OutputCaptureMode.FAILED && !failed) {
                pendingLen = 0;
                pendingEntry = null;
            } else {
                flushPending();
            }
        }
        if (mode == OutputCaptureMode.FAILED) {
            if (!failed) {
                return;
            }
            replaySpool(e);
        }
        if (e.dropped > 0) {
            writeGap(e);
        }
        if (e.ring != null) {
            for (Segment s : e.ring) {
                writeChunk(e, s.stderr, s.buf, s.start, s.end - s.start);
            }
            e.ring = null;
        }
        if (e.headerWritten) {
            main.writeByte(TestLogFormat.FINISHED);
            main.writeInt(e.id);
            main.writeLong(e.totalBytes);
        }
    }

    private void appendPending(Entry e, boolean stderr, byte[] b, int off, int len) throws IOException {
        if (pendingLen > 0 && (pendingEntry != e || pendingStderr != stderr)) {
            flushPending();
        }
        while (len > 0) {
            pendingEntry = e;
            pendingStderr = stderr;
            int n = Math.min(len, CHUNK - pendingLen);
            System.arraycopy(b, off, pending, pendingLen, n);
            pendingLen += n;
            off += n;
            len -= n;
            if (pendingLen == CHUNK) {
                flushPending();
            }
        }
    }

    private void flushPending() throws IOException {
        if (pendingLen == 0) {
            return;
        }
        Entry e = pendingEntry;
        int len = pendingLen;
        pendingLen = 0;
        pendingEntry = null;
        if (mode == OutputCaptureMode.FAILED) {
            spoolChunk(e, pendingStderr, pending, 0, len);
        } else {
            writeChunk(e, pendingStderr, pending, 0, len);
        }
    }

    private void appendTail(Entry e, boolean stderr, byte[] b, int off, int len) {
        if (len >= tailBytes) {
            long skip = len - tailBytes;
            e.dropped += e.ringBytes + skip;
            e.ring = null;
            e.ringBytes = 0;
            off += (int) skip;
            len = (int) tailBytes;
            if (len == 0) {
                return;
            }
        }
        if (e.ring == null) {
            e.ring = new ArrayDeque<>();
        }
        while (len > 0) {
            Segment last = e.ring.peekLast();
            if (last == null || last.stderr != stderr || last.end == CHUNK) {
                last = new Segment(stderr, new byte[Math.min(CHUNK, len)]);
                e.ring.addLast(last);
            } else if (last.end == last.buf.length) {
                last.buf = Arrays.copyOf(last.buf, Math.min(CHUNK, Math.max(last.buf.length * 2, last.end + len)));
            }
            int n = Math.min(len, last.buf.length - last.end);
            System.arraycopy(b, off, last.buf, last.end, n);
            last.end += n;
            e.ringBytes += n;
            off += n;
            len -= n;
        }
        while (e.ringBytes > tailBytes || e.ring.size() > maxTailSegments) {
            Segment first = e.ring.peekFirst();
            int size = first.end - first.start;
            long excess = e.ringBytes - tailBytes;
            if (e.ring.size() > maxTailSegments || size <= excess) {
                e.ring.removeFirst();
                e.dropped += size;
                e.ringBytes -= size;
            } else {
                first.start += (int) excess;
                e.dropped += excess;
                e.ringBytes -= excess;
            }
        }
    }

    private void writeChunk(Entry e, boolean stderr, byte[] b, int off, int len) throws IOException {
        if (len == 0) {
            return;
        }
        if (limitReached) {
            batchDropped += len;
            return;
        }
        long recordSize = 9L + len + (e.headerWritten ? 0 : e.headerSize());
        if (!fits(recordSize)) {
            limitReached = true;
            batchDropped += len;
            main.writeByte(TestLogFormat.BATCH_LIMIT);
            main.writeLong(batchDropped);
            return;
        }
        if (!e.headerWritten) {
            main.writeByte(TestLogFormat.ENTRY);
            main.writeInt(e.id);
            main.writeByte(e.kind.code());
            main.writeUTF(e.key);
            main.writeUTF(e.className);
            main.writeUTF(e.name);
            e.headerWritten = true;
        }
        main.writeByte(stderr ? TestLogFormat.STDERR : TestLogFormat.STDOUT);
        main.writeInt(e.id);
        main.writeInt(len);
        main.write(b, off, len);
        hasOutput = true;
        fileOut.open();
    }

    private void writeGap(Entry e) throws IOException {
        if (e.headerWritten) {
            main.writeByte(TestLogFormat.GAP);
            main.writeInt(e.id);
            main.writeLong(e.dropped);
        }
    }

    /**
     * True when a record of the given uncompressed size fits under the batch cap. The compressed count lags
     * behind what the deflater buffers, so the uncompressed bytes since the last flush are added as an upper
     * bound; only when that bound is exceeded is the deflater sync-flushed to get the exact count.
     */
    private boolean fits(long recordSize) throws IOException {
        long sinceFlush = uncompressed.count - uncompressedAtFlush;
        if (compressed.count + sinceFlush + recordSize <= batchCap) {
            return true;
        }
        main.flush();
        uncompressedAtFlush = uncompressed.count;
        return compressed.count + recordSize <= batchCap;
    }

    private void spoolChunk(Entry e, boolean stderr, byte[] b, int off, int len) throws IOException {
        if (e.spool == null) {
            Path dir = file.toAbsolutePath().getParent();
            e.spoolFile = Files.createTempFile(dir, file.getFileName() + ".", ".spool");
            e.spool = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(e.spoolFile.toFile()), CHUNK));
        }
        e.spool.writeBoolean(stderr);
        e.spool.writeInt(len);
        e.spool.write(b, off, len);
    }

    private void replaySpool(Entry e) throws IOException {
        if (e.spool == null) {
            return;
        }
        e.spool.close();
        e.spool = null;
        byte[] buf = new byte[CHUNK];
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(Files.newInputStream(e.spoolFile), CHUNK))) {
            while (true) {
                boolean stderr;
                try {
                    stderr = in.readBoolean();
                } catch (EOFException end) {
                    break;
                }
                int len = in.readInt();
                in.readFully(buf, 0, len);
                writeChunk(e, stderr, buf, 0, len);
            }
        }
    }

    private void discardSpool(Entry e) {
        if (e.spool != null) {
            closeQuietly(e.spool);
            e.spool = null;
        }
        if (e.spoolFile != null) {
            try {
                Files.deleteIfExists(e.spoolFile);
            } catch (IOException ex) {
                fail(ex);
            }
            e.spoolFile = null;
        }
        e.ring = null;
    }

    private void fail(IOException ex) {
        if (failure == null) {
            failure = ex;
        } else if (failure != ex) {
            failure.addSuppressed(ex);
        }
    }

    private static void closeQuietly(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
            // best effort
        }
    }

    private static String limitUtf(String value) {
        if (value == null) {
            return "";
        }
        return value.length() > MAX_UTF_CHARS ? value.substring(0, MAX_UTF_CHARS) : value;
    }

    private static final class Entry {
        private final int id;
        private final EntryKind kind;
        private final String key;
        private final String className;
        private final String name;

        private long totalBytes;
        private long headWritten;
        private long dropped;
        private boolean headerWritten;

        private ArrayDeque<Segment> ring;
        private long ringBytes;

        private Path spoolFile;
        private DataOutputStream spool;

        private Entry(int id, EntryKind kind, String key, String className, String name) {
            this.id = id;
            this.kind = kind;
            this.key = limitUtf(key);
            this.className = limitUtf(className);
            this.name = limitUtf(name);
        }

        private long headerSize() {
            return 6L + 6 + 3L * (key.length() + className.length() + name.length());
        }
    }

    private static final class Segment {
        private final boolean stderr;
        private byte[] buf;
        private int start;
        private int end;

        private Segment(boolean stderr, byte[] buf) {
            this.stderr = stderr;
            this.buf = buf;
        }
    }

    /**
     * Holds what is written in memory until {@link #open()}, then creates the file and writes through. Before that
     * only the gzip header can arrive here: everything else stays in the buffered and deflater streams above until
     * a flush, and the writer opens this stream as soon as the first chunk is written.
     */
    private static final class DeferredFileOutputStream extends OutputStream {
        private final Path file;
        private ByteArrayOutputStream pending = new ByteArrayOutputStream(64);
        private FileOutputStream out;

        private DeferredFileOutputStream(Path file) {
            this.file = file;
        }

        void open() throws IOException {
            if (out == null) {
                out = new FileOutputStream(file.toFile());
                pending.writeTo(out);
                pending = null;
            }
        }

        @Override
        public void write(int b) throws IOException {
            if (out != null) {
                out.write(b);
            } else {
                pending.write(b);
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (out != null) {
                out.write(b, off, len);
            } else {
                pending.write(b, off, len);
            }
        }

        @Override
        public void flush() throws IOException {
            if (out != null) {
                out.flush();
            }
        }

        @Override
        public void close() throws IOException {
            if (out != null) {
                out.close();
            }
        }
    }

    private static final class CountingOutputStream extends FilterOutputStream {
        private long count;

        private CountingOutputStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            count += len;
        }
    }
}
