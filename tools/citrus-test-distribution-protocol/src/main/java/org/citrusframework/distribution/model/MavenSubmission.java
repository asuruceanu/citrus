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

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import org.citrusframework.distribution.config.DistributionSettings;

/** Displayable Maven user properties and observed CLI options at session creation. */
public record MavenSubmission(Map<String, String> properties, String projects, boolean noTransferProgress, boolean truncated,
                              String workSubmissionId) {
    private static final int MAX_PROPERTIES = 64;
    private static final int MAX_PROPERTY_CHARS = 8192;
    private static final Pattern PROPERTY_NAME = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,191}");
    private static final Set<String> VISIBLE = Set.of(
            "maven.repo.local", "maven.repo.local.tail", "skipTests", "maven.test.skip", "skipITs",
            "aether.checksums.algorithms", "maven.javadoc.skip", "maven.source.skip", "maven.test.failure.ignore",
            DistributionSettings.ENABLED_PROPERTY, DistributionSettings.PARTITION_POLICY_PROPERTY,
            DistributionSettings.POOL_ID_PROPERTY, DistributionSettings.PROJECT_NAME_PROPERTY,
            DistributionSettings.PROJECT_KEY_PROPERTY, DistributionSettings.RUN_GROUP_PROPERTY,
            DistributionSettings.PREWARM_PROPERTY, DistributionSettings.FALLBACK_LOCAL_PROPERTY,
            DistributionSettings.MIN_REMOTE_DURATION_MS_PROPERTY, DistributionSettings.MIN_REMOTE_COLD_UNITS_PROPERTY,
            DistributionSettings.MAX_PARTITION_SIZE_PROPERTY, DistributionSettings.MAX_RETRIES_PROPERTY,
            DistributionSettings.DEFAULT_DURATION_MS_PROPERTY, DistributionSettings.LOCAL_EXECUTORS_PROPERTY,
            DistributionSettings.TEST_FACTORY_SHARDS_PROPERTY,
            DistributionSettings.FORK_PROPERTY, DistributionSettings.SKIP_PROPERTY, DistributionSettings.OUTPUT_CAPTURE_PROPERTY,
            DistributionSettings.COVERAGE_REQUIRED_PROPERTY);

    public MavenSubmission(Map<String, String> properties, String projects, boolean noTransferProgress, boolean truncated) {
        this(properties, projects, noTransferProgress, truncated, null);
    }

    public MavenSubmission(Map<String, String> properties, String projects, boolean noTransferProgress) {
        this(properties, projects, noTransferProgress, false);
    }

    public MavenSubmission {
        // Reserve the budget for displayable settings before retaining names with hidden values.
        var display = new TreeMap<String, String>();
        int remaining = MAX_PROPERTY_CHARS;
        if (properties != null) {
            for (String key : VISIBLE.stream().sorted().toList()) {
                if (!properties.containsKey(key)) continue;
                String value = bounded(properties.get(key));
                int cost = key.length() + (value == null ? 0 : value.length());
                if (cost > remaining) {
                    truncated = true;
                    continue;
                }
                display.put(key, value);
                remaining -= cost;
            }
            for (String key : properties.keySet()) {
                if (key == null || VISIBLE.contains(key) || !PROPERTY_NAME.matcher(key).matches()) continue;
                int cost = key.length() + "[hidden]".length();
                if (display.size() >= MAX_PROPERTIES || cost > remaining) {
                    truncated = true;
                    break;
                }
                display.put(key, "[hidden]");
                remaining -= cost;
            }
        }
        properties = Collections.unmodifiableMap(display);
        projects = bounded(projects);
    }

    private static String bounded(String value) {
        return value == null || value.length() <= 2048 ? value : value.substring(0, 2047) + "…";
    }
}
