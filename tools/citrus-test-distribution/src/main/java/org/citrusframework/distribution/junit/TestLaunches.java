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

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.citrusframework.distribution.model.WorkUnitSpec;

/**
 * Remembers which test classes this JVM launched for a test plugin execution. Surefire and Failsafe repeat failed tests
 * ({@code rerunFailingTestsCount}) by launching them again in the same JVM, so a class that was launched before is
 * being repeated. A build that is resumed after a crash starts a new JVM and counts from the first run again.
 */
final class TestLaunches {

    private static final Map<List<String>, TestLaunches> BY_EXECUTION = new HashMap<>();

    /** How often each test class was launched. */
    private final Map<List<String>, Integer> launches = new HashMap<>();
    /** By test class: whether each part of it that could have run on a worker ran on this machine. */
    private final Map<List<String>, Map<Part, Boolean>> placedLocally = new HashMap<>();

    /** A method or share of a test factory; both are {@code null} for the whole class. */
    private record Part(String method, String share) {

        private static final Part WHOLE_CLASS = new Part(null, null);

        private static Part of(WorkUnitSpec unit) {
            return new Part(unit.methodName(), unit.testFactoryShard());
        }
    }

    /** The launches of one test plugin execution in a session. */
    static TestLaunches of(String sessionId, String moduleName, String execution) {
        synchronized (BY_EXECUTION) {
            return BY_EXECUTION.computeIfAbsent(
                    List.of(sessionId, moduleName, execution == null ? "" : execution), key -> new TestLaunches());
        }
    }

    /** Behaves like a new JVM; for tests. */
    static void reset() {
        synchronized (BY_EXECUTION) {
            BY_EXECUTION.clear();
        }
    }

    /**
     * Counts a launch of these work units.
     *
     * @return how often their tests were launched before; 0 is the first run
     */
    synchronized int start(Collection<WorkUnitSpec> units) {
        Set<List<String>> classes = new HashSet<>();
        units.forEach(unit -> classes.add(testClass(unit)));
        int rerun = 0;
        for (List<String> testClass : classes) {
            rerun = Math.max(rerun, launches.merge(testClass, 1, Integer::sum) - 1);
        }
        return rerun;
    }

    /**
     * The keys of the units to run on this machine. A repeated test runs where it failed: elsewhere, another
     * environment could explain a different outcome.
     */
    Set<String> localKeys(int rerun, List<WorkUnitSpec> units, Supplier<Set<String>> chooseLocal) {
        if (rerun == 0) {
            return chooseLocal.get();
        }
        synchronized (this) {
            Set<String> local = new HashSet<>();
            units.stream().filter(this::ranLocally).forEach(unit -> local.add(unit.key()));
            return local;
        }
    }

    synchronized void placed(List<WorkUnitSpec> units, Set<String> localKeys) {
        units.forEach(unit -> placedLocally.computeIfAbsent(testClass(unit), name -> new HashMap<>())
                .putIfAbsent(Part.of(unit), localKeys.contains(unit.key())));
    }

    private boolean ranLocally(WorkUnitSpec unit) {
        Map<Part, Boolean> parts = placedLocally.getOrDefault(testClass(unit), Map.of());
        Boolean local = parts.getOrDefault(Part.of(unit), parts.get(Part.WHOLE_CLASS));
        // A build can repeat a whole class that first ran in parts.
        return local != null ? local : !parts.isEmpty() && !parts.containsValue(false);
    }

    private static List<String> testClass(WorkUnitSpec unit) {
        List<String> names = new ArrayList<>(unit.enclosingClassNames());
        names.add(unit.className());
        return names;
    }
}
