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

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.config.ReportedEndpoints;
import org.citrusframework.distribution.factory.TestFactoryShard;
import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.TestFailureKind;
import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.citrusframework.distribution.workspace.IsolatedTestLock;
import org.junit.platform.engine.DiscoverySelector;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.engine.reporting.ReportEntry;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;

/**
 * Executes {@code @LocalOnly}, fallback, or {@code LOST} work units locally using the underlying raw JUnit {@link Launcher}.
 */
public final class LocalFallbackExecutor {

    private LocalFallbackExecutor() {
    }

    public record LocalExecutionStats(
            int passed,
            int failed,
            int skipped,
            long serialDurationMs,
            List<WorkerTestEventPayload> executions) {

        public LocalExecutionStats {
            executions = executions != null ? List.copyOf(executions) : List.of();
        }

        public LocalExecutionStats(int passed, int failed, int skipped, long serialDurationMs) {
            this(passed, failed, skipped, serialDurationMs, List.of());
        }
    }

    public static LocalExecutionStats executeLocally(Launcher delegate,
                                                     List<WorkUnitSpec> units,
                                                     TestExecutionListener[] additionalListeners) {
        return executeLocally(delegate, units, additionalListeners, result -> {});
    }

    static LocalExecutionStats executeLocally(Launcher delegate, List<WorkUnitSpec> units,
                                               TestExecutionListener[] additionalListeners,
                                               Consumer<WorkerTestEventPayload> resultSink) {
        if (units.isEmpty()) {
            return new LocalExecutionStats(0, 0, 0, 0L, List.of());
        }

        Map<String, List<WorkUnitSpec>> unitsByClass = units.stream()
                .collect(Collectors.groupingBy(WorkUnitSpec::className));
        AtomicReference<WorkUnitSpec> activeShard = new AtomicReference<>();
        return collectExecutions(units, additionalListeners, resultSink, activeShard::get, (plan, identifier) -> {
            WorkUnitSpec shard = activeShard.get();
            return shard == null ? resolvePlanUnit(plan, identifier, unitsByClass)
                    : new ExecutionUnit(shard.className(), shard.key());
        }, merged -> {
            List<DiscoverySelector> regularSelectors = new ArrayList<>();
            List<WorkUnitSpec> shardUnits = new ArrayList<>();

            for (WorkUnitSpec unit : units) {
                if (unit.sharded()) {
                    shardUnits.add(unit);
                } else {
                    regularSelectors.add(toSelector(unit));
                }
            }

            if (!regularSelectors.isEmpty()) {
                LauncherDiscoveryRequest req = LauncherDiscoveryRequestBuilder.request()
                        .selectors(regularSelectors)
                        .build();
                delegate.execute(req, merged);
            }

            for (WorkUnitSpec unit : shardUnits) {
                activeShard.set(unit);
                try {
                    delegate.execute(TestFactoryShard.parse(unit.testFactoryShard()).configure(
                            LauncherDiscoveryRequestBuilder.request().selectors(toSelector(unit))).build(), merged);
                } finally {
                    activeShard.set(null);
                }
            }
        });
    }

    public static LocalExecutionStats executeTestPlanLocally(Launcher delegate,
                                                             TestPlan testPlan,
                                                             List<WorkUnitSpec> units,
                                                             TestExecutionListener[] additionalListeners) {
        return executeTestPlanLocally(delegate, testPlan, units, additionalListeners, result -> {});
    }

    static LocalExecutionStats executeTestPlanLocally(Launcher delegate, TestPlan testPlan, List<WorkUnitSpec> units,
                                                       TestExecutionListener[] additionalListeners,
                                                       Consumer<WorkerTestEventPayload> resultSink) {
        LocalExecutionStats stats;
        if (units.stream().anyMatch(WorkUnitSpec::sharded)) {
            stats = executeShares(delegate, testPlan, units, additionalListeners, resultSink);
        } else {
            Map<String, List<WorkUnitSpec>> unitsByClass = units.stream()
                    .collect(Collectors.groupingBy(WorkUnitSpec::className));
            stats = collectExecutions(units, additionalListeners, resultSink, () -> null,
                    (plan, identifier) -> resolvePlanUnit(plan, identifier, unitsByClass),
                    merged -> delegate.execute(testPlan, merged));
        }

        String reportDir = System.getProperty(DistributionSettings.REPORT_DIR_PROPERTY);
        if (reportDir != null && !reportDir.isBlank()) {
            SurefireReportWriter writer = new SurefireReportWriter();
            stats.executions().forEach(writer::record);
            try {
                writer.writeReports(Path.of(reportDir));
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to write local test reports", e);
            }
        }
        return stats;
    }

    /**
     * Runs shares of test factories as they run beside other tests on workers. A rerun can run in either way, and the
     * build and the coordinator recognize a repeated test only by the same name and id.
     */
    static LocalExecutionStats executeShares(Launcher delegate, TestPlan testPlan, List<WorkUnitSpec> units,
                                             TestExecutionListener[] listeners,
                                             Consumer<WorkerTestEventPayload> resultSink) {
        RemoteResultReplayer replayer = new RemoteResultReplayer(testPlan, List.of(listeners), units);
        for (TestExecutionListener listener : listeners) {
            listener.testPlanExecutionStarted(testPlan);
        }
        try {
            LocalExecutionStats stats = executeLocally(delegate, units,
                    new TestExecutionListener[] {replayer.liveListener()}, resultSink);
            replayer.localUnitsDone(units.stream().map(WorkUnitSpec::key).toList());
            return stats;
        } finally {
            replayer.finishStartedContainers();
            for (TestExecutionListener listener : listeners) {
                listener.testPlanExecutionFinished(testPlan);
            }
        }
    }

    private record ExecutionUnit(String className, String key) {
    }

    private static ExecutionUnit resolvePlanUnit(TestPlan plan, TestIdentifier identifier,
                                                 Map<String, List<WorkUnitSpec>> unitsByClass) {
        List<String> classes = new ArrayList<>();
        MethodSource method = null;
        for (TestIdentifier current = identifier; current != null; current = plan.getParent(current).orElse(null)) {
            TestSource source = current.getSource().orElse(null);
            if (source instanceof ClassSource classSource) {
                classes.add(classSource.getClassName());
            } else if (classes.isEmpty() && method == null && source instanceof MethodSource methodSource) {
                method = methodSource;
            }
        }
        if (classes.isEmpty()) {
            return new ExecutionUnit(method != null ? method.getClassName() : "local", null);
        }

        String className = classes.getFirst();
        List<String> enclosing = classes.subList(1, classes.size()).reversed();
        String classKey = null;
        for (WorkUnitSpec unit : unitsByClass.getOrDefault(className, List.of())) {
            if (!unit.enclosingClassNames().equals(enclosing)) {
                continue;
            }
            if (unit.methodName() == null || unit.methodName().isBlank()) {
                classKey = unit.key();
            } else if (method != null && matchesMethod(unit, method)) {
                return new ExecutionUnit(className, unit.key());
            }
        }
        return new ExecutionUnit(className, classKey);
    }

    private static boolean matchesMethod(WorkUnitSpec unit, MethodSource method) {
        String parameters = method.getMethodParameterTypes();
        return (parameters.isBlank() && method.getMethodName().equals(unit.methodName()))
                || (method.getMethodName() + "(" + parameters + ")").equals(unit.methodName());
    }

    /** The id to report, which differs between the shares of a test factory; {@code shard} is {@code null} outside one. */
    private static String reportedId(WorkUnitSpec shard, TestIdentifier identifier) {
        return shard == null ? identifier.getUniqueId()
                : TestFactoryShard.parse(shard.testFactoryShard()).reportedId(identifier);
    }

    /** Fails the run when a test runs outside its share, since another share runs it too. */
    private static void requireInShard(WorkUnitSpec shard, TestPlan plan, TestIdentifier identifier) {
        if (shard != null) {
            TestFactoryShard.createdNode(plan, identifier).map(TestIdentifier::getDisplayName)
                    .filter(name -> !TestFactoryShard.parse(shard.testFactoryShard()).contains(name))
                    .ifPresent(name -> {
                        throw new IllegalStateException("JUnit did not limit " + shard.key()
                                + " to its share of the tests: it also ran " + name);
                    });
        }
    }

    private static LocalExecutionStats collectExecutions(List<WorkUnitSpec> units,
                                                          TestExecutionListener[] additionalListeners,
                                                          Consumer<WorkerTestEventPayload> resultSink,
                                                          Supplier<WorkUnitSpec> activeShard,
                                                          BiFunction<TestPlan, TestIdentifier, ExecutionUnit> resolver,
                                                          Consumer<TestExecutionListener[]> execute) {
        AtomicInteger passed = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        AtomicInteger skipped = new AtomicInteger();
        List<WorkerTestEventPayload> executions = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<RuntimeException> deliveryFailure = new AtomicReference<>();
        Consumer<WorkerTestEventPayload> record = result -> {
            try {
                resultSink.accept(result);
                executions.add(result);
            } catch (RuntimeException e) {
                deliveryFailure.compareAndSet(null, e);
            }
        };
        Map<String, Long> testStartTimes = new ConcurrentHashMap<>();
        long startNs = System.nanoTime();

        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        try (IsolatedTestLock isolation = IsolatedTestLock.acquire(units, loader);
             LocalOutputTee outputTee = LocalOutputTee.install(DistributionSettings.getOutputCaptureMode())) {
            ReportedEndpoints endpoints = new ReportedEndpoints();
            TestExecutionListener countingListener = new TestExecutionListener() {
                private volatile TestPlan plan;

                @Override
                public void testPlanExecutionStarted(TestPlan currentPlan) {
                    this.plan = currentPlan;
                }

                @Override
                public void reportingEntryPublished(TestIdentifier testIdentifier, ReportEntry entry) {
                    endpoints.record(testIdentifier, entry);
                }

                @Override
                public void executionStarted(TestIdentifier testIdentifier) {
                    try {
                        requireInShard(activeShard.get(), plan, testIdentifier);
                    } catch (IllegalStateException e) {
                        // JUnit only logs what a listener throws.
                        deliveryFailure.compareAndSet(null, e);
                    }
                    if (testIdentifier.isTest()) {
                        if (resultSink instanceof LocalResultDelivery delivery) {
                            delivery.traceStart(reportedId(activeShard.get(), testIdentifier), resolver.apply(plan, testIdentifier).key());
                        }
                        outputTee.testStarted(testIdentifier.getUniqueId());
                        testStartTimes.put(testIdentifier.getUniqueId(), System.currentTimeMillis());
                    }
                }

                @Override
                public void executionSkipped(TestIdentifier testIdentifier, String reason) {
                    if (testIdentifier.isTest() || testIdentifier.getSource().isPresent()) {
                        skipped.incrementAndGet();
                        ExecutionUnit unit = resolver.apply(plan, testIdentifier);
                        record.accept(new WorkerTestEventPayload(
                                "local",
                                "",
                                1,
                                unit.key(),
                                unit.className(),
                                testIdentifier.getDisplayName(),
                                TestOutcomeStatus.SKIPPED,
                                0L,
                                reason,
                                null,
                                List.of(), reportedId(activeShard.get(), testIdentifier)));
                    }
                }

                @Override
                public void executionFinished(TestIdentifier testIdentifier, TestExecutionResult result) {
                    if (!testIdentifier.isTest()) {
                        if (result.getStatus() == TestExecutionResult.Status.FAILED) {
                            failed.incrementAndGet();
                            ExecutionUnit unit = resolver.apply(plan, testIdentifier);
                            record.accept(new WorkerTestEventPayload(
                                    "local",
                                    "",
                                    1,
                                    unit.key(),
                                    unit.className(),
                                    testIdentifier.getDisplayName(),
                                    TestOutcomeStatus.FAILED,
                                    0L,
                                    result.getThrowable().map(Throwable::getMessage).orElse("Container failed"),
                                    result.getThrowable().map(LocalFallbackExecutor::formatStackTrace).orElse(null),
                                    endpoints.drain(testIdentifier), reportedId(activeShard.get(), testIdentifier),
                                    TestFailureKind.of(result.getThrowable().orElse(null)),
                                    // container output is not attributed, so this is EMPTY (DISABLED when capture is off)
                                    outputTee.testFinished(testIdentifier.getUniqueId(), true)));
                        }
                        return;
                    }
                    Long startedAt = testStartTimes.remove(testIdentifier.getUniqueId());
                    long elapsed = startedAt != null ? Math.max(0L, System.currentTimeMillis() - startedAt) : 0L;
                    TestOutcomeStatus outcomeStatus = switch (result.getStatus()) {
                        case SUCCESSFUL -> {
                            passed.incrementAndGet();
                            yield TestOutcomeStatus.PASSED;
                        }
                        case FAILED -> {
                            failed.incrementAndGet();
                            yield TestOutcomeStatus.FAILED;
                        }
                        case ABORTED -> {
                            skipped.incrementAndGet();
                            yield TestOutcomeStatus.SKIPPED;
                        }
                    };
                    boolean testFailed = outcomeStatus == TestOutcomeStatus.FAILED;
                    FailureOutput failureOutput = outputTee.testFinished(testIdentifier.getUniqueId(), testFailed);
                    ExecutionUnit unit = resolver.apply(plan, testIdentifier);
                    record.accept(new WorkerTestEventPayload(
                            "local",
                            "",
                            1,
                            unit.key(),
                            unit.className(),
                            testIdentifier.getDisplayName(),
                            outcomeStatus,
                            elapsed,
                            result.getThrowable().map(Throwable::getMessage).orElse(null),
                            result.getThrowable().map(LocalFallbackExecutor::formatStackTrace).orElse(null),
                            endpoints.drain(testIdentifier), reportedId(activeShard.get(), testIdentifier),
                            testFailed ? TestFailureKind.of(result.getThrowable().orElse(null)) : null,
                            failureOutput));
                }
            };

            DistributionLauncherInterceptor.runLocally(mergeListeners(additionalListeners, countingListener), execute);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for isolated tests", e);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to lock isolated tests", e);
        }

        if (deliveryFailure.get() != null) {
            throw deliveryFailure.get();
        }
        long durationMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
        return new LocalExecutionStats(passed.get(), failed.get(), skipped.get(), durationMs, executions);
    }

    private static String formatStackTrace(Throwable throwable) {
        StringWriter sw = new StringWriter();
        throwable.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }

    private static DiscoverySelector toSelector(WorkUnitSpec unit) {
        List<String> enclosing = unit.enclosingClassNames();
        if (unit.methodName() != null && !unit.methodName().isBlank()) {
            if (enclosing.isEmpty()) {
                return DiscoverySelectors.selectMethod(unit.className() + "#" + unit.methodName());
            }
            String method = unit.methodName();
            int open = method.indexOf('(');
            return open > 0 && method.endsWith(")")
                    ? DiscoverySelectors.selectNestedMethod(enclosing, unit.className(), method.substring(0, open),
                            method.substring(open + 1, method.length() - 1))
                    : DiscoverySelectors.selectNestedMethod(enclosing, unit.className(), method);
        }
        // A @Nested class goes through the classes enclosing it in the plan (e.g. the subclass inheriting it).
        return enclosing.isEmpty()
                ? DiscoverySelectors.selectClass(unit.className())
                : DiscoverySelectors.selectNestedClass(enclosing, unit.className());
    }

    private static TestExecutionListener[] mergeListeners(TestExecutionListener[] existing,
                                                          TestExecutionListener extra) {
        if (existing == null || existing.length == 0) {
            return new TestExecutionListener[]{extra};
        }
        TestExecutionListener[] out = new TestExecutionListener[existing.length + 1];
        System.arraycopy(existing, 0, out, 0, existing.length);
        out[existing.length] = extra;
        return out;
    }
}
