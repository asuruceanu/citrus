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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.citrusframework.distribution.config.DistributionSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.citrusframework.distribution.config.DistributionSettings.EXECUTOR_NETWORK_PROPERTY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExecutorOptionsTest {

    @TempDir
    Path tmp;

    @Test
    void defaultsWhenNothingIsSet() {
        assertEquals(ExecutorOptions.DEFAULT, ExecutorOptions.resolve(new Properties(), Map.of()));
    }

    @Test
    void readsEverySettingFromTheEnvironment() throws Exception {
        // short on purpose: the work folder length is capped and the JUnit temp dir is too long on macOS
        Path dir = Files.createDirectories(Path.of("/tmp/ctd-eo-" + ProcessHandle.current().pid()));
        try {
            assertAllSettings(dir);
        } finally {
            Files.deleteIfExists(dir);
        }
    }

    private static void assertAllSettings(Path dir) {
        Map<String, String> env = Map.of(
                "CITRUS_DIST_EXECUTOR_NETWORK", "ctd-1",
                "CITRUS_DIST_EXECUTOR_ENV", "DOCKER_HOST=tcp://test-docker:2375",
                "CITRUS_DIST_EXECUTOR_WORK_DIR", dir.toString(),
                "CITRUS_DIST_EXECUTOR_MEMORY_MB", "8192",
                "CITRUS_DIST_EXECUTOR_PIDS_LIMIT", "1024",
                "CITRUS_DIST_EXECUTOR_TMP_MB", "4096");
        ExecutorOptions o = ExecutorOptions.resolve(new Properties(), env);
        assertEquals("ctd-1", o.network());
        assertEquals(Map.of("DOCKER_HOST", "tcp://test-docker:2375"), o.environment());
        assertEquals(dir, o.workDir());
        assertEquals(8192, o.memoryMb());
        assertEquals(1024, o.pidsLimit());
        assertEquals(4096, o.tmpMb());
    }

    @Test
    void environmentOverridesProperty() {
        Properties p = new Properties();
        p.setProperty(EXECUTOR_NETWORK_PROPERTY, "from-property");
        ExecutorOptions o = ExecutorOptions.resolve(p, Map.of("CITRUS_DIST_EXECUTOR_NETWORK", "from-env"));
        assertEquals("from-env", o.network());
    }

    @Test
    void propertyIsUsedWhenEnvironmentIsAbsentOrBlank() {
        Properties p = new Properties();
        p.setProperty(EXECUTOR_NETWORK_PROPERTY, "from-property");
        assertEquals("from-property", ExecutorOptions.resolve(p, Map.of()).network());
        assertEquals("from-property",
                ExecutorOptions.resolve(p, Map.of("CITRUS_DIST_EXECUTOR_NETWORK", " ")).network());
    }

    @Test
    void propertyNamesAreStable() {
        String prefix = "citrus.test.distribution.worker.executor.";
        assertEquals(prefix + "network", DistributionSettings.EXECUTOR_NETWORK_PROPERTY);
        assertEquals(prefix + "env", DistributionSettings.EXECUTOR_ENV_PROPERTY);
        assertEquals(prefix + "workDir", DistributionSettings.EXECUTOR_WORK_DIR_PROPERTY);
        assertEquals(prefix + "memoryMb", DistributionSettings.EXECUTOR_MEMORY_MB_PROPERTY);
        assertEquals(prefix + "pidsLimit", DistributionSettings.EXECUTOR_PIDS_LIMIT_PROPERTY);
        assertEquals(prefix + "tmpMb", DistributionSettings.EXECUTOR_TMP_MB_PROPERTY);
    }

    @Test
    void keepsEverythingAfterTheFirstEquals() {
        ExecutorOptions o = ExecutorOptions.resolve(new Properties(),
                Map.of("CITRUS_DIST_EXECUTOR_ENV", "OPTS=-Da=b, ,X=1,"));
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("OPTS", "-Da=b");
        expected.put("X", "1");
        assertEquals(expected, o.environment());
        assertEquals(List.of("OPTS", "X"), List.copyOf(o.environment().keySet()));
    }

    @Test
    void treatsNoneAsNoNetwork() {
        assertNull(ExecutorOptions.resolve(new Properties(), Map.of("CITRUS_DIST_EXECUTOR_NETWORK", "none")).network());
    }

    @ParameterizedTest
    @ValueSource(strings = {"host", "container:abc", "-x", "a b"})
    void rejectsNetwork(String n) {
        assertNamed("CITRUS_DIST_EXECUTOR_NETWORK", Map.of("CITRUS_DIST_EXECUTOR_NETWORK", n));
    }

    @ParameterizedTest
    @ValueSource(strings = {"HOME=x", "JAVA_TOOL_OPTIONS=x", "CITRUS_DIST_WORKER_REGISTRATION_KEY=x", "1A=x", "=x", "NOVALUE"})
    void rejectsEnvironmentEntry(String e) {
        assertNamed("CITRUS_DIST_EXECUTOR_ENV", Map.of("CITRUS_DIST_EXECUTOR_ENV", e));
    }

    @Test
    void rejectsRelativeLongMissingOrCommaWorkDir() throws Exception {
        Path comma = Files.createDirectory(tmp.resolve("a,b"));
        for (String bad : new String[]{"relative/dir", "/" + "x".repeat(ExecutorOptions.MAX_WORK_DIR_LENGTH),
                tmp.resolve("missing").toString(), comma.toString(), "/ctd/../work"}) {
            assertNamed("CITRUS_DIST_EXECUTOR_WORK_DIR", Map.of("CITRUS_DIST_EXECUTOR_WORK_DIR", bad));
        }
    }

    @Test
    void acceptsNonexistentWorkDirInTheConstructor() {
        assertEquals(Path.of("/ctd-work"),
                new ExecutorOptions(null, Map.of(), Path.of("/ctd-work"), 4096, 512, 3072).workDir());
    }

    @Test
    void rejectsLimitsOutsideTheirRanges() {
        for (String v : new String[]{"511", "65537", "abc"}) {
            assertNamed("CITRUS_DIST_EXECUTOR_MEMORY_MB", Map.of("CITRUS_DIST_EXECUTOR_MEMORY_MB", v));
        }
        for (String v : new String[]{"63", "32769", "abc"}) {
            assertNamed("CITRUS_DIST_EXECUTOR_PIDS_LIMIT", Map.of("CITRUS_DIST_EXECUTOR_PIDS_LIMIT", v));
        }
        for (String v : new String[]{"255", "65537", "abc"}) {
            assertNamed("CITRUS_DIST_EXECUTOR_TMP_MB", Map.of("CITRUS_DIST_EXECUTOR_TMP_MB", v));
        }
    }

    private static void assertNamed(String variable, Map<String, String> env) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ExecutorOptions.resolve(new Properties(), env), env.toString());
        assertTrue(e.getMessage().contains(variable), e.getMessage());
    }
}
