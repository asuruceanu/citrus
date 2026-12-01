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

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Objects;

import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.OutputChunk;
import org.citrusframework.distribution.model.TestOutputState;

/**
 * Collects the output of one test, keeping only the first {@code headBytes} and the last {@code tailBytes}.
 * Memory use is bounded by head + tail plus a bounded list of stream runs. {@link #write} is synchronized so
 * several threads may write for one test.
 */
public class FailureOutputCollector {

    /** A byte range [start, end) of the whole output that was written to one stream. */
    private static final class Run {
        final boolean stderr;
        final long start;
        long end;

        Run(boolean stderr, long start, long end) {
            this.stderr = stderr;
            this.start = start;
            this.end = end;
        }
    }

    private final int headBytes;
    private final int tailBytes;
    private final Charset outCharset;
    private final Charset errCharset;
    private byte[] head = new byte[0];
    private int headLen;
    private byte[] ring;
    private long total;
    /** Runs starting inside the head; stops growing once the head is full (at most headBytes entries). */
    private final List<Run> headRuns = new ArrayList<>();
    /** Runs starting after the head; popped from the front as the tail ring overwrites them. */
    private final Deque<Run> tailRuns = new ArrayDeque<>();

    public FailureOutputCollector(int headBytes, int tailBytes) {
        this(headBytes, tailBytes, StandardCharsets.UTF_8, StandardCharsets.UTF_8);
    }

    /**
     * Collects stdout written in {@code outCharset} and stderr written in {@code errCharset};
     * {@link #toFailureOutput()} decodes each stream with its charset.
     */
    public FailureOutputCollector(int headBytes, int tailBytes, Charset outCharset, Charset errCharset) {
        if (headBytes < 1 || tailBytes < 1) {
            throw new IllegalArgumentException("headBytes and tailBytes must be at least 1");
        }
        this.headBytes = headBytes;
        this.tailBytes = tailBytes;
        this.outCharset = Objects.requireNonNull(outCharset, "outCharset");
        this.errCharset = Objects.requireNonNull(errCharset, "errCharset");
    }

    public synchronized void write(boolean stderr, byte[] b, int off, int len) {
        Objects.checkFromIndexSize(off, len, b.length);
        if (len == 0) {
            return;
        }
        Run last = !tailRuns.isEmpty() ? tailRuns.peekLast()
                : headRuns.isEmpty() ? null : headRuns.get(headRuns.size() - 1);
        if (last != null && last.stderr == stderr) {
            last.end = total + len;
        } else {
            Run run = new Run(stderr, total, total + len);
            if (total < headBytes) {
                headRuns.add(run);
            } else {
                tailRuns.addLast(run);
            }
        }
        long tailStart = total + len - tailBytes;
        while (!tailRuns.isEmpty() && tailRuns.peekFirst().end <= tailStart) {
            tailRuns.pollFirst();
        }

        int i = 0;
        if (headLen < headBytes) {
            int n = Math.min(len, headBytes - headLen);
            if (head.length < headLen + n) {
                head = Arrays.copyOf(head, Math.min(headBytes, Math.max(headLen + n, head.length * 2)));
            }
            System.arraycopy(b, off, head, headLen, n);
            headLen += n;
            i = n;
        }
        if (i < len && tailBytes > 0) {
            if (ring == null) {
                ring = new byte[tailBytes];
            }
            long g = total + i;
            for (; i < len; i++, g++) {
                ring[(int) ((g - headBytes) % tailBytes)] = b[off + i];
            }
        }
        total += len;
    }

    /** Number of stream runs currently tracked; bounded by headBytes + tailBytes + 1. */
    synchronized int runCount() {
        return headRuns.size() + tailRuns.size();
    }

    public synchronized FailureOutput toFailureOutput() {
        if (total == 0L) {
            return FailureOutput.of(TestOutputState.EMPTY);
        }
        long tailCount = Math.min(Math.max(0L, total - headBytes), tailBytes);
        long tailStart = total - tailCount;
        long dropped = total - headLen - tailCount;

        List<OutputChunk> chunks = new ArrayList<>();
        StringBuilder current = null;
        Boolean currentErr = null;
        boolean gapDone = dropped == 0;
        List<Run> all = new ArrayList<>(headRuns.size() + tailRuns.size());
        all.addAll(headRuns);
        all.addAll(tailRuns);
        for (Run r : all) {
            for (int part = 0; part < 2; part++) {
                long from = part == 0 ? r.start : Math.max(r.start, tailStart);
                long to = part == 0 ? Math.min(r.end, headLen) : r.end;
                if (to <= from) {
                    continue;
                }
                if (part == 1 && !gapDone) {
                    if (current != null) {
                        chunks.add(chunk(currentErr, current));
                        current = null;
                    }
                    chunks.add(OutputChunk.gap(dropped));
                    gapDone = true;
                }
                if (current != null && currentErr != r.stderr) {
                    chunks.add(chunk(currentErr, current));
                    current = null;
                }
                if (current == null) {
                    current = new StringBuilder();
                    currentErr = r.stderr;
                }
                current.append(decode(from, to, r.stderr ? errCharset : outCharset));
            }
        }
        if (current != null) {
            chunks.add(chunk(currentErr, current));
        }
        return new FailureOutput(TestOutputState.CAPTURED, chunks, total, headLen + tailCount, dropped > 0);
    }

    private static OutputChunk chunk(boolean stderr, StringBuilder text) {
        return stderr ? OutputChunk.err(text.toString()) : OutputChunk.out(text.toString());
    }

    private String decode(long from, long to, Charset charset) {
        int n = (int) (to - from);
        byte[] bytes = new byte[n];
        for (int i = 0; i < n; i++) {
            long g = from + i;
            bytes[i] = g < headBytes ? head[(int) g] : ring[(int) ((g - headBytes) % tailBytes)];
        }
        return new String(bytes, charset);
    }
}
