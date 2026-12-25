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

package org.citrusframework.jbang.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import org.citrusframework.TestSource;
import org.citrusframework.exceptions.CitrusRuntimeException;
import org.citrusframework.api.main.TestRunConfiguration;
import org.citrusframework.distribution.annotations.RemoteOnly;
import org.citrusframework.spi.Resources;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

@Isolated("JBang execution shares ~/.jbang cache and process output")
public class JBangTestEngineProcessTest {

    private static final String APP_PROPERTY = "citrus.jbang.app";
    private static final String ARGS_PROPERTY = "citrus.jbang.args";

    private String originalApp;
    private String originalArgs;
    private final StringBuilder output = new StringBuilder();

    @BeforeEach
    void configureOfflineApp(@TempDir Path appDir) throws IOException {
        originalApp = System.getProperty(APP_PROPERTY);
        originalArgs = System.getProperty(ARGS_PROPERTY);
        Path script = appDir.resolve("OfflineCitrus.java");
        try (var resource = getClass().getResourceAsStream("/org/citrusframework/jbang/engine/OfflineCitrus.java")) {
            Files.copy(resource, script);
        }
        // The worker fork and Maven both already have these artifacts on their test classpaths.
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        System.setProperty(APP_PROPERTY, shellArgument(script.toString()));
        System.setProperty(ARGS_PROPERTY, "offline=,cp=" + shellArgument(classpath));
    }

    @AfterEach
    void restoreAppSettings() {
        restoreProperty(APP_PROPERTY, originalApp);
        restoreProperty(ARGS_PROPERTY, originalArgs);
    }

    private static void restoreProperty(String property, String value) {
        if (value == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, value);
        }
    }

    private static String shellArgument(String value) {
        if (System.getProperty("os.name").startsWith("Windows")) {
            return '"' + value + '"';
        }
        return "'" + value.replace("'", "'\\''") + "'";
    }

    @Test
    @RemoteOnly(reason = "Starts a real JBang process in a worker workspace")
    public void testRunFromWorkDirectory() {
        TestRunConfiguration configuration = new TestRunConfiguration();
        runTestEngine(configuration, Resources.fromClasspath("org/citrusframework/jbang/sample").file().toPath());
    }

    @Test
    @RemoteOnly(reason = "Starts a real JBang process in a worker workspace")
    public void testRunDirectory() {
        TestRunConfiguration configuration = new TestRunConfiguration();
        configuration.setPackages(Collections.singletonList(Resources.fromClasspath("org/citrusframework/jbang/sample").file().getAbsolutePath()));
        runTestEngine(configuration);
    }

    @Test
    @RemoteOnly(reason = "Starts real JBang processes in a worker workspace")
    void testRunDottedDirectoryAndJavaPackage(@TempDir Path workDir) throws IOException {
        Path sample = Resources.fromClasspath("org/citrusframework/jbang/sample/hello.citrus.it.yaml").file().toPath();
        Path dottedDirectory = Files.createDirectory(workDir.resolve("sample.with.dots"));
        Path packageDirectory = Files.createDirectories(workDir.resolve("org/citrusframework/jbang/sample"));
        Files.copy(sample, dottedDirectory.resolve(sample.getFileName()));
        Files.copy(sample, packageDirectory.resolve(sample.getFileName()));

        TestRunConfiguration configuration = new TestRunConfiguration();
        configuration.setPackages(List.of(dottedDirectory.toAbsolutePath().toString(), "org.citrusframework.jbang.sample"));
        runTestEngine(configuration, workDir);
    }

    @Test
    @RemoteOnly(reason = "Starts a real JBang process in a worker workspace")
    public void testRunSource() {
        TestRunConfiguration configuration = new TestRunConfiguration();
        configuration.setTestSources(Collections.singletonList(new TestSource("yaml", "hello",
                Resources.fromClasspath("org/citrusframework/jbang/sample/hello.citrus.it.yaml").file().getAbsolutePath())));

        runTestEngine(configuration);
    }

    @Test
    @RemoteOnly(reason = "Starts a real JBang process in a worker workspace")
    public void testRunNoMatch() {
        TestRunConfiguration configuration = new TestRunConfiguration();
        configuration.setPackages(Collections.singletonList("some.foo.directory"));
        var failure = Assertions.assertThrows(CitrusRuntimeException.class, () -> runTestEngine(configuration));
        Assertions.assertTrue(failure.getMessage().endsWith("exit code: 1"), failure::getMessage);
        Assertions.assertTrue(output.toString().contains("No tests to run in current directory"), output::toString);
    }

    private void runTestEngine(TestRunConfiguration configuration, Path workDir) {
        JBangTestEngine engine = new JBangTestEngine(configuration);
        engine.withOutputListener(output::append);
        engine.withWorkingDir(workDir);
        engine.run();
        Assertions.assertTrue(output.toString().contains("Hello from Citrus"), output::toString);
    }

    private void runTestEngine(TestRunConfiguration configuration) {
        runTestEngine(configuration, null);
    }
}
