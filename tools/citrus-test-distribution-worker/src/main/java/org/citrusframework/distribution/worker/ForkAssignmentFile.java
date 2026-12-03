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

package org.citrusframework.distribution.worker;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.worker.ForkedPartitionMain.ForkRequest;

/** Private handoff between two processes launched from the same worker jar. */
final class ForkAssignmentFile {
    private ForkAssignmentFile() {
    }

    static byte[] encode(ForkRequest request) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            writeText(out, request.partitionId());
            writeText(out, request.sessionId());
            out.writeInt(request.attempt());
            writeText(out, request.authToken());
            writeMap(out, request.systemProperties());
            writeText(out, request.testLogFile());
            writeText(out, request.outputCapture());
            out.writeInt(request.workUnits().size());
            for (WorkUnitSpec unit : request.workUnits()) {
                writeText(out, unit.key());
                writeText(out, unit.className());
                writeText(out, unit.methodName());
                writeText(out, unit.dynamicSourceName());
                writeMap(out, unit.requiredCapabilities());
                out.writeLong(unit.estimatedDurationMs());
                out.writeInt(unit.enclosingClassNames().size());
                for (String name : unit.enclosingClassNames()) {
                    writeText(out, name);
                }
                out.writeBoolean(unit.isolated());
            }
        }
        return bytes.toByteArray();
    }

    static ForkRequest read(Path path) throws IOException {
        // A bounded in-memory input also lets us validate lengths before allocating strings.
        try (var in = new DataInputStream(new ByteArrayInputStream(Files.readAllBytes(path)))) {
            String partition = readText(in);
            String session = readText(in);
            int attempt = in.readInt();
            String token = readText(in);
            Map<String, String> properties = readMap(in);
            String log = readText(in);
            String capture = readText(in);
            List<WorkUnitSpec> units = new ArrayList<>();
            for (int i = readSize(in, false); i > 0; i--) {
                String key = readText(in);
                String className = readText(in);
                String method = readText(in);
                String source = readText(in);
                Map<String, String> capabilities = readMap(in);
                long duration = in.readLong();
                List<String> enclosing = new ArrayList<>();
                for (int n = readSize(in, false); n > 0; n--) {
                    enclosing.add(readText(in));
                }
                units.add(new WorkUnitSpec(key, className, method, source, capabilities, duration, enclosing, in.readBoolean()));
            }
            if (in.available() != 0) {
                throw new IOException("Trailing data in fork assignment");
            }
            return new ForkRequest(partition, session, attempt, token, properties, units, log, capture);
        }
    }

    private static void writeMap(DataOutputStream out, Map<String, String> values) throws IOException {
        out.writeInt(values == null ? -1 : values.size());
        if (values != null) {
            for (var entry : values.entrySet()) {
                writeText(out, entry.getKey());
                writeText(out, entry.getValue());
            }
        }
    }

    private static Map<String, String> readMap(DataInputStream in) throws IOException {
        int count = readSize(in, true);
        if (count == -1) {
            return null;
        }
        var values = new LinkedHashMap<String, String>();
        for (int i = 0; i < count; i++) {
            values.put(readText(in), readText(in));
        }
        return values;
    }

    private static void writeText(DataOutputStream out, String text) throws IOException {
        if (text == null) {
            out.writeInt(-1);
        } else {
            byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
            out.writeInt(utf8.length);
            out.write(utf8);
        }
    }

    private static String readText(DataInputStream in) throws IOException {
        int size = readSize(in, true);
        return size == -1 ? null : new String(in.readNBytes(size), StandardCharsets.UTF_8);
    }

    private static int readSize(DataInputStream in, boolean nullable) throws IOException {
        int size = in.readInt();
        if (size < (nullable ? -1 : 0) || size > in.available()) {
            throw new IOException("Invalid length in fork assignment: " + size);
        }
        return size;
    }
}
