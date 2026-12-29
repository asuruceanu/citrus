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

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.apache.maven.plugin.MojoExecution;

/** How one module's steps may run while the tests of other modules still run in the background. */
record ModuleTestPlan(Mode mode, List<MojoExecution> foreground, List<MojoExecution> background, String reason) {

    enum Mode {
        /** No test steps: the module runs as usual beside the background tests. */
        BESIDE,
        /** The test steps run in the background, the other steps before them. */
        SPLIT,
        /** The module runs in Maven's order with nothing beside it. */
        USUAL_ORDER
    }

    /** The value a step will really use, after properties and defaults; null when it has none. */
    interface Parameters {
        String read(MojoExecution step, String... path);
    }

    /** Phases whose steps all run in the background. */
    private static final Set<String> AFTER_PACKAGING =
            Set.of("pre-integration-test", "integration-test", "post-integration-test", "verify");

    static ModuleTestPlan of(List<MojoExecution> steps, String outputDirectory, Parameters parameters) {
        Optional<String> problem = steps.stream()
                .map(ModuleTestPlan::concurrencyProblem)
                .filter(Objects::nonNull)
                .findFirst();
        if (problem.isPresent()) {
            return usualOrder(steps, problem.get());
        }
        if (steps.stream().noneMatch(VerifiedSteps::isTestStep)) {
            return new ModuleTestPlan(Mode.BESIDE, List.copyOf(steps), List.of(), null);
        }

        List<MojoExecution> foreground = new ArrayList<>();
        List<MojoExecution> background = new ArrayList<>();
        boolean hasSurefire = steps.stream().anyMatch(VerifiedSteps::isSurefireTest);
        boolean surefireSeen = false;
        for (MojoExecution step : steps) {
            surefireSeen |= VerifiedSteps.isSurefireTest(step);
            boolean inBackground = isInBackground(step, surefireSeen);
            (inBackground ? background : foreground).add(step);
            // A test step is checked wherever it runs. With Surefire, the packaging steps move ahead of the tests,
            // so they are checked too.
            if (inBackground || VerifiedSteps.isTestStep(step)
                    || hasSurefire && VerifiedSteps.isPackagingStep(step)) {
                Optional<String> unverified = VerifiedSteps.problemWith(step, steps, outputDirectory, parameters);
                if (unverified.isPresent()) {
                    return usualOrder(steps, unverified.get());
                }
            }
        }
        return new ModuleTestPlan(Mode.SPLIT, List.copyOf(foreground), List.copyOf(background), null);
    }

    private static boolean isInBackground(MojoExecution step, boolean surefireSeen) {
        String phase = step.getLifecyclePhase();
        return VerifiedSteps.isSurefireTest(step)
                || surefireSeen && "test".equals(phase)
                || phase != null && AFTER_PACKAGING.contains(phase);
    }

    private static String concurrencyProblem(MojoExecution step) {
        if (!step.getMojoDescriptor().isThreadSafe()) {
            return VerifiedSteps.name(step) + " is not marked thread-safe";
        }
        if (step.getMojoDescriptor().isAggregator()) {
            return VerifiedSteps.name(step) + " works on several modules";
        }
        if (!step.getForkedExecutions().isEmpty()) {
            return VerifiedSteps.name(step) + " starts another Maven lifecycle";
        }
        return null;
    }

    private static ModuleTestPlan usualOrder(List<MojoExecution> steps, String reason) {
        return new ModuleTestPlan(Mode.USUAL_ORDER, List.copyOf(steps), List.of(), reason);
    }
}
