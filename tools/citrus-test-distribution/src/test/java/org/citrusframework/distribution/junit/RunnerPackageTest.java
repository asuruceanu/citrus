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

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.citrusframework.distribution.cache.ClasspathPackager;
import org.citrusframework.distribution.config.ProtocolVersion;
import org.citrusframework.distribution.model.ArtifactKind;
import org.citrusframework.distribution.runner.TestRunnerMain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.commons.JUnitException;
import org.junit.platform.engine.TestEngine;
import org.junit.platform.launcher.Launcher;
import org.opentest4j.TestAbortedException;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunnerPackageTest {

    private static final String LAUNCHER_INTERCEPTOR = "org/junit/platform/launcher/LauncherInterceptor.class";

    @TempDir
    Path tempDir;

    private Path runner;
    private Path protocol;
    /** Jackson, OpenTest4J and SLF4J. */
    private List<Path> otherLibraries;

    @BeforeEach
    void locateLibraries() throws Exception {
        runner = locationOf(TestRunnerMain.class);
        protocol = locationOf(ProtocolVersion.class);
        otherLibraries = new ArrayList<>();
        for (Class<?> type : List.of(ObjectMapper.class, JsonParser.class, JsonProperty.class, TestAbortedException.class,
                LoggerFactory.class)) {
            otherLibraries.add(locationOf(type));
        }
    }

    @Test
    void addsOnlyTheJUnitLauncherWhenTheTestClasspathLacksIt() throws Exception {
        Path launcher = locationOf(Launcher.class);
        List<Path> testClasspath = with(otherLibraries, runner, protocol, locationOf(TestEngine.class),
                locationOf(JUnitException.class));

        RunnerPackage resolved = resolve(testClasspath, with(testClasspath, launcher));

        assertThat(resolved.artifacts()).containsExactly(runner, protocol);
        assertThat(resolved.libraries()).containsExactly(launcher);
    }

    /** The worker must run the same protocol classes as this process, also when the project has another copy. */
    @Test
    void sendsTheProtocolJarThatThisProcessUses() throws Exception {
        Path projectCopy = copy(ProtocolVersion.class, "project");
        List<Path> testClasspath = with(List.of(projectCopy), Stream.concat(otherLibraries.stream(), Stream.of(runner, protocol,
                locationOf(TestEngine.class), locationOf(JUnitException.class), locationOf(Launcher.class))).toArray(Path[]::new));

        RunnerPackage resolved = resolve(testClasspath, testClasspath);

        assertThat(resolved.artifacts()).containsExactly(runner, projectCopy);
        assertThat(resolved.libraries()).isEmpty();
    }

    @Test
    void addsNothingWhenTheTestClasspathHasEverything() throws Exception {
        List<Path> testClasspath = with(otherLibraries, runner, protocol, locationOf(TestEngine.class),
                locationOf(JUnitException.class), locationOf(Launcher.class));

        assertThat(resolve(testClasspath, testClasspath).libraries()).isEmpty();
    }

    @Test
    void keepsTheJacksonVersionsOfTheModule() throws Exception {
        Path jackson2 = Files.createDirectories(tempDir.resolve("jackson-databind-2"));
        Path mapper = jackson2.resolve("com/fasterxml/jackson/databind/ObjectMapper.class");
        Files.createDirectories(mapper.getParent());
        Files.createFile(mapper);
        List<Path> testClasspath = List.of(jackson2, copy(ObjectMapper.class, "3.0.3"), copy(JsonParser.class, "3.0.3"),
                copy(JsonProperty.class, "2.20"), locationOf(TestAbortedException.class), locationOf(LoggerFactory.class),
                locationOf(TestEngine.class), locationOf(JUnitException.class), locationOf(Launcher.class));
        List<Path> process = with(otherLibraries, runner, protocol, locationOf(TestEngine.class),
                locationOf(JUnitException.class), locationOf(Launcher.class));

        assertThat(resolve(testClasspath, process).libraries()).isEmpty();
    }

    @Test
    void addsTheLauncherOfAnOlderJUnitPlatform() throws Exception {
        List<Path> testClasspath = with(otherLibraries, copy(TestEngine.class, "1.14.1"), copy(JUnitException.class, "1.14.1"));
        Path launcher = copy(Launcher.class, "1.14.1");

        assertThat(resolve(testClasspath, with(testClasspath, runner, protocol, launcher)).libraries())
                .containsExactly(launcher);
    }

    @Test
    void refusesAJUnitPlatformBefore110() throws Exception {
        List<Path> testClasspath = with(otherLibraries, copy(TestEngine.class, "1.9.3"), copy(JUnitException.class, "1.9.3"));
        Path launcher = copy(Launcher.class, "1.9.3", LAUNCHER_INTERCEPTOR);
        List<Path> process = with(testClasspath, runner, protocol, launcher);

        assertThatThrownBy(() -> resolve(testClasspath, process)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JUnit Platform 1.10 or newer");
        assertThatThrownBy(() -> resolve(with(testClasspath, launcher), process))
                .as("a module that brings the old launcher itself").isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JUnit Platform 1.10 or newer");
    }

    @Test
    void addsTheLauncherOfTheTestProcessWhenItsVersionDiffersFromTheModulesEngine() throws Exception {
        List<Path> testClasspath = with(otherLibraries, copy(TestEngine.class, "6.0.1"), copy(JUnitException.class, "6.0.1"));
        Path launcher = copy(Launcher.class, "6.1.3");

        assertThat(resolve(testClasspath, with(testClasspath, runner, protocol, launcher)).libraries())
                .containsExactly(launcher);
    }

    @Test
    void sendsARunnerThatWasLoadedFromAFolder() throws Exception {
        Path classes = tempDir.resolve("runner/target/classes");
        copyClasses(runner, classes);
        List<Path> testClasspath = with(otherLibraries, locationOf(TestEngine.class), locationOf(JUnitException.class),
                locationOf(Launcher.class));

        List<Path> artifacts = resolve(testClasspath, with(testClasspath, classes, protocol)).artifacts();

        assertThat(artifacts).containsExactly(classes, protocol);
        assertThat(ClasspathPackager.packagePath(artifacts.getFirst()).ref().kind()).isEqualTo(ArtifactKind.DIRECTORY_ZIP);
    }

    /** Resolves the runner in a test process that loads its classes from {@code process} only. */
    private static RunnerPackage resolve(List<Path> testClasspath, List<Path> process) throws Exception {
        List<URL> urls = new ArrayList<>();
        for (Path path : process) {
            urls.add(path.toUri().toURL());
        }
        try (var tests = new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader())) {
            return RunnerPackage.resolve(testClasspath, tests);
        }
    }

    private static List<Path> with(List<Path> paths, Path... more) {
        return Stream.concat(paths.stream(), Stream.of(more)).toList();
    }

    private static Path locationOf(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    /** The library that contains {@code type}, in a jar that stands for {@code version} and lacks the files {@code omitted}. */
    private Path copy(Class<?> type, String version, String... omitted) throws Exception {
        Path classes = tempDir.resolve(type.getSimpleName() + "-" + version);
        copyClasses(locationOf(type), classes);
        for (String file : omitted) {
            Files.delete(classes.resolve(file));
        }
        Path jar = tempDir.resolve(classes.getFileName() + ".jar");
        try (var out = new JarOutputStream(Files.newOutputStream(jar)); var files = Files.walk(classes)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                out.putNextEntry(new ZipEntry(classes.relativize(file).toString().replace('\\', '/')));
                Files.copy(file, out);
            }
        }
        return jar;
    }

    private static void copyClasses(Path library, Path target) throws IOException {
        if (Files.isDirectory(library)) {
            copyTree(library, target);
        } else {
            try (FileSystem jar = FileSystems.newFileSystem(library, Map.of())) {
                copyTree(jar.getPath("/"), target);
            }
        }
    }

    private static void copyTree(Path source, Path target) throws IOException {
        try (var files = Files.walk(source)) {
            for (Path file : files.filter(file -> file.toString().endsWith(".class")).toList()) {
                Path copy = target.resolve(source.relativize(file).toString());
                Files.createDirectories(copy.getParent());
                Files.copy(file, copy);
            }
        }
    }
}
