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

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.citrusframework.distribution.logs.TestLogReader;
import org.citrusframework.distribution.model.TestFailureKind;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.TestOutputState;
import org.citrusframework.distribution.model.WorkerTestEventPayload;

/**
 * Writes standard Maven Surefire / Failsafe {@code TEST-<className>.xml} report files from remote worker events.
 * A test's captured output becomes its {@code <system-out>}/{@code <system-err>}, a class's own output the
 * suite-level ones. The partition's own output cannot be attributed to a class and is not written. When a partition's
 * log reached the per-batch cap, the first class of that partition gets a note saying so in its suite-level system-out.
 * Recorded {@link TestLogReader.Entry} objects are read while {@link #writeReports} runs, one test at a time, so
 * their readers must stay open until then.
 */
public final class SurefireReportWriter {

    private static final System.Logger LOG = System.getLogger(SurefireReportWriter.class.getName());
    private static final String DEFAULT_CLASS = "org.citrusframework.distribution.DistributedTests";

    private final Map<String, List<Recorded>> byClass = new LinkedHashMap<>();
    private final Map<String, List<TestLogReader.Entry>> classOutput = new LinkedHashMap<>();
    private final Map<String, StringBuilder> classNotes = new LinkedHashMap<>();
    private boolean unreadableWarned;

    private record Recorded(WorkerTestEventPayload event, TestLogReader.Entry output, String note) {
    }

    public void record(WorkerTestEventPayload event) {
        record(event, null);
    }

    /** Records a finished test with its captured output ({@code null} when there is none). */
    public synchronized void record(WorkerTestEventPayload event, TestLogReader.Entry output) {
        add(event, output, null);
    }

    /** Records a finished test whose system-out is {@code note}, for tests that have no captured output. */
    public synchronized void recordNote(WorkerTestEventPayload event, String note) {
        add(event, null, note);
    }

    /** Records the output of a class itself (for example {@code @BeforeAll}), written as the suite's system-out/err. */
    public synchronized void recordClassOutput(String className, TestLogReader.Entry output) {
        if (output != null) {
            classOutput.computeIfAbsent(classNameOf(className), k -> new ArrayList<>()).add(output);
        }
    }

    /** Records a partition's replayed events with the output {@code logs} holds for them. */
    public synchronized void recordPartition(List<WorkerTestEventPayload> events, RemoteResultReplayer.PartitionLogs logs) {
        TestLogReader reader = logs != null ? logs.reader() : null;
        boolean notCaptured = logs != null && logs.state() == TestOutputState.NOT_CAPTURED_IN_WORKER;
        Set<String> classes = new LinkedHashSet<>();
        for (WorkerTestEventPayload event : events) {
            if (notCaptured) {
                add(event, null, RemoteResultReplayer.AUTO_NOTE);
                continue;
            }
            TestLogReader.Entry output = reader != null && event.uniqueId() != null
                    ? reader.test(event.uniqueId()).orElse(null) : null;
            add(event, output, null);
            if (event.className() != null) {
                classes.add(event.className());
            }
        }
        if (reader != null && reader.batchLimitReached() && !classes.isEmpty()) {
            classNotes.computeIfAbsent(classNameOf(classes.iterator().next()), k -> new StringBuilder())
                    .append(RemoteResultReplayer.BATCH_LIMIT_NOTE).append(System.lineSeparator());
        }
        if (reader != null) {
            for (String className : classes) {
                reader.classEntry(className).ifPresent(entry -> recordClassOutput(className, entry));
            }
        }
    }

    private void add(WorkerTestEventPayload event, TestLogReader.Entry output, String note) {
        if (event == null || event.status() == TestOutcomeStatus.STARTED) {
            return;
        }
        byClass.computeIfAbsent(classNameOf(event.className()), k -> new ArrayList<>())
                .add(new Recorded(event, output, note));
    }

    private static String classNameOf(String className) {
        return className != null && !className.isBlank() ? className : DEFAULT_CLASS;
    }

    public synchronized void writeReports(Path reportDir) throws IOException {
        if (reportDir == null || byClass.isEmpty()) {
            return;
        }
        Files.createDirectories(reportDir);
        for (Map.Entry<String, List<Recorded>> entry : byClass.entrySet()) {
            String className = entry.getKey();
            Path target = reportDir.resolve("TEST-" + className + ".xml");
            try (Writer out = new BufferedWriter(Files.newBufferedWriter(target, StandardCharsets.UTF_8))) {
                writeSuite(out, className, entry.getValue());
            }
        }
    }

    private void writeSuite(Writer out, String className, List<Recorded> recorded) throws IOException {
        int failures = 0;
        int errors = 0;
        int skipped = 0;
        long totalMs = 0L;
        for (Recorded r : recorded) {
            WorkerTestEventPayload ev = r.event();
            totalMs += Math.max(0L, ev.durationMs());
            if (ev.status() == TestOutcomeStatus.FAILED) {
                if (isError(ev)) {
                    errors++;
                } else {
                    failures++;
                }
            } else if (ev.status() == TestOutcomeStatus.SKIPPED) {
                skipped++;
            }
        }

        out.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        out.write(String.format(Locale.ROOT,
                "<testsuite name=\"%s\" time=\"%.3f\" tests=\"%d\" errors=\"%d\" skipped=\"%d\" failures=\"%d\">\n",
                escapeXml(className), totalMs / 1000.0, recorded.size(), errors, skipped, failures));
        for (Recorded r : recorded) {
            writeTestCase(out, className, r);
        }
        writeOutput(out, "  ", "system-out", classText(className, false));
        writeOutput(out, "  ", "system-err", classText(className, true));
        out.write("</testsuite>\n");
    }

    private void writeTestCase(Writer out, String className, Recorded r) throws IOException {
        WorkerTestEventPayload ev = r.event();
        String testName = ev.testName() != null ? ev.testName() : ev.workUnitKey();
        out.write(String.format(Locale.ROOT, "  <testcase name=\"%s\" classname=\"%s\" time=\"%.3f\"",
                escapeXml(testName), escapeXml(className), Math.max(0L, ev.durationMs()) / 1000.0));
        String stdout = r.note() != null ? r.note() : entryText(r.output(), false);
        String stderr = entryText(r.output(), true);
        boolean hasOutput = !stdout.isEmpty() || !stderr.isEmpty();
        if (ev.status() == TestOutcomeStatus.PASSED && !hasOutput) {
            out.write("/>\n");
            return;
        }
        out.write(">\n");
        if (ev.status() == TestOutcomeStatus.SKIPPED) {
            out.write("    <skipped");
            if (ev.errorMessage() != null && !ev.errorMessage().isBlank()) {
                out.write(" message=\"" + escapeXml(ev.errorMessage()) + "\"");
            }
            out.write("/>\n");
        } else if (ev.status() != TestOutcomeStatus.PASSED) {
            boolean error = isError(ev);
            String tag = error ? "error" : "failure";
            out.write("    <" + tag);
            if (ev.errorMessage() != null && !ev.errorMessage().isBlank()) {
                out.write(" message=\"" + escapeXml(ev.errorMessage()) + "\"");
            }
            out.write(" type=\"" + escapeXml(typeOf(ev, error)) + "\">");
            if (ev.stackTrace() != null) {
                out.write(escapeXml(ev.stackTrace()));
            }
            out.write("</" + tag + ">\n");
        }
        writeOutput(out, "    ", "system-out", stdout);
        writeOutput(out, "    ", "system-err", stderr);
        out.write("  </testcase>\n");
    }

    private static void writeOutput(Writer out, String indent, String tag, String text) throws IOException {
        if (text == null || text.isEmpty()) {
            return;
        }
        out.write(indent + "<" + tag + "><![CDATA[");
        out.write(sanitize(text).replace("]]>", "]]]]><![CDATA[>"));
        out.write("]]></" + tag + ">\n");
    }

    private String classText(String className, boolean stderr) {
        StringBuilder text = new StringBuilder();
        if (!stderr && classNotes.containsKey(className)) {
            text.append(classNotes.get(className));
        }
        for (TestLogReader.Entry entry : classOutput.getOrDefault(className, List.of())) {
            text.append(entryText(entry, stderr));
        }
        return text.toString();
    }

    private String entryText(TestLogReader.Entry entry, boolean stderr) {
        if (entry == null) {
            return "";
        }
        try {
            return entry.text(stderr);
        } catch (IOException | RuntimeException e) {
            if (!unreadableWarned) {
                unreadableWarned = true;
                LOG.log(System.Logger.Level.WARNING,
                        "Could not read captured test output for the Surefire report ({0}); reporting without it", e.toString());
            }
            return "";
        }
    }

    private static boolean isError(WorkerTestEventPayload ev) {
        if (ev.failureKind() != null) {
            return ev.failureKind() == TestFailureKind.ERROR;
        }
        String type = firstLineClass(ev.stackTrace());
        if (type == null) {
            return false;
        }
        return !(type.endsWith("AssertionError") || type.endsWith("AssertionFailedError")
                || type.endsWith("ComparisonFailure") || type.endsWith("MultipleFailuresError"));
    }

    private static String typeOf(WorkerTestEventPayload ev, boolean error) {
        String type = firstLineClass(ev.stackTrace());
        if (type != null) {
            return type;
        }
        return error ? "java.lang.Throwable" : "java.lang.AssertionError";
    }

    /** Class name of the first stack trace line ({@code Class: message}), or {@code null} when it has none. */
    private static String firstLineClass(String stackTrace) {
        if (stackTrace == null) {
            return null;
        }
        String line = stackTrace.strip();
        int end = line.indexOf('\n');
        if (end >= 0) {
            line = line.substring(0, end);
        }
        int colon = line.indexOf(':');
        String name = (colon >= 0 ? line.substring(0, colon) : line).strip();
        return name.isEmpty() || name.chars().anyMatch(Character::isWhitespace) ? null : name;
    }

    /** Replaces characters XML 1.0 cannot carry (including unpaired surrogates) with U+FFFD. */
    static String sanitize(String s) {
        StringBuilder sb = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok;
            if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                if (sb != null) {
                    sb.append(c).append(s.charAt(i + 1));
                }
                i++;
                continue;
            }
            ok = c == 0x9 || c == 0xA || c == 0xD || (c >= 0x20 && c <= 0xD7FF) || (c >= 0xE000 && c <= 0xFFFD);
            if (!ok && sb == null) {
                sb = new StringBuilder(s.length()).append(s, 0, i);
            }
            if (sb != null) {
                sb.append(ok ? c : '\uFFFD');
            }
        }
        return sb == null ? s : sb.toString();
    }

    private static String escapeXml(String s) {
        if (s == null) {
            return "";
        }
        return sanitize(s).replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }
}
