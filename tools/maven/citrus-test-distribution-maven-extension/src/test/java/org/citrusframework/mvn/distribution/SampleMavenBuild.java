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

import java.io.File;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.coordinator.AuthenticatedTestCluster;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs Maven, in its own process, on a copy of a sample project.
 *
 * @param extension the class path of the Maven extension that the build uses
 */
record SampleMavenBuild(String coordinatorUrl, AuthenticatedTestCluster identity, Path trustStore, List<Path> extension) {

    record Result(int exitCode, String log) {
    }

    /** A Maven build that may still be running. Closing it ends what is left of it. */
    record Running(Process process, Path log) implements AutoCloseable {

        @Override
        public void close() {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
    }

    /** Copies a project from the test resources, for example {@code rerun-project}. */
    static Path copyProject(String name, Path target) throws Exception {
        Path source = Path.of(SampleMavenBuild.class.getResource("/" + name + "/pom.xml").toURI()).getParent();
        try (Stream<Path> files = Files.walk(source)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                Path copy = target.resolve(source.relativize(file).toString());
                Files.createDirectories(copy.getParent());
                Files.copy(file, copy);
            }
        }
        // Maven takes the directory that holds .mvn as the project root.
        Files.createDirectory(target.resolve(".mvn"));
        return target;
    }

    /** Runs a build to its end. Empty arguments are left out. */
    Result run(Path project, String projectKey, List<String> arguments) throws Exception {
        try (Running build = start(project, projectKey, arguments)) {
            assertThat(build.process().waitFor(3, TimeUnit.MINUTES)).as("Maven build ended").isTrue();
            return new Result(build.process().exitValue(), Files.readString(build.log()));
        }
    }

    /** Starts a build and returns at once. Empty arguments are left out. */
    Running start(Path project, String projectKey, List<String> arguments) throws Exception {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("ctd.it.maven.home"), "bin", windows ? "mvn.cmd" : "mvn").toString(), "-B", "-ntp",
                "-Dmaven.ext.class.path=" + extension.stream().map(Path::toString).collect(Collectors.joining(File.pathSeparator)),
                "-Djavax.net.ssl.trustStore=" + trustStore, "-Djavax.net.ssl.trustStorePassword=changeit",
                "-D" + DistributionSettings.ENABLED_PROPERTY + "=true",
                "-D" + DistributionSettings.COORDINATOR_URL_PROPERTY + "=" + coordinatorUrl,
                "-D" + DistributionSettings.FALLBACK_LOCAL_PROPERTY + "=false",
                "-D" + DistributionSettings.PROJECT_KEY_PROPERTY + "=" + projectKey));
        String localRepository = System.getProperty("localRepository");
        if (localRepository != null) {
            command.add("-Dmaven.repo.local=" + localRepository);
        }
        arguments.stream().filter(argument -> !argument.isEmpty()).forEach(command::add);

        Path log = project.resolveSibling("build.log");
        ProcessBuilder builder = new ProcessBuilder(command).directory(project.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().keySet().removeIf(name -> name.startsWith("MAVEN_") || name.startsWith("CITRUS_DIST_"));
        builder.environment().put("JAVA_HOME", System.getProperty("java.home"));
        builder.environment().put("CITRUS_DIST_CI_CLIENT_ID", identity.clientId);
        builder.environment().put("CITRUS_DIST_CI_CLIENT_SECRET", identity.clientSecret);
        return new Running(builder.start(), log);
    }

    /** The extension as this build compiled it, with the libraries Maven would resolve for it. */
    static List<Path> extensionClasspath() {
        return Stream.concat(
                        Stream.of(TestDistributionLifecycleParticipant.class, org.junit.platform.launcher.Launcher.class,
                                org.junit.platform.engine.TestEngine.class, org.junit.platform.commons.JUnitException.class,
                                org.opentest4j.TestAbortedException.class)
                                .map(SampleMavenBuild::locate),
                        TestDistributionLifecycleParticipant.resolveInterceptorClasspathJars().stream())
                .distinct().toList();
    }

    static Path locate(Class<?> type) {
        try {
            return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Maven uses the trust store for its repositories too, so it keeps the public CAs. */
    static Path trustCoordinatorAndPublicCas(Path target) throws Exception {
        AuthenticatedTestCluster.writeTrustStore(target);
        char[] password = "changeit".toCharArray();
        KeyStore trust = KeyStore.getInstance(target.toFile(), password);
        KeyStore publicCas = KeyStore.getInstance(
                Path.of(System.getProperty("java.home"), "lib", "security", "cacerts").toFile(), password);
        for (String alias : Collections.list(publicCas.aliases())) {
            trust.setCertificateEntry(alias, publicCas.getCertificate(alias));
        }
        try (var out = Files.newOutputStream(target)) {
            trust.store(out, password);
        }
        return target;
    }
}
