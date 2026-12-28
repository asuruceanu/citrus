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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import org.citrusframework.distribution.config.RunnerContract;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Checks the packaged layout after {@code package}: {@code target/<artifactId>.jar} is a thin launcher whose manifest
 * points to {@code lib/}. The test runner is a {@code lib/} jar without a {@code Class-Path}, so partition JVMs that put
 * that jar on their classpath do not also get every worker library.
 */
class LauncherJarLayoutIT {

    private static final String ARTIFACT_ID = "citrus-test-distribution-worker";
    private static final String RUNNER_MAIN = RunnerContract.MAIN_CLASS.replace('.', '/') + ".class";

    private final Path target = Path.of(System.getProperty("basedir", ".")).resolve("target");

    @Test
    void launcherJarReferencesModuleJarAndDependenciesInLib() throws IOException {
        Path launcher = target.resolve(ARTIFACT_ID + ".jar");
        try (JarFile jar = new JarFile(launcher.toFile())) {
            Attributes main = jar.getManifest().getMainAttributes();
            assertThat(main.getValue(Attributes.Name.MAIN_CLASS))
                    .isEqualTo("org.citrusframework.distribution.worker.DistributionWorkerMain");
            List<String> classPath = Arrays.asList(main.getValue(Attributes.Name.CLASS_PATH).trim().split("\\s+"));
            assertThat(classPath).contains("lib/" + ARTIFACT_ID + ".jar");
            assertThat(classPath).allSatisfy(entry -> {
                assertThat(entry).startsWith("lib/");
                assertThat(launcher.resolveSibling(entry)).isRegularFile();
            });
            assertThat(jar.stream().map(entry -> entry.getName()).filter(name -> name.endsWith(".class"))).isEmpty();
        }
    }

    @Test
    void runnerJarHasNoClassPath() throws IOException {
        List<Path> withRunner = new ArrayList<>();
        try (Stream<Path> libs = Files.list(target.resolve("lib"))) {
            for (Path lib : libs.filter(path -> path.toString().endsWith(".jar")).toList()) {
                try (JarFile jar = new JarFile(lib.toFile())) {
                    if (jar.getEntry(RUNNER_MAIN) != null) {
                        withRunner.add(lib);
                        assertThat(jar.getManifest().getMainAttributes().getValue(Attributes.Name.CLASS_PATH))
                                .as("Class-Path of %s", lib).isNull();
                    }
                }
            }
        }
        assertThat(withRunner).singleElement().satisfies(path ->
                assertThat(path.getFileName().toString()).startsWith("citrus-test-distribution-runner-"));
    }
}
