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

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.stream.Stream;

import org.citrusframework.distribution.config.DistributionSettings.OutputCaptureMode;
import org.citrusframework.distribution.logs.TestLogFormat.EntryKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class TestLogWriterReaderTest {

    private static final int KIB = 1024;
    private static final int MIB = 1024 * KIB;

    @TempDir
    Path tempDir;

    @Test
    void roundTripsTwoInterleavedTests() throws Exception {
        Path log = tempDir.resolve("batch.log.gz");
        try (TestLogWriter writer = new TestLogWriter(log, OutputCaptureMode.ALL,
                TestLogWriter.PER_ENTRY_CAP, TestLogWriter.BATCH_CAP)) {
            int a = writer.open(EntryKind.TEST, "[engine:junit]/[class:A]/[method:a()]", "A", "a()");
            int b = writer.open(EntryKind.TEST, "[engine:junit]/[class:B]/[method:b()]", "B", "b()");
            write(writer, a, false, "A1 line\n");
            write(writer, b, false, "B1 line\n");
            write(writer, a, true, "A err\n");
            write(writer, a, false, "A2 line\n");
            write(writer, b, false, "B2 line\n");
            writer.finish(a, false);
            writer.finish(b, false);
            writer.close();
            assertThat(writer.hasOutput()).isTrue();
        }

        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            TestLogReader.Entry a = reader.test("[engine:junit]/[class:A]/[method:a()]").orElseThrow();
            assertThat(a.text(false)).isEqualTo("A1 line\nA2 line\n");
            assertThat(a.text(true)).isEqualTo("A err\n");
            StringBuilder out = new StringBuilder();
            StringBuilder err = new StringBuilder();
            a.copyTo(out, err);
            assertThat(out).hasToString("A1 line\nA2 line\n");
            assertThat(err).hasToString("A err\n");
            assertThat(reader.test("[engine:junit]/[class:B]/[method:b()]").orElseThrow().text(false))
                    .isEqualTo("B1 line\nB2 line\n");
            assertThat(reader.batchLimitReached()).isFalse();
        }
    }

    @Test
    void copiesMultibyteTextSplitAcrossReadsAndSegmentsAsDecodedCharacters() throws Exception {
        Path log = tempDir.resolve("batch.log.gz");
        String text = "\u00e4\u20ac\uD83D\uDE00 ".repeat(3_000);
        String errText = "\u00f6\u20ac\uD83D\uDE01 ".repeat(1_000);
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        byte[] errBytes = errText.getBytes(StandardCharsets.UTF_8);
        assertThat(bytes.length).isGreaterThan(8 * KIB);
        assertThat((bytes.length + 1000) / 1001 * 347).isGreaterThanOrEqualTo(errBytes.length);
        try (TestLogWriter writer = new TestLogWriter(log, OutputCaptureMode.ALL,
                TestLogWriter.PER_ENTRY_CAP, TestLogWriter.BATCH_CAP)) {
            int a = writer.open(EntryKind.TEST, "a", "C", "a()");
            int other = writer.open(EntryKind.TEST, "other", "C", "other()");
            // 1001-byte pieces split characters; the other test's writes in between end every segment mid-character
            for (int off = 0, piece = 0; off < bytes.length; off += 1001, piece++) {
                writer.write(a, false, bytes, off, Math.min(1001, bytes.length - off));
                if (piece % 3 == 0) {
                    write(writer, other, false, "x");
                }
                int errOff = piece * 347;
                if (errOff < errBytes.length) {
                    writer.write(a, true, errBytes, errOff, Math.min(347, errBytes.length - errOff));
                }
            }
            writer.finish(a, false);
            writer.finish(other, false);
        }

        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            java.nio.charset.Charset utf16 = StandardCharsets.UTF_16LE;
            java.io.PrintStream outStream = new java.io.PrintStream(out, true, utf16);
            java.io.PrintStream errStream = new java.io.PrintStream(err, true, utf16);
            reader.test("a").orElseThrow().copyTo(outStream, errStream);
            outStream.flush();
            errStream.flush();
            assertThat(out.toString(utf16)).isEqualTo(text);
            assertThat(err.toString(utf16)).isEqualTo(errText);
            assertThat(reader.test("a").orElseThrow().text(false)).isEqualTo(text);
        }
    }

    @Test
    void keepsHeadAndTailOfOversizedTest() throws Exception {
        Path log = tempDir.resolve("batch.log.gz");
        byte[] payload = asciiPayload(3 * MIB, 7);
        try (TestLogWriter writer = new TestLogWriter(log, OutputCaptureMode.ALL, MIB, 256L * KIB,
                TestLogWriter.BATCH_CAP)) {
            int id = writer.open(EntryKind.TEST, "t", "C", "t()");
            for (int off = 0; off < payload.length; off += 1000) {
                writer.write(id, false, payload, off, Math.min(1000, payload.length - off));
            }
            writer.finish(id, false);
        }

        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            String text = reader.test("t").orElseThrow().text(false);
            String full = new String(payload, StandardCharsets.US_ASCII);
            String note = "[output truncated, 2097152 bytes dropped]\n";
            assertThat(text).startsWith(full.substring(0, 768 * KIB));
            assertThat(text).endsWith(full.substring(full.length() - 256 * KIB));
            assertThat(text).contains(note);
            assertThat(text).hasSize(MIB + note.length());
        }
    }

    @Test
    void stopsAtBatchCapAndRecordsIt() throws Exception {
        Path log = tempDir.resolve("batch.log.gz");
        long cap = 64L * KIB;
        Random random = new Random(42);
        try (TestLogWriter writer = new TestLogWriter(log, OutputCaptureMode.ALL,
                TestLogWriter.PER_ENTRY_CAP, TestLogWriter.TAIL_BYTES, cap)) {
            for (int t = 0; t < 4; t++) {
                int id = writer.open(EntryKind.TEST, "t" + t, "C", "t" + t);
                byte[] chunk = new byte[4 * KIB];
                for (int i = 0; i < 32; i++) {
                    random.nextBytes(chunk);
                    writer.write(id, i % 3 == 0, chunk, 0, chunk.length);
                }
                writer.finish(id, false);
            }
        }

        assertThat(Files.size(log)).isLessThanOrEqualTo(cap + 16 * KIB);
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            assertThat(reader.batchLimitReached()).isTrue();
            assertThat(reader.test("t0")).isPresent();
        }
    }

    @Test
    void emptyLogDeletesFile() throws Exception {
        Path log = tempDir.resolve("batch.log.gz");
        TestLogWriter writer = new TestLogWriter(log, OutputCaptureMode.ALL,
                TestLogWriter.PER_ENTRY_CAP, TestLogWriter.BATCH_CAP);
        int id = writer.open(EntryKind.TEST, "t", "C", "t()");
        writer.finish(id, false);
        writer.close();

        assertThat(writer.hasOutput()).isFalse();
        assertThat(log).doesNotExist();
        assertThat(listDir()).isEmpty();
    }

    @Test
    void failedModeKeepsOnlyFailedTests() throws Exception {
        Path log = tempDir.resolve("batch.log.gz");
        try (TestLogWriter writer = new TestLogWriter(log, OutputCaptureMode.FAILED,
                TestLogWriter.PER_ENTRY_CAP, TestLogWriter.BATCH_CAP)) {
            int passed = writer.open(EntryKind.TEST, "passed", "C", "passed()");
            int failed = writer.open(EntryKind.TEST, "failed", "C", "failed()");
            write(writer, passed, false, "passing output\n");
            write(writer, failed, false, "failing output\n");
            write(writer, failed, true, "boom\n");
            writer.finish(passed, false);
            writer.finish(failed, true);
            writer.close();
            assertThat(writer.hasOutput()).isTrue();
        }

        assertThat(listDir()).containsExactly(log.getFileName().toString());
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            assertThat(reader.test("passed")).isEmpty();
            TestLogReader.Entry failed = reader.test("failed").orElseThrow();
            assertThat(failed.text(false)).isEqualTo("failing output\n");
            assertThat(failed.text(true)).isEqualTo("boom\n");
        }
    }

    @Test
    void readsTruncatedLogUpToLastCompleteRecord() throws Exception {
        Path log = tempDir.resolve("batch.log.gz");
        byte[] first = asciiPayload(100 * KIB, 1);
        byte[] second = asciiPayload(100 * KIB, 2);
        try (TestLogWriter writer = new TestLogWriter(log, OutputCaptureMode.ALL,
                TestLogWriter.PER_ENTRY_CAP, TestLogWriter.BATCH_CAP)) {
            int a = writer.open(EntryKind.TEST, "a", "C", "a()");
            writer.write(a, false, first, 0, first.length);
            writer.finish(a, false);
            int b = writer.open(EntryKind.TEST, "b", "C", "b()");
            writer.write(b, false, second, 0, second.length);
            writer.finish(b, false);
        }

        byte[] bytes = Files.readAllBytes(log);
        Path cut = tempDir.resolve("cut.log.gz");
        Files.write(cut, Arrays.copyOf(bytes, bytes.length - 100));

        Path spoolDir = Files.createDirectory(tempDir.resolve("spool"));
        try (TestLogReader reader = TestLogReader.index(cut, spoolDir)) {
            assertThat(reader.test("a").orElseThrow().text(false))
                    .isEqualTo(new String(first, StandardCharsets.US_ASCII));
            // only the end of the deflate stream is cut: b's entry record survives, its last chunk and finish do not
            TestLogReader.Entry b = reader.test("b").orElseThrow();
            assertThat(b.finished()).isFalse();
            String partial = b.text(false);
            assertThat(partial).hasSizeLessThan(second.length);
            assertThat(new String(second, StandardCharsets.US_ASCII)).startsWith(partial);
        }
        assertThat(spoolDir).isEmptyDirectory();
    }

    @Test
    void flushMakesWrittenOutputReadableWithoutClose() throws Exception {
        Path log = tempDir.resolve("batch.log.gz");
        TestLogWriter writer = new TestLogWriter(log, OutputCaptureMode.ALL,
                TestLogWriter.PER_ENTRY_CAP, TestLogWriter.BATCH_CAP);
        try {
            int a = writer.open(EntryKind.TEST, "a", "C", "a()");
            write(writer, a, false, "finished line\n");
            writer.finish(a, false);
            int b = writer.open(EntryKind.TEST, "b", "C", "b()");
            write(writer, b, false, "running line\n");
            writer.flush();

            // A crashed JVM leaves the file as it is now: no gzip trailer, entry b unfinished.
            Path copy = Files.copy(log, tempDir.resolve("crashed.log.gz"));
            Path spoolDir = Files.createDirectory(tempDir.resolve("spool"));
            try (TestLogReader reader = TestLogReader.index(copy, spoolDir)) {
                assertThat(reader.test("a").orElseThrow().text(false)).isEqualTo("finished line\n");
                assertThat(reader.test("b").orElseThrow().text(false)).isEqualTo("running line\n");
            }
        } finally {
            writer.close();
        }
    }

    @Test
    void interruptedWritersKeepTheLog() throws Exception {
        for (OutputCaptureMode mode : new OutputCaptureMode[] {OutputCaptureMode.ALL, OutputCaptureMode.FAILED}) {
            Path log = tempDir.resolve("interrupted-" + mode + ".log.gz");
            TestLogWriter writer = new TestLogWriter(log, mode, TestLogWriter.PER_ENTRY_CAP, TestLogWriter.BATCH_CAP);
            java.util.concurrent.atomic.AtomicReference<Throwable> error = new java.util.concurrent.atomic.AtomicReference<>();
            Thread interrupted = new Thread(() -> {
                Thread.currentThread().interrupt();
                try {
                    int a = writer.open(EntryKind.TEST, "a", "C", "a()");
                    // More than one chunk, so data reaches the file while the interrupt flag is set.
                    write(writer, a, false, "interrupted line\n" + "x".repeat(64 * KIB) + "\n");
                    writer.flush();
                    writer.finish(a, true);
                    writer.flush();
                } catch (Throwable t) {
                    error.set(t);
                }
            });
            interrupted.start();
            interrupted.join();
            assertThat(error.get()).isNull();
            writer.close();

            assertThat(writer.hasOutput()).as(mode.name()).isTrue();
            Path spoolDir = Files.createDirectories(tempDir.resolve("spool-" + mode));
            try (TestLogReader reader = TestLogReader.index(log, spoolDir)) {
                assertThat(reader.test("a").orElseThrow().text(false)).as(mode.name()).startsWith("interrupted line\n");
            }
        }
    }

    @Test
    void logWithoutOutputNeverReachesTheDisk() throws Exception {
        Path log = tempDir.resolve("batch.log.gz");
        TestLogWriter writer = new TestLogWriter(log, OutputCaptureMode.ALL,
                TestLogWriter.PER_ENTRY_CAP, TestLogWriter.BATCH_CAP);
        int a = writer.open(EntryKind.TEST, "a", "C", "a()");
        writer.flush();
        // A JVM dying now must not leave a header-only gzip behind.
        assertThat(log).doesNotExist();
        writer.finish(a, false);
        writer.close();
        assertThat(log).doesNotExist();
        assertThat(writer.hasOutput()).isFalse();
    }

    private static void write(TestLogWriter writer, int id, boolean stderr, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        writer.write(id, stderr, bytes, 0, bytes.length);
    }

    private static byte[] asciiPayload(int size, long seed) {
        Random random = new Random(seed);
        byte[] bytes = new byte[size];
        for (int i = 0; i < size; i++) {
            bytes[i] = (byte) ('a' + random.nextInt(26));
        }
        return bytes;
    }

    private java.util.List<String> listDir() throws Exception {
        try (Stream<Path> files = Files.list(tempDir)) {
            return files.map(path -> path.getFileName().toString()).toList();
        }
    }
}
