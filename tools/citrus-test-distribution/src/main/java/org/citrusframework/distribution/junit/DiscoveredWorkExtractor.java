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

package org.citrusframework.distribution.junit;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.citrusframework.distribution.annotations.RemoteOnly;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.factory.TestFactoryShard;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.scheduler.CapabilityMatcher;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Extracts distributable remote {@link WorkUnitSpec}s and pinned {@code @LocalOnly} units from a JUnit {@link TestPlan},
 * and spreads the tests of {@code @TestFactory} methods over several units when the build asks for it.
 */
public final class DiscoveredWorkExtractor {

    private static final Logger LOG = LoggerFactory.getLogger(DiscoveredWorkExtractor.class);

    private DiscoveredWorkExtractor() {
    }

    public record ExtractedWork(
            List<WorkUnitSpec> localUnits,
            List<WorkUnitSpec> remoteUnits,
            boolean hasRemoteOnlyUnits,
            Set<String> durationEligibleKeys) {
        public ExtractedWork(List<WorkUnitSpec> localUnits, List<WorkUnitSpec> remoteUnits, boolean hasRemoteOnlyUnits) {
            this(localUnits, remoteUnits, hasRemoteOnlyUnits, Set.of());
        }
    }

    public static ExtractedWork extract(TestPlan testPlan, long defaultDurationMs) {
        return extract(testPlan, defaultDurationMs, Set.of());
    }

    /**
     * @param partiallySelectedClasses unique ids of class containers whose tests the host's discovery filters pruned
     *                                 (see {@link #partiallySelectedClasses}); they are split into method units, since a
     *                                 class unit would run the tests the host excluded
     */
    public static ExtractedWork extract(TestPlan testPlan, long defaultDurationMs, Set<String> partiallySelectedClasses) {
        return extract(testPlan, defaultDurationMs, partiallySelectedClasses, Set.of(), Set.of());
    }

    static ExtractedWork extract(TestPlan testPlan, long defaultDurationMs, Set<String> partiallySelectedClasses,
                                 Set<String> remoteLocalOnlyClasses, Set<String> remoteLocalOnlyMethods) {
        Selection selection = new Selection(
                partiallySelectedClasses != null ? partiallySelectedClasses : Set.of(), remoteLocalOnlyClasses,
                remoteLocalOnlyMethods.stream().map(DiscoveredWorkExtractor::normalizeMethodSelector)
                        .collect(Collectors.toUnmodifiableSet()), new LinkedHashSet<>(), factoryShards());
        return extractWork(testPlan, defaultDurationMs, selection);
    }

    private static int factoryShards() {
        int shards = DistributionSettings.getTestFactoryShards();
        if (shards > 1 && !TestFactoryShard.isSupported(DiscoveredWorkExtractor.class.getClassLoader())) {
            LOG.warn("{} needs a newer JUnit Jupiter; the tests of a test factory stay together",
                    DistributionSettings.TEST_FACTORY_SHARDS_PROPERTY);
            return 1;
        }
        return shards;
    }

    private static String normalizeMethodSelector(String selector) {
        return selector.replaceAll("\\s+", "");
    }

    private record Selection(Set<String> partialClasses, Set<String> remoteLocalOnlyClasses,
                             Set<String> remoteLocalOnlyMethods, Set<String> durationEligibleKeys, int factoryShards) {

        boolean isLocalOnly(Class<?> testClass) {
            return !remoteLocalOnlyClasses.contains(testClass.getName())
                    && CapabilityMatcher.isLocalOnly(testClass, null);
        }

        boolean overridesMethodPin(Class<?> testClass, String methodSelector) {
            return !remoteLocalOnlyMethods.isEmpty()
                    && remoteLocalOnlyMethods.contains(testClass.getName() + "#" + normalizeMethodSelector(methodSelector));
        }

        boolean isLocalOnly(Class<?> testClass, Method method, String methodSelector) {
            if (CapabilityMatcher.isLocalOnly(null, method) && overridesMethodPin(testClass, methodSelector)) {
                return isLocalOnly(testClass);
            }
            return CapabilityMatcher.isLocalOnly(
                    remoteLocalOnlyClasses.contains(testClass.getName()) ? null : testClass, method);
        }

        boolean declaresRemoteOnly(Class<?> testClass) {
            return testClass.isAnnotationPresent(RemoteOnly.class);
        }

        boolean declaresRemoteOnly(Class<?> testClass, Method method) {
            return declaresRemoteOnly(testClass) || (method != null && method.isAnnotationPresent(RemoteOnly.class));
        }
    }

    /**
     * Class containers of {@code testPlan} that hold fewer tests than the same classes discovered without filters:
     * Surefire's {@code -Dtest=Class#method}, {@code groups} and {@code excludedGroups} prune the host plan with
     * discovery filters that a worker would not apply to a whole-class selection. Returns no classes when the
     * unfiltered discovery fails, which keeps whole-class units.
     */
    public static Set<String> partiallySelectedClasses(org.junit.platform.launcher.Launcher launcher, TestPlan testPlan) {
        List<org.junit.platform.engine.DiscoverySelector> selectors = new ArrayList<>();
        Map<String, Integer> planned = new LinkedHashMap<>();
        for (TestIdentifier root : testPlan.getRoots()) {
            for (TestIdentifier top : testPlan.getChildren(root)) {
                if (top.getSource().orElse(null) instanceof ClassSource) {
                    selectors.add(org.junit.platform.engine.discovery.DiscoverySelectors.selectUniqueId(top.getUniqueId()));
                }
            }
            countTests(testPlan, root, planned);
        }
        if (selectors.isEmpty()) {
            return Set.of();
        }
        try {
            TestPlan full = launcher.discover(org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder.request()
                    .selectors(selectors)
                    .build());
            Map<String, Integer> available = new LinkedHashMap<>();
            for (TestIdentifier root : full.getRoots()) {
                countTests(full, root, available);
            }
            Set<String> partial = new java.util.HashSet<>();
            planned.forEach((uid, count) -> {
                Integer all = available.get(uid);
                if (all != null && count < all) {
                    partial.add(uid);
                }
            });
            return partial;
        } catch (RuntimeException e) {
            return Set.of();
        }
    }

    /** Number of tests below every class container under {@code node}, keyed by the container's unique id. */
    private static int countTests(TestPlan plan, TestIdentifier node, Map<String, Integer> counts) {
        Set<TestIdentifier> children = plan.getChildren(node);
        boolean testMethod = node.getSource().orElse(null) instanceof MethodSource;
        // Template and data-driven methods can add their test invocations during execution.
        int tests = node.isTest() || (testMethod && children.isEmpty()) ? 1 : 0;
        for (TestIdentifier child : children) {
            tests += countTests(plan, child, counts);
        }
        if (node.isContainer() && node.getSource().orElse(null) instanceof ClassSource) {
            counts.put(node.getUniqueId(), tests);
        }
        return tests;
    }

    private static ExtractedWork extractWork(TestPlan testPlan, long defaultDurationMs, Selection selection) {
        Map<String, WorkUnitSpec> localByKey = new LinkedHashMap<>();
        Map<String, WorkUnitSpec> remoteByKey = new LinkedHashMap<>();
        boolean[] hasRemoteOnly = {false};

        for (TestIdentifier root : testPlan.getRoots()) {
            for (TestIdentifier topChild : testPlan.getChildren(root)) {
                collectClassOrMethodNode(testPlan, topChild, defaultDurationMs, localByKey, remoteByKey, hasRemoteOnly, selection);
            }
        }
        return new ExtractedWork(
                List.copyOf(localByKey.values()),
                List.copyOf(remoteByKey.values()),
                hasRemoteOnly[0], Set.copyOf(selection.durationEligibleKeys()));
    }

    private static void collectClassOrMethodNode(TestPlan plan,
                                                 TestIdentifier node,
                                                 long defaultDurationMs,
                                                 Map<String, WorkUnitSpec> localByKey,
                                                 Map<String, WorkUnitSpec> remoteByKey,
                                                 boolean[] hasRemoteOnly,
                                                 Selection selection) {
        Optional<TestSource> srcOpt = node.getSource();
        if (srcOpt.isPresent() && srcOpt.get() instanceof ClassSource classSource) {
            Class<?> testClass = classSource.getJavaClass();
            inspectTestClass(plan, node, testClass, defaultDurationMs, localByKey, remoteByKey, hasRemoteOnly, selection);
            return;
        }
        for (TestIdentifier child : plan.getChildren(node)) {
            collectClassOrMethodNode(plan, child, defaultDurationMs, localByKey, remoteByKey, hasRemoteOnly, selection);
        }
    }

    private static void inspectTestClass(TestPlan plan,
                                         TestIdentifier classNode,
                                         Class<?> testClass,
                                         long defaultDurationMs,
                                         Map<String, WorkUnitSpec> localByKey,
                                         Map<String, WorkUnitSpec> remoteByKey,
                                         boolean[] hasRemoteOnly,
                                         Selection selection) {
        Set<TestIdentifier> children = plan.getChildren(classNode);
        // Classes enclosing this one in the plan (outermost first): for an inherited @Nested class this is the
        // subclass, which the worker must select it through. Their class-level pins and capabilities apply here too.
        List<Class<?>> enclosing = enclosingClasses(plan, classNode);
        List<String> enclosingNames = enclosing.stream().map(Class::getName).toList();
        String keyPrefix = enclosingNames.isEmpty() ? "" : String.join("/", enclosingNames) + "/";
        boolean enclosingLocal = enclosing.stream().anyMatch(selection::isLocalOnly);
        boolean enclosingRemote = enclosing.stream().anyMatch(selection::declaresRemoteOnly);
        Map<String, String> enclosingCaps = new LinkedHashMap<>();
        enclosing.forEach(c -> enclosingCaps.putAll(CapabilityMatcher.extractRequiredCapabilities(c, null)));
        boolean hasSpecialMethodAnnotations = false;
        boolean splitsFactory = false;
        // A class unit selects the whole class, nested classes included. When nested classes are in the plan, the
        // plan may hold only some of them (Surefire includes such as *Tests select single nested classes), so the
        // class is split into its own method units and one unit per nested class instead.
        boolean hasNestedClasses = children.stream().anyMatch(
                child -> child.getSource().orElse(null) instanceof ClassSource);

        for (TestIdentifier child : children) {
            if (child.getSource().isPresent() && child.getSource().get() instanceof MethodSource ms) {
                Method javaMethod = resolveMethod(testClass, ms);
                if (javaMethod != null) {
                    String methodSelector = buildMethodSelectorName(ms);
                    boolean methodPin = CapabilityMatcher.isLocalOnly(null, javaMethod);
                    if (methodPin || selection.isLocalOnly(testClass, javaMethod, methodSelector)
                            || selection.declaresRemoteOnly(testClass, javaMethod)
                            || !CapabilityMatcher.extractRequiredCapabilities(null, javaMethod).isEmpty()) {
                        hasSpecialMethodAnnotations = true;
                    }
                }
                if (selection.factoryShards() > 1 && TestFactoryShard.isFactory(child)) {
                    splitsFactory = true;
                }
            }
        }

        boolean pruned = selection.partialClasses().contains(classNode.getUniqueId());
        if (!hasSpecialMethodAnnotations && !splitsFactory && !hasNestedClasses && !pruned && !children.isEmpty()) {
            boolean local = enclosingLocal || selection.isLocalOnly(testClass);
            if (!local && (enclosingRemote || selection.declaresRemoteOnly(testClass))) {
                hasRemoteOnly[0] = true;
            }
            Map<String, String> caps = new LinkedHashMap<>(enclosingCaps);
            caps.putAll(CapabilityMatcher.extractRequiredCapabilities(testClass, null));
            WorkUnitSpec unit = new WorkUnitSpec(keyPrefix + testClass.getName(), testClass.getName(), null, null,
                    caps, defaultDurationMs, enclosingNames);
            if (!local && !enclosingRemote && !selection.declaresRemoteOnly(testClass) && caps.isEmpty()) {
                selection.durationEligibleKeys().add(unit.key());
            }
            (local ? localByKey : remoteByKey).putIfAbsent(unit.key(), unit);
            return;
        }

        for (TestIdentifier child : children) {
            if (child.getSource().isPresent() && child.getSource().get() instanceof MethodSource ms) {
                Method javaMethod = resolveMethod(testClass, ms);
                String methodSelector = buildMethodSelectorName(ms);
                boolean local = enclosingLocal || selection.isLocalOnly(testClass, javaMethod, methodSelector);
                if (!local && (enclosingRemote || selection.declaresRemoteOnly(testClass, javaMethod))) {
                    hasRemoteOnly[0] = true;
                }
                Map<String, String> caps = new LinkedHashMap<>(enclosingCaps);
                caps.putAll(CapabilityMatcher.extractRequiredCapabilities(testClass, javaMethod));
                String key = keyPrefix + testClass.getName() + "#" + methodSelector;
                int shards = !local && TestFactoryShard.isFactory(child) ? selection.factoryShards() : 1;
                for (int index = 1; index <= shards; index++) {
                    String shard = shards > 1 ? new TestFactoryShard(index, shards).toString() : null;
                    String unitKey = shard != null ? key + "[" + shard + "]" : key;
                    WorkUnitSpec unit = new WorkUnitSpec(
                            unitKey, testClass.getName(), methodSelector, shard, caps, defaultDurationMs, enclosingNames);
                    (local ? localByKey : remoteByKey).putIfAbsent(unitKey, unit);
                }
            } else if (child.getSource().isPresent() && child.getSource().get() instanceof ClassSource) {
                // @Nested classes are not covered by the outer class's method units: give them their own units.
                collectClassOrMethodNode(plan, child, defaultDurationMs, localByKey, remoteByKey, hasRemoteOnly, selection);
            }
        }
    }

    /** Classes of the plan's class containers above {@code classNode}, outermost first. */
    private static List<Class<?>> enclosingClasses(TestPlan plan, TestIdentifier classNode) {
        List<Class<?>> enclosing = new ArrayList<>();
        Optional<TestIdentifier> parent = plan.getParent(classNode);
        while (parent.isPresent()) {
            if (parent.get().getSource().orElse(null) instanceof ClassSource cs) {
                try {
                    enclosing.add(0, cs.getJavaClass());
                } catch (RuntimeException notLoadable) {
                    break;
                }
            }
            parent = plan.getParent(parent.get());
        }
        return enclosing;
    }

    private static String buildMethodSelectorName(MethodSource ms) {
        String types = ms.getMethodParameterTypes();
        if (types != null && !types.isBlank()) {
            return ms.getMethodName() + "(" + types + ")";
        }
        return ms.getMethodName();
    }

    private static Method resolveMethod(Class<?> testClass, MethodSource ms) {
        try {
            return ms.getJavaMethod();
        } catch (Exception ignored) {
            for (Method m : testClass.getDeclaredMethods()) {
                if (m.getName().equals(ms.getMethodName())) {
                    return m;
                }
            }
            return null;
        }
    }
}
