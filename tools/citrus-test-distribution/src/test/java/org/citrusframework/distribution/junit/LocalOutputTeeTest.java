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

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import org.citrusframework.distribution.config.DistributionSettings.OutputCaptureMode;
import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.TestOutputState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LocalOutputTeeTest {

    private PrintStream originalOut;
    private PrintStream originalErr;
    private ByteArrayOutputStream outBytes;
    private ByteArrayOutputStream errBytes;
    private PrintStream fakeOut;
    private PrintStream fakeErr;

    @BeforeEach
    void setUp() {
        originalOut = System.out;
        originalErr = System.err;
        outBytes = new ByteArrayOutputStream();
        errBytes = new ByteArrayOutputStream();
        fakeOut = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
        fakeErr = new PrintStream(errBytes, true, StandardCharsets.UTF_8);
        System.setOut(fakeOut);
        System.setErr(fakeErr);
    }

    @AfterEach
    void tearDown() {
        System.setOut(originalOut);
        System.setErr(originalErr);
    }

    @Test
    void forwardsEverythingToOriginalStreams() {
        try (LocalOutputTee tee = LocalOutputTee.install(OutputCaptureMode.ALL)) {
            System.out.println("before any test");
            tee.testStarted("t1");
            System.out.print("hello ");
            System.out.println("world");
            System.err.println("oops");
            tee.testFinished("t1", false);
            System.out.println("after");
        }
        assertThat(outBytes.toString(StandardCharsets.UTF_8))
                .isEqualTo("before any test\nhello world\nafter\n".replace("\n", System.lineSeparator()));
        assertThat(errBytes.toString(StandardCharsets.UTF_8)).isEqualTo("oops" + System.lineSeparator());
    }

    @Test
    void failedLocalTestCarriesTrimmedOutput() {
        try (LocalOutputTee tee = LocalOutputTee.install(OutputCaptureMode.ALL)) {
            tee.testStarted("t1");
            System.out.println("first line");
            System.err.println("an error");
            System.out.print("x".repeat(100_000));
            System.out.println("LAST");
            FailureOutput output = tee.testFinished("t1", true);

            assertThat(output.state()).isEqualTo(TestOutputState.CAPTURED);
            assertThat(output.truncated()).isTrue();
            assertThat(output.keptBytes()).isLessThanOrEqualTo(64 * 1024);
            String all = output.chunks().stream().map(c -> c.text() == null ? "" : c.text()).reduce("", String::concat);
            assertThat(all).contains("first line").contains("an error").contains("LAST");
        }
    }

    @Test
    void usesTheCharsetOfTheStreamsItReplaces() {
        java.nio.charset.Charset utf16 = StandardCharsets.UTF_16LE;
        System.setOut(new PrintStream(outBytes, true, utf16));
        System.setErr(new PrintStream(errBytes, true, StandardCharsets.UTF_16BE));
        String text = "gr\u00fc\u00df \u20ac \uD83D\uDE00";
        try (LocalOutputTee tee = LocalOutputTee.install(OutputCaptureMode.ALL)) {
            tee.testStarted("t1");
            System.out.print(text);
            System.err.print(text);
            FailureOutput output = tee.testFinished("t1", true);

            assertThat(output.chunks()).extracting(c -> c.text()).containsExactly(text, text);
        }
        assertThat(outBytes.toString(utf16)).isEqualTo(text);
        assertThat(errBytes.toString(StandardCharsets.UTF_16BE)).isEqualTo(text);
    }

    @Test
    void passedLocalTestCarriesNoOutput() {
        try (LocalOutputTee tee = LocalOutputTee.install(OutputCaptureMode.ALL)) {
            tee.testStarted("t1");
            System.out.println("noise");
            assertThat(tee.testFinished("t1", false)).isNull();
        }
    }

    @Test
    void restoresStreamsOnClose() {
        LocalOutputTee tee = LocalOutputTee.install(OutputCaptureMode.FAILED);
        assertThat(System.out).isNotSameAs(fakeOut);
        assertThat(System.err).isNotSameAs(fakeErr);
        tee.close();
        assertThat(System.out).isSameAs(fakeOut);
        assertThat(System.err).isSameAs(fakeErr);
    }

    @Test
    void doesNotRestoreStreamsReplacedByOthers() {
        LocalOutputTee tee = LocalOutputTee.install(OutputCaptureMode.ALL);
        PrintStream other = new PrintStream(new ByteArrayOutputStream());
        System.setOut(other);
        tee.close();
        assertThat(System.out).isSameAs(other);
        assertThat(System.err).isSameAs(fakeErr);
    }

    @Test
    void modeNoneInstallsNothingAndMarksFailuresDisabled() {
        try (LocalOutputTee tee = LocalOutputTee.install(OutputCaptureMode.NONE)) {
            assertThat(System.out).isSameAs(fakeOut);
            tee.testStarted("t1");
            System.out.println("x");
            assertThat(tee.testFinished("t1", true).state()).isEqualTo(TestOutputState.DISABLED);
            assertThat(tee.testFinished("t2", false)).isNull();
        }
    }

    @Test
    void unboundThreadWritesGoToTheSingleRunningTest() throws Exception {
        try (LocalOutputTee tee = LocalOutputTee.install(OutputCaptureMode.ALL)) {
            tee.testStarted("t1");
            Thread other = new Thread(() -> System.out.println("from elsewhere"));
            // a thread started before the binding would not inherit it; simulate by a pool-like fresh thread
            other.start();
            other.join();
            FailureOutput output = tee.testFinished("t1", true);
            assertThat(output.chunks().get(0).text()).contains("from elsewhere");
        }
    }
}
