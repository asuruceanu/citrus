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
import java.util.Set;

import org.citrusframework.distribution.model.WorkUnitSpec;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TestLaunchesTest {

    private final TestLaunches launches = new TestLaunches();

    @Test
    void countsHowOftenAClassIsRepeated() {
        assertThat(launches.start(List.of(unit("pkg.A", null), unit("pkg.B", null)))).isZero();
        assertThat(launches.start(List.of(unit("pkg.A", "one"), unit("pkg.A", "two")))).isEqualTo(1);
        assertThat(launches.start(List.of(unit("pkg.A", "one")))).isEqualTo(2);
    }

    @Test
    void classesLaunchedOneByOneAreFirstRuns() {
        assertThat(launches.start(List.of(unit("pkg.A", null)))).isZero();
        assertThat(launches.start(List.of(unit("pkg.B", null)))).isZero();
        assertThat(launches.start(List.of(unit("pkg.A", "one"), unit("pkg.B", "one")))).isEqualTo(1);
    }

    @Test
    void repeatsATestWhereItRanFirst() {
        List<WorkUnitSpec> first = List.of(unit("pkg.A", null), unit("pkg.B", null));
        int run = launches.start(first);
        Set<String> placement = launches.localKeys(run, first, () -> Set.of("pkg.A"));
        assertThat(placement).containsExactly("pkg.A");
        launches.placed(first, placement);

        List<WorkUnitSpec> failed = List.of(unit("pkg.A", "one"), unit("pkg.B", "one"));
        int rerun = launches.start(failed);

        assertThat(launches.localKeys(rerun, failed, () -> Set.of("pkg.B#one"))).containsExactly("pkg.A#one");
    }

    @Test
    void repeatsEveryShareAndMethodWhereItRanFirst() {
        List<WorkUnitSpec> first = List.of(share("1/2"), share("2/2"), unit("pkg.A", "one"), unit("pkg.A", "two"));
        int run = launches.start(first);
        launches.placed(first, launches.localKeys(run, first, () -> Set.of("pkg.A#made[1/2]", "pkg.A#one")));

        int rerun = launches.start(first);

        assertThat(launches.localKeys(rerun, first, Set::of)).containsExactlyInAnyOrder("pkg.A#made[1/2]", "pkg.A#one");
        List<WorkUnitSpec> whole = List.of(unit("pkg.A", null));
        assertThat(launches.localKeys(rerun, whole, Set::of)).as("a part of the class ran on a worker").isEmpty();
    }

    private static WorkUnitSpec share(String share) {
        return new WorkUnitSpec("pkg.A#made[" + share + "]", "pkg.A", "made", share, Map.of(), 0L);
    }

    @Test
    void executionsOfOneBuildAreCountedSeparately() {
        try {
            assertThat(TestLaunches.of("session", "module", "surefire").start(List.of(unit("pkg.A", null)))).isZero();
            assertThat(TestLaunches.of("session", "module", "failsafe").start(List.of(unit("pkg.A", null)))).isZero();
            assertThat(TestLaunches.of("session", "module", "surefire").start(List.of(unit("pkg.A", null)))).isEqualTo(1);
        } finally {
            TestLaunches.reset();
        }
    }

    private static WorkUnitSpec unit(String className, String method) {
        return new WorkUnitSpec(method == null ? className : className + "#" + method, className, method, null, Map.of(), 0L);
    }
}
