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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.OutputChunk;
import org.citrusframework.distribution.model.TestOutputState;

/**
 * Collects the output of one test, keeping only the first {@code headBytes} and the last {@code tailBytes}.
 * Memory use is bounded by head + tail plus a bounded list of stream runs. {@link #write} is synchronized so
 * several threads may write for one test.
 */
public class FailureOutputCollector {

    private static final int COMPACT_THRESHOLD = 1024;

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
    private byte[] head = new byte[0];
    private int headLen;
    private byte[] ring;
    private long total;
    private final List<Run> runs = new ArrayList<>();

    public FailureOutputCollector(int headBytes, int tailBytes) {
        this.headBytes = Math.max(0, headBytes);
        this.tailBytes = Math.max(0, tailBytes);
    }

    public synchronized void write(boolean stderr, byte[] b, int off, int len) {
        if (len <= 0) {
            return;
        }
        Run last = runs.isEmpty() ? null : runs.get(runs.size() - 1);
        if (last != null && last.stderr == stderr) {
            last.end = total + len;
        } else {
            runs.add(new Run(stderr, total, total + len));
            if (runs.size() > COMPACT_THRESHOLD) {
                compactRuns(total + len);
            }
        }

        int i = 0;
        if (headLen < headBytes) {
            int n = Math.min(len, headBytes - headLen);
            if (head.length < headLen + n) {
                head = java.util.Arrays.copyOf(head, Math.min(headBytes, Math.max(headLen + n, head.length * 2)));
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

    /** Drops runs that lie entirely in the discarded middle so tiny alternating writes stay bounded. */
    private void compactRuns(long newTotal) {
        long tailStart = newTotal - tailBytes;
        runs.removeIf(r -> r.start >= headBytes && r.end <= tailStart);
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
        for (Run r : runs) {
            for (int part = 0; part < 2; part++) {
                long from = part == 0 ? r.start : Math.max(r.start, tailStart);
                long to = part == 0 ? Math.min(r.end, headLen) : r.end;
                if (part == 1 && tailCount == 0) {
                    break;
                }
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
                current.append(decode(from, to));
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

    private String decode(long from, long to) {
        int n = (int) (to - from);
        byte[] bytes = new byte[n];
        for (int i = 0; i < n; i++) {
            long g = from + i;
            bytes[i] = g < headBytes ? head[(int) g] : ring[(int) ((g - headBytes) % tailBytes)];
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
