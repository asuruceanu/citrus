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

class ProvisioningAuditRoutesIT extends AccountHttpFixture {
    @Test
    void onlyAdministratorsCanReadOperations() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            var admin = adminHeaders(server);
            String path = "/api/v1/provisioning/audit";
            assertThat(browser("GET", path, "", "").statusCode()).isEqualTo(401);
            var response = browser("GET", path, admin[0], "");
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("[]");
        }
    }
}
