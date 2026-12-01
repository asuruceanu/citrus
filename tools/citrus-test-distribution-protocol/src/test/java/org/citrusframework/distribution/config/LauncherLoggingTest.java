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

import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.Configuration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class LauncherLoggingTest {

    private static final String PROPERTY = "log4j2.configurationFile";

    @Test
    void shouldConfigureOnlyTheGivenLoaderContext() {
        String previous = System.clearProperty(PROPERTY);
        try {
            ClassLoader loader = getClass().getClassLoader();
            LauncherLogging.initialize(loader);

            LoggerContext context = LoggerContext.getContext(loader, false, null);
            assertNotNull(context.getConfiguration().getAppender("STDOUT"));
            assertNull(System.getProperty(PROPERTY));
        } finally {
            restore(previous);
        }
    }

    @Test
    void shouldRespectUserConfigurationFile() {
        String previous = System.setProperty(PROPERTY, "user-config-that-does-not-matter.xml");
        try {
            ClassLoader loader = getClass().getClassLoader();
            Configuration before = LoggerContext.getContext(loader, false, null).getConfiguration();

            LauncherLogging.initialize(loader);

            assertSame(before, LoggerContext.getContext(loader, false, null).getConfiguration());
        } finally {
            restore(previous);
        }
    }

    private static void restore(String previous) {
        if (previous == null) {
            System.clearProperty(PROPERTY);
        } else {
            System.setProperty(PROPERTY, previous);
        }
    }
}
