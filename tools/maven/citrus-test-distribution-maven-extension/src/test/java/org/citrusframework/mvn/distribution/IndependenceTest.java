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

package org.citrusframework.mvn.distribution;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.coordinator.DistributionCoordinatorServer;
import org.citrusframework.distribution.junit.DistributedLauncher;
import org.citrusframework.distribution.runner.TestRunnerMain;
import org.citrusframework.distribution.worker.DistributionWorkerClient;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** Test Distribution runs any JUnit tests, so its modules must not know the classes of the Citrus framework. */
class IndependenceTest {

    /** A class of the framework, by the name it has in bytecode or in a string for reflection. */
    private static final Pattern FRAMEWORK_CLASS = Pattern.compile(
            "org([./])citrusframework\\1(?!distribution\\1|mvn\\1distribution\\1)[\\w./$]+");

    @ParameterizedTest
    @ValueSource(classes = {DistributionSettings.class, DistributedLauncher.class, TestRunnerMain.class,
            DistributionWorkerClient.class, DistributionCoordinatorServer.class, TestDistributionLifecycleParticipant.class})
    void doesNotUseFrameworkClasses(Class<?> moduleClass) throws Exception {
        URI location = moduleClass.getProtectionDomain().getCodeSource().getLocation().toURI();
        List<String> found = new ArrayList<>();
        if (Files.isDirectory(Path.of(location))) {
            collect(Path.of(location), found);
        } else {
            try (FileSystem jar = FileSystems.newFileSystem(Path.of(location), Map.of())) {
                collect(jar.getPath("/"), found);
            }
        }

        assertThat(found).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"org/citrusframework/TestAction", "org.citrusframework.junit.jupiter.CitrusExtension"})
    void recognizesFrameworkClasses(String name) {
        assertThat(FRAMEWORK_CLASS.matcher(name).find()).isTrue();
        assertThat(FRAMEWORK_CLASS.matcher(DistributedLauncher.class.getName()).find()).isFalse();
    }

    private static void collect(Path root, List<String> found) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            List<Path> classes = files.filter(file -> file.toString().endsWith(".class")).toList();
            assertThat(classes).isNotEmpty();
            for (Path file : classes) {
                Matcher matcher = FRAMEWORK_CLASS.matcher(Files.readString(file, StandardCharsets.ISO_8859_1));
                while (matcher.find()) {
                    found.add(file + ": " + matcher.group());
                }
            }
        }
    }
}
