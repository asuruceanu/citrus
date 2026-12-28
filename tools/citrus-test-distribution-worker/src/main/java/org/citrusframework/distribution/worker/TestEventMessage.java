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

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.PartitionAssignPayload;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectReader;

/** A test event as the runner wrote it, with fields that this worker does not know. */
record TestEventMessage(Map<String, Object> fields) {

    private static final ObjectReader READER = DistributionJson.mapper().readerFor(new TypeReference<Map<String, Object>>() {})
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            // A double would change the numbers that the coordinator gets.
            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    /**
     * @throws MissingStatusException if the event has no status
     * @throws IOException if the event belongs to another partition, session or attempt than {@code expected}
     */
    static TestEventMessage parse(String json, PartitionAssignPayload expected) throws IOException {
        Map<String, Object> fields = READER.readValue(json);
        if (fields == null || !expected.partitionId().equals(fields.get("partitionId"))
                || !expected.sessionId().equals(fields.get("sessionId"))
                || !Integer.valueOf(expected.attempt()).equals(fields.get("attempt"))) {
            throw new IOException("Unrelated partition result");
        }
        if (fields.get("status") == null) {
            throw new MissingStatusException();
        }
        return new TestEventMessage(fields);
    }

    TestEventMessage withoutOutput() {
        Map<String, Object> remaining = new LinkedHashMap<>(fields);
        remaining.remove("output");
        return new TestEventMessage(remaining);
    }

    static final class MissingStatusException extends IOException {
        MissingStatusException() {
            super("Partition returned a test event without a status");
        }
    }
}
