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

package org.citrusframework.agent;

import org.citrusframework.api.agent.CitrusAgentConfiguration;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CitrusAgentOptionsTest {

    private static CitrusAgentConfiguration parse(String... args) {
        return new CitrusAgentOptions().apply(args);
    }

    @Test
    void shouldParseHelpWithoutConsumingTheNextOption() {
        CitrusAgentOptions options = new CitrusAgentOptions();
        assertThat(options.parse(new CitrusAgentConfiguration(), new String[] {"-h", "--port", "8181"})
                .configuration().getPort()).isEqualTo(8181);
        assertThat(options.parse(new CitrusAgentConfiguration(), new String[] {"--port", "8181", "--help"}))
                .satisfies(parsed -> {
                    assertThat(parsed.configuration().getPort()).isEqualTo(8181);
                    assertThat(parsed.usage()).isNotNull().contains("Citrus application option usage:");
                });
        assertThat(options.parse(new CitrusAgentConfiguration(), new String[] {"--port", "8181"}).usage()).isNull();
    }

    @Test
    void shouldKeepHelpConfigurationBehaviorForDirectOptionsCallers() {
        CitrusAgentConfiguration configuration = parse("-h", "--port", "8181");
        assertThat(configuration.getPort()).isEqualTo(8181);
        assertThat(configuration.isSkipTests()).isTrue();
        assertThat(configuration.getTimeToLive()).isEqualTo(1000L);
    }
}
