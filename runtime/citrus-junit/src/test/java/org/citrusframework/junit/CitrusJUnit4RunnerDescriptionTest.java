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

package org.citrusframework.junit;

import java.util.List;

import org.citrusframework.annotations.CitrusTestSource;
import org.citrusframework.api.common.TestLoader;
import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.Description;
import org.junit.runner.manipulation.Filter;

/**
 * A Citrus method that expands to several test sources reports one distinct JUnit description per source, so reports
 * and result history can tell the sources apart. A method with one source keeps its plain method name.
 */
public class CitrusJUnit4RunnerDescriptionTest {

    @Test
    public void keepsMethodNameForSingleSource() throws Exception {
        List<Description> children = new CitrusJUnit4Runner(SingleSource.class).getDescription().getChildren();

        Assert.assertEquals(1, children.size());
        Assert.assertEquals("single", children.getFirst().getMethodName());
    }

    @Test
    public void distinguishesEachSourceOfOneMethod() throws Exception {
        List<String> names = new CitrusJUnit4Runner(MultiSource.class).getDescription().getChildren().stream()
                .map(Description::getMethodName).toList();

        Assert.assertEquals(List.of("multi[org.citrusframework.junit.First]", "multi[org.citrusframework.junit.Second]"), names);
    }

    @Test
    public void filtersOneSourceByItsDescription() throws Exception {
        CitrusJUnit4Runner runner = new CitrusJUnit4Runner(MultiSource.class);
        runner.filter(Filter.matchMethodDescription(
                Description.createTestDescription(MultiSource.class, "multi[org.citrusframework.junit.Second]")));

        List<Description> children = runner.getDescription().getChildren();
        Assert.assertEquals(1, children.size());
        Assert.assertEquals("multi[org.citrusframework.junit.Second]", children.getFirst().getMethodName());
    }

    public static class SingleSource {
        @Test
        @CitrusTestSource(type = TestLoader.XML, name = "Single")
        public void single() {
        }
    }

    public static class MultiSource {
        @Test
        @CitrusTestSource(type = TestLoader.XML, name = {"First", "Second"})
        public void multi() {
        }
    }
}
