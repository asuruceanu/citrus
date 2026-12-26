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

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.platform.engine.reporting.ReportEntry;
import org.junit.platform.launcher.TestIdentifier;

/**
 * Endpoints that tests name themselves, through JUnit's own reporting: a test or extension publishes a report entry with
 * the key {@value #ENTRY_KEY}, for example {@code testReporter.publishEntry("endpoint", "orders")}.
 */
public final class ReportedEndpoints {

    public static final String ENTRY_KEY = "endpoint";

    private final Map<String, Set<String>> byTest = new ConcurrentHashMap<>();

    public void record(TestIdentifier test, ReportEntry entry) {
        String endpoint = entry.getKeyValuePairs().get(ENTRY_KEY);
        if (endpoint != null && !endpoint.isBlank()) {
            byTest.compute(test.getUniqueId(), (id, endpoints) -> {
                Set<String> all = endpoints != null ? endpoints : new LinkedHashSet<>();
                all.add(endpoint.trim());
                return all;
            });
        }
    }

    /** The endpoints {@code test} reported; forgets them. */
    public List<String> drain(TestIdentifier test) {
        Set<String> endpoints = byTest.remove(test.getUniqueId());
        return endpoints == null ? List.of() : List.copyOf(endpoints);
    }
}
