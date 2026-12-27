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

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.citrusframework.distribution.config.DistributionSettings;

/** Launches a sibling of an independently managed worker with its own cache, result journal and working directory. */
final class IndependentOverflowSlot {

    private IndependentOverflowSlot() {
    }

    static Process start(DistributionWorkerConfig config) throws IOException {
        String packagedDir = System.getenv("CITRUS_DIST_WORKER_OVERFLOW_DIR");
        Path dir = (packagedDir == null ? config.cacheDir().resolve("overflow-slot") : Path.of(packagedDir))
                .toAbsolutePath().normalize();
        Files.createDirectories(dir);
        var command = new ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(jvmOptions());
        for (String property : List.of("javax.net.ssl.trustStore", "javax.net.ssl.keyStore")) {
            String store = System.getProperty(property);
            if (store != null && !store.isBlank() && !"NONE".equals(store)) {
                command.add("-D" + property + "=" + Path.of(store).toAbsolutePath().normalize());
            }
        }
        command.add("-D" + DistributionWorkerMain.OVERFLOW_SLOT + "=true");
        command.add("-D" + DistributionWorkerMain.PARENT_PIPE + "=true");
        command.add("-cp");
        command.add(Arrays.stream(System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator), -1))
                .map(entry -> Path.of(entry).toAbsolutePath().normalize().toString())
                .collect(Collectors.joining(File.pathSeparator)));
        command.add(DistributionWorkerMain.class.getName());
        command.add("--coordinator-url=" + config.coordinatorUrl());
        command.add("--worker-id=" + config.workerId());
        command.add("--pool=" + config.poolId());
        command.add("--registration-key-id=" + config.registrationKeyId());
        command.add("--capabilities=" + config.capabilities().entrySet().stream()
                .map(entry -> entry.getKey() + "=" + entry.getValue()).collect(Collectors.joining(",")));
        command.add("--cache-dir=" + dir.resolve("cache"));
        command.add("--cache-cleanup=" + config.cacheCleanup());
        command.add("--cache-free-space-buffer-size=" + config.cacheFreeSpaceBufferBytes());
        var builder = new ProcessBuilder(command).directory(dir.toFile())
                .redirectOutput(ProcessBuilder.Redirect.INHERIT).redirectError(ProcessBuilder.Redirect.INHERIT);
        builder.environment().put(DistributionSettings.WORKER_REGISTRATION_KEY_ENV, config.registrationKey());
        return builder.start();
    }

    private static List<String> jvmOptions() {
        // JAVA_TOOL_OPTIONS, JDK_JAVA_OPTIONS and _JAVA_OPTIONS already apply to the child.
        // Use the launcher command line so agents from those variables are not installed twice.
        var arguments = ProcessHandle.current().info().arguments().map(List::of).orElse(List.of());
        int entry = arguments.indexOf("-jar");
        if (entry < 0) entry = arguments.indexOf(DistributionWorkerMain.class.getName());
        List<String> options = entry < 0 ? ManagementFactory.getRuntimeMXBean().getInputArguments()
                : arguments.subList(0, entry);
        return forwardedOptions(options);
    }

    static List<String> forwardedOptions(List<String> options) {
        return options.stream()
                .filter(option -> !option.startsWith("-D" + DistributionSettings.WORKER_REGISTRATION_KEY_PROPERTY + "="))
                .filter(option -> !option.equals("-agentlib:jdwp") && !option.startsWith("-agentlib:jdwp=")
                        && !option.startsWith("-Xrunjdwp:"))
                .map(IndependentOverflowSlot::resolveAgentJar)
                .toList();
    }

    private static String resolveAgentJar(String option) {
        String prefix = "-javaagent:";
        if (!option.startsWith(prefix)) return option;
        int separator = option.indexOf('=', prefix.length());
        String jar = option.substring(prefix.length(), separator < 0 ? option.length() : separator);
        String arguments = separator < 0 ? "" : option.substring(separator);
        return prefix + Path.of(jar).toAbsolutePath() + arguments;
    }
}
