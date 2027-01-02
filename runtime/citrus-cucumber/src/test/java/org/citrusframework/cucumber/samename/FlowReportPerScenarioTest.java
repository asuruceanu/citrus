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

package org.citrusframework.cucumber.samename;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.citrusframework.CitrusInstanceManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.EngineFilter;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

import static io.cucumber.junit.platform.engine.Constants.GLUE_PROPERTY_NAME;
import static io.cucumber.junit.platform.engine.Constants.PLUGIN_PROPERTY_NAME;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Scenarios with the same name in two feature files keep their own flow reports.
 */
@Isolated("Changes JVM-wide system properties and the Citrus instance")
class FlowReportPerScenarioTest {

    private static final String REPORT_DIRECTORY_PROPERTY = "citrus.report.directory";
    private static final String REPORT_HISTORY_PROPERTY = "citrus.test.flow.report.history";

    @TempDir
    private Path reportDirectory;

    private String previousDirectory;
    private String previousHistory;

    @BeforeEach
    void setUp() {
        CitrusInstanceManager.reset();
        previousDirectory = System.getProperty(REPORT_DIRECTORY_PROPERTY);
        previousHistory = System.getProperty(REPORT_HISTORY_PROPERTY);
        System.setProperty(REPORT_DIRECTORY_PROPERTY, reportDirectory.toString());
        System.setProperty(REPORT_HISTORY_PROPERTY, "false");
    }

    @AfterEach
    void tearDown() {
        try {
            CitrusInstanceManager.reset();
        } finally {
            restore(REPORT_DIRECTORY_PROPERTY, previousDirectory);
            restore(REPORT_HISTORY_PROPERTY, previousHistory);
        }
    }

    @Test
    void shouldWriteReportOfEachScenario() throws IOException {
        LauncherFactory.create().execute(LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectPackage("org.citrusframework.cucumber.samename"))
                .filters(EngineFilter.includeEngines("cucumber"))
                .configurationParameter(GLUE_PROPERTY_NAME, "org.citrusframework.cucumber.samename")
                .configurationParameter(PLUGIN_PROPERTY_NAME, "org.citrusframework.cucumber.CitrusReporter")
                .build());

        List<Path> reports;
        try (Stream<Path> files = Files.list(reportDirectory)) {
            reports = files.filter(file -> file.getFileName().toString().startsWith("Same_name-"))
                    .sorted()
                    .toList();
        }
        assertEquals(2, reports.size(), reports.toString());
        List<String> texts = reports.stream().map(FlowReportPerScenarioTest::read).toList();
        assertTrue(texts.stream().anyMatch(text -> text.contains("text of the first feature")
                && !text.contains("text of the second feature")), texts.toString());
        assertTrue(texts.stream().anyMatch(text -> text.contains("text of the second feature")
                && !text.contains("text of the first feature")), texts.toString());
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read flow report " + file, e);
        }
    }

    private static void restore(String property, String value) {
        if (value == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, value);
        }
    }
}
