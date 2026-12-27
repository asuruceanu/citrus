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

import java.util.List;

import org.citrusframework.distribution.model.TestExecutionRecord;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.citrusframework.distribution.model.TestOutcomeStatus.FAILED;
import static org.citrusframework.distribution.model.TestOutcomeStatus.PASSED;

class SessionTestResultsTest {

    private static final String CLASS = "[engine:junit-jupiter]/[class:pkg.A]";

    private final SessionTestResults results = new SessionTestResults();
    private long clock;

    @Test
    void rerunOfOneTestReplacesTheFailureOfTheWholeClassRun() {
        report(results, "pkg.A", "stable", PASSED, 1, 0);
        report(results, "pkg.A", "flaky", FAILED, 1, 0);
        assertTotals(1, 1);

        var rerun = report(results, "pkg.A#flaky()", "flaky", PASSED, 1, 1);

        assertThat(rerun.workUnitKey()).isEqualTo("pkg.A");
        assertThat(rerun.flaky()).isTrue();
        assertTotals(2, 0);
    }

    @Test
    void countsOneRecoveryWhenAPassedTestIsRepeatedWithItsSiblings() {
        report(results, "pkg.A", "one", FAILED, 1, 0);
        report(results, "pkg.A", "stable", PASSED, 1, 0);

        assertThat(report(results, "pkg.A", "stable", PASSED, 1, 1).flaky()).as("never failed").isFalse();
        assertThat(report(results, "pkg.A", "one", PASSED, 1, 1).flaky()).isTrue();
        assertThat(report(results, "pkg.A", "one", PASSED, 1, 2).flaky()).as("counted before").isFalse();
        assertTotals(2, 0);
    }

    @Test
    void oneSuccessIsEnoughWhenARerunFails() {
        report(results, "pkg.A", "one", PASSED, 1, 0);

        assertThat(report(results, "pkg.A", "one", FAILED, 1, 1).flaky()).isTrue();
        assertTotals(1, 0);
        assertThat(report(results, "pkg.A", "one", PASSED, 1, 2).flaky()).isFalse();
        assertTotals(1, 0);
    }

    @Test
    void laterAttemptOfTheFirstRunDoesNotReplaceARerun() {
        report(results, "pkg.A", "one", FAILED, 2, 0);
        assertThat(report(results, "pkg.A", "one", PASSED, 1, 1).flaky()).isTrue();

        report(results, "pkg.A", "one", FAILED, 3, 0);

        assertTotals(1, 0);
    }

    @Test
    void passedRerunOfTheTestsClearsAFailedClassSetup() {
        container(results, "pkg.A", 0);
        assertTotals(0, 1);

        assertThat(report(results, "pkg.A", "one", PASSED, 1, 1).flaky()).isTrue();
        assertThat(report(results, "pkg.A", "two", PASSED, 1, 1).flaky()).as("its class failed too").isTrue();
        assertTotals(2, 0);
        assertThat(report(results, "pkg.A", "one", PASSED, 1, 2).flaky()).isFalse();
    }

    @Test
    void classThatFailsAgainAfterItsTestsStaysFailed() {
        report(results, "pkg.A", "one", PASSED, 1, 0);
        container(results, "pkg.A", 0);
        report(results, "pkg.A", "one", PASSED, 1, 1);
        assertTotals(1, 0);

        container(results, "pkg.A", 1);

        assertTotals(1, 1);
    }

    @Test
    void rerunClearsTheFailedFactoryOfEveryShare() {
        String factory = CLASS + "/[test-factory:f()]";
        for (String unit : List.of("pkg.A#f[1/2]", "pkg.A#f[2/2]")) {
            results.record(result(results, unit, "f", factory, FAILED, 1, 0));
        }
        assertTotals(0, 2);

        var first = result(results, "pkg.A#f[1/2]", "a", factory + "/[dynamic-test:#1]", PASSED, 1, 1);
        results.record(first);

        // Share 2 may have no tests, so only its sibling can show that the factory ran again.
        assertTotals(1, 0);
        assertThat(first.flaky()).isTrue();
        results.record(result(results, "pkg.A#f[2/2]", "f", factory, FAILED, 1, 1));
        assertTotals(1, 1);
    }

    @Test
    void lateFailureOfAnEarlierRunDoesNotReturnToTheClass() {
        container(results, "pkg.A", 0);
        report(results, "pkg.A", "one", PASSED, 1, 1);
        assertTotals(1, 0);

        container(results, "pkg.A", 0);
        assertTotals(1, 0);

        container(results, "pkg.A", 1);
        assertTotals(1, 1);
    }

    @Test
    void successOfAnEarlierRunCountsWhenARetriedRerunFails() {
        report(results, "pkg.A", "one", PASSED, 1, 0);
        report(results, "pkg.A", "one", PASSED, 1, 1);

        assertThat(report(results, "pkg.A", "one", FAILED, 2, 1).flaky()).isTrue();

        assertTotals(1, 0);
        assertThat(results.nextAttempt(results.key("pkg.A", "pkg.A", "one", CLASS + "/[method:one()]"), 1)).isEqualTo(3);
    }

    @Test
    void laterAttemptReplacesASuccessOfTheSameRun() {
        report(results, "pkg.A", "one", PASSED, 1, 1);
        report(results, "pkg.A", "one", FAILED, 2, 1);
        assertTotals(0, 1);
    }

    @Test
    void pendingBatchSeesItsOwnFailuresAndLeavesTheStoredResultsAlone() {
        report(results, "pkg.A", "one", FAILED, 1, 0);
        var pending = results.pending();

        assertThat(report(pending, "pkg.A#one()", "one", PASSED, 1, 1).flaky()).isTrue();
        report(pending, "pkg.A", "two", FAILED, 1, 0);
        var second = report(pending, "pkg.A#two()", "two", PASSED, 1, 1);
        assertThat(second.flaky()).isTrue();
        assertThat(second.workUnitKey()).isEqualTo("pkg.A");

        assertTotals(0, 1);
    }

    @Test
    void factorySourcesWithTheSameUniqueIdStaySeparate() {
        String id = CLASS + "/[test-factory:f()]/[dynamic-test:#1]";
        for (String source : List.of("a", "b")) {
            results.record(result(results, "pkg.A#f[" + source + "]", "test", id, FAILED, 1, 0));
        }
        assertTotals(0, 2);

        var rerun = result(results, "pkg.A#f[b]", "test", id, PASSED, 1, 1);
        results.record(rerun);

        assertThat(rerun.workUnitKey()).isEqualTo("pkg.A#f[b]");
        assertTotals(1, 1);
    }

    @Test
    void numbersAttemptsWithinEachRerun() {
        report(results, "pkg.A", "one", FAILED, 1, 0);
        String key = results.key("pkg.A", "pkg.A", "one", CLASS + "/[method:one()]");

        assertThat(results.nextAttempt(key, 0)).isEqualTo(2);
        assertThat(results.nextAttempt(key, 1)).isEqualTo(1);
    }

    private TestExecutionRecord report(SessionTestResults target, String workUnit, String test, TestOutcomeStatus status,
                                       int attempt, int rerun) {
        var result = result(target, workUnit, test, CLASS + "/[method:" + test + "()]", status, attempt, rerun);
        target.record(result);
        return result;
    }

    private void container(SessionTestResults target, String workUnit, int rerun) {
        target.record(result(target, workUnit, "A", CLASS, FAILED, 1, rerun));
    }

    /** The record the coordinator builds for a reported result. */
    private TestExecutionRecord result(SessionTestResults target, String reportedUnit, String test, String uniqueId,
                                       TestOutcomeStatus status, int attempt, int rerun) {
        String workUnit = target.workUnitKey(reportedUnit, uniqueId, rerun);
        String key = target.key(workUnit, "pkg.A", test, uniqueId);
        clock++;
        return new TestExecutionRecord("id-" + clock, "session", "partition", "worker", workUnit, "pkg.A", test, status,
                1L, attempt, target.flaky(key, uniqueId, status, attempt, rerun), null, null, List.of(), clock, uniqueId, rerun);
    }

    private void assertTotals(int passed, int failed) {
        assertThat(results.passed()).as("passed").isEqualTo(passed);
        assertThat(results.failed()).as("failed").isEqualTo(failed);
        assertThat(results.serialDurationMs()).isEqualTo(passed + failed);
        assertThat(results.counted()).hasSize(passed + failed);
    }
}
