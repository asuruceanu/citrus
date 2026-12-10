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

package org.citrusframework.camel.cli;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class CamelLauncherSupportTest {

    public static final String CAMEL_CLI_JAR = "/opt/camel/camel-cli.jar";

    @Test
    public void shouldBuildBasicCommand() {
        CamelLauncherSupport launcher = new CamelLauncherSupport(CAMEL_CLI_JAR);

        List<String> command = launcher.buildCommand("run", List.of("route.yaml"));

        Assertions.assertEquals(List.of("java", "-jar", CAMEL_CLI_JAR, "run", "route.yaml"), command);
    }

    @Test
    public void shouldKeepEachPropertyAndArgumentIntact() {
        CamelLauncherSupport launcher = new CamelLauncherSupport("/space in path/camel.jar");
        launcher.withSystemProperty("greeting", "Hello Camel").withSystemProperty("enabled", "true");

        List<String> command = launcher.buildCommand("run", List.of("--name", "my integration", "route.yaml"));

        Assertions.assertEquals("java", command.get(0));
        Assertions.assertTrue(command.subList(1, 3).containsAll(List.of("-Dgreeting=Hello Camel", "-Denabled=true")));
        Assertions.assertEquals(List.of("-jar", "/space in path/camel.jar", "run", "--name", "my integration", "route.yaml"),
                command.subList(3, command.size()));
    }

    @Test
    public void shouldBuildCommandWithNoArgs() {
        CamelLauncherSupport launcher = new CamelLauncherSupport(CAMEL_CLI_JAR);

        Assertions.assertEquals(List.of("java", "-jar", CAMEL_CLI_JAR, "--version"),
                launcher.buildCommand("--version", List.of()));
    }

    @Test
    public void shouldBuildStopCommand() {
        CamelLauncherSupport launcher = new CamelLauncherSupport(CAMEL_CLI_JAR);

        Assertions.assertEquals(List.of("java", "-jar", CAMEL_CLI_JAR, "stop", "12345"),
                launcher.buildCommand("stop", List.of("12345")));
    }

    @Test
    public void shouldSetWorkingDir() {
        CamelLauncherSupport launcher = new CamelLauncherSupport(CAMEL_CLI_JAR);

        launcher.workingDir(Path.of("/tmp/test"));

        Assertions.assertEquals(Path.of("/tmp/test"), launcher.getWorkingDir());
    }
}
