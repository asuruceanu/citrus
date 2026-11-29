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
import java.util.List;

import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.OutputChunk;
import org.citrusframework.distribution.model.TestOutputState;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FailureOutputCollectorTest {

    private static void write(FailureOutputCollector c, boolean err, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        c.write(err, b, 0, b.length);
    }

    @Test
    void emptyCollectorReportsEmpty() {
        FailureOutput out = new FailureOutputCollector(32768, 32768).toFailureOutput();
        assertThat(out.state()).isEqualTo(TestOutputState.EMPTY);
        assertThat(out.chunks()).isEmpty();
    }

    @Test
    void keepsStreamsInPrintOrder() {
        FailureOutputCollector c = new FailureOutputCollector(32768, 32768);
        write(c, false, "a");
        write(c, true, "b");
        write(c, false, "c");
        FailureOutput out = c.toFailureOutput();
        assertThat(out.state()).isEqualTo(TestOutputState.CAPTURED);
        assertThat(out.chunks()).containsExactly(OutputChunk.out("a"), OutputChunk.err("b"), OutputChunk.out("c"));
        assertThat(out.totalBytes()).isEqualTo(3);
        assertThat(out.keptBytes()).isEqualTo(3);
        assertThat(out.truncated()).isFalse();
    }

    @Test
    void trimsTo32KiBHeadAndTail() {
        FailureOutputCollector c = new FailureOutputCollector(32768, 32768);
        byte[] data = new byte[200 * 1024];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) ('a' + (i / 1024) % 26);
        }
        c.write(false, data, 0, data.length);
        FailureOutput out = c.toFailureOutput();
        assertThat(out.keptBytes()).isEqualTo(65536);
        assertThat(out.totalBytes()).isEqualTo(200 * 1024);
        assertThat(out.truncated()).isTrue();
        List<OutputChunk> chunks = out.chunks();
        assertThat(chunks).hasSize(3);
        assertThat(chunks.get(1).isGap()).isTrue();
        assertThat(chunks.get(1).droppedBytes()).isEqualTo(139264L);
        assertThat(chunks.get(0).text()).isEqualTo(new String(data, 0, 32768, StandardCharsets.UTF_8));
        assertThat(chunks.get(2).text()).isEqualTo(new String(data, data.length - 32768, 32768, StandardCharsets.UTF_8));
    }

    @Test
    void tinyAlternatingWritesStayBounded() {
        FailureOutputCollector c = new FailureOutputCollector(32768, 32768);
        int total = 1024 * 1024 + 7;
        for (int i = 0; i < total; i++) {
            byte[] b = {(byte) ('a' + i % 26)};
            c.write(i % 2 == 1, b, 0, 1);
            assertThat(c.runCount()).isLessThanOrEqualTo(32768 + 32768 + 1);
        }
        FailureOutput out = c.toFailureOutput();
        assertThat(out.totalBytes()).isEqualTo(total);
        assertThat(out.keptBytes()).isEqualTo(65536);
        assertThat(out.truncated()).isTrue();
        List<OutputChunk> chunks = out.chunks();
        assertThat(chunks).hasSize(65536 + 1);
        assertThat(chunks.get(0)).isEqualTo(OutputChunk.out("a"));
        assertThat(chunks.get(1)).isEqualTo(OutputChunk.err("b"));
        assertThat(chunks.get(32768).isGap()).isTrue();
        assertThat(chunks.get(32768).droppedBytes()).isEqualTo((long) total - 65536);
        int firstTail = total - 32768;
        assertThat(chunks.get(32769).stream()).isEqualTo(firstTail % 2 == 1 ? OutputChunk.ERR : OutputChunk.OUT);
        assertThat(chunks.get(65536).text()).isEqualTo(String.valueOf((char) ('a' + (total - 1) % 26)));
    }

    @Test
    void rejectsInvalidArguments() {
        assertThatThrownBy(() -> new FailureOutputCollector(0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FailureOutputCollector(1, 0)).isInstanceOf(IllegalArgumentException.class);
        FailureOutputCollector c = new FailureOutputCollector(4, 4);
        assertThatThrownBy(() -> c.write(false, new byte[2], 1, 5)).isInstanceOf(IndexOutOfBoundsException.class);
        assertThat(c.toFailureOutput().state()).isEqualTo(TestOutputState.EMPTY);
    }

    @Test
    void budgetStopsAfterOneMiB() {
        FailureOutputBudget budget = new FailureOutputBudget(1024 * 1024);
        FailureOutput big = new FailureOutput(TestOutputState.CAPTURED, List.of(OutputChunk.out("x")), 65536, 65536, false);
        for (int i = 0; i < 16; i++) {
            assertThat(budget.claim(big).state()).isEqualTo(TestOutputState.CAPTURED);
        }
        assertThat(budget.claim(big).state()).isEqualTo(TestOutputState.BUDGET_EXCEEDED);
        FailureOutput empty = FailureOutput.of(TestOutputState.EMPTY);
        assertThat(budget.claim(empty)).isSameAs(empty);
    }
}
