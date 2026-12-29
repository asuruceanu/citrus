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

package org.citrusframework.mvn.distribution;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.apache.maven.execution.AbstractExecutionListener;
import org.apache.maven.execution.BuildFailure;
import org.apache.maven.execution.BuildSuccess;
import org.apache.maven.execution.BuildSummary;
import org.apache.maven.execution.ExecutionListener;
import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.execution.MavenExecutionResult;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.lifecycle.LifecycleExecutionException;
import org.apache.maven.lifecycle.internal.MojoExecutor;
import org.apache.maven.lifecycle.internal.ProjectIndex;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.PluginParameterExpressionEvaluator;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.component.configurator.expression.ExpressionEvaluationException;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lets Maven build the next modules while the tests of finished modules still run in {@link BackgroundTestLanes}.
 * There is one per build, kept in the session data. All methods but {@link #insideModule} and
 * {@link #isResultComplete} are for Maven's thread.
 */
final class BackgroundTests {

    private static final Logger LOG = LoggerFactory.getLogger(BackgroundTests.class);

    /** The class calls Maven's own step runner. A version is added after BackgroundTestStepsIT passed with it. */
    static final Set<String> VERIFIED_MAVEN_VERSIONS = Set.of("3.9.8", "3.9.9", "3.9.16");

    /** Runs steps of a module as Maven does without background tests. */
    interface ModuleRunner {
        void run(List<MojoExecution> steps) throws LifecycleExecutionException;
    }

    private final BackgroundTestLanes lanes;
    private final Thread shutdownHook;
    private final ThreadLocal<Boolean> insideModule = ThreadLocal.withInitial(() -> false);
    private int modulesInUsualOrder;
    /** The build was interrupted. From then on nothing waits for the tests. */
    private boolean interrupted;
    private boolean finished;
    /** Guarded by the result of the build: tests that end from now on must not change it. */
    private boolean resultComplete;

    private BackgroundTests(int maxLanes) {
        lanes = new BackgroundTestLanes(maxLanes);
        shutdownHook = new Thread(lanes::cancel, "ctd-background-tests-stop");
    }

    /** Why this build cannot use background tests; empty when it can. */
    static Optional<String> whyOff(MavenSession session, boolean deferredFailures) {
        if (!TestDistributionLifecycleParticipant.isDistributionEnabled(session)) {
            return Optional.of("Test Distribution is off");
        }
        if (!deferredFailures) {
            return Optional.of("it needs --fail-at-end and verify as the only goal");
        }
        String version = session.getSystemProperties().getProperty("maven.version", "of unknown version");
        if (!VERIFIED_MAVEN_VERSIONS.contains(version)) {
            return Optional.of("Maven " + version + " is not verified");
        }
        MavenExecutionRequest request = session.getRequest();
        if (request.getDegreeOfConcurrency() > 1 || !"singlethreaded".equals(request.getBuilderId())) {
            return Optional.of("Maven builds modules in parallel (-T)");
        }
        return Optional.empty();
    }

    /** Switches background tests on. The build must have no reason in {@link #whyOff}. */
    static void enable(MavenSession session, int maxLanes) {
        // More lanes than modules would never be used.
        BackgroundTests tests = new BackgroundTests(Math.min(maxLanes, session.getProjects().size()));
        session.getRepositorySession().getData().set(BackgroundTests.class, tests);
        ExecutionListener listener = session.getRequest().getExecutionListener();
        session.getRequest().setExecutionListener(
                new EndOfBuildListener(listener != null ? listener : new AbstractExecutionListener(), tests));
        try {
            Runtime.getRuntime().addShutdownHook(tests.shutdownHook);
        } catch (IllegalStateException e) {
            // The JVM is already shutting down.
            tests.lanes.cancel();
        }
        LOG.info("Background tests are on, up to {} at a time", maxLanes);
    }

    /** The background tests of this build, or null when they are off. */
    static BackgroundTests of(MavenSession session) {
        return session.getRepositorySession() == null ? null
                : (BackgroundTests) session.getRepositorySession().getData().get(BackgroundTests.class);
    }

    /** Whether this thread already runs steps of a module, so that the steps they start must not be split again. */
    boolean insideModule() {
        return insideModule.get();
    }

    /** Whether tests must not change the result of the build any more. The caller holds the lock of that result. */
    boolean isResultComplete() {
        return resultComplete;
    }

    /** Runs the steps of the current module; its test steps may still run when this returns. */
    void execute(List<MojoExecution> steps, MavenSession session, ModuleRunner runner, MojoExecutor maven)
            throws LifecycleExecutionException {
        MavenProject module = session.getCurrentProject();
        ModuleTestPlan plan = plan(steps, module, session);
        if (plan.mode() == ModuleTestPlan.Mode.USUAL_ORDER) {
            LOG.info("{} runs in the usual order: {}", module.getArtifactId(), plan.reason());
            modulesInUsualOrder++;
            whileWaiting(module, lanes::drain);
        }
        run(plan.foreground(), runner);
        if (plan.mode() == ModuleTestPlan.Mode.SPLIT) {
            handOver(plan.background(), module, session, maven);
        }
    }

    private static ModuleTestPlan plan(List<MojoExecution> steps, MavenProject module, MavenSession session)
            throws LifecycleExecutionException {
        try {
            return ModuleTestPlan.of(steps, module.getBuild().getOutputDirectory(),
                    (step, path) -> parameter(session, step, path));
        } catch (IllegalArgumentException e) {
            throw new LifecycleExecutionException("Invalid test configuration in module " + module.getId() + ": "
                    + e.getMessage(), null, module, e);
        }
    }

    /** The value Maven gives to a plugin parameter: the configured one, else the default of the plugin. */
    private static String parameter(MavenSession session, MojoExecution step, String... path) {
        Xpp3Dom element = step.getConfiguration();
        for (String name : path) {
            element = element == null ? null : element.getChild(name);
        }
        if (element == null) {
            return null;
        }
        var evaluator = new PluginParameterExpressionEvaluator(session, step);
        try {
            Object value = evaluator.evaluate(element.getValue());
            if (value == null || value.equals("")) {
                value = evaluator.evaluate(element.getAttribute("default-value"));
            }
            return value == null ? null : value.toString();
        } catch (ExpressionEvaluationException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    private void handOver(List<MojoExecution> steps, MavenProject module, MavenSession session, MojoExecutor maven)
            throws LifecycleExecutionException {
        // Maven changes the current module of its session when it goes on, so the lane needs a copy.
        MavenSession copy = session.clone();
        ClassLoader classLoader = Thread.currentThread().getContextClassLoader();
        // Logged first, because the tests may end before the hand-over returns.
        LOG.info("Tests of {} continue in the background", module.getArtifactId());
        whileWaiting(module, () -> lanes.submit(module, () -> runInLane(steps, module, copy, classLoader, maven)));
    }

    private void runInLane(List<MojoExecution> steps, MavenProject module, MavenSession copy, ClassLoader classLoader,
                           MojoExecutor maven) throws LifecycleExecutionException {
        Thread lane = Thread.currentThread();
        ClassLoader ownClassLoader = lane.getContextClassLoader();
        long start = System.nanoTime();
        lane.setContextClassLoader(classLoader);
        try {
            copy.setCurrentProject(module);
            run(steps, background -> maven.execute(copy, background, new ProjectIndex(copy.getProjects())));
        } finally {
            lane.setContextClassLoader(ownClassLoader);
            LOG.info("Background tests of {} finished in {} s", module.getArtifactId(),
                    seconds(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)));
        }
    }

    private void run(List<MojoExecution> steps, ModuleRunner runner) throws LifecycleExecutionException {
        insideModule.set(true);
        try {
            runner.run(steps);
        } finally {
            insideModule.remove();
        }
    }

    private interface Waiting {
        void await() throws InterruptedException;
    }

    /** A module that cannot get its turn fails, and with it the build. */
    private void whileWaiting(MavenProject module, Waiting waiting) throws LifecycleExecutionException {
        try {
            if (interrupted) {
                throw new RejectedExecutionException("The build was interrupted");
            }
            waiting.await();
        } catch (InterruptedException e) {
            stopAfterInterrupt();
            throw new LifecycleExecutionException("The build was interrupted before it finished "
                    + module.getArtifactId(), null, module, e);
        } catch (RejectedExecutionException e) {
            throw new LifecycleExecutionException("The tests of " + module.getArtifactId()
                    + " do not run, because the build is being stopped", null, module, e);
        }
    }

    private void stopAfterInterrupt() {
        interrupted = true;
        lanes.cancel();
        Thread.currentThread().interrupt();
    }

    /**
     * Waits for all background tests and puts their outcome into the result of the build. Later calls do nothing.
     * An interrupted build does not wait: tests that have not ended by then count as failed.
     */
    void finish(MavenSession session) {
        if (finished) {
            return;
        }
        finished = true;
        try {
            MavenExecutionResult result = session.getResult();
            List<BackgroundTestLanes.Outcome> outcomes = awaitOutcomes(result);
            synchronized (result) {
                resultComplete = true;
            }
            outcomes.forEach(outcome -> record(outcome, result));
            result.getExceptions().sort(Comparator.comparingInt(failure -> position(failure, session.getProjects())));
            BackgroundTestLanes.Statistics statistics = lanes.statistics();
            LOG.info("Background tests: {} modules in the background, {} in the usual order, at most {} at once and {} "
                            + "waiting. Maven waited {} s for a free place and {} s before modules in the usual order.",
                    statistics.modules(), modulesInUsualOrder, statistics.mostRunning(), statistics.mostWaiting(),
                    seconds(statistics.waitedForPlaceMs()), seconds(statistics.waitedForUsualOrderMs()));
        } finally {
            lanes.close();
            removeShutdownHook();
        }
    }

    private List<BackgroundTestLanes.Outcome> awaitOutcomes(MavenExecutionResult result) {
        if (!interrupted) {
            try {
                return lanes.finish();
            } catch (InterruptedException e) {
                result.addException(e);
                stopAfterInterrupt();
            }
        }
        // No further wait: a test step may go on after an interrupt for as long as its test JVM lives.
        return lanes.outcomes();
    }

    private static void record(BackgroundTestLanes.Outcome outcome, MavenExecutionResult result) {
        MavenProject module = outcome.module();
        // Missing when Maven stopped right after the hand-over.
        BuildSummary foreground = result.getBuildSummary(module);
        long time = (foreground == null ? 0 : foreground.getTime()) + outcome.elapsedMs();
        if (outcome.failure() != null) {
            LifecycleExecutionException failure = ofModule(outcome.failure(), module);
            result.addException(failure);
            result.addBuildSummary(new BuildFailure(module, time, failure));
        } else if (foreground instanceof BuildSuccess) {
            result.addBuildSummary(new BuildSuccess(module, time));
        }
    }

    /** Maven's hint to resume the build needs the module of a failure. Failures of test steps already have it. */
    private static LifecycleExecutionException ofModule(Throwable failure, MavenProject module) {
        return failure instanceof LifecycleExecutionException known ? known
                : new LifecycleExecutionException("The background tests of " + module.getArtifactId() + " failed: "
                        + failure.getMessage(), null, module, failure);
    }

    /**
     * Maven lists the failures in this order and names the module of the first one in its hint to resume the build.
     * So they are listed as without background tests: by module, and those without a module last.
     */
    private static int position(Throwable failure, List<MavenProject> modules) {
        int position = failure instanceof LifecycleExecutionException ofModule ? modules.indexOf(ofModule.getProject()) : -1;
        return position < 0 ? modules.size() : position;
    }

    private void removeShutdownHook() {
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException e) {
            // The JVM is shutting down and runs the hook itself.
        }
    }

    Thread shutdownHook() {
        return shutdownHook;
    }

    private static String seconds(long milliseconds) {
        return String.format(Locale.ROOT, "%.1f", milliseconds / 1000.0);
    }
}
