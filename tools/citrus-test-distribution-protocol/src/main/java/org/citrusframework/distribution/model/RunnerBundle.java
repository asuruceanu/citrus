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

package org.citrusframework.distribution.model;

import java.util.List;
import java.util.stream.Stream;

/**
 * The test runner that a build sends to the workers.
 *
 * @param contract  the {@link org.citrusframework.distribution.config.RunnerContract} the runner follows
 * @param artifacts the runner's own jars, first on the classpath so that a module's copy cannot win
 * @param libraries jars that the runner needs and the module lacks, last on the classpath so that a module keeps its own
 */
public record RunnerBundle(int contract, List<ArtifactRef> artifacts, List<ArtifactRef> libraries) {

    public RunnerBundle {
        artifacts = artifacts == null ? List.of() : List.copyOf(artifacts);
        libraries = libraries == null ? List.of() : List.copyOf(libraries);
    }

    /** All files of the runner: artifacts, then libraries. */
    public List<ArtifactRef> all() {
        return Stream.concat(artifacts.stream(), libraries.stream()).toList();
    }
}
