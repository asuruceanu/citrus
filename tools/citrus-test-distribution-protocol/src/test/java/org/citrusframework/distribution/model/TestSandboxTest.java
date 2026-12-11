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

package org.citrusframework.distribution.model;

import org.citrusframework.distribution.config.DistributionJson;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestSandboxTest {

    @Test
    void defaultsMatchTodaysFlags() {
        assertThat(TestSandbox.DEFAULT).isEqualTo(new TestSandbox("off", "none", 4096, null, 512, 3072));
        assertThat(DistributionJson.fromJson("{}", TestSandbox.class)).isEqualTo(TestSandbox.DEFAULT);
    }

    @Test
    void isolatedDockerForcesOutboundNetwork() {
        assertThat(new TestSandbox("isolated", "none", null, null, null, null).network()).isEqualTo("outbound");
    }

    @Test
    void rejectsValuesOutsideTheirRange() {
        assertThatThrownBy(() -> new TestSandbox("off", "none", 511, null, null, null))
                .hasMessage("testSandbox.memoryMb must be between 512 and 65536");
        assertThatThrownBy(() -> new TestSandbox("off", "none", null, null, 63, null)).hasMessageContaining("pidsLimit");
        assertThatThrownBy(() -> new TestSandbox("host", "none", null, null, null, null)).hasMessageContaining("docker");
        assertThatThrownBy(() -> new TestSandbox("off", "host", null, null, null, null)).hasMessageContaining("network");
    }

    @Test
    void serializesOnlyRecordComponents() {
        assertThat(DistributionJson.toJson(TestSandbox.DEFAULT)).doesNotContain("dockerEnabled");
        assertThat(TestSandbox.DEFAULT.dockerEnabled()).isFalse();
    }
}
