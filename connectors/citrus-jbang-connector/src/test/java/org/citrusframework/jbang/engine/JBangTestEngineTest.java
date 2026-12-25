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

package org.citrusframework.jbang.engine;

import java.util.List;

import org.citrusframework.api.main.TestEngine;
import org.citrusframework.api.main.TestRunConfiguration;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class JBangTestEngineTest {

    @Test
    public void shouldConvertPackageNameToDirectory() {
        Assertions.assertEquals("com/foo/bar", JBangTestEngine.toDirectory("com.foo.bar"));
        Assertions.assertEquals("foo", JBangTestEngine.toDirectory("foo"));
        Assertions.assertEquals("", JBangTestEngine.toDirectory(""));
    }

    @Test
    public void shouldNotConvertDirectoryPath() {
        List<String> paths = List.of(
                "/home/john.doe/tests",
                "C:\\Users\\john.doe\\tests",
                "C:/Users/john.doe/tests",
                "tests/v1.0",
                "tests\\v1.0",
                "my.tests/",
                "./tests",
                "../tests",
                ".",
                "..",
                ".hidden");

        for (String path : paths) {
            Assertions.assertEquals(path, JBangTestEngine.toDirectory(path));
        }
    }

    @Test
    public void shouldResolveJBangEngine() {
        TestRunConfiguration configuration = new TestRunConfiguration();
        configuration.setEngine("jbang");
        TestEngine engine = TestEngine.lookup(configuration);

        Assertions.assertEquals(JBangTestEngine.class, engine.getClass());
    }
}
