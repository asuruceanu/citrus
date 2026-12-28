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

package org.citrusframework.distribution.config;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RunnerContractTest {

    @Test
    void namesTheCapabilityOfAContract() {
        assertThat(RunnerContract.capability(1)).isEqualTo("citrus.workspace.runner.v1");
        assertThat(RunnerContract.isCapability("citrus.workspace.runner.v12")).isTrue();
    }

    @Test
    void readsTheContractsAWorkerSupports() {
        assertThat(RunnerContract.supportedBy(Map.of("citrus.workspace.runner.v1", "true", "citrus.workspace.runner.v2", "true",
                "citrus.workspace.runner.v3", "false", "jdk", "21"))).containsExactly(1, 2);
    }

    @Test
    void ignoresCapabilitiesWithoutAReadableContractNumber() {
        for (String key : List.of("citrus.workspace.runner.v", "citrus.workspace.runner.v0", "citrus.workspace.runner.vx",
                "citrus.workspace.runner.v1.5", "citrus.workspace.runner.v99999999999", "jdk")) {
            assertThat(RunnerContract.isCapability(key)).as(key).isFalse();
            assertThat(RunnerContract.supportedBy(Map.of(key, "true"))).as(key).isEmpty();
        }
    }

    @Test
    void mismatchNamesBothSidesAndTheOneToUpgrade() {
        assertThat(RunnerContract.mismatch(2, List.of(1))).isEqualTo("RUNNER_CONTRACT_MISMATCH: this build's test runner needs "
                + "contract 2, the workers support contract 1. Upgrade the workers.");
        assertThat(RunnerContract.mismatch(1, List.of(2, 3))).isEqualTo("RUNNER_CONTRACT_MISMATCH: this build's test runner needs "
                + "contract 1, the workers support contract 2, 3. Upgrade Test Distribution in the build.");
        assertThat(RunnerContract.mismatch(1, List.of())).isEqualTo("RUNNER_CONTRACT_MISMATCH: this build's test runner needs "
                + "contract 1, the workers support none. Upgrade the workers.");
    }

    @Test
    void mismatchListsEachContractOnceInOrder() {
        assertThat(RunnerContract.mismatch(1, List.of(3, 2, 3))).contains("the workers support contract 2, 3.");
    }
}
