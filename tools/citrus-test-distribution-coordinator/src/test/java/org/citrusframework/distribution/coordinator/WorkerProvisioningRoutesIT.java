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

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WorkerProvisioningRoutesIT extends AccountHttpFixture {
    @Test
    void missingProviderLeavesNoPartiallyConfiguredPool() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            var admin = adminHeaders(server);
            var response = browser("POST", "/api/v1/agent-pools", admin[0], """
                    {"displayName":"Unusable","provisioning":{"providerId":"missing","runnerProfile":"small",
                      "settings":{},"maxConcurrentWorkers":1}}
                    """, "Content-Type", "application/json", "X-CSRF-Token", admin[1]);
            assertThat(response.statusCode()).isGreaterThanOrEqualTo(400);
            assertThat(browser("GET", "/api/v1/agent-pools", admin[0], "").body()).doesNotContain("Unusable");
        }
    }
}
