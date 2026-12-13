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

import java.io.StringWriter;

import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.model.WorkerTestEventPayload;

import tools.jackson.core.JsonGenerator;
import tools.jackson.core.ObjectWriteContext;
import tools.jackson.core.json.JsonFactory;

/** Writes the common child messages without initializing a data-binding mapper in every fresh JVM. */
final class ForkEventJson {
    private static final JsonFactory JSON = new JsonFactory();

    private ForkEventJson() {
    }

    static String event(WorkerTestEventPayload event) {
        if (event.failureKind() != null || event.output() != null) {
            return DistributionJson.toJson(event);
        }
        var text = new StringWriter();
        try (var json = JSON.createGenerator(ObjectWriteContext.empty(), text)) {
            json.writeStartObject();
            json.writeStringProperty("partitionId", event.partitionId());
            json.writeStringProperty("sessionId", event.sessionId());
            json.writeNumberProperty("attempt", event.attempt());
            json.writeStringProperty("workUnitKey", event.workUnitKey());
            json.writeStringProperty("className", event.className());
            json.writeStringProperty("testName", event.testName());
            json.writeStringProperty("status", event.status().name());
            json.writeNumberProperty("durationMs", event.durationMs());
            json.writeStringProperty("errorMessage", event.errorMessage());
            json.writeStringProperty("stackTrace", event.stackTrace());
            json.writeName("endpoints");
            if (event.endpoints() == null) {
                json.writeNull();
            } else {
                json.writeStartArray();
                for (String endpoint : event.endpoints()) {
                    json.writeString(endpoint);
                }
                json.writeEndArray();
            }
            json.writeStringProperty("uniqueId", event.uniqueId());
            json.writeEndObject();
        }
        return text.toString();
    }

    static String result(ForkedPartitionMain.ForkedExecutionSummary summary) {
        var text = new StringWriter();
        try (var json = JSON.createGenerator(ObjectWriteContext.empty(), text)) {
            json.writeStartObject();
            json.writeBooleanProperty("success", summary.success());
            json.writeStringProperty("errorMessage", summary.errorMessage());
            json.writeNumberProperty("eventCount", summary.eventCount());
            var timing = summary.timing();
            json.writeName("timing");
            json.writeStartObject();
            nullableNumber(json, "startupMs", timing.startupMs());
            nullableNumber(json, "executionMs", timing.executionMs());
            json.writeNumberProperty("testSumMs", timing.testSumMs());
            nullableNumber(json, "reportingMs", timing.reportingMs());
            json.writeEndObject();
            json.writeEndObject();
        }
        return text.toString();
    }

    private static void nullableNumber(JsonGenerator json, String name, Long value) {
        if (value == null) {
            json.writeNullProperty(name);
        } else {
            json.writeNumberProperty(name, value);
        }
    }
}
