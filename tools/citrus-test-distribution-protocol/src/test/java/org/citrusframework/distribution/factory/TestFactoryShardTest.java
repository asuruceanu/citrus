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

package org.citrusframework.distribution.factory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicContainer;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestFactoryShardTest {

    private static final int COUNT = 3;

    @Test
    void sharesTogetherRunEveryTestOnce() {
        for (String method : List.of("stream", "collection", "iterable", "iterator", "array", "single", "containers")) {
            List<String> all = run(method, null).stream().map(Result::name).sorted().toList();
            List<Result> shared = new ArrayList<>();
            for (int index = 1; index <= COUNT; index++) {
                shared.addAll(run(method, new TestFactoryShard(index, COUNT)));
            }
            assertTrue(!all.isEmpty(), method);
            assertEquals(all, shared.stream().map(Result::name).sorted().toList(), method);
            assertEquals(shared.size(), shared.stream().map(Result::reportedId).distinct().count(), method + " ids");
        }
    }

    @Test
    void keepsAContainerTogether() {
        for (int index = 1; index <= COUNT; index++) {
            List<String> names = run("containers", new TestFactoryShard(index, COUNT)).stream().map(Result::name).toList();
            for (int container = 0; container < 5; container++) {
                String prefix = "c" + container + "-";
                long tests = names.stream().filter(name -> name.startsWith(prefix)).count();
                assertTrue(tests == 0 || tests == 2, names.toString());
            }
        }
    }

    @Test
    void leavesExtensionsTheBuildDidNotEnableOut() {
        TestFactoryShard shard = new TestFactoryShard(1, 1);
        var plain = shard.configure(LauncherDiscoveryRequestBuilder.request()).build()
                .getConfigurationParameters();
        assertEquals(TestFactoryShardExtension.class.getName(),
                plain.get("junit.jupiter.extensions.autodetection.include").orElseThrow());

        var enabled = shard.configure(LauncherDiscoveryRequestBuilder.request().configurationParameters(
                Map.of("junit.jupiter.extensions.autodetection.enabled", "true",
                        "junit.jupiter.extensions.autodetection.include", BeforeAllCallback.class.getName()))).build()
                .getConfigurationParameters();
        assertEquals(BeforeAllCallback.class.getName() + "," + TestFactoryShardExtension.class.getName(),
                enabled.get("junit.jupiter.extensions.autodetection.include").orElseThrow());
    }

    @Test
    void rejectsABuildThatExcludesTheExtension() {
        for (String exclude : List.of("*", "org.citrusframework.*", "other.Ext, *ShardExtension",
                TestFactoryShardExtension.class.getName())) {
            var request = detecting(exclude);
            var failure = assertThrows(IllegalStateException.class, () -> new TestFactoryShard(1, 2).configure(request), exclude);
            assertTrue(failure.getMessage().contains("junit.jupiter.extensions.autodetection.exclude"), failure.getMessage());
        }
        for (String exclude : List.of("", "other.*", "org.citrusframework", "org?citrusframework*")) {
            new TestFactoryShard(1, 2).configure(detecting(exclude));
        }
    }

    private static LauncherDiscoveryRequestBuilder detecting(String exclude) {
        return LauncherDiscoveryRequestBuilder.request().configurationParameters(Map.of(
                "junit.jupiter.extensions.autodetection.enabled", "true",
                "junit.jupiter.extensions.autodetection.exclude", exclude));
    }

    /** Machines can list files in another order, and a build must still recognize a repeated test. */
    @Test
    void numbersTestsTheSameWhateverTheirOrder() {
        for (int index = 1; index <= COUNT; index++) {
            TestFactoryShard shard = new TestFactoryShard(index, COUNT);
            assertEquals(numbers(run("stream", shard)), numbers(run("reversed", shard)));
        }
    }

    private static Map<String, String> numbers(List<Result> results) {
        return results.stream().collect(Collectors.toMap(Result::name,
                result -> result.reportedId().substring(result.reportedId().lastIndexOf('/'))));
    }

    @Test
    void parsesItsOwnText() {
        assertEquals(new TestFactoryShard(2, 4), TestFactoryShard.parse(new TestFactoryShard(2, 4).toString()));
        for (String invalid : List.of("", "2", "0/4", "5/4", "a/b", "/")) {
            assertThrows(IllegalArgumentException.class, () -> TestFactoryShard.parse(invalid), invalid);
        }
    }

    @Test
    void reportedIdsCanBeReadBack() {
        assertTrue(run("containers", new TestFactoryShard(1, 1)).stream().map(Result::reportedId)
                .allMatch(id -> UniqueId.parse(id).toString().equals(id)));
    }

    @Test
    void currentJupiterIsSupported() {
        assertTrue(TestFactoryShard.isSupported(getClass().getClassLoader()));
    }

    private record Result(String name, String reportedId) {
    }

    private static List<Result> run(String method, TestFactoryShard shard) {
        LauncherDiscoveryRequestBuilder request = LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectMethod(Factories.class, method));
        if (shard != null) {
            shard.configure(request);
        }
        List<Result> results = new ArrayList<>();
        LauncherFactory.create().execute(request.build(), new TestExecutionListener() {
            private TestPlan plan;

            @Override
            public void testPlanExecutionStarted(TestPlan testPlan) {
                plan = testPlan;
            }

            @Override
            public void executionFinished(TestIdentifier test, TestExecutionResult result) {
                assertEquals(TestExecutionResult.Status.SUCCESSFUL, result.getStatus(), test.getDisplayName());
                if (test.isTest()) {
                    if (shard != null) {
                        assertTrue(shard.contains(TestFactoryShard.createdNode(plan, test).orElseThrow().getDisplayName()));
                    }
                    results.add(new Result(test.getDisplayName(),
                            shard != null ? shard.reportedId(test) : test.getUniqueId()));
                }
            }
        });
        return results;
    }

    static class Factories {
        private static List<DynamicNode> tests() {
            return IntStream.range(0, 10).<DynamicNode>mapToObj(i -> DynamicTest.dynamicTest("test-" + i, () -> { })).toList();
        }

        @TestFactory
        Stream<DynamicNode> stream() {
            return tests().stream();
        }

        @TestFactory
        Stream<DynamicNode> reversed() {
            return tests().reversed().stream();
        }

        @TestFactory
        Collection<DynamicNode> collection() {
            return tests();
        }

        @TestFactory
        Iterable<DynamicNode> iterable() {
            return tests()::iterator;
        }

        @TestFactory
        Iterator<DynamicNode> iterator() {
            return tests().iterator();
        }

        @TestFactory
        DynamicNode[] array() {
            return tests().toArray(DynamicNode[]::new);
        }

        @TestFactory
        DynamicNode single() {
            return tests().getFirst();
        }

        @TestFactory
        Stream<DynamicNode> containers() {
            return IntStream.range(0, 5).mapToObj(c -> DynamicContainer.dynamicContainer("container-" + c,
                    Stream.of("a", "b").map(test -> DynamicTest.dynamicTest("c" + c + "-" + test, () -> { }))));
        }
    }
}
