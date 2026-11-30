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

/**
 * Binary format of a per-batch test log: a gzip ({@code Deflater.BEST_SPEED}) stream of
 * {@link java.io.DataOutputStream} records that starts with {@link #MAGIC}.
 * <ul>
 *     <li>{@code 'E'} entry: int id, byte kind, UTF key, UTF className, UTF name</li>
 *     <li>{@code 'O'} / {@code 'R'} stdout / stderr chunk: int id, int length, bytes</li>
 *     <li>{@code 'G'} gap: int id, long droppedBytes</li>
 *     <li>{@code 'F'} entry finished: int id, long totalBytes</li>
 *     <li>{@code 'L'} batch limit reached: long droppedBytes so far</li>
 * </ul>
 * Keys: test entries use the JUnit unique id, class entries the class name, the partition entry {@code ""}.
 */
public final class TestLogFormat {

    public static final byte[] MAGIC = "CTL1".getBytes(StandardCharsets.US_ASCII);

    public static final byte ENTRY = 'E';
    public static final byte STDOUT = 'O';
    public static final byte STDERR = 'R';
    public static final byte GAP = 'G';
    public static final byte FINISHED = 'F';
    public static final byte BATCH_LIMIT = 'L';

    /** Largest chunk the writer emits; the reader rejects anything larger as corrupt. */
    public static final int MAX_CHUNK = 8 * 1024;

    private TestLogFormat() {
    }

    /** Text written in place of dropped output, followed by {@code \n}. */
    public static String gapNote(long droppedBytes) {
        return "[output truncated, " + droppedBytes + " bytes dropped]\n";
    }

    /** What a log entry belongs to. */
    public enum EntryKind {
        TEST,
        CLASS,
        PARTITION;

        byte code() {
            return (byte) ordinal();
        }

        static EntryKind fromCode(byte code) {
            EntryKind[] kinds = values();
            if (code < 0 || code >= kinds.length) {
                throw new IllegalArgumentException("Unknown log entry kind " + code);
            }
            return kinds[code];
        }
    }
}
