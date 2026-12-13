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

package org.citrusframework.distribution.worker;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class IndependentOverflowSlotTest {

    @Test
    void leavesDebuggerAttachedToPrimaryOnly() {
        String listener = "transport=dt_socket,server=y,suspend=n,address=127.0.0.1:5005";
        assertThat(IndependentOverflowSlot.forwardedOptions(List.of("-ea", "-agentlib:jdwp=" + listener,
                "-Xrunjdwp:" + listener, "-agentlib:other=option"))).containsExactly("-ea", "-agentlib:other=option");
    }

    @Test
    void resolvesOnlyAgentJarPathsBeforeChangingWorkingDirectory() {
        String jar = "agent dir/probe.jar";
        String absolute = Path.of(jar).toAbsolutePath().toString();
        String arguments = "=destfile=target/probe data,tag=x=y";
        assertThat(IndependentOverflowSlot.forwardedOptions(List.of("-ea", "-javaagent:" + jar,
                "-javaagent:" + jar + arguments, "-javaagent:" + absolute + "=", "-Xmx256m")))
                .containsExactly("-ea", "-javaagent:" + absolute, "-javaagent:" + absolute + arguments,
                        "-javaagent:" + absolute + "=", "-Xmx256m");
    }
}
