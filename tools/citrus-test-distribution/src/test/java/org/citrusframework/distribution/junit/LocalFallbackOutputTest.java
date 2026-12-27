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

import java.util.List;
import java.util.Map;

import org.citrusframework.distribution.model.TestOutcomeStatus;
import org.citrusframework.distribution.model.TestOutputState;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.junit.jupiter.api.Test;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.core.LauncherFactory;

import static org.assertj.core.api.Assertions.assertThat;

class LocalFallbackOutputTest {

    @Test
    void failedLocalTestResultCarriesItsOutput() {
        Launcher launcher = LauncherFactory.create();
        WorkUnitSpec failing = new WorkUnitSpec("k-fail", PrintingFixture.class.getName(), "fails()", null,
                Map.of(), 0L);
        WorkUnitSpec passing = new WorkUnitSpec("k-pass", PrintingFixture.class.getName(), "passes()", null,
                Map.of(), 0L);

        LocalFallbackExecutor.LocalExecutionStats stats = LocalFallbackExecutor.executeLocally(
                launcher, List.of(failing, passing), new TestExecutionListener[0]);

        WorkerTestEventPayload failed = stats.executions().stream()
                .filter(e -> e.status() == TestOutcomeStatus.FAILED).findFirst().orElseThrow();
        WorkerTestEventPayload passed = stats.executions().stream()
                .filter(e -> e.status() == TestOutcomeStatus.PASSED).findFirst().orElseThrow();
        assertThat(failed.failureKind()).isNotNull();
        assertThat(failed.output().state()).isEqualTo(TestOutputState.CAPTURED);
        assertThat(failed.output().chunks()).anyMatch(c -> c.text() != null && c.text().contains("marker-from-failing"));
        assertThat(failed.output().chunks()).noneMatch(c -> c.text() != null && c.text().contains("marker-from-passing"));
        assertThat(passed.output()).isNull();
        assertThat(passed.failureKind()).isNull();
    }

    static class PrintingFixture {
        @Test
        void fails() {
            System.out.println("marker-from-failing");
            throw new AssertionError("boom");
        }

        @Test
        void passes() {
            System.out.println("marker-from-passing");
        }
    }
}
