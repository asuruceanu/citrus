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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;

import static org.citrusframework.distribution.config.DistributionSettings.*;

/**
 * Settings a worker's launcher can apply to the locked executor container that runs each test partition. They only
 * attach the executor to things (a network, environment variables, a shared work folder) and size it; none of them
 * can weaken the executor's safety floor.
 *
 * @param network     name of an existing Docker network, or {@code null} for no network
 * @param environment extra environment variables, in insertion order
 * @param workDir     host folder for partition work folders, mounted at the identical path, or {@code null}
 * @param memoryMb    memory limit in MB
 * @param pidsLimit   process limit
 * @param tmpMb       size of the executor's {@code /tmp} in MB
 */
record ExecutorOptions(String network, Map<String, String> environment, Path workDir,
                       int memoryMb, int pidsLimit, int tmpMb) {

    static final ExecutorOptions DEFAULT = new ExecutorOptions(null, Map.of(), null, 4096, 512, 3072);

    /** Longest work folder: {@code <workDir>/<16 hex>/tmp/cdtmp-<13 hex>} must stay within 64 characters. */
    static final int MAX_WORK_DIR_LENGTH = 23;

    private static final Pattern NETWORK = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_.-]*");
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Set<String> REFUSED_ENV_NAMES = Set.of("HOME", "TMPDIR", "PATH", "CLASSPATH", "JAVA_HOME",
            "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS");

    ExecutorOptions {
        if (network != null && (!NETWORK.matcher(network).matches() || network.equals("host")
                || network.equals("none"))) {
            throw invalid(EXECUTOR_NETWORK_ENV, "must be a plain Docker network name, not 'host' or a mode such as "
                    + "'container:<id>': " + network);
        }
        Map<String, String> copy = new LinkedHashMap<>();
        environment.forEach((name, value) -> {
            checkEnvironmentEntry(name, value);
            copy.put(name, value);
        });
        environment = Collections.unmodifiableMap(copy);
        if (workDir != null) {
            String text = workDir.toString();
            if (!workDir.isAbsolute() || !workDir.normalize().equals(workDir) || text.contains(",")
                    || text.length() > MAX_WORK_DIR_LENGTH) {
                throw invalid(EXECUTOR_WORK_DIR_ENV, "must be an absolute, normalised path of at most "
                        + MAX_WORK_DIR_LENGTH + " characters without a comma: " + text);
            }
        }
        checkRange(EXECUTOR_MEMORY_MB_ENV, memoryMb, 512, 65536);
        checkRange(EXECUTOR_PIDS_LIMIT_ENV, pidsLimit, 64, 32768);
        checkRange(EXECUTOR_TMP_MB_ENV, tmpMb, 256, 65536);
    }

    /** Resolves the options; a system property wins over the environment variable, like other worker settings. */
    static ExecutorOptions resolve(Properties properties, Map<String, String> environment) {
        String network = setting(properties, environment, EXECUTOR_NETWORK_PROPERTY, EXECUTOR_NETWORK_ENV);
        if ("none".equals(network)) {
            network = null;
        }
        Map<String, String> env = parseEnvironment(
                setting(properties, environment, EXECUTOR_ENV_PROPERTY, EXECUTOR_ENV_ENV));
        Path workDir = null;
        String dir = setting(properties, environment, EXECUTOR_WORK_DIR_PROPERTY, EXECUTOR_WORK_DIR_ENV);
        if (dir != null) {
            workDir = Path.of(dir);
            if (!Files.isDirectory(workDir)) {
                throw invalid(EXECUTOR_WORK_DIR_ENV, "must be an existing directory: " + dir);
            }
        }
        return new ExecutorOptions(network, env, workDir,
                number(properties, environment, EXECUTOR_MEMORY_MB_PROPERTY, EXECUTOR_MEMORY_MB_ENV, DEFAULT.memoryMb),
                number(properties, environment, EXECUTOR_PIDS_LIMIT_PROPERTY, EXECUTOR_PIDS_LIMIT_ENV, DEFAULT.pidsLimit),
                number(properties, environment, EXECUTOR_TMP_MB_PROPERTY, EXECUTOR_TMP_MB_ENV, DEFAULT.tmpMb));
    }

    private static Map<String, String> parseEnvironment(String value) {
        Map<String, String> result = new LinkedHashMap<>();
        if (value == null) {
            return result;
        }
        for (String entry : value.split(",")) {
            if (entry.isBlank()) {
                continue;
            }
            int eq = entry.indexOf('=');
            if (eq < 0) {
                throw invalid(EXECUTOR_ENV_ENV, "entries must be NAME=value: " + entry.trim());
            }
            result.put(entry.substring(0, eq).trim(), entry.substring(eq + 1).trim());
        }
        return result;
    }

    private static void checkEnvironmentEntry(String name, String value) {
        if (!ENV_NAME.matcher(name).matches()) {
            throw invalid(EXECUTOR_ENV_ENV, "invalid environment variable name: " + name);
        }
        if (REFUSED_ENV_NAMES.contains(name) || name.startsWith("CITRUS_DIST_")) {
            throw invalid(EXECUTOR_ENV_ENV, "the executor sets or protects this variable itself: " + name);
        }
        if (value == null || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw invalid(EXECUTOR_ENV_ENV, "the value of " + name + " must not contain a line break");
        }
    }

    private static String setting(Properties properties, Map<String, String> environment, String propertyKey,
                                  String environmentKey) {
        String value = properties.getProperty(propertyKey);
        if (value == null || value.isBlank()) {
            value = environment.get(environmentKey);
        }
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static int number(Properties properties, Map<String, String> environment, String propertyKey,
                              String environmentKey, int fallback) {
        String value = setting(properties, environment, propertyKey, environmentKey);
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw invalid(environmentKey, "must be a whole number: " + value);
        }
    }

    private static void checkRange(String variable, int value, int min, int max) {
        if (value < min || value > max) {
            throw invalid(variable, "must be between " + min + " and " + max + ": " + value);
        }
    }

    private static IllegalArgumentException invalid(String variable, String message) {
        return new IllegalArgumentException(variable + " " + message);
    }
}
