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

package org.citrusframework.distribution.coordinator;

import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.citrusframework.distribution.TestExecutionIdentity;
import org.citrusframework.distribution.model.TestExecutionRecord;
import org.citrusframework.distribution.model.TestOutcomeStatus;

/**
 * The results of one session by test: which outcome counts for each test, and the totals. A test can report more than
 * one result, because its partition was retried after a lost worker (a higher attempt) or because the build repeated it
 * after a failure (a higher rerun). Not thread-safe.
 */
final class SessionTestResults {

    /** As in Maven, one successful run is enough for a test that the build repeats. Otherwise the last run counts. */
    private static final Comparator<TestExecutionRecord> COUNTS_BEFORE = Comparator
            .comparing((TestExecutionRecord run) -> run.status() == TestOutcomeStatus.PASSED)
            .thenComparing(TestExecutionRecord::rerun);

    private final SessionTestResults base;
    private final TestExecutionIdentity identities;
    private final Map<String, TestExecutionRecord> counted = new LinkedHashMap<>();
    private final Set<String> failedOrInterrupted = new HashSet<>();
    /** The latest attempt of every run of a test, by the number of the rerun. */
    private final Map<String, Map<Integer, TestExecutionRecord>> runs = new HashMap<>();
    /** The shares of a test factory report the factory and its class under the same id, so an id can have several. */
    private final Map<String, Set<String>> workUnitsByUniqueId = new HashMap<>();
    /** The last rerun that ran tests inside a class or factory, by its id. */
    private final Map<String, Integer> repeatedContainers = new HashMap<>();
    private int passed;
    private int failed;
    private int skipped;
    private long serialDurationMs;

    SessionTestResults() {
        this(null, new TestExecutionIdentity());
    }

    private SessionTestResults(SessionTestResults base, TestExecutionIdentity identities) {
        this.base = base;
        this.identities = identities;
    }

    /** Results that build on these without changing them, to prepare a batch before it is stored. */
    SessionTestResults pending() {
        return new SessionTestResults(this, identities.copy());
    }

    /**
     * The work unit a result belongs to. A build repeats single tests of a class that first ran as a whole, so a rerun
     * reports another work unit than the run it repeats. Its JUnit unique id leads back to the original one.
     */
    String workUnitKey(String reported, String uniqueId, int rerun) {
        if (rerun == 0 || uniqueId == null || uniqueId.isBlank()
                || counted(TestExecutionIdentity.key(reported, null, null, uniqueId)) != null) {
            return reported;
        }
        return Objects.requireNonNullElse(originalWorkUnit(uniqueId), reported);
    }

    /** Identity of a test of the given {@link #workUnitKey work unit}. */
    String key(String workUnitKey, String className, String testName, String uniqueId) {
        return identities.resolve(workUnitKey, className, testName, uniqueId, key -> counted(key) != null);
    }

    int nextAttempt(String key, int rerun) {
        TestExecutionRecord previous = runs(key).get(rerun);
        return previous == null ? 1 : previous.attempt() + 1;
    }

    /** Whether a new result shows that its test both fails and passes. Each recovery is reported once. */
    boolean flaky(String key, String uniqueId, TestOutcomeStatus status, int attempt, int rerun) {
        if (rerun == 0) {
            return attempt > 1 && status == TestOutcomeStatus.PASSED && hasFailed(key);
        }
        TestExecutionRecord previous = counted(key);
        boolean passedBefore = previous != null && previous.status() == TestOutcomeStatus.PASSED;
        return switch (status) {
            case PASSED -> (hasFailed(key) && !passedBefore)
                    || (ancestorFailed(uniqueId) && !(passedBefore && previous.rerun() > 0));
            case FAILED -> runs(key).values().stream()
                    .anyMatch(run -> run.rerun() < rerun && run.status() == TestOutcomeStatus.PASSED);
            case SKIPPED, STARTED -> false;
        };
    }

    void addInterrupted(Collection<String> keys) {
        failedOrInterrupted.addAll(keys);
    }

    void record(TestExecutionRecord result) {
        String key = key(result.workUnitKey(), result.className(), result.testName(), result.uniqueId());
        if ("|#".equals(key)) {
            key = result.id();
        }
        if (result.status() == TestOutcomeStatus.FAILED) {
            failedOrInterrupted.add(key);
        }
        if (result.uniqueId() != null && !result.uniqueId().isBlank() && result.workUnitKey() != null) {
            workUnitsByUniqueId.computeIfAbsent(TestExecutionIdentity.boundedUniqueId(result.uniqueId()),
                    id -> new LinkedHashSet<>()).add(result.workUnitKey());
        }
        if (result.rerun() > 0) {
            dropFailedAncestors(result);
        }
        if (result.status() == TestOutcomeStatus.FAILED && result.rerun() < repeatedInRerun(result.uniqueId())) {
            return; // arrived after the tests of a later rerun had shown that the class or factory ran again
        }
        Map<Integer, TestExecutionRecord> latest = new HashMap<>(runs(key));
        latest.merge(result.rerun(), result, (previous, next) -> supersedes(next, previous) ? next : previous);
        runs.put(key, Map.copyOf(latest));
        TestExecutionRecord previous = counted(key);
        TestExecutionRecord best = Collections.max(latest.values(), COUNTS_BEFORE);
        if (best != previous) {
            if (previous != null) {
                adjustTotals(previous, -1);
            }
            counted.put(key, best);
            adjustTotals(best, 1);
        }
    }

    /** Whether a result replaces another one of the same rerun. */
    private static boolean supersedes(TestExecutionRecord result, TestExecutionRecord previous) {
        return result.attempt() > previous.attempt()
                || (result.attempt() == previous.attempt() && result.recordedAt() >= previous.recordedAt());
    }

    /**
     * A failed class setup is reported for the class, which reports nothing when it succeeds. A test that ran inside it
     * later proves that the failure was repeated, and the class reports a new failure if there is one. That holds for
     * every share of a test factory: a rerun repeats all of them, and a share without tests reports nothing.
     */
    private void dropFailedAncestors(TestExecutionRecord result) {
        for (String ancestor = parent(result.uniqueId()); ancestor != null; ancestor = parent(ancestor)) {
            repeatedContainers.merge(TestExecutionIdentity.boundedUniqueId(ancestor), result.rerun(), Math::max);
            for (String key : keysOf(ancestor)) {
                TestExecutionRecord container = counted.get(key);
                if (container != null && container.status() == TestOutcomeStatus.FAILED && container.rerun() < result.rerun()) {
                    counted.remove(key);
                    runs.remove(key);
                    adjustTotals(container, -1);
                }
            }
        }
    }

    private boolean ancestorFailed(String uniqueId) {
        for (String ancestor = parent(uniqueId); ancestor != null; ancestor = parent(ancestor)) {
            if (keysOf(ancestor).stream().anyMatch(this::hasFailed)) {
                return true;
            }
        }
        return false;
    }

    private List<String> keysOf(String uniqueId) {
        return workUnits(uniqueId).stream()
                .map(workUnit -> TestExecutionIdentity.key(workUnit, null, null, uniqueId)).toList();
    }

    private int repeatedInRerun(String uniqueId) {
        if (uniqueId == null) {
            return 0;
        }
        int own = repeatedContainers.getOrDefault(TestExecutionIdentity.boundedUniqueId(uniqueId), 0);
        return base == null ? own : Math.max(own, base.repeatedInRerun(uniqueId));
    }

    /** JUnit escapes the separator inside segment values, so the last one starts the last segment. */
    private static String parent(String uniqueId) {
        int separator = uniqueId == null ? -1 : uniqueId.lastIndexOf("/[");
        return separator < 0 ? null : uniqueId.substring(0, separator);
    }

    private String originalWorkUnit(String uniqueId) {
        return workUnits(uniqueId).stream().findFirst().orElse(null);
    }

    /** The work units that reported this id, the first one first. */
    private Set<String> workUnits(String uniqueId) {
        Set<String> own = workUnitsByUniqueId.getOrDefault(TestExecutionIdentity.boundedUniqueId(uniqueId), Set.of());
        if (base == null) {
            return own;
        }
        Set<String> all = new LinkedHashSet<>(base.workUnits(uniqueId));
        all.addAll(own);
        return all;
    }

    private Map<Integer, TestExecutionRecord> runs(String key) {
        Map<Integer, TestExecutionRecord> own = runs.get(key);
        return own != null ? own : base == null ? Map.of() : base.runs(key);
    }

    private boolean hasFailed(String key) {
        return failedOrInterrupted.contains(key) || base != null && base.hasFailed(key);
    }

    private TestExecutionRecord counted(String key) {
        TestExecutionRecord result = counted.get(key);
        return result != null || base == null ? result : base.counted(key);
    }

    private void adjustTotals(TestExecutionRecord result, int delta) {
        serialDurationMs += delta * Math.max(0L, result.durationMs());
        switch (result.status()) {
            case PASSED -> passed += delta;
            case FAILED -> failed += delta;
            case SKIPPED -> skipped += delta;
            case STARTED -> { }
        }
    }

    /** The result that counts for each test. */
    Collection<TestExecutionRecord> counted() {
        return counted.values();
    }

    int passed() {
        return passed;
    }

    int failed() {
        return failed;
    }

    int skipped() {
        return skipped;
    }

    long serialDurationMs() {
        return serialDurationMs;
    }
}
