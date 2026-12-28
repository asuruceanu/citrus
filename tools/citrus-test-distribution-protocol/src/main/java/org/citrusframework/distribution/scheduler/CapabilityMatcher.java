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

package org.citrusframework.distribution.scheduler;

import java.lang.reflect.Method;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.citrusframework.distribution.annotations.AgentRequirement;
import org.citrusframework.distribution.annotations.LocalOnly;
import org.citrusframework.distribution.annotations.RemoteOnly;
import org.citrusframework.distribution.config.RunnerContract;

/**
 * Evaluates test placement annotations and matches required capabilities against worker attributes.
 */
public final class CapabilityMatcher {

    private static final Set<String> NUMERIC_THRESHOLD_KEYS = Set.of("memoryMb", "cpuCores");
    private static final Pattern CAPABILITY_TOKEN = Pattern.compile("[A-Za-z0-9._-]+");

    private CapabilityMatcher() {
    }

    public static boolean isLocalOnly(Class<?> testClass, Method testMethod) {
        if (testMethod != null) {
            if (testMethod.isAnnotationPresent(LocalOnly.class)) {
                return true;
            }
            if (testMethod.isAnnotationPresent(RemoteOnly.class)) {
                return false;
            }
        }
        return testClass != null && testClass.isAnnotationPresent(LocalOnly.class);
    }

    public static boolean isRemoteOnly(Class<?> testClass, Method testMethod) {
        if (isLocalOnly(testClass, testMethod)) {
            return false;
        }
        if (testMethod != null && testMethod.isAnnotationPresent(RemoteOnly.class)) {
            return true;
        }
        return testClass != null && testClass.isAnnotationPresent(RemoteOnly.class);
    }

    public static Map<String, String> extractRequiredCapabilities(Class<?> testClass, Method testMethod) {
        Map<String, String> merged = new LinkedHashMap<>();
        if (testClass != null) {
            for (AgentRequirement req : testClass.getAnnotationsByType(AgentRequirement.class)) {
                merged.put(req.key(), req.value());
            }
        }
        if (testMethod != null) {
            for (AgentRequirement req : testMethod.getAnnotationsByType(AgentRequirement.class)) {
                merged.put(req.key(), req.value());
            }
        }
        return merged;
    }

    /**
     * Validates capability keys and values for settings that require strict capability tokens.
     *
     * @throws IllegalArgumentException if a key or value does not match {@code [A-Za-z0-9._-]+}
     */
    public static void validateCapabilities(Map<String, String> capabilities) {
        if (capabilities == null) {
            return;
        }
        for (Map.Entry<String, String> entry : capabilities.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || !CAPABILITY_TOKEN.matcher(key).matches()) {
                throw new IllegalArgumentException("Invalid capability key '" + key + "'");
            }
            if (value == null || !CAPABILITY_TOKEN.matcher(value).matches()) {
                throw new IllegalArgumentException("Invalid value '" + value + "' for capability '" + key + "'");
            }
        }
    }

    /**
     * Whether an independently managed pool may run work with these requirements. Requirements on capabilities that
     * every worker reports about itself ({@code jdk} and the {@code citrus.workspace.*} protocol versions) are left
     * out: the build adds them to every forked partition, the worker's own capabilities are checked against them, and
     * a pool admits only workers that have every capability the pool declares. All other requirements must be
     * declared by the pool.
     */
    public static boolean matchesPool(Map<String, String> requiredCapabilities, Map<String, String> poolCapabilities) {
        if (requiredCapabilities == null || requiredCapabilities.isEmpty()) {
            return true;
        }
        Map<String, String> declared = new LinkedHashMap<>();
        requiredCapabilities.forEach((key, value) -> {
            if (!isWorkerReported(key)) {
                declared.put(key, value);
            }
        });
        return matches(declared, poolCapabilities);
    }

    /** Capabilities every worker reports about its own runtime, rather than ones a pool owner vouches for. */
    public static boolean isWorkerReported(String key) {
        return key != null && ("jdk".equals(key) || key.startsWith(WORKSPACE_CAPABILITY_PREFIX));
    }

    private static final String WORKSPACE_CAPABILITY_PREFIX = "citrus.workspace.";

    /** The worker-reported entries of the given capabilities. */
    public static Map<String, String> builtIns(Map<String, String> capabilities) {
        Map<String, String> builtIns = new LinkedHashMap<>();
        if (capabilities != null) {
            capabilities.forEach((key, value) -> {
                if (isWorkerReported(key)) {
                    builtIns.put(key, value);
                }
            });
        }
        return builtIns;
    }

    /**
     * The requirements other than the contract of the build's test runner. What an earlier worker reported says nothing
     * about the contracts of the next one, so remembered capabilities are compared with these only.
     */
    public static Map<String, String> withoutRunnerContract(Map<String, String> requirements) {
        Map<String, String> others = new LinkedHashMap<>();
        if (requirements != null) {
            requirements.forEach((key, value) -> {
                if (!RunnerContract.isCapability(key)) {
                    others.put(key, value);
                }
            });
        }
        return others;
    }

    /**
     * Whether a managed pool may run work with these requirements. Declared keys are compared with the declaration;
     * built-in keys that are not declared are skipped while no worker has reported them yet
     * ({@code observedBuiltIns == null}) and compared with the observed values afterwards; anything else is unmet.
     */
    public static boolean matchesManaged(Map<String, String> required, Map<String, String> declared,
                                         Map<String, String> observedBuiltIns) {
        return matchesManagedRuntimes(required, declared, observedBuiltIns == null ? null : List.of(observedBuiltIns));
    }

    /**
     * Like {@link #matchesManaged(Map, Map, Map)}, for a revision whose workers report different built-ins, such as
     * during a rolling update of the worker image. The undeclared built-in requirements must all be met by one of the
     * observed runtimes, because one worker runs the work; {@code null} skips them while no worker has reported any.
     */
    public static boolean matchesManagedRuntimes(Map<String, String> required, Map<String, String> declared,
                                                 Collection<Map<String, String>> observedRuntimes) {
        if (required == null || required.isEmpty()) {
            return true;
        }
        Map<String, String> builtIns = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : required.entrySet()) {
            String key = entry.getKey();
            String declaredValue = declared == null ? null : declared.get(key);
            if (declaredValue != null) {
                if (!matchesRequirement(key, entry.getValue(), declaredValue)) {
                    return false;
                }
            } else if (isWorkerReported(key)) {
                builtIns.put(key, entry.getValue());
            } else {
                return false;
            }
        }
        if (builtIns.isEmpty() || observedRuntimes == null) {
            return true;
        }
        for (Map<String, String> runtime : observedRuntimes) {
            if (matches(builtIns, runtime)) {
                return true;
            }
        }
        return false;
    }

    public static boolean matches(Map<String, String> requiredCapabilities, Map<String, String> workerCapabilities) {
        if (requiredCapabilities == null || requiredCapabilities.isEmpty()) {
            return true;
        }
        if (workerCapabilities == null || workerCapabilities.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, String> entry : requiredCapabilities.entrySet()) {
            String key = entry.getKey();
            String required = entry.getValue();
            String actual = workerCapabilities.get(key);
            if (!matchesRequirement(key, required, actual)) {
                return false;
            }
        }
        return true;
    }

    public static boolean matchesRequirement(String key, String required, String actual) {
        if (required == null || actual == null) {
            return false;
        }
        required = required.trim();
        actual = actual.trim();
        if (required.startsWith(">=")) {
            return compareNumericAtLeast(required.substring(2).trim(), actual);
        }
        if (NUMERIC_THRESHOLD_KEYS.contains(key)) {
            try {
                double reqVal = Double.parseDouble(required);
                double actVal = Double.parseDouble(actual);
                return actVal >= reqVal;
            } catch (NumberFormatException ignored) {
                // Fall back to exact string comparison
            }
        }
        return required.equalsIgnoreCase(actual);
    }

    private static boolean compareNumericAtLeast(String thresholdText, String actualText) {
        try {
            double threshold = Double.parseDouble(thresholdText);
            double actual = Double.parseDouble(actualText);
            return actual >= threshold;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
