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

import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.AbstractExecutionListener;
import org.apache.maven.execution.BuildFailure;
import org.apache.maven.execution.BuildSuccess;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.DefaultMavenExecutionResult;
import org.apache.maven.execution.ExecutionEvent;
import org.apache.maven.execution.ExecutionListener;
import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.lifecycle.LifecycleExecutionException;
import org.apache.maven.lifecycle.internal.MojoExecutor;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoExecutionRunner;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.project.MavenProject;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.mvn.distribution.BackgroundTestLanesTest.Caller;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@Timeout(30)
class BackgroundTestsTest {

    private static final long FOREGROUND_MS = 100;
    private static final String STOPPED = "The test JVM was stopped";

    @TempDir
    Path directory;

    private final MavenExecutionRequest request = new DefaultMavenExecutionRequest();
    @SuppressWarnings("deprecation") // Maven 3.9 itself uses this constructor.
    private final MavenSession session = new MavenSession(null, new DefaultRepositorySystemSession(), request,
            new DefaultMavenExecutionResult());
    private final MavenProject library = module("library");
    private final MavenProject consumer = module("consumer");
    private final ExecutionListener mavenListener = mock(ExecutionListener.class);
    private final MojoExecutor maven = mock(MojoExecutor.class);
    /** The goals that ran on the thread of the test, which stands for Maven's thread. */
    private final List<String> foreground = new ArrayList<>();
    private final CountDownLatch started = new CountDownLatch(1);
    private volatile Thread lane;

    @BeforeEach
    void prepareSession() {
        session.setProjects(List.of(library, consumer));
        request.setExecutionListener(mavenListener);
    }

    @AfterEach
    void endBuild() {
        // A test that interrupts must not disturb the next one.
        Thread.interrupted();
        BackgroundTests tests = BackgroundTests.of(session);
        if (tests != null) {
            // Stops the work of a test that failed too early to end it.
            tests.shutdownHook().run();
            tests.finish(session);
        }
    }

    static Stream<Arguments> buildsAndReasons() {
        return Stream.of(
                arguments("true", true, "3.9.16", "singlethreaded", 1, null),
                arguments("true", true, "3.9.8", "singlethreaded", 1, null),
                arguments("true", true, "3.9.9", "singlethreaded", 1, null),
                arguments("false", true, "3.9.16", "singlethreaded", 1, "Test Distribution is off"),
                arguments("true", false, "3.9.16", "singlethreaded", 1,
                        "it needs --fail-at-end and verify as the only goal"),
                arguments("true", true, "3.9.15", "singlethreaded", 1, "Maven 3.9.15 is not verified"),
                arguments("true", true, "4.0.0", "singlethreaded", 1, "Maven 4.0.0 is not verified"),
                arguments("true", true, "3.9.16", "multithreaded", 2, "Maven builds modules in parallel (-T)"),
                arguments("true", true, "3.9.16", "smart", 1, "Maven builds modules in parallel (-T)"),
                arguments("true", true, "3.9.16", "singlethreaded", 2, "Maven builds modules in parallel (-T)"));
    }

    @ParameterizedTest
    @MethodSource("buildsAndReasons")
    void saysWhyItIsOff(String distribution, boolean deferredFailures, String mavenVersion, String builder, int threads,
                        String reason) {
        session.getUserProperties().setProperty(DistributionSettings.ENABLED_PROPERTY, distribution);
        session.getSystemProperties().setProperty("maven.version", mavenVersion);
        request.setBuilderId(builder);
        request.setDegreeOfConcurrency(threads);

        if (reason == null) {
            assertThat(BackgroundTests.whyOff(session, deferredFailures)).isEmpty();
        } else {
            assertThat(BackgroundTests.whyOff(session, deferredFailures)).contains(reason);
        }
    }

    @ParameterizedTest
    @CsvSource({
            "verify, FAIL_AT_END, true",
            "clean verify, FAIL_AT_END, false",
            "verify sample:goal, FAIL_AT_END, false",
            "install, FAIL_AT_END, false",
            "package, FAIL_AT_END, false",
            "verify, FAIL_FAST, false"})
    void isOnOnlyForVerifyWithFailAtEnd(String goals, String failureBehavior, boolean on) throws Exception {
        distributedBuild();
        request.setGoals(List.of(goals.split(" ")));
        request.setReactorFailureBehavior(failureBehavior);
        session.getUserProperties().setProperty(DistributionSettings.BACKGROUND_TESTS_PROPERTY, "true");

        new TestDistributionLifecycleParticipant().afterProjectsRead(session);

        assertThat(BackgroundTests.of(session) != null).isEqualTo(on);
        assertThat(request.getExecutionListener() != mavenListener).isEqualTo(on);
    }

    @Test
    void withoutTheSettingNothingChanges() throws Exception {
        distributedBuild();
        request.setGoals(List.of("verify"));
        request.setReactorFailureBehavior(MavenExecutionRequest.REACTOR_FAIL_AT_END);

        new TestDistributionLifecycleParticipant().afterProjectsRead(session);

        assertThat(BackgroundTests.of(session)).isNull();
        assertThat(request.getExecutionListener()).isSameAs(mavenListener);
    }

    @ParameterizedTest
    @CsvSource({
            "true, 0, citrus.test.distribution.backgroundTests.max",
            "true, -1, citrus.test.distribution.backgroundTests.max",
            "true, two, citrus.test.distribution.backgroundTests.max",
            "yes, 4, citrus.test.distribution.backgroundTests"})
    void refusesInvalidSettings(String on, String max, String property) {
        distributedBuild();
        session.getUserProperties().setProperty(DistributionSettings.BACKGROUND_TESTS_PROPERTY, on);
        session.getUserProperties().setProperty(DistributionSettings.BACKGROUND_TESTS_MAX_PROPERTY, max);

        assertThatThrownBy(() -> new TestDistributionLifecycleParticipant().afterProjectsRead(session))
                .isInstanceOf(MavenExecutionException.class)
                .hasMessageContaining(property + " ");
    }

    @Test
    void listenerWaitsBeforeMavenSeesTheEnd() throws Exception {
        BackgroundTests.enable(session, 1);

        assertThatMavenSeesTheEndAfterTheTests();
    }

    @Test
    void waitsAlsoWhenAnotherExtensionWrapsTheListener() throws Exception {
        BackgroundTests.enable(session, 1);
        ExecutionListener ours = request.getExecutionListener();
        request.setExecutionListener(new AbstractExecutionListener() {
            @Override
            public void sessionEnded(ExecutionEvent event) {
                ours.sessionEnded(event);
            }
        });

        assertThatMavenSeesTheEndAfterTheTests();
    }

    private void assertThatMavenSeesTheEndAfterTheTests() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        List<String> order = new CopyOnWriteArrayList<>();
        inBackground(copy -> {
            release.await();
            order.add("tests ended");
        });
        doAnswer(call -> order.add("Maven saw the end")).when(mavenListener).sessionEnded(any());
        build(library);

        ExecutionEvent end = event();
        Caller mavenThread = new Caller(() -> request.getExecutionListener().sessionEnded(end));
        mavenThread.awaitWaiting();
        assertThat(order).isEmpty();
        release.countDown();
        mavenThread.join();

        assertThat(mavenThread.failure()).isNull();
        assertThat(order).containsExactly("tests ended", "Maven saw the end");
        verify(mavenListener).sessionEnded(end);
    }

    @Test
    void listenerPassesOnEveryOtherEvent() throws Exception {
        BackgroundTests.enable(session, 1);
        ExecutionEvent event = event();
        Method[] events = ExecutionListener.class.getMethods();

        assertThat(events).hasSize(17);
        for (Method method : events) {
            method.invoke(request.getExecutionListener(), event);
            method.invoke(verify(mavenListener), event);
        }
        verifyNoMoreInteractions(mavenListener);
    }

    @Test
    void worksWithoutAListenerOfMaven() throws Exception {
        request.setExecutionListener(null);
        BackgroundTests.enable(session, 1);
        AtomicBoolean ended = new AtomicBoolean();
        inBackground(copy -> ended.set(true));

        build(library);
        request.getExecutionListener().sessionEnded(event());

        assertThat(ended).isTrue();
    }

    @Test
    void laneUsesTheModulesClassLoaderAndSession() throws Exception {
        BackgroundTests.enable(session, 1);
        CountDownLatch mavenWentOn = new CountDownLatch(1);
        AtomicReference<ClassLoader> loader = new AtomicReference<>();
        AtomicReference<MavenSession> copy = new AtomicReference<>();
        AtomicReference<MavenProject> current = new AtomicReference<>();
        inBackground(used -> {
            mavenWentOn.await();
            loader.set(Thread.currentThread().getContextClassLoader());
            copy.set(used);
            current.set(used.getCurrentProject());
        });
        Thread mavenThread = Thread.currentThread();
        ClassLoader original = mavenThread.getContextClassLoader();
        try (URLClassLoader ofConsumer = new URLClassLoader(new URL[0], original)) {
            mavenThread.setContextClassLoader(ofConsumer);
            build(consumer);
            assertThat(mavenThread.getContextClassLoader()).isSameAs(ofConsumer);
            mavenThread.setContextClassLoader(original);
            session.setCurrentProject(library);
            mavenWentOn.countDown();
            finish();

            assertThat(loader).hasValue(ofConsumer);
            assertThat(lane).isNotSameAs(mavenThread);
            assertThat(copy.get()).isNotSameAs(session);
            assertThat(current).hasValue(consumer);
            assertThat(foreground).containsExactly("compile", "jar");
            verify(maven).execute(any(), argThat(steps -> steps.size() == 1 && steps.getFirst().getGoal().equals("test")),
                    any());
        } finally {
            mavenThread.setContextClassLoader(original);
        }
    }

    @Test
    void laneGetsItsOwnClassLoaderBack() throws Exception {
        BackgroundTests.enable(session, 1);
        List<ClassLoader> used = new CopyOnWriteArrayList<>();
        inBackground(copy -> used.add(Thread.currentThread().getContextClassLoader()));
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (URLClassLoader ofConsumer = new URLClassLoader(new URL[0], original)) {
            // A new thread takes over the class loader of its creator.
            build(library);
            Thread.currentThread().setContextClassLoader(ofConsumer);
            build(consumer);
            finish();

            assertThat(used).containsExactly(original, ofConsumer);
            assertThat(lane.getContextClassLoader()).isSameAs(original);
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    @Test
    void addsAnEscapedFailureOnce() throws Exception {
        BackgroundTests.enable(session, 1);
        LifecycleExecutionException crash = new LifecycleExecutionException(step("1"), library,
                new MojoExecutionException("The test JVM crashed"));
        inBackground(copy -> {
            throw crash;
        });

        build(library);
        finish();
        finish();

        assertThat(session.getResult().getExceptions()).containsExactly(crash);
        assertThat(session.getResult().getBuildSummary(library)).isInstanceOfSatisfying(BuildFailure.class, summary -> {
            assertThat(summary.getCause()).isSameAs(crash);
            assertThat(summary.getTime()).isGreaterThanOrEqualTo(FOREGROUND_MS);
        });
    }

    @Test
    void finishedTestsAddTheirTimeToTheModule() throws Exception {
        BackgroundTests.enable(session, 1);
        inBackground(copy -> {
            long end = System.nanoTime() + 20_000_000;
            while (System.nanoTime() < end) {
                Thread.onSpinWait();
            }
        });

        build(library);
        finish();

        assertThat(session.getResult().getExceptions()).isEmpty();
        assertThat(session.getResult().getBuildSummary(library)).isInstanceOf(BuildSuccess.class);
        assertThat(session.getResult().getBuildSummary(library).getTime()).isGreaterThanOrEqualTo(FOREGROUND_MS + 20);
    }

    @Test
    void keepsAFailureThatMavenRecordedAfterTheHandOver() throws Exception {
        BackgroundTests.enable(session, 1);
        inBackground(copy -> { });
        RuntimeException listenerFailure = new RuntimeException("A project listener failed");

        build(library);
        session.getResult().addBuildSummary(new BuildFailure(library, FOREGROUND_MS, listenerFailure));
        finish();

        assertThat(session.getResult().getBuildSummary(library)).isInstanceOfSatisfying(BuildFailure.class,
                summary -> assertThat(summary.getCause()).isSameAs(listenerFailure));
    }

    @Test
    void reportsAFailureOfAModuleThatMavenDidNotRecord() throws Exception {
        BackgroundTests.enable(session, 1);
        IllegalStateException crash = new IllegalStateException("The test JVM crashed");
        inBackground(copy -> {
            throw crash;
        });
        session.setCurrentProject(library);
        BackgroundTests.of(session).execute(steps("1"), session, this::runInForeground, maven);

        finish();

        assertThat(session.getResult().getExceptions()).containsExactly(crash);
        assertThat(session.getResult().getBuildSummary(library)).isInstanceOf(BuildFailure.class);
    }

    @Test
    void failuresAreListedInModuleOrder() throws Exception {
        BackgroundTests.enable(session, 1);
        LifecycleExecutionException crash = failureOf(library, "The test JVM crashed");
        inBackground(copy -> {
            throw crash;
        });
        build(library);
        RuntimeException withoutModule = new RuntimeException("not of a module");
        LifecycleExecutionException firstOfConsumer = failureOf(consumer, "first");
        LifecycleExecutionException secondOfConsumer = failureOf(consumer, "second");
        LifecycleExecutionException testsOfLibrary = failureOf(library, "There are test failures");
        for (Throwable failure : List.of(withoutModule, firstOfConsumer, secondOfConsumer, testsOfLibrary)) {
            session.getResult().addException(failure);
        }

        finish();

        assertThat(session.getResult().getExceptions())
                .containsExactly(testsOfLibrary, crash, firstOfConsumer, secondOfConsumer, withoutModule);
    }

    @Test
    void failedForegroundHandsNothingOver() throws Exception {
        BackgroundTests.enable(session, 1);
        LifecycleExecutionException compileError = new LifecycleExecutionException("does not compile", library);
        session.setCurrentProject(library);

        assertThatThrownBy(() -> BackgroundTests.of(session).execute(steps("1"), session, steps -> {
            throw compileError;
        }, maven)).isSameAs(compileError);

        finish();
        verifyNoInteractions(maven);
        assertThat(session.getResult().getExceptions()).as("Maven itself records the failure").isEmpty();
    }

    @Test
    void interruptedWaitCancelsAndFailsTheBuild() throws Exception {
        BackgroundTests.enable(session, 1);
        inBackgroundUntilInterrupted();
        build(library);
        started.await();

        Thread.currentThread().interrupt();
        finish();

        assertThat(Thread.interrupted()).as("the flag is set again").isTrue();
        assertThat(session.getResult().getExceptions()).satisfiesExactly(
                interrupt -> assertThat(interrupt).isInstanceOf(InterruptedException.class),
                stopped -> assertThat(stopped).hasMessage(STOPPED));
        assertThat(session.getResult().getBuildSummary(library)).isInstanceOf(BuildFailure.class);
    }

    @Test
    void failureBeforeAnInterruptedWaitIsStillReported() throws Exception {
        BackgroundTests.enable(session, 2);
        CountDownLatch crashed = new CountDownLatch(1);
        IllegalStateException crash = new IllegalStateException("The test JVM crashed");
        inBackground(copy -> {
            if (copy.getCurrentProject() == library) {
                crashed.countDown();
                throw crash;
            }
            started.countDown();
            new CountDownLatch(1).await();
        });
        build(library);
        build(consumer);
        crashed.await();
        started.await();

        Thread.currentThread().interrupt();
        finish();

        assertThat(session.getResult().getExceptions()).contains(crash);
        assertThat(session.getResult().getBuildSummary(library)).isInstanceOf(BuildFailure.class);
    }

    @Test
    void interruptedHandOverCancelsAndFailsTheModule() throws Exception {
        BackgroundTests.enable(session, 1);
        Thread mavenThread = Thread.currentThread();
        CountDownLatch consumerFailed = new CountDownLatch(1);
        inBackground(copy -> {
            started.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                // Still stopping when the wait at the end of the build begins. That wait clears the flag.
                consumerFailed.await();
                while (mavenThread.isInterrupted()) {
                    Thread.onSpinWait();
                }
                throw new IllegalStateException(STOPPED);
            }
        });
        build(library);
        started.await();

        Thread.currentThread().interrupt();
        Throwable failure = catchThrowable(() -> build(consumer));
        boolean flagIsSetAgain = mavenThread.isInterrupted();
        consumerFailed.countDown();
        assertThat(failure).isInstanceOf(LifecycleExecutionException.class)
                .hasMessageContaining("consumer").hasCauseInstanceOf(InterruptedException.class);
        assertThat(flagIsSetAgain).isTrue();
        finish();

        assertThat(Thread.interrupted()).as("the flag is still set").isTrue();
        assertThat(session.getResult().getExceptions()).as("Maven itself records the failure of consumer")
                .singleElement().satisfies(stopped -> assertThat(stopped).hasMessage(STOPPED));
        assertThatThrownBy(() -> build(consumer)).as("the build is stopping")
                .isInstanceOf(LifecycleExecutionException.class).hasMessageContaining("consumer");
    }

    @Test
    void usualOrderWaitsForTheRunningTests() throws Exception {
        BackgroundTests.enable(session, 1);
        CountDownLatch release = new CountDownLatch(1);
        List<String> order = new CopyOnWriteArrayList<>();
        inBackground(copy -> {
            release.await();
            order.add("tests of library");
        });
        build(library);

        Caller mavenThread = new Caller(() -> {
            session.setCurrentProject(consumer);
            BackgroundTests.of(session).execute(steps("2"), session, steps -> order.add("steps of consumer"), maven);
        });
        mavenThread.awaitWaiting();
        assertThat(order).isEmpty();
        release.countDown();
        mavenThread.join();

        assertThat(mavenThread.failure()).isNull();
        assertThat(order).containsExactly("tests of library", "steps of consumer");
    }

    @Test
    void interruptedWaitBeforeTheUsualOrderFailsTheModule() throws Exception {
        BackgroundTests.enable(session, 1);
        inBackground(copy -> new CountDownLatch(1).await());
        build(library);

        Thread.currentThread().interrupt();
        session.setCurrentProject(consumer);
        assertThatThrownBy(() -> BackgroundTests.of(session).execute(steps("2"), session, this::runInForeground, maven))
                .isInstanceOf(LifecycleExecutionException.class).hasCauseInstanceOf(InterruptedException.class);

        assertThat(Thread.currentThread().isInterrupted()).isTrue();
        assertThat(foreground).as("only the steps of library").containsExactly("compile", "jar");
    }

    @Test
    void stepsStartedByAStepAreNotSplitAgain() throws Exception {
        BackgroundTests.enable(session, 1);
        DeferredTestFailures.enable(session);
        DeferredTestFailures strategy = new DeferredTestFailures(() -> maven);
        List<String> ran = new CopyOnWriteArrayList<>();
        AtomicReference<Thread> nestedThread = new AtomicReference<>();
        inBackground(copy -> {
            assertThat(BackgroundTests.of(copy).insideModule()).isTrue();
            strategy.execute(steps("1"), copy, step -> {
                nestedThread.set(Thread.currentThread());
                ran.add("background " + step.getGoal());
            });
        });
        MojoExecutionRunner foregroundRunner = step -> {
            assertThat(BackgroundTests.of(session).insideModule()).isTrue();
            ran.add(step.getGoal());
            if (step.getGoal().equals("compile")) {
                strategy.execute(List.of(ModuleTestPlanTest.surefire()), session,
                        started -> ran.add("started by compile: " + started.getGoal()));
            }
        };
        session.setCurrentProject(library);

        strategy.execute(steps("1"), session, foregroundRunner);
        session.getResult().addBuildSummary(new BuildSuccess(library, FOREGROUND_MS));
        assertThat(BackgroundTests.of(session).insideModule()).isFalse();
        finish();

        assertThat(session.getResult().getExceptions()).isEmpty();
        assertThat(ran).containsSubsequence("compile", "started by compile: test", "jar")
                .containsSubsequence("background compile", "background test", "background jar").hasSize(6);
        assertThat(nestedThread.get()).isNotSameAs(Thread.currentThread());
        verify(maven).execute(any(), any(), any());
    }

    @Test
    void testFailureInALaneIsDeferredAsUsual() throws Exception {
        BackgroundTests.enable(session, 1);
        DeferredTestFailures.enable(session);
        DeferredTestFailures strategy = new DeferredTestFailures(() -> maven);
        LifecycleExecutionException failure = new LifecycleExecutionException(step("1"), library,
                new MojoFailureException("There are test failures"));
        doAnswer(call -> {
            strategy.execute(call.getArgument(1), call.getArgument(0), step -> {
                throw failure;
            });
            return null;
        }).when(maven).execute(any(), any(), any());
        session.setCurrentProject(library);

        strategy.execute(steps("1"), session, step -> { });
        session.getResult().addBuildSummary(new BuildSuccess(library, FOREGROUND_MS));
        finish();

        assertThat(session.getResult().getExceptions()).containsExactly(failure);
        assertThat(session.getResult().getBuildSummary(library)).isInstanceOf(BuildSuccess.class);
    }

    @Test
    void readsTheValuesTheStepsReallyUse() throws Exception {
        BackgroundTests.enable(session, 1);
        inBackground(copy -> { });

        build(library);
        assertThat(foreground).as("the default of the plugin").containsExactly("compile", "jar");

        library.getProperties().setProperty("forkCount", "2");
        build(library);
        assertThat(foreground).as("a property of the module").endsWith("compile", "test", "jar");

        session.getUserProperties().setProperty("forkCount", "1");
        build(library);
        assertThat(foreground).as("the command line wins").endsWith("compile", "jar");
    }

    @Test
    void badOutputsFailTheModuleWithAClearMessage() {
        BackgroundTests.enable(session, 1);
        MojoExecution surefire = step("1");
        Xpp3Dom variables = new Xpp3Dom("systemPropertyVariables");
        variables.addChild(element(DistributionSettings.OUTPUTS_PROPERTY, "target/report?", null));
        surefire.getConfiguration().addChild(variables);
        session.setCurrentProject(library);

        assertThatThrownBy(() -> BackgroundTests.of(session).execute(List.of(surefire), session, this::runInForeground, maven))
                .isInstanceOf(LifecycleExecutionException.class)
                .hasMessageContaining(library.getId())
                .hasMessageContaining(DistributionSettings.OUTPUTS_PROPERTY)
                .hasMessageContaining("target/report?");
        assertThat(foreground).isEmpty();
    }

    @Test
    void stopsTheTestsWhenTheJvmEndsAndLeavesNothingBehind() throws Exception {
        BackgroundTests.enable(session, 1);
        inBackgroundUntilInterrupted();
        build(library);
        started.await();
        Thread hook = BackgroundTests.of(session).shutdownHook();

        hook.run();
        finish();

        assertThat(session.getResult().getExceptions()).singleElement()
                .satisfies(stopped -> assertThat(stopped).hasMessage(STOPPED));
        assertThat(Runtime.getRuntime().removeShutdownHook(hook)).as("already removed").isFalse();
        lane.join();
        assertThat(lane.isAlive()).isFalse();
    }

    @Test
    void waitsAlsoWhenAnotherExtensionReplacedTheListener() throws Exception {
        BackgroundTests.enable(session, 1);
        request.setExecutionListener(mavenListener);
        IllegalStateException crash = new IllegalStateException("The test JVM crashed");
        inBackground(copy -> {
            throw crash;
        });
        build(library);

        new TestDistributionLifecycleParticipant().afterSessionEnd(session);

        assertThat(session.getResult().getExceptions()).containsExactly(crash);
    }

    private interface LaneWork {
        void run(MavenSession copy) throws Exception;
    }

    /** Tests that run until they are interrupted, and then fail like a test JVM that was stopped. */
    private void inBackgroundUntilInterrupted() throws LifecycleExecutionException {
        inBackground(copy -> {
            started.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(STOPPED);
            }
        });
    }

    /** What Maven's own step runner does when a lane calls it. */
    private void inBackground(LaneWork work) throws LifecycleExecutionException {
        doAnswer(call -> {
            lane = Thread.currentThread();
            work.run(call.getArgument(0));
            return null;
        }).when(maven).execute(any(), any(), any());
    }

    /** Builds a module with one test step, as Maven does. */
    private void build(MavenProject module) throws LifecycleExecutionException {
        session.setCurrentProject(module);
        BackgroundTests.of(session).execute(steps("${forkCount}"), session, this::runInForeground, maven);
        session.getResult().addBuildSummary(new BuildSuccess(module, FOREGROUND_MS));
    }

    private void runInForeground(List<MojoExecution> steps) {
        steps.forEach(step -> foreground.add(step.getGoal()));
    }

    private void finish() {
        BackgroundTests.of(session).finish(session);
    }

    private ExecutionEvent event() {
        ExecutionEvent event = mock(ExecutionEvent.class);
        when(event.getSession()).thenReturn(session);
        return event;
    }

    /** A build with Test Distribution whose coordinator cannot be reached, so that the tests run locally. */
    private void distributedBuild() {
        request.setBaseDirectory(directory.toFile());
        session.getSystemProperties().setProperty("maven.version", "3.9.16");
        Properties settings = session.getUserProperties();
        settings.setProperty(DistributionSettings.ENABLED_PROPERTY, "true");
        settings.setProperty(DistributionSettings.COORDINATOR_URL_PROPERTY, "http://127.0.0.1:1");
        settings.setProperty(DistributionSettings.FALLBACK_LOCAL_PROPERTY, "true");
    }

    private static List<MojoExecution> steps(String forkCount) {
        MojoExecution jar = ModuleTestPlanTest.jar();
        jar.setConfiguration(new Xpp3Dom("configuration"));
        jar.getConfiguration().addChild(element("classesDirectory", null, "${project.build.outputDirectory}"));
        return List.of(ModuleTestPlanTest.compile(), step(forkCount), jar);
    }

    private static MojoExecution step(String forkCount) {
        MojoExecution surefire = ModuleTestPlanTest.surefire();
        surefire.setConfiguration(new Xpp3Dom("configuration"));
        surefire.getConfiguration().addChild(element("forkCount", forkCount, "1"));
        return surefire;
    }

    private static Xpp3Dom element(String name, String value, String defaultValue) {
        Xpp3Dom element = new Xpp3Dom(name);
        element.setValue(value);
        if (defaultValue != null) {
            element.setAttribute("default-value", defaultValue);
        }
        return element;
    }

    private static LifecycleExecutionException failureOf(MavenProject module, String message) {
        return new LifecycleExecutionException(step("1"), module, new MojoExecutionException(message));
    }

    private static MavenProject module(String artifactId) {
        MavenProject module = new MavenProject();
        module.setGroupId("sample");
        module.setArtifactId(artifactId);
        module.setVersion("1");
        module.getBuild().setOutputDirectory(ModuleTestPlanTest.OUTPUT_DIRECTORY);
        return module;
    }
}
