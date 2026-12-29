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
import java.util.stream.Collectors;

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
            new Verified("maven-jar-plugin", "jar", Set.of("package"), "3.5.1", VerifiedSteps::jarProblem),
            new Verified("maven-source-plugin", "jar-no-fork", Set.of("package"), "3.4.0", VerifiedSteps::noProblem),
            new Verified("maven-javadoc-plugin", "jar", Set.of("package"), "3.12.0", VerifiedSteps::noProblem),
            new Verified("maven-dependency-plugin", "copy-dependencies", Set.of("package"), "3.11.0",
                    VerifiedSteps::copyProblem),
            new Verified("maven-antrun-plugin", "run", PACKAGING_PHASES, "3.2.0", VerifiedSteps::scriptProblem),
            new Verified("maven-surefire-plugin", "test", Set.of("test"), "3.5.6", VerifiedSteps::testRunProblem),
            new Verified("maven-failsafe-plugin", "integration-test", Set.of("integration-test"), "3.5.6",
                    VerifiedSteps::testRunProblem),
            new Verified("maven-failsafe-plugin", "verify", Set.of("verify"), "3.5.6", VerifiedSteps::noProblem));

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
    static Optional<String> problemWith(MojoExecution step, List<MojoExecution> steps, String outputDirectory,
                                        ModuleTestPlan.Parameters parameters) {
        Optional<Verified> verified = VERIFIED.stream()
                .filter(candidate -> is(step, candidate.artifactId(), candidate.goal()))
                .findFirst();
        if (verified.isPresent() && !verified.get().version().equals(step.getVersion())) {
            return Optional.of(step.getArtifactId() + ":" + step.getVersion() + " is not a verified version");
        }
        if (verified.isEmpty() || !verified.get().phases().contains(step.getLifecyclePhase())) {
            String risk = isPackagingStep(step) ? " may need test results" : " may change files other modules use";
            return Optional.of(name(step) + " in " + step.getLifecyclePhase() + risk);
        }
        return verified.get().configuration().problem(step, steps, outputDirectory, parameters)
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

    private static Optional<String> noProblem(MojoExecution step, List<MojoExecution> steps, String outputDirectory,
                                              ModuleTestPlan.Parameters parameters) {
        return Optional.empty();
    }

    private static Optional<String> jarProblem(MojoExecution step, List<MojoExecution> steps, String outputDirectory,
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

    private static Optional<String> testRunProblem(MojoExecution step, List<MojoExecution> steps, String outputDirectory,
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

    private static Optional<String> copyProblem(MojoExecution step, List<MojoExecution> steps, String outputDirectory,
                                                ModuleTestPlan.Parameters parameters) {
        return libraryFolder(step, outputDirectory, parameters).isPresent()
                ? Optional.empty() : Optional.of("does not copy to a folder of its own in the build directory");
    }

    private static Optional<String> scriptProblem(MojoExecution step, List<MojoExecution> steps, String outputDirectory,
                                                  ModuleTestPlan.Parameters parameters) {
        Set<Path> libraries = steps.stream()
                .filter(other -> is(other, "maven-dependency-plugin", "copy-dependencies"))
                .flatMap(other -> libraryFolder(other, outputDirectory, parameters).stream())
                .collect(Collectors.toSet());
        return LauncherScript.usesOnlyJars(step.getConfiguration(), buildDirectory(outputDirectory), libraries)
                ? Optional.empty() : Optional.of("in " + step.getLifecyclePhase() + " may need test results");
    }

    /** The folder below the build directory that receives the libraries, unless it also holds compiled classes. */
    private static Optional<Path> libraryFolder(MojoExecution copyStep, String outputDirectory,
                                                ModuleTestPlan.Parameters parameters) {
        Path build = buildDirectory(outputDirectory);
        return Optional.ofNullable(parameters.read(copyStep, "outputDirectory"))
                .map(folder -> Path.of(folder).normalize())
                .filter(folder -> build.equals(folder.getParent()) && !folder.equals(Path.of(outputDirectory).normalize()));
    }

    private static Path buildDirectory(String outputDirectory) {
        return Path.of(outputDirectory).normalize().getParent();
    }

    private record Verified(String artifactId, String goal, Set<String> phases, String version, Configuration configuration) {
    }

    /** The configuration a verified step is allowed to have. */
    private interface Configuration {
        Optional<String> problem(MojoExecution step, List<MojoExecution> steps, String outputDirectory,
                                 ModuleTestPlan.Parameters parameters);
    }
}
