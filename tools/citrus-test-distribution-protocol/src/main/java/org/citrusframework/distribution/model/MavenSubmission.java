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
public record MavenSubmission(Map<String, String> properties, String projects, boolean noTransferProgress) {
    private static final Pattern PROPERTY_NAME = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,191}");
    private static final Set<String> VISIBLE = Set.of(
            "maven.repo.local", "maven.repo.local.tail", "skipTests", "maven.test.skip", "skipITs",
            DistributionSettings.ENABLED_PROPERTY, DistributionSettings.PARTITION_POLICY_PROPERTY,
            DistributionSettings.POOL_ID_PROPERTY, DistributionSettings.PROJECT_NAME_PROPERTY,
            DistributionSettings.PROJECT_KEY_PROPERTY, DistributionSettings.RUN_GROUP_PROPERTY,
            DistributionSettings.PREWARM_PROPERTY, DistributionSettings.FALLBACK_LOCAL_PROPERTY,
            DistributionSettings.MIN_REMOTE_DURATION_MS_PROPERTY, DistributionSettings.MIN_REMOTE_COLD_UNITS_PROPERTY,
            DistributionSettings.MAX_PARTITION_SIZE_PROPERTY, DistributionSettings.MAX_RETRIES_PROPERTY,
            DistributionSettings.DEFAULT_DURATION_MS_PROPERTY, DistributionSettings.LOCAL_EXECUTORS_PROPERTY,
            DistributionSettings.FORK_PROPERTY, DistributionSettings.SKIP_PROPERTY, DistributionSettings.OUTPUT_CAPTURE_PROPERTY);

    public MavenSubmission {
        var display = new TreeMap<String, String>();
        if (properties != null) {
            properties.forEach((key, value) -> {
                if (key != null && PROPERTY_NAME.matcher(key).matches()) {
                    display.put(key, VISIBLE.contains(key) ? bounded(value) : "[hidden]");
                }
            });
        }
        properties = Collections.unmodifiableMap(display);
        projects = bounded(projects);
    }

    private static String bounded(String value) {
        return value == null || value.length() <= 2048 ? value : value.substring(0, 2047) + "…";
    }
}
