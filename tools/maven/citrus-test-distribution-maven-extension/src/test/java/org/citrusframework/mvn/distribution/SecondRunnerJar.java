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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.spi.ToolProvider;
import java.util.stream.Stream;

import org.citrusframework.distribution.runner.TestRunnerMain;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Builds another version of the test runner from its sources. Its events carry the extra field
 * {@code "runnerBuild": "second"}, and it prints the path of its own jar to the test log.
 */
final class SecondRunnerJar {

    static final String FIELD = "runnerBuild";
    static final String FIELD_VALUE = "second";
    /** Stands before the path of the jar in the test log. */
    static final String LOG_PREFIX = "Second test runner: ";

    private static final Path SOURCES = Path.of(System.getProperty("basedir", "."))
            .resolve("../../citrus-test-distribution-runner/src/main/java").toAbsolutePath().normalize();

    private SecondRunnerJar() {
    }

    static Path create(Path directory) throws Exception {
        Path changed = directory.resolve("sources");
        List<String> compile = new ArrayList<>(List.of("--release", "21", "-proc:none", "-nowarn",
                "-classpath", System.getProperty("java.class.path"), "-d", directory.resolve("classes").toString()));
        try (Stream<Path> files = Files.walk(SOURCES)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                String source = Files.readString(file);
                if (file.endsWith("TestRunnerMain.java")) {
                    source = change(source);
                }
                Path copy = changed.resolve(SOURCES.relativize(file).toString());
                Files.createDirectories(copy.getParent());
                compile.add(Files.writeString(copy, source).toString());
            }
        }
        run("javac", compile);
        Path jar = directory.resolve("citrus-test-distribution-runner-second.jar");
        run("jar", List.of("--create", "--file", jar.toString(), "-C", directory.resolve("classes").toString(), "."));
        return jar;
    }

    private static String change(String source) {
        String withField = replaceOnce(source, "RunEventJson.event(event)",
                "RunEventJson.event(event).replaceFirst(\"\\\\{\", \"{\\\"" + FIELD + "\\\":\\\"" + FIELD_VALUE + "\\\",\")");
        String startCapture = "capture = ChildCapture.start(request);";
        return replaceOnce(withField, startCapture, startCapture + " System.out.println(\"" + LOG_PREFIX + "\" + "
                + "java.nio.file.Path.of(" + TestRunnerMain.class.getSimpleName()
                + ".class.getProtectionDomain().getCodeSource().getLocation().toURI()));");
    }

    private static String replaceOnce(String source, String code, String replacement) {
        assertThat(source.split(Pattern.quote(code), -1)).as("the runner has the code once: " + code).hasSize(2);
        return source.replace(code, replacement);
    }

    private static void run(String tool, List<String> arguments) {
        assertThat(ToolProvider.findFirst(tool).orElseThrow().run(System.out, System.err, arguments.toArray(String[]::new)))
                .as(tool).isZero();
    }
}
