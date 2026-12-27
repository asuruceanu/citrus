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
import tools.jackson.core.JacksonException;

/**
 * Parses HTTP request bodies. A validating record constructor that rejects client input surfaces as
 * the {@link IllegalArgumentException} it threw, not as Jackson's "Cannot construct instance" wrapper,
 * so the routes answer 400 with the record's own message. Stored columns keep using
 * {@link DistributionJson#fromJson}, where a corrupt row is a server fault and stays a
 * {@link JacksonException}.
 */
final class RequestJson {

    private RequestJson() {
    }

    static <T> T parse(String json, Class<T> type) {
        try {
            return DistributionJson.fromJson(json, type);
        } catch (JacksonException e) {
            throw unwrapValidation(e);
        }
    }

    private static JacksonException unwrapValidation(JacksonException error) {
        IllegalArgumentException invalid = null;
        for (Throwable cause = error.getCause(); cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof IllegalArgumentException found) {
                invalid = found;
            }
        }
        if (invalid != null) {
            throw invalid;
        }
        return error;
    }
}
