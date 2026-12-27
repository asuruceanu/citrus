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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;

import org.jacoco.core.data.ExecutionData;
import org.jacoco.core.data.ExecutionDataWriter;
import org.jacoco.core.data.SessionInfo;
import org.jacoco.core.tools.ExecFileLoader;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Checks the format against files written and read by JaCoCo itself. */
class JacocoExecutionDataTest {

    @Test
    void mergesHitsOfTheSameClassAndKeepsTheRest() throws Exception {
        boolean[] first = new boolean[300];
        first[0] = true;
        first[299] = true;
        boolean[] second = new boolean[300];
        second[8] = true;
        JacocoExecutionData data = read(file("worker-1", new ExecutionData(1L, "a/Shared", first)));
        data.merge(read(file("worker-2", new ExecutionData(1L, "a/Shared", second),
                new ExecutionData(-2L, "a/Other", new boolean[] {false, true}))));

        ExecFileLoader loaded = load(write(data));

        boolean[] expected = new boolean[300];
        expected[0] = expected[8] = expected[299] = true;
        assertThat(loaded.getExecutionDataStore().get(1L).getProbes()).isEqualTo(expected);
        assertThat(loaded.getExecutionDataStore().get(-2L).getProbes()).containsExactly(false, true);
        assertThat(loaded.getSessionInfoStore().getInfos()).extracting(SessionInfo::getId)
                .containsExactlyInAnyOrder("worker-1", "worker-2");
    }

    @Test
    void readsFilesThatAnAgentAppendedTo() throws Exception {
        ByteArrayOutputStream appended = new ByteArrayOutputStream();
        appended.write(file("one", new ExecutionData(1L, "a/A", new boolean[] {true, false})));
        appended.write(file("two", new ExecutionData(1L, "a/A", new boolean[] {false, true})));

        assertThat(load(write(read(appended.toByteArray()))).getExecutionDataStore().get(1L).getProbes())
                .containsExactly(true, true);
    }

    @Test
    void refusesIncompleteAndForeignFiles() throws Exception {
        byte[] complete = file("one", new ExecutionData(1L, "a/A", new boolean[] {true, false}));
        // Only a cut after the header or a whole block leaves a readable file.
        for (int length : new int[] {1, 4, 7, complete.length - 1}) {
            assertThatThrownBy(() -> read(Arrays.copyOf(complete, length))).isInstanceOf(IOException.class);
        }
        assertThatThrownBy(() -> read(new byte[0])).isInstanceOf(IOException.class).hasMessage("the file is empty");
        assertThatThrownBy(() -> read("text".getBytes())).isInstanceOf(IOException.class)
                .hasMessage("not JaCoCo execution data");
    }

    @Test
    void refusesOtherDataForTheSameClassWithoutChangingAnything() throws Exception {
        JacocoExecutionData data = read(file("one", new ExecutionData(1L, "a/A", new boolean[] {true, false})));
        JacocoExecutionData other = read(file("two", new ExecutionData(2L, "a/B", new boolean[] {true}),
                new ExecutionData(1L, "a/A", new boolean[] {true, true, true})));
        byte[] before = write(data);

        assertThatThrownBy(() -> data.merge(other)).isInstanceOf(IOException.class).hasMessageContaining("a/A");

        assertThat(write(data)).isEqualTo(before);
    }

    static byte[] file(String session, ExecutionData... classes) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ExecutionDataWriter writer = new ExecutionDataWriter(bytes);
        writer.visitSessionInfo(new SessionInfo(session, 1L, 2L));
        for (ExecutionData data : classes) {
            writer.visitClassExecution(data);
        }
        writer.flush();
        return bytes.toByteArray();
    }

    private static JacocoExecutionData read(byte[] file) throws IOException {
        return JacocoExecutionData.read(new ByteArrayInputStream(file));
    }

    private static byte[] write(JacocoExecutionData data) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        data.write(bytes);
        return bytes.toByteArray();
    }

    private static ExecFileLoader load(byte[] file) throws IOException {
        ExecFileLoader loader = new ExecFileLoader();
        loader.load(new ByteArrayInputStream(file));
        return loader;
    }
}
