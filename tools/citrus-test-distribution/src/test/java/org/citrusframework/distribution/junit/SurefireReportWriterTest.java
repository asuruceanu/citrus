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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import javax.xml.parsers.DocumentBuilderFactory;

import org.citrusframework.distribution.config.DistributionSettings.OutputCaptureMode;
import org.citrusframework.distribution.logs.TestLogFormat.EntryKind;
import org.citrusframework.distribution.logs.TestLogReader;
import org.citrusframework.distribution.logs.TestLogWriter;
import org.citrusframework.distribution.model.TestFailureKind;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import static org.assertj.core.api.Assertions.assertThat;

class SurefireReportWriterTest {

    private static final String CLASS = "com.acme.SampleIT";

    @TempDir
    Path tempDir;

    @Test
    void writesSystemOutAndSystemErr() throws Exception {
        Path log = writeLog(w -> {
            int id = w.open(EntryKind.TEST, "u1", CLASS, "ok()");
            put(w, id, false, "hello out\n");
            put(w, id, true, "hello err\n");
            w.finish(id, false);
        });
        SurefireReportWriter writer = new SurefireReportWriter();
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            writer.record(event("u1", "ok()", TestOutcomeStatus.PASSED, null, null), reader.test("u1").orElseThrow());
            writer.record(event("u2", "quiet()", TestOutcomeStatus.PASSED, null, null), null);
            writer.writeReports(tempDir.resolve("reports"));
        }

        Document doc = parse();
        Element ok = testcase(doc, "ok()");
        assertThat(text(ok, "system-out")).isEqualTo("hello out\n");
        assertThat(text(ok, "system-err")).isEqualTo("hello err\n");
        assertThat(testcase(doc, "quiet()").getChildNodes().getLength()).isZero();
    }

    @Test
    void countsUnexpectedExceptionAsError() throws Exception {
        SurefireReportWriter writer = new SurefireReportWriter();
        writer.record(event("u1", "assertion()", TestOutcomeStatus.FAILED, TestFailureKind.ASSERTION,
                "java.lang.AssertionError: nope\n\tat x"), null);
        writer.record(event("u2", "error()", TestOutcomeStatus.FAILED, TestFailureKind.ERROR,
                "java.lang.IllegalStateException: boom\n\tat y"), null);
        writer.writeReports(tempDir.resolve("reports"));

        Document doc = parse();
        Element suite = doc.getDocumentElement();
        assertThat(suite.getAttribute("errors")).isEqualTo("1");
        assertThat(suite.getAttribute("failures")).isEqualTo("1");
        assertThat(testcase(doc, "error()").getElementsByTagName("error").getLength()).isEqualTo(1);
        assertThat(((Element) testcase(doc, "error()").getElementsByTagName("error").item(0)).getAttribute("type"))
                .isEqualTo("java.lang.IllegalStateException");
        assertThat(testcase(doc, "assertion()").getElementsByTagName("failure").getLength()).isEqualTo(1);
    }

    @Test
    void classifiesByStackTraceWhenFailureKindIsMissing() throws Exception {
        SurefireReportWriter writer = new SurefireReportWriter();
        writer.record(event("u1", "a()", TestOutcomeStatus.FAILED, null,
                "org.opentest4j.AssertionFailedError: x\n\tat a"), null);
        writer.record(event("u2", "b()", TestOutcomeStatus.FAILED, null,
                "java.io.IOException: x\n\tat a"), null);
        writer.record(event("u3", "c()", TestOutcomeStatus.FAILED, null, null), null);
        writer.writeReports(tempDir.resolve("reports"));

        Element suite = parse().getDocumentElement();
        assertThat(suite.getAttribute("errors")).isEqualTo("1");
        assertThat(suite.getAttribute("failures")).isEqualTo("2");
    }

    @Test
    void escapesCdataTerminatorAndInvalidXmlChars() throws Exception {
        Path log = writeLog(w -> {
            int id = w.open(EntryKind.TEST, "u1", CLASS, "odd()");
            put(w, id, false, "a]]>b\u0000c");
            w.finish(id, false);
        });
        SurefireReportWriter writer = new SurefireReportWriter();
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            writer.record(event("u1", "odd()", TestOutcomeStatus.FAILED, TestFailureKind.ERROR,
                    "java.lang.Error: bad\u0001 \ud800 ]]> <x>"), reader.test("u1").orElseThrow());
            writer.writeReports(tempDir.resolve("reports"));
        }

        Document doc = parse();
        Element odd = testcase(doc, "odd()");
        assertThat(text(odd, "system-out")).isEqualTo("a]]>b�c");
        assertThat(text(odd, "error")).isEqualTo("java.lang.Error: bad� � ]]> <x>");
    }

    @Test
    void recordsAutoNoteAndClassOutput() throws Exception {
        Path log = writeLog(w -> {
            int id = w.open(EntryKind.CLASS, CLASS, CLASS, CLASS);
            put(w, id, false, "class out\n");
            put(w, id, true, "class err\n");
            w.finish(id, false);
        });
        SurefireReportWriter writer = new SurefireReportWriter();
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            writer.recordNote(event("u1", "t()", TestOutcomeStatus.PASSED, null, null), RemoteResultReplayer.AUTO_NOTE);
            writer.recordClassOutput(CLASS, reader.classEntry(CLASS).orElseThrow());
            writer.writeReports(tempDir.resolve("reports"));
        }

        Document doc = parse();
        assertThat(text(testcase(doc, "t()"), "system-out")).isEqualTo(RemoteResultReplayer.AUTO_NOTE);
        assertThat(text(doc.getDocumentElement(), "system-out")).isEqualTo("class out\n");
        assertThat(text(doc.getDocumentElement(), "system-err")).isEqualTo("class err\n");
    }

    @Test
    void addsTheBatchLimitNoteToTheFirstClassSuiteOutput() throws Exception {
        String other = "com.acme.OtherIT";
        Path log = tempDir.resolve("capped.log.gz");
        byte[] noise = new byte[256 * 1024];
        new java.util.Random(7).nextBytes(noise);
        try (TestLogWriter w = new TestLogWriter(log, OutputCaptureMode.ALL, TestLogWriter.PER_ENTRY_CAP, 64 * 1024)) {
            int id = w.open(EntryKind.TEST, "u1", CLASS, "t()");
            w.write(id, false, noise, 0, noise.length);
            w.finish(id, false);
        }
        SurefireReportWriter writer = new SurefireReportWriter();
        try (TestLogReader reader = TestLogReader.index(log, tempDir)) {
            assertThat(reader.batchLimitReached()).isTrue();
            WorkerTestEventPayload otherEvent = new WorkerTestEventPayload("p1", "s1", 1, "unit", other, "o()",
                    TestOutcomeStatus.PASSED, 5L, null, null, List.of(), "u2", null, null);
            writer.recordPartition(List.of(event("u1", "t()", TestOutcomeStatus.PASSED, null, null), otherEvent),
                    new RemoteResultReplayer.PartitionLogs(reader, org.citrusframework.distribution.model.TestOutputState.CAPTURED));
            writer.writeReports(tempDir.resolve("reports"));
        }

        String note = "[output limit for this batch reached; later output was not kept]";
        assertThat(text(parse().getDocumentElement(), "system-out")).isEqualTo(note + System.lineSeparator());
        String otherReport = Files.readString(tempDir.resolve("reports").resolve("TEST-" + other + ".xml"));
        assertThat(otherReport).doesNotContain(note);
    }

    private Document parse() throws Exception {
        return DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(tempDir.resolve("reports").resolve("TEST-" + CLASS + ".xml").toFile());
    }

    private static Element testcase(Document doc, String name) {
        NodeList cases = doc.getElementsByTagName("testcase");
        for (int i = 0; i < cases.getLength(); i++) {
            Element e = (Element) cases.item(i);
            if (name.equals(e.getAttribute("name"))) {
                return e;
            }
        }
        throw new AssertionError("no testcase " + name);
    }

    /** Text of the direct child element {@code tag}. */
    private static String text(Element parent, String tag) {
        for (var n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && e.getTagName().equals(tag)) {
                return e.getTextContent();
            }
        }
        throw new AssertionError("no child " + tag);
    }

    private static WorkerTestEventPayload event(String uniqueId, String name, TestOutcomeStatus status,
                                                TestFailureKind kind, String stackTrace) {
        return new WorkerTestEventPayload("p1", "s1", 1, "unit", CLASS, name, status, 5L,
                status == TestOutcomeStatus.FAILED ? "msg" : null, stackTrace, List.of(), uniqueId, kind, null);
    }

    private Path writeLog(LogContent content) throws Exception {
        Path log = Files.createTempFile(tempDir, "batch-", ".log.gz");
        try (TestLogWriter w = new TestLogWriter(log, OutputCaptureMode.ALL, TestLogWriter.PER_ENTRY_CAP,
                TestLogWriter.BATCH_CAP)) {
            content.write(w);
        }
        return log;
    }

    private static void put(TestLogWriter w, int entry, boolean stderr, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        w.write(entry, stderr, bytes, 0, bytes.length);
    }

    @FunctionalInterface
    private interface LogContent {
        void write(TestLogWriter writer) throws Exception;
    }
}
