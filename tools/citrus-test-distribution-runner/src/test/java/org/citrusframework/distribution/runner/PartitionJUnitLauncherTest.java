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

package org.citrusframework.distribution.runner;

import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.citrusframework.distribution.config.ReportedEndpoints;
import org.citrusframework.distribution.factory.TestFactoryShard;
import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.TestFailureKind;
import org.citrusframework.distribution.model.TestOutputState;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.citrusframework.distribution.workspace.IsolatedTestLock;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DynamicContainer;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.opentest4j.TestAbortedException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

class PartitionJUnitLauncherTest {

    /** Not run by Surefire directly (nested class); executed through the launcher. */
    public static class OverloadedFixture {
        @Test
        void named() {
        }

        @Test
        void named(TestInfo info) {
            assertThat(info.getTestMethod()).isPresent();
        }
    }

    /** Fails before any test starts. */
    public static class FailingSetupFixture {
        @org.junit.jupiter.api.BeforeAll
        static void setUp() {
            throw new IllegalStateException("setup exploded");
        }

        @Test
        void neverRuns() {
        }
    }

    public static class AbortedSetupFixture {
        @org.junit.jupiter.api.BeforeAll
        static void setUp() {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "network unavailable");
        }

        @Test
        void neverRuns() {
            throw new AssertionError("setup aborted");
        }
    }

    /** Declares the no-argument overload; the subclass adds another. */
    public static class InheritedBaseFixture {
        @Test
        void named() {
        }
    }

    public static class InheritedOverloadFixture extends InheritedBaseFixture {
        @Test
        void named(TestInfo info) {
        }
    }

    /** Has no tests at all. */
    public static class NoTestsFixture {
        void helper() {
        }
    }

    /** Skipped as a whole. */
    @org.junit.jupiter.api.Disabled("not today")
    public static class DisabledFixture {
        @Test
        void skipped() {
        }
    }

    @Test
    void shouldSelectOverloadedMethodByParameterTypes() {
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        PartitionJUnitLauncher.ExecutionSummary summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 3,
                List.of(unit(OverloadedFixture.class, "named(org.junit.jupiter.api.TestInfo)")),
                getClass().getClassLoader(), events::add);

        assertThat(summary.success()).isTrue();
        assertThat(finished(events)).singleElement().satisfies(e -> {
            assertThat(e.testName()).isEqualTo("named(TestInfo)");
            assertThat(e.status()).isEqualTo(TestOutcomeStatus.PASSED);
            assertThat(e.attempt()).isEqualTo(3);
            assertThat(e.sessionId()).isEqualTo("s1");
        });

        events.clear();
        PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1, List.of(unit(OverloadedFixture.class, "named()")),
                getClass().getClassLoader(), events::add);
        assertThat(finished(events)).singleElement().satisfies(e -> {
            assertThat(e.testName()).isEqualTo("named()");
            assertThat(e.uniqueId()).as("JUnit unique id lets the host replay into its own test plan")
                    .startsWith("[engine:junit-jupiter]/[class:" + OverloadedFixture.class.getName() + "]")
                    .endsWith("[method:named()]");
        });
    }

    @Test
    void shouldAttributeOverloadsInOnePartitionToTheirOwnUnits() {
        // The host keys a no-argument method by its bare name, so the bare key must not fall to another overload.
        WorkUnitSpec withInfo = unit(OverloadedFixture.class, "named(org.junit.jupiter.api.TestInfo)");
        WorkUnitSpec noArgs = unit(OverloadedFixture.class, "named");
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        PartitionJUnitLauncher.ExecutionSummary summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                List.of(withInfo, noArgs), getClass().getClassLoader(), events::add);

        assertThat(summary.success()).as(summary.errorMessage()).isTrue();
        assertThat(finished(events)).extracting(WorkerTestEventPayload::testName, WorkerTestEventPayload::workUnitKey)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("named(TestInfo)", withInfo.key()),
                        org.assertj.core.groups.Tuple.tuple("named()", noArgs.key()));
    }

    @Test
    void shouldResolveBareNameToTheNoArgumentOverload() {
        // The host sends a bare name exactly for methods without parameters.
        for (int i = 0; i < 5; i++) {
            List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
            PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1, List.of(unit(OverloadedFixture.class, "named")),
                    getClass().getClassLoader(), events::add);
            assertThat(finished(events)).singleElement().satisfies(e -> assertThat(e.testName()).isEqualTo("named()"));
        }
    }

    @Test
    void shouldResolveBareNameToAnInheritedNoArgumentOverload() {
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1, List.of(unit(InheritedOverloadFixture.class, "named")),
                getClass().getClassLoader(), events::add);
        assertThat(finished(events)).singleElement().satisfies(e -> assertThat(e.testName()).isEqualTo("named()"));
    }

    @Test
    void shouldReportContainerFailureBeforeAnyTestAsFailedEvent() {
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        PartitionJUnitLauncher.ExecutionSummary summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                List.of(unit(FailingSetupFixture.class, null)), getClass().getClassLoader(), events::add);

        assertThat(summary.success()).isTrue();
        assertThat(finished(events)).singleElement().satisfies(e -> {
            assertThat(e.status()).isEqualTo(TestOutcomeStatus.FAILED);
            assertThat(e.className()).isEqualTo(FailingSetupFixture.class.getName());
            assertThat(e.errorMessage()).contains("setup exploded");
            assertThat(e.stackTrace()).contains("IllegalStateException");
            assertThat(e.failureKind()).isEqualTo(TestFailureKind.ERROR);
        });
    }

    @Test
    void shouldReportAbortedClassSetupAsSkipped() {
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        var summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                List.of(unit(AbortedSetupFixture.class, null), unit(OverloadedFixture.class, "named()")),
                getClass().getClassLoader(), events::add);

        assertThat(summary.success()).as(summary.errorMessage()).isTrue();
        assertThat(finished(events)).filteredOn(e -> e.className().equals(AbortedSetupFixture.class.getName()))
                .singleElement().satisfies(e -> {
                    assertThat(e.status()).isEqualTo(TestOutcomeStatus.SKIPPED);
                    assertThat(e.errorMessage()).contains("network unavailable");
                });
    }

    @Test
    void shouldFailWorkUnitThatMatchesNoTestsButAcceptSkippedContainers() {
        PartitionJUnitLauncher.ExecutionSummary empty = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                List.of(unit(NoTestsFixture.class, null)), getClass().getClassLoader(), e -> { });
        assertThat(empty.success()).isFalse();
        assertThat(empty.timing().startupMs()).isNull();
        assertThat(empty.timing().executionMs()).isNull();
        assertThat(empty.timing().testSumMs()).isZero();
        assertThat(empty.timing().reportingMs()).isNull();
        assertThat(empty.errorMessage()).contains(NoTestsFixture.class.getName()).contains("no tests");

        List<WorkerTestEventPayload> unresolved = new CopyOnWriteArrayList<>();
        PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                List.of(unit(OverloadedFixture.class, "named(java.lang.String)")),
                getClass().getClassLoader(), unresolved::add);
        assertThat(finished(unresolved)).as("an unresolvable selector surfaces as the engine's discovery failure")
                .singleElement().satisfies(e -> {
                    assertThat(e.status()).isEqualTo(TestOutcomeStatus.FAILED);
                    assertThat(e.errorMessage()).contains("discovery");
                });

        List<WorkerTestEventPayload> uncaptured = new CopyOnWriteArrayList<>();
        PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                List.of(unit(OverloadedFixture.class, "named(java.lang.String)")),
                getClass().getClassLoader(), uncaptured::add,
                PartitionJUnitLauncher.uncapturedOutput(TestOutputState.DISABLED));
        assertThat(finished(uncaptured)).as("an engine-level failure states why it carries no output")
                .singleElement().satisfies(e -> assertThat(e.output()).isEqualTo(FailureOutput.of(TestOutputState.DISABLED)));

        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        PartitionJUnitLauncher.ExecutionSummary disabled = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                List.of(unit(DisabledFixture.class, null)), getClass().getClassLoader(), events::add);
        assertThat(disabled.success()).as(disabled.errorMessage()).isTrue();
        assertThat(finished(events)).singleElement().satisfies(e -> {
            assertThat(e.status()).isEqualTo(TestOutcomeStatus.SKIPPED);
            assertThat(e.errorMessage()).contains("not today");
        });
    }

    /** Exceptions whose own methods fail, for example because they describe a lazily loaded object. */
    public static class BrokenExceptionFixture {
        @Test
        void message() {
            throw new BrokenMessage();
        }

        @Test
        void text() {
            throw new RuntimeException("broken text") {
                @Override
                public String toString() {
                    throw new IllegalStateException("no text");
                }
            };
        }

        @Test
        void stackTrace() {
            throw new RuntimeException("broken stack trace") {
                @Override
                public void printStackTrace(PrintWriter out) {
                    throw new StackOverflowError();
                }
            };
        }

        @Test
        void assertion() {
            throw new AssertionError() {
                @Override
                public String getMessage() {
                    throw new IllegalStateException("no message");
                }
            };
        }

        @Test
        void aborted() {
            throw new BrokenAbort();
        }

        @TestFactory
        Stream<DynamicTest> dynamic() {
            return Stream.of(DynamicTest.dynamicTest("dynamic", () -> {
                throw new BrokenMessage();
            }));
        }

        @Test
        void passes() {
        }
    }

    public static class BrokenCauseFixture {
        @Test
        void cause() {
            throw new RuntimeException("broken cause") {
                @Override
                public synchronized Throwable getCause() {
                    throw new IllegalStateException("no cause");
                }
            };
        }
    }

    static class BrokenMessage extends RuntimeException {
        @Override
        public String getMessage() {
            throw new IllegalStateException("no message");
        }
    }

    static class BrokenAbort extends TestAbortedException {
        @Override
        public String getMessage() {
            throw new IllegalStateException("no message");
        }
    }

    public static class BrokenSetupFixture {
        @BeforeAll
        static void setUp() {
            throw new BrokenMessage();
        }

        @Test
        void neverRuns() {
        }
    }

    public static class BrokenAbortedSetupFixture {
        @BeforeAll
        static void setUp() {
            throw new BrokenAbort();
        }

        @Test
        void neverRuns() {
        }
    }

    @Test
    void reportsEveryFailedTestWhoseExceptionCannotDescribeItself() {
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        var summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                List.of(classUnit(BrokenExceptionFixture.class)), getClass().getClassLoader(), events::add);

        Map<String, WorkerTestEventPayload> finished = new HashMap<>();
        finished(events).forEach(event -> finished.put(event.testName(), event));
        assertThat(finished).containsOnlyKeys("message()", "text()", "stackTrace()", "assertion()", "aborted()",
                "dynamic", "passes()");
        for (String failed : List.of("message()", "text()", "stackTrace()", "assertion()", "dynamic")) {
            assertThat(finished.get(failed).status()).as(failed).isEqualTo(TestOutcomeStatus.FAILED);
            assertThat(finished.get(failed).stackTrace()).as(failed).contains(BrokenExceptionFixture.class.getName());
        }
        assertThat(finished.get("message()").errorMessage()).isEqualTo(BrokenMessage.class.getName());
        assertThat(finished.get("text()").errorMessage()).isEqualTo("broken text");
        assertThat(finished.get("stackTrace()").errorMessage()).isEqualTo("broken stack trace");
        assertThat(finished.get("assertion()").failureKind()).isEqualTo(TestFailureKind.ASSERTION);
        assertThat(finished.get("aborted()").status()).isEqualTo(TestOutcomeStatus.SKIPPED);
        assertThat(finished.get("aborted()").errorMessage()).isEqualTo(BrokenAbort.class.getName());
        assertThat(finished.get("passes()").status()).isEqualTo(TestOutcomeStatus.PASSED);
        assertThat(summary.success()).as(summary.errorMessage()).isTrue();
    }

    /** JUnit reads the cause before it reports the test, and then gives up on the class. */
    @Test
    void failsThePartitionWhenJUnitNeverReportsTheEndOfAStartedTest() {
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        var summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1, List.of(classUnit(BrokenCauseFixture.class)),
                getClass().getClassLoader(), events::add);

        assertThat(events).filteredOn(event -> event.testName().equals("cause()"))
                .extracting(WorkerTestEventPayload::status).containsExactly(TestOutcomeStatus.STARTED);
        assertThat(summary.success()).isFalse();
        assertThat(summary.errorMessage()).contains("outcome", BrokenCauseFixture.class.getName(), "cause()");
    }

    @Test
    void reportsClassSetupWhoseExceptionCannotDescribeItself() {
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        var summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                List.of(classUnit(BrokenSetupFixture.class), classUnit(BrokenAbortedSetupFixture.class)),
                getClass().getClassLoader(), events::add);

        assertThat(finished(events)).extracting(WorkerTestEventPayload::className, WorkerTestEventPayload::status,
                        WorkerTestEventPayload::errorMessage)
                .containsExactlyInAnyOrder(
                        tuple(BrokenSetupFixture.class.getName(), TestOutcomeStatus.FAILED, BrokenMessage.class.getName()),
                        tuple(BrokenAbortedSetupFixture.class.getName(), TestOutcomeStatus.SKIPPED,
                                BrokenAbort.class.getName()));
        assertThat(summary.success()).as(summary.errorMessage()).isTrue();
    }

    @TestFactory
    Stream<DynamicTest> failsThePartitionWhenAnOutcomeCannotBeReported() {
        return Stream.of(TestOutcomeStatus.PASSED, TestOutcomeStatus.FAILED, TestOutcomeStatus.SKIPPED)
                .map(lost -> DynamicTest.dynamicTest(lost.name(), () -> {
                    var summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                            List.of(classUnit(OutcomesFixture.class)), getClass().getClassLoader(), event -> {
                                if (event.status() == lost) {
                                    throw new IllegalStateException("cannot send");
                                }
                            });

                    assertThat(summary.success()).isFalse();
                    assertThat(summary.errorMessage()).contains("outcome", OutcomesFixture.class.getName());
                }));
    }

    @Test
    void failsThePartitionWhenAFailedClassSetupCannotBeReported() {
        var summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1, List.of(classUnit(FailingSetupFixture.class)),
                getClass().getClassLoader(), event -> {
                    throw new IllegalStateException("cannot send");
                });

        assertThat(summary.success()).isFalse();
        assertThat(summary.errorMessage()).contains("outcome", FailingSetupFixture.class.getName());
    }

    /** One test for every way in which a test, or the class around it, can end. */
    public static class OutcomesFixture {
        @Test
        void passes() {
        }

        @Test
        void fails() {
            throw new AssertionError("expected");
        }

        @Test
        void assumes() {
            Assumptions.assumeTrue(false, "not here");
        }

        @Test
        @Disabled("not today")
        void disabled() {
        }

        @RepeatedTest(2)
        void repeated() {
        }

        @TestFactory
        Stream<DynamicNode> dynamic() {
            return Stream.of(DynamicContainer.dynamicContainer("group", Stream.of(DynamicTest.dynamicTest("inner", () -> { }))),
                    DynamicTest.dynamicTest("direct", () -> { }));
        }

        @TestFactory
        Stream<DynamicTest> brokenFactory() {
            return Stream.concat(Stream.of(DynamicTest.dynamicTest("before", () -> { })), Stream.generate(() -> {
                throw new IllegalStateException("no more tests");
            }));
        }

        @AfterAll
        static void tearDown() {
            throw new IllegalStateException("teardown failed");
        }
    }

    @Test
    void acceptsEveryWayInWhichTestsAndContainersEnd() {
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        var summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                List.of(classUnit(OutcomesFixture.class), classUnit(FailingSetupFixture.class),
                        classUnit(AbortedSetupFixture.class), classUnit(DisabledFixture.class)),
                getClass().getClassLoader(), events::add);

        assertThat(summary.success()).as(summary.errorMessage()).isTrue();
        assertThat(finished(events)).filteredOn(event -> event.className().equals(OutcomesFixture.class.getName()))
                .extracting(WorkerTestEventPayload::testName, WorkerTestEventPayload::status)
                .contains(tuple("before", TestOutcomeStatus.PASSED), tuple("brokenFactory()", TestOutcomeStatus.FAILED),
                        tuple("inner", TestOutcomeStatus.PASSED), tuple("assumes()", TestOutcomeStatus.SKIPPED),
                        tuple("disabled()", TestOutcomeStatus.SKIPPED), tuple("fails()", TestOutcomeStatus.FAILED));
    }

    @Test
    void acceptsEveryWayInWhichTestNgTestsEnd() {
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        var summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                List.of(classUnit(OutcomesOfTestNg.Tests.class), classUnit(OutcomesOfTestNg.FailingSetup.class)),
                getClass().getClassLoader(), events::add);

        assertThat(summary.success()).as(summary.errorMessage()).isTrue();
        assertThat(finished(events)).extracting(WorkerTestEventPayload::status).contains(TestOutcomeStatus.PASSED,
                TestOutcomeStatus.FAILED, TestOutcomeStatus.SKIPPED);
        assertThat(events).filteredOn(event -> event.uniqueId().contains("retried")).hasSizeGreaterThanOrEqualTo(4);
    }

    @Test
    void shouldReportMissingTestClassAsFailedExecution() {
        PartitionJUnitLauncher.ExecutionSummary summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                List.of(new WorkUnitSpec("missing", "org.example.DoesNotExist", null, null, Map.of(), 0L)),
                getClass().getClassLoader(), e -> { });
        assertThat(summary.success()).isFalse();
        assertThat(summary.errorMessage()).contains("org.example.DoesNotExist");
    }

    @Test
    void shouldStillRunThePartitionsOtherUnitsWhenOneTestClassIsMissing() {
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        PartitionJUnitLauncher.ExecutionSummary summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                List.of(new WorkUnitSpec("missing", "org.example.DoesNotExist", null, null, Map.of(), 0L),
                        unit(OverloadedFixture.class, "named()")),
                getClass().getClassLoader(), events::add);

        assertThat(finished(events)).singleElement().satisfies(e -> {
            assertThat(e.testName()).isEqualTo("named()");
            assertThat(e.status()).isEqualTo(TestOutcomeStatus.PASSED);
        });
        assertThat(summary.success()).isFalse();
        assertThat(summary.errorMessage()).isEqualTo("Test class not found: org.example.DoesNotExist");
    }

    public static class EndpointsFixture {
        @Test
        void orders(TestReporter reporter) {
            reporter.publishEntry(ReportedEndpoints.ENTRY_KEY, "ordersHttp");
            reporter.publishEntry(ReportedEndpoints.ENTRY_KEY, "auditKafka");
        }

        @Test
        void billingFails(TestReporter reporter) {
            reporter.publishEntry(ReportedEndpoints.ENTRY_KEY, "billingSoap");
            throw new AssertionError("boom");
        }

        @Test
        void silent() {
        }
    }

    @Test
    void shouldReportTheEndpointsEachTestPublishes() {
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        PartitionJUnitLauncher.ExecutionSummary summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                List.of(classUnit(EndpointsFixture.class)), getClass().getClassLoader(), events::add);

        assertThat(summary.success()).as(summary.errorMessage()).isTrue();
        assertThat(finished(events)).extracting(WorkerTestEventPayload::testName, WorkerTestEventPayload::endpoints)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("orders(TestReporter)", List.of("ordersHttp", "auditKafka")),
                        org.assertj.core.groups.Tuple.tuple("billingFails(TestReporter)", List.of("billingSoap")),
                        org.assertj.core.groups.Tuple.tuple("silent()", List.of()));
    }

    public static class FactoryFixture {
        @TestFactory
        Stream<DynamicTest> tests() {
            return IntStream.range(0, 5).mapToObj(i -> DynamicTest.dynamicTest("test-" + i, () -> { }));
        }
    }

    @Test
    void shouldRunEveryTestOfAFactoryInExactlyOneShare() {
        int count = 8;
        List<WorkUnitSpec> shares = IntStream.rangeClosed(1, count)
                .mapToObj(index -> new TestFactoryShard(index, count).toString())
                .map(shard -> new WorkUnitSpec("factory[" + shard + "]", FactoryFixture.class.getName(), "tests", shard,
                        Map.of(), 0L)).toList();
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        PartitionJUnitLauncher.ExecutionSummary summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                shares, getClass().getClassLoader(), events::add);

        assertThat(summary.success()).as("shares without tests are fine: %s", summary.errorMessage()).isTrue();
        assertThat(finished(events)).extracting(WorkerTestEventPayload::testName)
                .containsExactlyInAnyOrder("test-0", "test-1", "test-2", "test-3", "test-4");
        assertThat(finished(events)).allSatisfy(event -> assertThat(shares.stream()
                .filter(unit -> unit.key().equals(event.workUnitKey())).findFirst().orElseThrow().testFactoryShard())
                .satisfies(shard -> assertThat(TestFactoryShard.parse(shard).contains(event.testName())).isTrue()));
        assertThat(finished(events)).extracting(WorkerTestEventPayload::uniqueId).doesNotHaveDuplicates();
    }

    @Test
    void shouldFailAShareWhenTheBuildKeepsJUnitFromLimitingIt() {
        // Without this check every share would run all tests of the factory.
        Map<String, String> excluded = Map.of("junit.jupiter.extensions.autodetection.enabled", "true",
                "junit.jupiter.extensions.autodetection.exclude", "*");
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        excluded.forEach(System::setProperty);
        try {
            PartitionJUnitLauncher.ExecutionSummary summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                    List.of(new WorkUnitSpec("factory[1/8]", FactoryFixture.class.getName(), "tests", "1/8", Map.of(), 0L)),
                    getClass().getClassLoader(), events::add);

            assertThat(summary.success()).isFalse();
            assertThat(summary.errorMessage()).contains("share 1/8", "autodetection.exclude=*");
            assertThat(events).as("no test ran").isEmpty();
        } finally {
            excluded.keySet().forEach(System::clearProperty);
        }
    }

    @Test
    void shouldRunThePartitionsClassesInOneJUnitRunSoTheirParallelConfigurationApplies() {
        BarrierFixtureA.BARRIER.reset();
        Map<String, String> parallel = Map.of(
                "junit.jupiter.execution.parallel.enabled", "true",
                "junit.jupiter.execution.parallel.mode.default", "same_thread",
                "junit.jupiter.execution.parallel.mode.classes.default", "concurrent");
        parallel.forEach(System::setProperty);
        try {
            List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
            PartitionJUnitLauncher.ExecutionSummary summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                    List.of(classUnit(BarrierFixtureA.class), classUnit(BarrierFixtureB.class)),
                    getClass().getClassLoader(), events::add);

            assertThat(summary.success()).isTrue();
            assertThat(summary.timing().testSumMs()).isEqualTo(finished(events).stream()
                    .mapToLong(WorkerTestEventPayload::durationMs).sum());
            assertThat(summary.timing().executionMs()).isLessThan(summary.timing().testSumMs());
            assertThat(finished(events)).as("both classes waited for each other at the barrier")
                    .extracting(WorkerTestEventPayload::workUnitKey, WorkerTestEventPayload::status)
                    .containsExactlyInAnyOrder(
                            org.assertj.core.groups.Tuple.tuple(BarrierFixtureA.class.getName(), TestOutcomeStatus.PASSED),
                            org.assertj.core.groups.Tuple.tuple(BarrierFixtureB.class.getName(), TestOutcomeStatus.PASSED));
        } finally {
            parallel.keySet().forEach(System::clearProperty);
        }
    }

    @Test
    void shouldHonourTheModulesLauncherInterceptorsLikeSurefireDoes() {
        // e.g. quarkus-junit5-config enables interceptors in its junit-platform.properties to load @QuarkusTest classes
        System.setProperty("junit.platform.launcher.interceptors.enabled", "true");
        CountingLauncherInterceptor.INVOCATIONS.set(0);
        try {
            List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
            PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1, List.of(classUnit(BarrierFixtureB.class)),
                    getClass().getClassLoader(), events::add);

            assertThat(CountingLauncherInterceptor.INVOCATIONS.get()).as("module's launcher interceptor ran").isPositive();
        } finally {
            System.clearProperty("junit.platform.launcher.interceptors.enabled");
        }
    }

    @Test
    void shouldSelectTestsByNameSoFrameworkInterceptorsCanLoadTheClasses() {
        // Quarkus' launcher interceptor loads @QuarkusTest classes through its own class loader; a selector that
        // already holds a Class loaded by the partition loader bypasses it.
        org.junit.platform.engine.DiscoverySelector classSelector =
                PartitionJUnitLauncher.selectorFor(classUnit(BarrierFixtureB.class));
        org.junit.platform.engine.DiscoverySelector methodSelector =
                PartitionJUnitLauncher.selectorFor(unit(OverloadedFixture.class, "named()"));

        assertThat(classSelector).isInstanceOfSatisfying(org.junit.platform.engine.discovery.ClassSelector.class,
                selector -> {
                    assertThat(selector.getClassName()).isEqualTo(BarrierFixtureB.class.getName());
                    assertThat(selector.getClassLoader()).as("resolved lazily, through the context loader").isNull();
                });
        assertThat(methodSelector).isInstanceOfSatisfying(org.junit.platform.engine.discovery.MethodSelector.class,
                selector -> {
                    assertThat(selector.getClassName()).isEqualTo(OverloadedFixture.class.getName());
                    assertThat(selector.getMethodName()).isEqualTo("named");
                    assertThat(selector.getClassLoader()).isNull();
                });
    }

    @Test
    void shouldRunAnInheritedNestedClassThroughTheSubclassItBelongsTo() {
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        WorkUnitSpec viaFirst = new WorkUnitSpec(FirstSub.class.getName() + "/" + Base.Inner.class.getName(),
                Base.Inner.class.getName(), null, null, Map.of(), 0L, List.of(FirstSub.class.getName()));
        WorkUnitSpec viaSecond = new WorkUnitSpec(SecondSub.class.getName() + "/" + Base.Inner.class.getName(),
                Base.Inner.class.getName(), null, null, Map.of(), 0L, List.of(SecondSub.class.getName()));

        PartitionJUnitLauncher.ExecutionSummary summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                List.of(viaFirst, viaSecond), getClass().getClassLoader(), events::add);

        assertThat(summary.success()).as(summary.errorMessage()).isTrue();
        assertThat(finished(events)).extracting(WorkerTestEventPayload::workUnitKey, WorkerTestEventPayload::uniqueId)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple(viaFirst.key(), "[engine:junit-jupiter]/[class:"
                                + FirstSub.class.getName() + "]/[nested-class:Inner]/[method:inherited()]"),
                        org.assertj.core.groups.Tuple.tuple(viaSecond.key(), "[engine:junit-jupiter]/[class:"
                                + SecondSub.class.getName() + "]/[nested-class:Inner]/[method:inherited()]"));
    }

    @Test
    void shouldAccountForUnitsOfADisabledClassThatWasSplit() {
        List<WorkerTestEventPayload> events = new CopyOnWriteArrayList<>();
        WorkUnitSpec method = unit(DisabledOuter.class, "outer");
        WorkUnitSpec nested = new WorkUnitSpec(DisabledOuter.class.getName() + "/" + DisabledOuter.Inner.class.getName(),
                DisabledOuter.Inner.class.getName(), null, null, Map.of(), 0L, List.of(DisabledOuter.class.getName()));

        PartitionJUnitLauncher.ExecutionSummary summary = PartitionJUnitLauncher.executeWorkUnits("p1", "s1", 1,
                List.of(method, nested), getClass().getClassLoader(), events::add);

        assertThat(summary.success()).as("a disabled class is reported as skipped, not as missing tests: %s",
                summary.errorMessage()).isTrue();
        assertThat(events).anyMatch(e -> e.status() == TestOutcomeStatus.SKIPPED);
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void nestedSelectionWaitsForItsEnclosingClassLock(@TempDir Path home) throws Exception {
        String previousHome = System.setProperty("user.home", home.toString());
        ClassLoader loader = getClass().getClassLoader();
        String outer = IsolatedSuite.class.getName();
        List<WorkUnitSpec> holderUnits = List.of(new WorkUnitSpec("outer", outer, null, null, Map.of(), 1_000));
        List<WorkUnitSpec> nestedUnits = List.of(new WorkUnitSpec("nested", IsolatedSuite.NestedSuite.class.getName(),
                null, null, Map.of(), 1_000, List.of(outer)));
        var events = new ArrayList<WorkerTestEventPayload>();
        var started = new CountDownLatch(1);

        try (var executor = Executors.newSingleThreadExecutor()) {
            try (var nestedLock = IsolatedTestLock.acquire(nestedUnits, loader)) {
                assertThat(nestedLock).isNotNull();
            }
            Future<PartitionJUnitLauncher.ExecutionSummary> pending;
            try (var holder = IsolatedTestLock.acquire(holderUnits, loader)) {
                assertThat(holder).isNotNull();
                pending = executor.submit(() -> {
                    started.countDown();
                    return PartitionJUnitLauncher.executeWorkUnits("partition", "session", 1,
                            nestedUnits, loader, events::add);
                });
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> pending.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            }
            assertThat(pending.get(5, TimeUnit.SECONDS).success()).isTrue();
            assertThat(events).extracting(WorkerTestEventPayload::status)
                    .containsExactly(TestOutcomeStatus.STARTED, TestOutcomeStatus.PASSED);
        } finally {
            if (previousHome == null) {
                System.clearProperty("user.home");
            } else {
                System.setProperty("user.home", previousHome);
            }
        }
    }

    @Isolated
    static class IsolatedSuite {

        @Nested
        class NestedSuite {
            @Test
            void nestedTest() {
            }
        }
    }

    public abstract static class Base {
        @org.junit.jupiter.api.Nested
        class Inner {
            @Test
            void inherited() {
            }
        }
    }

    public static class FirstSub extends Base {
    }

    public static class SecondSub extends Base {
    }

    @org.junit.jupiter.api.Disabled("not today")
    public static class DisabledOuter {
        @Test
        void outer() {
        }

        @org.junit.jupiter.api.Nested
        class Inner {
            @Test
            void inner() {
            }
        }
    }

    private static WorkUnitSpec classUnit(Class<?> fixture) {
        return new WorkUnitSpec(fixture.getName(), fixture.getName(), null, null, Map.of(), 0L);
    }

    public static class BarrierFixtureA {
        static final java.util.concurrent.CyclicBarrier BARRIER = new java.util.concurrent.CyclicBarrier(2, () -> {
            // Both test callbacks are active throughout this interval.
            java.util.concurrent.locks.LockSupport.parkNanos(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(40));
        });

        @Test
        void meet() throws Exception {
            BARRIER.await(5, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    public static class BarrierFixtureB {
        @Test
        void meet() throws Exception {
            BarrierFixtureA.BARRIER.await(5, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    private static WorkUnitSpec unit(Class<?> fixture, String methodName) {
        return new WorkUnitSpec(fixture.getName() + "#" + methodName, fixture.getName(), methodName, null, Map.of(), 0L);
    }

    private static List<WorkerTestEventPayload> finished(List<WorkerTestEventPayload> events) {
        return events.stream().filter(e -> e.status() != TestOutcomeStatus.STARTED).toList();
    }
}
