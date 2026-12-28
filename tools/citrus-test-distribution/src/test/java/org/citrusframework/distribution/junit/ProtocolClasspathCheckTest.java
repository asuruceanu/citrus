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

import java.io.File;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.jar.JarOutputStream;
import java.util.spi.ToolProvider;
import java.util.zip.ZipEntry;

import com.sun.net.httpserver.HttpServer;
import org.citrusframework.distribution.annotations.LocalOnly;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.config.ProtocolVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@LocalOnly(reason = "Compiles a source file of the protocol module, which workers do not have")
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ProtocolClasspathCheckTest {

    private static final String SETTINGS = "org/citrusframework/distribution/config/DistributionSettings.class";
    private static final String TEST_RAN = "protocol.classpath.check.test.ran";

    @TempDir
    Path tempDir;

    /** The test of the build. */
    public static class SampleTests {
        @Test
        void runs() {
            System.setProperty(TEST_RAN, "true");
        }
    }

    /** Runs {@link SampleTests} as the test process of a build does, with the classes of the loader it comes from. */
    public static class Build implements Runnable {
        @Override
        public void run() {
            new DistributedLauncher(LauncherFactory.create()).execute(LauncherDiscoveryRequestBuilder.request()
                    .selectors(DiscoverySelectors.selectClass(SampleTests.class)).build());
        }
    }

    @Test
    void refusesToRunWithTheProtocolClassesOfAnOlderVersion() throws Exception {
        Path older = Files.createDirectories(tempDir.resolve("older-protocol"));
        compileProtocolVersion(older, "CURRENT = " + (ProtocolVersion.CURRENT - 1) + ";");

        assertRefuses(older);
    }

    /** Such a jar has no numbers at all, so only its other classes would come from it. */
    @Test
    void refusesToRunWithTheProtocolClassesOfAVersionWithoutNumbers() throws Exception {
        Path older = tempDir.resolve("older-protocol");
        Path settings = older.resolve(SETTINGS);
        Files.createDirectories(settings.getParent());
        try (var current = DistributionSettings.class.getClassLoader().getResourceAsStream(SETTINGS)) {
            Files.copy(current, settings);
        }

        assertRefuses(older);
    }

    @Test
    void acceptsItsOwnProtocolClasses() {
        ProtocolClasspathCheck.requireOwnVersion();
        assertThat(ProtocolClasspathCheck.conflicts(getClass().getClassLoader())).isEmpty();
    }

    @Test
    void warnsAboutTwoProtocolJarsWithDifferentContent() throws Exception {
        Path project = jar("project-protocol", Map.of(SETTINGS, "a"));
        Path extension = jar("extension-protocol", Map.of(SETTINGS, "b"));

        assertThat(conflicts(project, extension)).singleElement().satisfies(conflict -> assertThat(conflict)
                .contains("citrus-test-distribution-protocol", project.toString(), extension.toString(),
                        "version of the extension"));
        assertThat(conflicts(project, jar("larger-protocol", Map.of(SETTINGS, "a", "org/citrusframework/New.class", "c"))))
                .hasSize(1);
    }

    @Test
    void acceptsOneProtocolJarAndEqualCopies() throws Exception {
        Path jar = jar("protocol", Map.of(SETTINGS, "a"));
        Path classes = Files.createDirectories(tempDir.resolve("classes with space").resolve(SETTINGS).getParent());
        Files.writeString(classes.resolve("DistributionSettings.class"), "a");

        assertThat(conflicts(jar)).isEmpty();
        assertThat(conflicts(jar, jar("copy", Map.of(SETTINGS, "a")), tempDir.resolve("classes with space"))).isEmpty();
        assertThat(conflicts()).isEmpty();
        assertThat(ProtocolClasspathCheck.conflicts(null)).isEmpty();
    }

    /** Runs a build whose class path starts with {@code older}, and a coordinator that must not hear of it. */
    private void assertRefuses(Path older) throws Exception {
        List<String> requests = new CopyOnWriteArrayList<>();
        HttpServer coordinator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        coordinator.createContext("/", exchange -> {
            requests.add(exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        coordinator.start();
        Map<String, String> settings = Map.of(DistributionSettings.ENABLED_PROPERTY, "true",
                DistributionSettings.FALLBACK_LOCAL_PROPERTY, "true",
                DistributionSettings.ALLOW_INSECURE_HTTP_PROPERTY, "true",
                DistributionSettings.COORDINATOR_URL_PROPERTY, "http://127.0.0.1:" + coordinator.getAddress().getPort());
        Map<String, String> previous = new HashMap<>();
        settings.forEach((name, value) -> previous.put(name, System.setProperty(name, value)));
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        try (var process = new URLClassLoader(processClasspath(older), ClassLoader.getPlatformClassLoader())) {
            Thread.currentThread().setContextClassLoader(process);
            var build = (Runnable) process.loadClass(Build.class.getName()).getConstructor().newInstance();

            assertThatThrownBy(build::run).isInstanceOf(IllegalStateException.class)
                    .hasMessage("This build uses the classes of " + older.toRealPath() + ", which belong to another version of Test "
                            + "Distribution. Give every citrus-test-distribution* dependency of the project the version of "
                            + "the extension.");

            assertThat(requests).isEmpty();
            assertThat(System.getProperty(TEST_RAN)).as("no silent local run").isNull();
        } finally {
            Thread.currentThread().setContextClassLoader(context);
            previous.forEach((name, value) -> {
                if (value == null) {
                    System.clearProperty(name);
                } else {
                    System.setProperty(name, value);
                }
            });
            System.clearProperty(TEST_RAN);
            coordinator.stop(0);
        }
    }

    private static URL[] processClasspath(Path first) throws Exception {
        List<URL> urls = new ArrayList<>(List.of(first.toRealPath().toUri().toURL()));
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            urls.add(Path.of(entry).toUri().toURL());
        }
        return urls.toArray(URL[]::new);
    }

    /** Compiles the class again with another number: the compiler copies constants, so a changed field is not enough. */
    private void compileProtocolVersion(Path classes, String number) throws Exception {
        Path source = Path.of(System.getProperty("basedir", ".")).resolve("../citrus-test-distribution-protocol/src/main/java")
                .resolve(ProtocolVersion.class.getName().replace('.', '/') + ".java");
        String current = "CURRENT = " + ProtocolVersion.CURRENT + ";";
        String text = Files.readString(source);
        assertThat(text).containsOnlyOnce(current);
        Path changed = Files.writeString(Files.createDirectories(tempDir.resolve("source")).resolve("ProtocolVersion.java"),
                text.replace(current, number));
        assertThat(ToolProvider.findFirst("javac").orElseThrow().run(System.out, System.err, "--release", "21", "-proc:none",
                "-classpath", System.getProperty("java.class.path"), "-d", classes.toString(), changed.toString())).isZero();
    }

    private static List<String> conflicts(Path... classpath) throws Exception {
        List<URL> urls = new ArrayList<>();
        for (Path entry : classpath) {
            urls.add(entry.toUri().toURL());
        }
        try (var loader = new URLClassLoader(urls.toArray(URL[]::new), null)) {
            return ProtocolClasspathCheck.conflicts(loader);
        }
    }

    private Path jar(String name, Map<String, String> files) throws Exception {
        Path jar = tempDir.resolve(name + ".jar");
        try (OutputStream file = Files.newOutputStream(jar); var out = new JarOutputStream(file)) {
            for (var entry : files.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue().getBytes());
            }
        }
        return jar;
    }
}
