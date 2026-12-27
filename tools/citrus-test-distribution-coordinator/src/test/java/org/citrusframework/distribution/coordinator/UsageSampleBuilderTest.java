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

package org.citrusframework.distribution.coordinator;

import java.util.List;
import java.util.Map;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.AgentPoolRecord;
import org.citrusframework.distribution.model.PartitionRecord;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class UsageSampleBuilderTest {
    @Test
    void distinguishesSameCapabilitiesAcrossPoolsAndCountsCurrentAttemptsOnly() {
        var a = new AgentPoolRecord("a", "A", Map.of(), 1, 1, 1, 0, 1L, 1);
        var b = new AgentPoolRecord("b", "B", Map.of(), 2, 1, 1);
        var sample = new UsageSampleBuilder(List.of(a, b));
        sample.addWorker(a, Map.of(), false);
        assertThat(sample.build(1).activeJobs()).isEmpty();
        for (String pool : List.of("a", "b")) {
            var partition = DistributionJson.fromJson("""
                    {"partitionId":"p","sessionId":"s","attempt":2,"state":"PENDING","requiredCapabilities":{}}
                    """, PartitionRecord.class);
            sample.addPartition(partition, pool);
        }
        var result = sample.build(2);
        assertThat(result.activeJobs()).hasSize(2).allMatch(d -> d.pendingPartitions() == 1);
        assertThat(result.activeJobs()).extracting(d -> d.selectedPoolId()).containsExactlyInAnyOrder("a", "b");
        assertThat(result.pools()).extracting(p -> p.eligibleForUnbound()).containsExactly(false, true);
    }
}
