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

package org.citrusframework.distribution.provisioning;

import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * Versioned provider catalogue entry. The optional icon asset identifies a trusted packaged
 * asset. Each profile ID maps to the capabilities guaranteed by that profile revision.
 */
public record ProviderDescriptor(String id, String displayName, int version, String iconAsset,
                                 List<Field> fields, Map<String, RunnerProfile> profiles) {

    public static final int CURRENT_VERSION = 1;

    public ProviderDescriptor {
        requireText(id, "provider ID");
        requireText(displayName, "display name");
        fields = List.copyOf(fields);
        profiles = Map.copyOf(profiles);
        var keys = new HashSet<String>();
        for (Field field : fields) {
            if (!keys.add(field.key())) {
                throw new IllegalArgumentException("Duplicate configuration field: " + field.key());
            }
        }
        profiles.keySet().forEach(key -> requireText(key, "runner profile ID"));
    }

    /**
     * Describes a string-encoded setting. Version 1 controls are text, number, choice, toggle
     * and credential-reference. The latter carries only a server-side alias. An editor that
     * cannot render a required control must present the configuration read-only. Choices are
     * ordered; constraints describe restrictions such as min, max or pattern. Default and
     * help text may be absent.
     */
    public record Field(String key, String label, String control, boolean required, List<String> choices,
                        Map<String, String> constraints, String defaultValue, String help) {
        public Field {
            requireText(key, "field key");
            requireText(label, "field label");
            requireText(control, "field control");
            choices = List.copyOf(choices);
            constraints = Map.copyOf(constraints);
        }
    }

    public record RunnerProfile(int version, Map<String, String> capabilities) {
        public RunnerProfile {
            if (version < 1) {
                throw new IllegalArgumentException("Runner profile version must be positive");
            }
            capabilities = Map.copyOf(capabilities);
        }
    }

    /** A field-keyed diagnostic safe to return to the editor. Never include credential material. */
    public record ValidationError(String fieldKey, String message) {
        public ValidationError {
            requireText(fieldKey, "field key");
            requireText(message, "validation message");
        }
    }

    static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing " + name);
        }
    }
}
