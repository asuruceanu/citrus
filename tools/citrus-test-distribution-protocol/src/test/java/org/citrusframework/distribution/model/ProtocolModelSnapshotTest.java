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

package org.citrusframework.distribution.model;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.citrusframework.distribution.config.ProtocolVersion;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Fails when the shape of a protocol message changes, so the protocol number is not forgotten. */
class ProtocolModelSnapshotTest {

    @Test
    void protocolModelMatchesRecordedShape() throws Exception {
        String actual = describeModel();
        Files.writeString(modelClasses().resolveSibling("protocol-model.txt"), actual);

        try (var recorded = getClass().getResourceAsStream("/protocol-model.txt")) {
            assertThat(recorded).as("src/test/resources/protocol-model.txt").isNotNull();
            assertThat(actual)
                    .as("The protocol model changed. If older coordinators, workers or builds cannot work with the change, "
                            + "raise ProtocolVersion.CURRENT. Then copy target/protocol-model.txt to "
                            + "src/test/resources/protocol-model.txt.")
                    .isEqualTo(new String(recorded.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static Path modelClasses() throws URISyntaxException {
        return Path.of(WorkerWsMessage.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static String describeModel() throws IOException, URISyntaxException, ReflectiveOperationException {
        Path classes = modelClasses();
        String packageName = WorkerWsMessage.class.getPackageName();
        List<String> names;
        try (Stream<Path> files = Files.list(classes.resolve(packageName.replace('.', '/')))) {
            names = files.map(file -> file.getFileName().toString())
                    .filter(name -> name.endsWith(".class"))
                    .map(name -> name.substring(0, name.length() - ".class".length()))
                    .sorted()
                    .toList();
        }
        List<String> lines = new ArrayList<>();
        lines.add("protocol=" + ProtocolVersion.CURRENT);
        for (String name : names) {
            Class<?> type = Class.forName(packageName + "." + name);
            if (type.isAnonymousClass() || type.isSynthetic()) {
                continue;
            }
            if (type.isRecord()) {
                lines.add(name + "(" + Arrays.stream(type.getRecordComponents())
                        .map(component -> component.getGenericType().getTypeName().replace(packageName + ".", "")
                                + " " + component.getName())
                        .collect(Collectors.joining(", ")) + ")");
            } else if (type.isEnum()) {
                lines.add(name + "{" + Arrays.stream(type.getEnumConstants())
                        .map(constant -> ((Enum<?>) constant).name())
                        .collect(Collectors.joining(", ")) + "}");
            }
            for (Field field : Arrays.stream(type.getDeclaredFields()).sorted((a, b) -> a.getName().compareTo(b.getName())).toList()) {
                int modifiers = field.getModifiers();
                if (Modifier.isPublic(modifiers) && Modifier.isStatic(modifiers) && field.getType() == String.class) {
                    lines.add(name + "." + field.getName() + "=" + field.get(null));
                }
            }
        }
        return String.join("\n", lines) + "\n";
    }
}
