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

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.apache.maven.plugin.MojoExecution;
import org.citrusframework.distribution.config.DistributionSettings;

/**
 * The steps we have checked for background test steps: the test steps themselves and the packaging steps that
 * may run before the tests end. A new plugin version is added here after BackgroundTestStepsIT passed with it.
 */
final class VerifiedSteps {

    private static final String APACHE_PLUGINS = "org.apache.maven.plugins";
    private static final Set<String> PACKAGING_PHASES = Set.of("prepare-package", "package");

    private static final List<Verified> VERIFIED = List.of(
            new Verified("maven-jar-plugin", "jar", "package", "3.5.1", VerifiedSteps::jarProblem),
            new Verified("maven-source-plugin", "jar-no-fork", "package", "3.4.0", VerifiedSteps::noProblem),
            new Verified("maven-javadoc-plugin", "jar", "package", "3.12.0", VerifiedSteps::noProblem),
            new Verified("maven-surefire-plugin", "test", "test", "3.5.6", VerifiedSteps::testRunProblem),
            new Verified("maven-failsafe-plugin", "integration-test", "integration-test", "3.5.6",
                    VerifiedSteps::testRunProblem),
            new Verified("maven-failsafe-plugin", "verify", "verify", "3.5.6", VerifiedSteps::noProblem));

    private VerifiedSteps() {
    }

    static boolean isTestStep(MojoExecution step) {
        return isSurefireTest(step)
                || is(step, "maven-failsafe-plugin", "integration-test")
                || is(step, "maven-failsafe-plugin", "verify");
    }

    static boolean isSurefireTest(MojoExecution step) {
        return is(step, "maven-surefire-plugin", "test");
    }

    static boolean isPackagingStep(MojoExecution step) {
        String phase = step.getLifecyclePhase();
        return phase != null && PACKAGING_PHASES.contains(phase);
    }

    /** Why this step may not be moved past or into the background; empty when it is verified. */
    static Optional<String> problemWith(MojoExecution step, String outputDirectory,
                                        ModuleTestPlan.Parameters parameters) {
        Optional<Verified> verified = VERIFIED.stream()
                .filter(candidate -> is(step, candidate.artifactId(), candidate.goal()))
                .findFirst();
        if (verified.isPresent() && !verified.get().version().equals(step.getVersion())) {
            return Optional.of(step.getArtifactId() + ":" + step.getVersion() + " is not a verified version");
        }
        if (verified.isEmpty() || !verified.get().phase().equals(step.getLifecyclePhase())) {
            String risk = isPackagingStep(step) ? " may need test results" : " may change files other modules use";
            return Optional.of(name(step) + " in " + step.getLifecyclePhase() + risk);
        }
        return verified.get().configuration().problem(step, outputDirectory, parameters)
                .map(problem -> name(step) + " " + problem);
    }

    /** How a step is named in the log. */
    static String name(MojoExecution step) {
        return step.getArtifactId() + ":" + step.getVersion() + ":" + step.getGoal();
    }

    private static boolean is(MojoExecution step, String artifactId, String goal) {
        return APACHE_PLUGINS.equals(step.getGroupId())
                && artifactId.equals(step.getArtifactId())
                && goal.equals(step.getGoal());
    }

    private static Optional<String> noProblem(MojoExecution step, String outputDirectory,
                                              ModuleTestPlan.Parameters parameters) {
        return Optional.empty();
    }

    private static Optional<String> jarProblem(MojoExecution step, String outputDirectory,
                                               ModuleTestPlan.Parameters parameters) {
        String classes = parameters.read(step, "classesDirectory");
        if (classes == null || !Path.of(classes).normalize().equals(Path.of(outputDirectory).normalize())) {
            return Optional.of("has its own classesDirectory");
        }
        if (parameters.read(step, "archive", "manifestFile") != null) {
            return Optional.of("has its own manifestFile");
        }
        return Optional.empty();
    }

    private static Optional<String> testRunProblem(MojoExecution step, String outputDirectory,
                                                   ModuleTestPlan.Parameters parameters) {
        String forkCount = parameters.read(step, "forkCount");
        if (!"1".equals(forkCount)) {
            return Optional.of("uses forkCount " + forkCount);
        }
        String outputs = parameters.read(step, "systemPropertyVariables", DistributionSettings.OUTPUTS_PROPERTY);
        if (!DistributionSettings.parseDeclaredOutputPaths(outputs).isEmpty()) {
            return Optional.of("declares worker outputs");
        }
        return Optional.empty();
    }

    private record Verified(String artifactId, String goal, String phase, String version, Configuration configuration) {
    }

    /** The configuration a verified step is allowed to have. */
    private interface Configuration {
        Optional<String> problem(MojoExecution step, String outputDirectory, ModuleTestPlan.Parameters parameters);
    }
}
