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

package org.citrusframework.distribution.model;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * Resource and isolation limits of the sandbox that runs a test on a hosted worker. Missing values take the defaults,
 * which equal the limits applied before the sandbox was configurable.
 *
 * @param docker         {@code off} or {@code isolated} (Docker available to tests inside the sandbox)
 * @param network        {@code none} or {@code outbound}; {@code isolated} Docker forces {@code outbound}
 * @param memoryMb       memory limit of the test sandbox in MB
 * @param dockerMemoryMb memory limit of the nested Docker daemon in MB
 * @param pidsLimit      maximum number of processes
 * @param tmpMb          size of the temporary file system in MB
 */
public record TestSandbox(String docker, String network, Integer memoryMb, Integer dockerMemoryMb,
                          Integer pidsLimit, Integer tmpMb) {

    public static final String DOCKER_OFF = "off";
    public static final String DOCKER_ISOLATED = "isolated";
    public static final String NETWORK_NONE = "none";
    public static final String NETWORK_OUTBOUND = "outbound";

    private static final int DEFAULT_MEMORY_MB = 4096;
    private static final int DEFAULT_DOCKER_MEMORY_MB = 6144;
    private static final int DEFAULT_PIDS_LIMIT = 512;
    private static final int DEFAULT_TMP_MB = 3072;

    public static final TestSandbox DEFAULT = new TestSandbox(null, null, null, null, null, null);

    public TestSandbox {
        docker = docker == null ? DOCKER_OFF : docker;
        if (!DOCKER_OFF.equals(docker) && !DOCKER_ISOLATED.equals(docker)) {
            throw new IllegalArgumentException("testSandbox.docker must be one of off, isolated");
        }
        network = network == null ? NETWORK_NONE : network;
        if (!NETWORK_NONE.equals(network) && !NETWORK_OUTBOUND.equals(network)) {
            throw new IllegalArgumentException("testSandbox.network must be one of none, outbound");
        }
        if (DOCKER_ISOLATED.equals(docker)) {
            network = NETWORK_OUTBOUND;
        }
        memoryMb = bounded("memoryMb", memoryMb, DEFAULT_MEMORY_MB, 512, 65536);
        dockerMemoryMb = bounded("dockerMemoryMb", dockerMemoryMb, DEFAULT_DOCKER_MEMORY_MB, 512, 65536);
        pidsLimit = bounded("pidsLimit", pidsLimit, DEFAULT_PIDS_LIMIT, 64, 32768);
        tmpMb = bounded("tmpMb", tmpMb, DEFAULT_TMP_MB, 256, 65536);
    }

    @JsonIgnore
    public boolean dockerEnabled() {
        return DOCKER_ISOLATED.equals(docker);
    }

    private static int bounded(String field, Integer value, int defaultValue, int min, int max) {
        if (value == null) {
            return defaultValue;
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException("testSandbox." + field + " must be between " + min + " and " + max);
        }
        return value;
    }
}
