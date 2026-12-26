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

package org.citrusframework.distribution.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.stream.Collectors;

/**
 * The JaCoCo agent of a build's test JVM, and how a worker starts the same agent in its own test JVMs.
 * <p>
 * The build sends its agent JAR as a workspace file and the options that decide which classes are measured. The worker
 * chooses where the agent writes and returns that file with the partition's results.
 */
public record JacocoAgent(Path jar, Map<String, String> options) {

    /** Reported by workers that run the build's agent and return its execution data. */
    public static final String CAPABILITY = "citrus.workspace.jacoco.v1";
    /** The agent options of a build that measures coverage; absent when it does not. */
    public static final String OPTIONS_PROPERTY = "citrus.test.distribution.internal.jacocoOptions";

    /** Workspace path of the agent JAR. */
    public static final String JAR_PATH = ".citrus-dist/coverage/jacocoagent.jar";
    /** Workspace path of the execution data the worker returns. */
    public static final String DATA_PATH = ".citrus-dist/coverage/jacoco.exec";

    private static final String ARGUMENT = "-javaagent:";
    /** The package was never renamed; released agents only append a commit to {@code internal}. */
    private static final String PREMAIN_PACKAGE = "org.jacoco.agent.rt.";
    /** Options about what is measured. The others say where the data goes, which differs on a worker. */
    private static final Set<String> FORWARDED = Set.of("includes", "excludes", "exclclassloader",
            "inclbootstrapclasses", "inclnolocationclasses", "sessionid");

    public JacocoAgent {
        options = Map.copyOf(options);
    }

    /** The first JaCoCo agent among {@code jvmArguments}. */
    public static Optional<JacocoAgent> find(List<String> jvmArguments) {
        return jvmArguments.stream().filter(JacocoAgent::isAgent).findFirst().map(argument -> {
            String options = argument.contains("=") ? argument.substring(argument.indexOf('=') + 1) : "";
            return new JacocoAgent(jarOf(argument), parse(options));
        });
    }

    /** Whether {@code jvmArgument} starts a JaCoCo agent, whatever its JAR is called. */
    public static boolean isAgent(String jvmArgument) {
        if (!jvmArgument.startsWith(ARGUMENT)) {
            return false;
        }
        Path jar = jarOf(jvmArgument);
        if (!Files.isRegularFile(jar)) {
            return false;
        }
        try (JarFile file = new JarFile(jar.toFile())) {
            Manifest manifest = file.getManifest();
            String premain = manifest == null ? null
                    : manifest.getMainAttributes().getValue(new Attributes.Name("Premain-Class"));
            return premain != null && premain.startsWith(PREMAIN_PACKAGE);
        } catch (IOException e) {
            return false;
        }
    }

    /** The options a worker needs to measure the same classes, in agent syntax. */
    public String forwardedOptions() {
        return options.entrySet().stream().filter(option -> FORWARDED.contains(option.getKey()))
                .sorted(Map.Entry.comparingByKey())
                .map(option -> option.getKey() + "=" + option.getValue())
                .collect(Collectors.joining(","));
    }

    /**
     * The JVM argument that measures a partition running in {@code workspace}.
     *
     * @throws IllegalArgumentException if {@code forwardedOptions} contains an option the build may not choose
     */
    public static String workerArgument(Path workspace, String forwardedOptions) {
        for (String option : parse(forwardedOptions).keySet()) {
            if (!FORWARDED.contains(option)) {
                throw new IllegalArgumentException("Unsupported JaCoCo option in partition assignment: " + option);
            }
        }
        return ARGUMENT + workspace.resolve(JAR_PATH) + "=destfile=" + workspace.resolve(DATA_PATH)
                + ",append=false,output=file,dumponexit=true" + (forwardedOptions.isEmpty() ? "" : "," + forwardedOptions);
    }

    private static Path jarOf(String argument) {
        // Like the JVM: the JAR path ends at the first '='.
        int end = argument.indexOf('=');
        return Path.of(argument.substring(ARGUMENT.length(), end < 0 ? argument.length() : end));
    }

    private static Map<String, String> parse(String options) {
        Map<String, String> result = new LinkedHashMap<>();
        // Like the agent: a comma separates options only in front of the next name.
        for (String option : options.split(",(?=[a-zA-Z0-9_\\-]+=)")) {
            int separator = option.indexOf('=');
            if (separator > 0) {
                result.put(option.substring(0, separator), option.substring(separator + 1));
            } else if (!option.isBlank()) {
                throw new IllegalArgumentException("Invalid JaCoCo agent option: " + option);
            }
        }
        return result;
    }
}
