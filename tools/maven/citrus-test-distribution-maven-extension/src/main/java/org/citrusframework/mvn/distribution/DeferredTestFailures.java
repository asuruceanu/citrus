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

import java.util.List;

import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Provider;
import javax.inject.Singleton;

import org.apache.maven.execution.MavenSession;
import org.apache.maven.lifecycle.LifecycleExecutionException;
import org.apache.maven.lifecycle.internal.MojoExecutor;
import org.apache.maven.plugin.DefaultMojosExecutionStrategy;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionRunner;
import org.apache.maven.plugin.MojoFailureException;
import org.eclipse.sisu.Priority;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Defer test verdicts during distributed fail-at-end verification so downstream projects still run. With
 * {@link BackgroundTests} the tests of a module may also run while Maven builds the next modules.
 */
@Named
@Singleton
@Priority(10)
public final class DeferredTestFailures extends DefaultMojosExecutionStrategy {

    private static final Logger LOG = LoggerFactory.getLogger(DeferredTestFailures.class);

    /** A provider, because Maven's step runner itself needs this strategy. */
    private final Provider<MojoExecutor> maven;

    @Inject
    DeferredTestFailures(Provider<MojoExecutor> maven) {
        this.maven = maven;
    }

    static void enable(MavenSession session) {
        session.getRepositorySession().getData().set(DeferredTestFailures.class, Boolean.TRUE);
    }

    @Override
    public void execute(List<MojoExecution> executions, MavenSession session, MojoExecutionRunner runner)
            throws LifecycleExecutionException {
        if (session.getRepositorySession() == null
                || !Boolean.TRUE.equals(session.getRepositorySession().getData().get(DeferredTestFailures.class))) {
            super.execute(executions, session, runner);
            return;
        }
        BackgroundTests backgroundTests = BackgroundTests.of(session);
        if (backgroundTests == null || backgroundTests.insideModule()) {
            executeDeferring(executions, session, runner);
        } else {
            backgroundTests.execute(executions, session, steps -> executeDeferring(steps, session, runner), maven.get());
        }
    }

    private void executeDeferring(List<MojoExecution> executions, MavenSession session, MojoExecutionRunner runner)
            throws LifecycleExecutionException {
        super.execute(executions, session, mojo -> {
            try {
                runner.run(mojo);
            } catch (LifecycleExecutionException failure) {
                if (!(failure.getCause() instanceof MojoFailureException) || !isTestVerdict(mojo)) {
                    throw failure;
                }
                // Maven reads these exceptions for its final verdict. Only throwing here would blacklist dependents.
                BackgroundTests backgroundTests = BackgroundTests.of(session);
                synchronized (session.getResult()) {
                    if (backgroundTests != null && backgroundTests.isResultComplete()) {
                        // The build ended without these tests, so the steps after them are of no use.
                        throw failure;
                    }
                    session.getResult().addException(failure);
                }
                LOG.warn("Deferring test failure in {} ({}) until the reactor finishes",
                        session.getCurrentProject().getArtifactId(), mojo.getExecutionId());
            }
        });
    }

    private static boolean isTestVerdict(MojoExecution mojo) {
        return "org.apache.maven.plugins".equals(mojo.getGroupId())
                && (("maven-surefire-plugin".equals(mojo.getArtifactId()) && "test".equals(mojo.getGoal()))
                || ("maven-failsafe-plugin".equals(mojo.getArtifactId()) && "verify".equals(mojo.getGoal())));
    }
}
