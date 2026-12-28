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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.citrusframework.distribution.config.ProtocolVersion;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Fails when the shape of a message changes, so that the number of its protocol is not forgotten. */
class ProtocolModelSnapshotTest {

    private static final String BUILD_FILE = "protocol-model-build.txt";
    private static final String WORKER_FILE = "protocol-model-worker.txt";
    private static final String PACKAGE = WorkerWsMessage.class.getPackageName();
    private static final Pattern MODEL_TYPE = Pattern.compile(Pattern.quote(PACKAGE) + "\\.([\\w$]+)");

    /** The types in the messages between a worker and the coordinator. */
    private static final Set<String> WORKER_TYPES = Set.of("ArtifactKind", "ArtifactRef", "InputPreparation",
            "PartitionAssignPayload", "PartitionCompletedPayload", "PartitionTiming", "RunnerBundle", "TestOutcomeStatus",
            "TestOutputState", "WorkerCacheStats", "WorkerHeartbeatPayload", "WorkerReconnectPayload",
            "WorkerRegisterPayload", "WorkerRejectedPayload", "WorkerRenewPayload", "WorkerWsMessage", "WorkspaceFileSet");

    /** The worker passes these through between the coordinator and the build's test runner, so they are not its own. */
    private static final Set<String> PASSED_THROUGH = Set.of("WorkUnitSpec", "WorkerTestEventPayload", "FailureOutput",
            "OutputChunk", "TestFailureKind");

    private static SortedSet<String> modelTypes;
    private static String build;
    private static String worker;

    @BeforeAll
    static void describeModel() throws Exception {
        Path classes = Path.of(WorkerWsMessage.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        modelTypes = modelTypes(classes);
        // A type that both kinds of messages use is in both files.
        build = describe("protocol=" + ProtocolVersion.CURRENT,
                withUsedTypes(modelTypes.stream().filter(name -> !WORKER_TYPES.contains(name)).toList()));
        worker = describe("worker=" + ProtocolVersion.WORKER, WORKER_TYPES);
        Files.writeString(classes.resolveSibling(BUILD_FILE), build);
        Files.writeString(classes.resolveSibling(WORKER_FILE), worker);
    }

    @Test
    void buildMessagesMatchTheirRecordedShape() throws Exception {
        assertThat(build).as("The messages of builds changed. If an older build or coordinator cannot work with the change, "
                + "raise ProtocolVersion.CURRENT. " + howToRecord(BUILD_FILE)).isEqualTo(recorded(BUILD_FILE));
    }

    @Test
    void workerMessagesMatchTheirRecordedShape() throws Exception {
        assertThat(worker).as("The messages of workers changed. If an older worker or coordinator cannot work with the change, "
                + "raise ProtocolVersion.WORKER. " + howToRecord(WORKER_FILE)).isEqualTo(recorded(WORKER_FILE));
    }

    @Test
    void everyTypeIsRecordedForBuildsOrWorkers() throws Exception {
        Set<String> recorded = Stream.of(recorded(BUILD_FILE), recorded(WORKER_FILE)).flatMap(String::lines)
                .map(line -> line.split("[({.=]", 2)[0]).collect(Collectors.toSet());
        List<String> missing = new ArrayList<>();
        for (String name : modelTypes) {
            if (!describe(name).isEmpty() && !recorded.contains(name)) {
                missing.add(name);
            }
        }
        assertThat(missing).as("These types are in neither recorded file. Add those that worker messages use to WORKER_TYPES. "
                + "If an older build cannot work with them, raise ProtocolVersion.CURRENT; if an older worker cannot, raise "
                + "ProtocolVersion.WORKER. " + howToRecord(BUILD_FILE) + " " + howToRecord(WORKER_FILE)).isEmpty();
    }

    @Test
    void workerTypesIncludeEveryTypeTheyUse() throws Exception {
        assertThat(withUsedTypes(WORKER_TYPES)).as("Types that worker messages use. Add a missing one to WORKER_TYPES.")
                .isSubsetOf(Stream.concat(WORKER_TYPES.stream(), PASSED_THROUGH.stream()).toList());
    }

    private static String howToRecord(String file) {
        return "Then copy target/" + file + " to src/test/resources/" + file + ".";
    }

    private static String recorded(String file) throws IOException {
        try (var recorded = ProtocolModelSnapshotTest.class.getResourceAsStream("/" + file)) {
            assertThat(recorded).as("src/test/resources/" + file).isNotNull();
            return new String(recorded.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static SortedSet<String> modelTypes(Path classes) throws IOException, ClassNotFoundException {
        List<String> names;
        try (Stream<Path> files = Files.list(classes.resolve(PACKAGE.replace('.', '/')))) {
            names = files.map(file -> file.getFileName().toString())
                    .filter(name -> name.endsWith(".class"))
                    .map(name -> name.substring(0, name.length() - ".class".length()))
                    .toList();
        }
        SortedSet<String> types = new TreeSet<>();
        for (String name : names) {
            Class<?> type = type(name);
            if (!type.isAnonymousClass() && !type.isSynthetic()) {
                types.add(name);
            }
        }
        return types;
    }

    private static Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(PACKAGE + "." + name);
    }

    /** These types and all model types in their fields, at any depth. */
    private static Set<String> withUsedTypes(Collection<String> names) throws ClassNotFoundException {
        Set<String> found = new TreeSet<>();
        var pending = new ArrayDeque<>(names);
        while (!pending.isEmpty()) {
            String name = pending.remove();
            if (found.add(name) && type(name).isRecord()) {
                for (var component : type(name).getRecordComponents()) {
                    MODEL_TYPE.matcher(component.getGenericType().getTypeName()).results()
                            .map(match -> match.group(1)).forEach(pending::add);
                }
            }
        }
        return found;
    }

    private static String describe(String header, Set<String> names) throws ReflectiveOperationException {
        List<String> lines = new ArrayList<>();
        lines.add(header);
        for (String name : new TreeSet<>(names)) {
            lines.addAll(describe(name));
        }
        return String.join("\n", lines) + "\n";
    }

    private static List<String> describe(String name) throws ReflectiveOperationException {
        Class<?> type = type(name);
        List<String> lines = new ArrayList<>();
        if (type.isRecord()) {
            lines.add(name + "(" + Arrays.stream(type.getRecordComponents())
                    .map(component -> component.getGenericType().getTypeName().replace(PACKAGE + ".", "")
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
        return lines;
    }
}
