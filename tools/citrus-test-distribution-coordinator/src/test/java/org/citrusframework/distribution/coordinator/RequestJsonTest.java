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

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.store.JdbcWorkerReservationStore.Configuration;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RequestJsonTest {

    private static final String INVALID =
            "{\"providerId\":\"fake\",\"capabilities\":{},\"settings\":{},\"maxConcurrentWorkers\":0,\"registrationTimeoutMs\":1}";
    private static final String VALID =
            "{\"providerId\":\"fake\",\"capabilities\":{},\"settings\":{},\"maxConcurrentWorkers\":1,\"registrationTimeoutMs\":1}";

    @Test
    void requestBodyReportsTheRecordsOwnValidationMessage() {
        assertThatThrownBy(() -> RequestJson.parse(INVALID, Configuration.class))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("Supply a provider, positive limit and timeout");
    }

    @Test
    void requestBodyKeepsMalformedJsonAsAParseFailure() {
        assertThatThrownBy(() -> RequestJson.parse("{", Configuration.class)).isInstanceOf(JacksonException.class);
    }

    @Test
    void storedColumnsAreNotUnwrapped() {
        assertThatThrownBy(() -> DistributionJson.fromJson(INVALID, Configuration.class))
                .isInstanceOf(JacksonException.class);
        assertThat(DistributionJson.fromJson(VALID, Configuration.class).maxConcurrentWorkers()).isEqualTo(1);
    }
}
