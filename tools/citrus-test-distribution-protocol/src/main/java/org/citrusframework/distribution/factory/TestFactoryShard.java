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

package org.citrusframework.distribution.factory;

import java.util.Arrays;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.platform.engine.ConfigurationParameters;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;

/**
 * One share of the tests a JUnit {@code @TestFactory} method creates. A test belongs to exactly one share, chosen by its
 * display name, so the shares need neither a list of the tests nor the same order of tests on every machine.
 *
 * @param index the number of this share, starting at 1
 * @param count how many shares there are
 */
public record TestFactoryShard(int index, int count) {

    private static final String FACTORY_SEGMENT = "test-factory";
    /** The configuration parameter that hands a run its share. */
    static final String PARAMETER = "citrus.test.distribution.testFactoryShard";

    private static final String AUTODETECTION = "junit.jupiter.extensions.autodetection.enabled";
    private static final String AUTODETECTION_INCLUDE = "junit.jupiter.extensions.autodetection.include";
    private static final String AUTODETECTION_EXCLUDE = "junit.jupiter.extensions.autodetection.exclude";
    /** Named, not referenced: its class needs JUnit Jupiter, which modules with other test engines do not have. */
    private static final String EXTENSION = TestFactoryShard.class.getName() + "Extension";

    public TestFactoryShard {
        if (count < 1 || index < 1 || index > count) {
            throw new IllegalArgumentException("Invalid test factory shard " + index + "/" + count);
        }
    }

    /** Parses the {@link #toString()} form, for example {@code 2/4}. */
    public static TestFactoryShard parse(String value) {
        int slash = value.indexOf('/');
        try {
            return new TestFactoryShard(Integer.parseInt(value.substring(0, Math.max(0, slash))),
                    Integer.parseInt(value.substring(slash + 1)));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid test factory shard " + value, e);
        }
    }

    /** The share that the run of {@code plan} is limited to. */
    public static Optional<TestFactoryShard> of(TestPlan plan) {
        return plan.getConfigurationParameters().get(PARAMETER).map(TestFactoryShard::parse);
    }

    /** Whether the JUnit Jupiter version in use can load this extension without loading others the build left out. */
    public static boolean isSupported(ClassLoader classLoader) {
        try {
            Class<?> constants = Class.forName("org.junit.jupiter.engine.Constants", false, classLoader);
            constants.getField("EXTENSIONS_AUTODETECTION_INCLUDE_PROPERTY_NAME");
            return true;
        } catch (ReflectiveOperationException | LinkageError e) {
            return false;
        }
    }

    /**
     * Limits the run to this share, and keeps the extensions the build itself lets JUnit detect.
     *
     * @throws IllegalStateException if the build excludes the extension, because the run would not be limited
     */
    public LauncherDiscoveryRequestBuilder configure(LauncherDiscoveryRequestBuilder request) {
        ConfigurationParameters configured = request.build().getConfigurationParameters();
        request.configurationParameter(PARAMETER, toString());
        if (configured.getBoolean(AUTODETECTION).orElse(false)) {
            configured.get(AUTODETECTION_EXCLUDE).filter(TestFactoryShard::matchesExtension).ifPresent(exclude -> {
                throw new IllegalStateException("Cannot run share " + this + " of a test factory: " + AUTODETECTION_EXCLUDE
                        + "=" + exclude + " excludes " + EXTENSION);
            });
            configured.get(AUTODETECTION_INCLUDE).filter(include -> !include.isBlank())
                    .ifPresent(include -> request.configurationParameter(AUTODETECTION_INCLUDE, include + "," + EXTENSION));
        } else {
            request.configurationParameter(AUTODETECTION, "true")
                    .configurationParameter(AUTODETECTION_INCLUDE, EXTENSION)
                    .configurationParameter(AUTODETECTION_EXCLUDE, "");
        }
        return request;
    }

    /** Whether one of the comma-separated patterns, in which {@code *} stands for any text, matches the extension. */
    private static boolean matchesExtension(String patterns) {
        return Arrays.stream(patterns.split(",")).map(String::trim).filter(pattern -> !pattern.isEmpty())
                .anyMatch(pattern -> EXTENSION.matches(
                        Arrays.stream(pattern.split("\\*", -1)).map(Pattern::quote).collect(Collectors.joining(".*"))));
    }

    /** Whether this share runs the test or container with this display name, created directly by the factory. */
    public boolean contains(String displayName) {
        return Math.floorMod(displayName.hashCode(), count) == index - 1;
    }

    /** Whether {@code identifier} is a method that creates tests at run time. */
    public static boolean isFactory(TestIdentifier identifier) {
        return FACTORY_SEGMENT.equals(identifier.getUniqueIdObject().getLastSegment().getType());
    }

    /** The test or container a factory created directly that is, or encloses, {@code identifier}. */
    public static Optional<TestIdentifier> createdNode(TestPlan plan, TestIdentifier identifier) {
        for (TestIdentifier node = identifier; node != null; ) {
            TestIdentifier parent = plan.getParent(node).orElse(null);
            if (parent != null && isFactory(parent)) {
                return Optional.of(node);
            }
            node = parent;
        }
        return Optional.empty();
    }

    /**
     * The id to report for a test of this share. JUnit numbers the tests of each run from 1, so tests of different
     * shares would otherwise have the same id. Test {@code #2} of share {@code 3/4} becomes {@code #7}: every share gets
     * numbers of its own, and the id keeps the form JUnit and build tools expect.
     */
    public String reportedId(TestIdentifier identifier) {
        UniqueId id = identifier.getUniqueIdObject();
        UniqueId reported = null;
        boolean created = false;
        for (UniqueId.Segment segment : id.getSegments()) {
            String value = created ? "#" + ownNumber(segment.getValue()) : segment.getValue();
            created = FACTORY_SEGMENT.equals(segment.getType());
            reported = reported == null ? UniqueId.root(segment.getType(), value) : reported.append(segment.getType(), value);
        }
        return reported == null ? id.toString() : reported.toString();
    }

    private long ownNumber(String number) {
        return (Long.parseLong(number.substring(1)) - 1) * count + index;
    }

    @Override
    public String toString() {
        return index + "/" + count;
    }
}
