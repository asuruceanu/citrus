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

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.engine.reporting.ReportEntry;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ReportedEndpointsTest {

    @Test
    void collectsTheEndpointsATestPublishes() {
        ReportedEndpoints endpoints = new ReportedEndpoints();
        List<List<String>> collected = new ArrayList<>();
        List<List<String>> afterwards = new ArrayList<>();
        LauncherFactory.create().execute(LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(Publishing.class)).build(), new TestExecutionListener() {
                    @Override
                    public void reportingEntryPublished(TestIdentifier test, ReportEntry entry) {
                        endpoints.record(test, entry);
                    }

                    @Override
                    public void executionFinished(TestIdentifier test, TestExecutionResult result) {
                        if (test.isTest()) {
                            collected.add(endpoints.drain(test));
                            afterwards.add(endpoints.drain(test));
                        }
                    }
                });

        assertEquals(List.of(List.of("orders", "invoices")), collected);
        assertEquals(List.of(List.of()), afterwards, "forgotten once read");
    }

    static class Publishing {
        @Test
        void publishes(TestReporter reporter) {
            reporter.publishEntry("endpoint", "orders");
            reporter.publishEntry("endpoint", "invoices");
            reporter.publishEntry("endpoint", "orders");
            reporter.publishEntry("other", "ignored");
        }
    }
}
