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

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Merges JaCoCo execution data the way JaCoCo's own {@code merge} goal does: a probe is hit when any file hit it.
 * <p>
 * This reads and writes the {@code .exec} format itself, because a JaCoCo library on the test classpath could clash with
 * the one of the module under test. JaCoCo has kept the format version since 0.5.
 */
final class JacocoExecutionData {

    private static final int BLOCK_HEADER = 0x01;
    private static final int BLOCK_SESSION = 0x10;
    private static final int BLOCK_CLASS = 0x11;
    private static final int MAGIC = 0xC0C0;
    private static final int VERSION = 0x1007;

    /** When one JVM was measured. */
    private record Session(String id, long start, long dump) {
    }

    /** Probe hits of the class whose bytecode has this checksum, packed eight to a byte. */
    private record Probes(String className, int count, byte[] hits) {
    }

    private final List<Session> sessions = new ArrayList<>();
    private final Map<Long, Probes> classes = new LinkedHashMap<>();

    /**
     * Reads one complete file.
     *
     * @throws IOException if it is empty, cut off or not execution data of a known version
     */
    static JacocoExecutionData read(InputStream source) throws IOException {
        JacocoExecutionData data = new JacocoExecutionData();
        DataInputStream input = new DataInputStream(new BufferedInputStream(source));
        int block = input.read();
        if (block != BLOCK_HEADER) {
            throw new IOException(block < 0 ? "the file is empty" : "not JaCoCo execution data");
        }
        for (; block >= 0; block = input.read()) {
            switch (block) {
                case BLOCK_HEADER -> {
                    if (input.readUnsignedShort() != MAGIC) {
                        throw new IOException("not JaCoCo execution data");
                    }
                    int version = input.readUnsignedShort();
                    if (version != VERSION) {
                        throw new IOException("unsupported JaCoCo data version 0x" + Integer.toHexString(version));
                    }
                }
                case BLOCK_SESSION -> data.sessions.add(new Session(input.readUTF(), input.readLong(), input.readLong()));
                case BLOCK_CLASS -> {
                    long id = input.readLong();
                    String name = input.readUTF();
                    int count = readVarInt(input);
                    int length = Math.ceilDiv(count, 8);
                    byte[] hits = input.readNBytes(length);
                    if (hits.length != length) {
                        throw new IOException("the file is cut off");
                    }
                    data.add(id, new Probes(name, count, hits));
                }
                default -> throw new IOException("unknown JaCoCo data block 0x" + Integer.toHexString(block));
            }
        }
        return data;
    }

    /**
     * Adds the hits of {@code other}.
     *
     * @throws IOException if both describe the same class differently; this data is unchanged then
     */
    void merge(JacocoExecutionData other) throws IOException {
        for (var entry : other.classes.entrySet()) {
            requireSameClass(classes.get(entry.getKey()), entry.getValue());
        }
        for (var entry : other.classes.entrySet()) {
            add(entry.getKey(), entry.getValue());
        }
        sessions.addAll(other.sessions);
    }

    boolean isEmpty() {
        return sessions.isEmpty() && classes.isEmpty();
    }

    /** Writes a complete file. JaCoCo reads files written one after the other as one. */
    void write(OutputStream target) throws IOException {
        DataOutputStream output = new DataOutputStream(target);
        output.writeByte(BLOCK_HEADER);
        output.writeShort(MAGIC);
        output.writeShort(VERSION);
        for (Session session : sessions) {
            output.writeByte(BLOCK_SESSION);
            output.writeUTF(session.id());
            output.writeLong(session.start());
            output.writeLong(session.dump());
        }
        for (var entry : classes.entrySet()) {
            Probes probes = entry.getValue();
            output.writeByte(BLOCK_CLASS);
            output.writeLong(entry.getKey());
            output.writeUTF(probes.className());
            writeVarInt(output, probes.count());
            output.write(probes.hits());
        }
        output.flush();
    }

    private void add(long id, Probes probes) throws IOException {
        Probes known = classes.putIfAbsent(id, probes);
        if (known != null) {
            requireSameClass(known, probes);
            for (int i = 0; i < known.hits().length; i++) {
                known.hits()[i] |= probes.hits()[i];
            }
        }
    }

    private static void requireSameClass(Probes known, Probes probes) throws IOException {
        if (known != null && (known.count() != probes.count() || !known.className().equals(probes.className()))) {
            throw new IOException("different execution data for class " + probes.className());
        }
    }

    private static int readVarInt(DataInputStream input) throws IOException {
        int value = 0;
        for (int shift = 0; shift < 28; shift += 7) {
            int next = input.readUnsignedByte();
            value |= (next & 0x7F) << shift;
            if ((next & 0x80) == 0) {
                return value;
            }
        }
        throw new IOException("invalid number of probes");
    }

    private static void writeVarInt(DataOutputStream output, int value) throws IOException {
        int rest = value;
        while ((rest & ~0x7F) != 0) {
            output.writeByte(0x80 | (rest & 0x7F));
            rest >>>= 7;
        }
        output.writeByte(rest);
    }
}
