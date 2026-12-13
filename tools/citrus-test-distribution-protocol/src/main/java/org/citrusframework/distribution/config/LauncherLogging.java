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

/**
 * Initializes Log4j2 for the Test Distribution launchers without touching global configuration.
 * <p>
 * The bundled configuration is only applied when the user did not set {@code log4j2.configurationFile} and
 * log4j-core is on the classpath. The log4j-core dependency is optional, so the {@code Configurator} call lives in a
 * nested holder class that is only loaded after the classpath check.
 */
public final class LauncherLogging {

    public static final String CONFIG_RESOURCE = "citrus-test-distribution-log4j2.properties";

    private static final String CONFIGURATION_FILE_PROPERTY = "log4j2.configurationFile";
    private static final String CONFIGURATOR_CLASS = "org.apache.logging.log4j.core.config.Configurator";

    private LauncherLogging() {
    }

    public static void initialize(ClassLoader loader) {
        if (System.getProperty(CONFIGURATION_FILE_PROPERTY) != null) {
            return;
        }
        try {
            Class.forName(CONFIGURATOR_CLASS, false, loader);
        } catch (ClassNotFoundException | LinkageError e) {
            return;
        }
        Log4jInitializer.initialize(loader);
    }

    private static final class Log4jInitializer {

        private static void initialize(ClassLoader loader) {
            org.apache.logging.log4j.core.config.Configurator.initialize(
                    "citrus-test-distribution", loader, "classpath:" + CONFIG_RESOURCE);
        }
    }
}
