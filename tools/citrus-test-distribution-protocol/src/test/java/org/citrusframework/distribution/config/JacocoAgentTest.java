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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JacocoAgentTest {

    @TempDir
    Path directory;

    @Test
    void recognizesTheAgentByItsManifestAndForwardsOnlyWhatIsMeasured() throws Exception {
        Path other = agent("jacoco-lookalike.jar", "com.example.Agent");
        Path jacoco = agent("renamed.jar", "org.jacoco.agent.rt.internal_0d33b58.PreMain");

        JacocoAgent found = JacocoAgent.find(List.of("-Xmx1g", "-javaagent:" + other + "=destfile=x",
                "-javaagent:" + directory.resolve("missing.jar"),
                "-javaagent:" + jacoco + "=destfile=/build/target/jacoco.exec,append=true,includes=org.foo.*:org.bar.*,"
                        + "excludes=**/Gen*,output=file")).orElseThrow();

        assertThat(found.jar()).isEqualTo(jacoco);
        assertThat(found.options()).containsEntry("append", "true").containsEntry("output", "file");
        assertThat(found.forwardedOptions()).isEqualTo("excludes=**/Gen*,includes=org.foo.*:org.bar.*");
    }

    @Test
    void acceptsAnAgentWithoutOptions() throws Exception {
        Path jacoco = agent("agent.jar", "org.jacoco.agent.rt.internal.PreMain");

        assertThat(JacocoAgent.find(List.of("-javaagent:" + jacoco)).orElseThrow().forwardedOptions()).isEmpty();
        assertThat(JacocoAgent.find(List.of("-Xmx1g"))).isEmpty();
    }

    @Test
    void workerWritesIntoItsOwnWorkspaceAndRefusesOptionsAboutTheDestination() {
        assertThat(JacocoAgent.workerArgument(directory, "includes=org.foo.*")).isEqualTo("-javaagent:"
                + directory.resolve(JacocoAgent.JAR_PATH) + "=destfile=" + directory.resolve(JacocoAgent.DATA_PATH)
                + ",append=false,output=file,dumponexit=true,includes=org.foo.*");
        assertThat(JacocoAgent.workerArgument(directory, "")).endsWith("dumponexit=true");
        assertThatThrownBy(() -> JacocoAgent.workerArgument(directory, "includes=*,destfile=/etc/passwd"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("destfile");
    }

    private Path agent(String name, String premain) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(new Attributes.Name("Premain-Class"), premain);
        Path jar = directory.resolve(name);
        new JarOutputStream(Files.newOutputStream(jar), manifest).close();
        return jar;
    }
}
