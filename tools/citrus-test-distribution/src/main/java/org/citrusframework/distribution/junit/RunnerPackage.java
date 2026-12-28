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
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;

import org.citrusframework.distribution.config.ProtocolVersion;
import org.citrusframework.distribution.runner.TestRunnerMain;

/**
 * The files of the test runner that this build sends to the workers.
 *
 * @param artifacts the runner and the protocol classes it uses
 * @param libraries what the runner needs and the module's test classpath lacks
 */
record RunnerPackage(List<Path> artifacts, List<Path> libraries) {

    private static final String JUNIT_LAUNCHER = "org.junit.platform.launcher.core.LauncherFactory";
    /** Added in JUnit Platform 1.10. */
    private static final String LAUNCHER_INTERCEPTOR = "org.junit.platform.launcher.LauncherInterceptor";

    /** One class of each library that the runner needs. */
    private static final List<String> LIBRARY_ANCHORS = List.of(
            "tools.jackson.databind.ObjectMapper",
            "tools.jackson.core.JsonParser",
            "com.fasterxml.jackson.annotation.JsonProperty",
            JUNIT_LAUNCHER,
            "org.junit.platform.engine.TestEngine",
            "org.junit.platform.commons.JUnitException",
            "org.opentest4j.TestAbortedException",
            "org.slf4j.LoggerFactory");

    /**
     * Finds the runner in this test process.
     *
     * @param testClasspath the module's test classpath
     * @param tests         the class loader of this process that runs the tests. Surefire gives it the JUnit launcher
     *                      without putting that on the test classpath.
     * @throws IllegalStateException if the JUnit launcher is older than 1.10
     */
    static RunnerPackage resolve(List<Path> testClasspath, ClassLoader tests) throws IOException {
        Set<Path> artifacts = new LinkedHashSet<>();
        artifacts.add(locate(TestRunnerMain.class.getName(), tests));
        artifacts.add(locate(ProtocolVersion.class.getName(), tests));

        Map<String, Path> provided = findLibraries(testClasspath);
        Set<Path> libraries = new LinkedHashSet<>();
        for (String anchor : LIBRARY_ANCHORS) {
            if (!provided.containsKey(anchor)) {
                // Whatever its version: this process already discovered the module's tests with it.
                libraries.add(locate(anchor, tests));
            }
        }
        Path launcher = provided.containsKey(JUNIT_LAUNCHER) ? provided.get(JUNIT_LAUNCHER) : locate(JUNIT_LAUNCHER, tests);
        if (!classesIn(launcher, List.of(LAUNCHER_INTERCEPTOR)).contains(LAUNCHER_INTERCEPTOR)) {
            throw new IllegalStateException("Distributed tests need JUnit Platform 1.10 or newer. Found "
                    + launcher.getFileName() + ".");
        }
        return new RunnerPackage(List.copyOf(artifacts), List.copyOf(libraries));
    }

    /** All files of the runner: artifacts, then libraries. */
    List<Path> all() {
        List<Path> files = new ArrayList<>(artifacts);
        files.addAll(libraries);
        return files;
    }

    private static Path locate(String className, ClassLoader loader) {
        try {
            CodeSource source = Class.forName(className, false, loader).getProtectionDomain().getCodeSource();
            if (source == null) {
                throw new IllegalStateException("Cannot locate " + className + ", which the test runner needs");
            }
            return Path.of(source.getLocation().toURI()).toAbsolutePath().normalize();
        } catch (ClassNotFoundException | URISyntaxException e) {
            throw new IllegalStateException("Cannot locate " + className + ", which the test runner needs", e);
        }
    }

    /** The first classpath entry with each anchor. Opens every archive once, because a classpath can have hundreds. */
    private static Map<String, Path> findLibraries(List<Path> classpath) throws IOException {
        Map<String, Path> found = new HashMap<>();
        for (Path entry : classpath) {
            for (String anchor : classesIn(entry, LIBRARY_ANCHORS)) {
                found.putIfAbsent(anchor, entry);
            }
        }
        return found;
    }

    private static List<String> classesIn(Path entry, List<String> classNames) throws IOException {
        if (Files.isDirectory(entry)) {
            return classNames.stream().filter(name -> Files.isRegularFile(entry.resolve(resource(name)))).toList();
        }
        if (!entry.toString().endsWith(".jar")) {
            return List.of();
        }
        try (JarFile jar = new JarFile(entry.toFile())) {
            return classNames.stream().filter(name -> jar.getEntry(resource(name)) != null).toList();
        }
    }

    private static String resource(String className) {
        return className.replace('.', '/') + ".class";
    }
}
