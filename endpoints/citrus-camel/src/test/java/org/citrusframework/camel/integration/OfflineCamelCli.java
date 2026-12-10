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

package org.citrusframework.camel.integration;

import java.nio.file.Path;
import java.util.Map;

import org.citrusframework.camel.cli.CamelCliSettings;

/** Uses the launcher and repository supplied by the distributed Failsafe build. */
final class OfflineCamelCli {
    private static final String QUARKUS_VERSION = System.getProperty("citrus.camel.test.quarkusVersion");

    private OfflineCamelCli() {
    }

    static boolean configured() {
        return QUARKUS_VERSION != null;
    }

    static String[] arguments() {
        return configured() ? new String[]{"--download=false", "--quarkus-version=" + QUARKUS_VERSION} : new String[0];
    }

    static Map<String, String> systemProperties() {
        if (!configured()) {
            return Map.of();
        }
        Path repository = Path.of(CamelCliSettings.getLauncherJarPath()).resolveSibling("repository");
        return Map.of("maven.repo.local", repository.toString());
    }
}
