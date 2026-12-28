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
package org.citrusframework.distribution.runner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.citrusframework.distribution.model.WorkUnitSpec;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.json.JsonFactory;

/** Reads the request file without initializing a data-binding mapper in every fresh JVM. Skips unknown fields. */
final class RunRequestReader {
    private static final JsonFactory JSON = new JsonFactory();

    private RunRequestReader() {
    }

    static RunRequest read(Path file) throws IOException {
        try (JsonParser json = JSON.createParser(ObjectReadContext.empty(), Files.readAllBytes(file))) {
            json.nextToken();
            RunRequest request = readRequest(json);
            if (json.nextToken() != null) {
                throw new IOException("Trailing data in request file " + file);
            }
            return request;
        } catch (JacksonException e) {
            throw new IOException("Invalid request file " + file, e);
        }
    }

    private static RunRequest readRequest(JsonParser json) throws IOException {
        String partitionId = null;
        String sessionId = null;
        int attempt = 0;
        String token = null;
        Map<String, String> systemProperties = null;
        List<WorkUnitSpec> workUnits = null;
        String testLogFile = null;
        expect(json, JsonToken.START_OBJECT);
        while (json.nextToken() != JsonToken.END_OBJECT) {
            String field = json.currentName();
            json.nextToken();
            switch (field) {
                case "partitionId" -> partitionId = readText(json);
                case "sessionId" -> sessionId = readText(json);
                case "attempt" -> attempt = json.getIntValue();
                case "token" -> token = readText(json);
                case "systemProperties" -> systemProperties = readMap(json);
                case "workUnits" -> workUnits = readWorkUnits(json);
                case "testLogFile" -> testLogFile = readText(json);
                default -> json.skipChildren();
            }
        }
        if (workUnits == null) {
            // Running nothing would look like success.
            throw new IOException("The request file names no work units");
        }
        return new RunRequest(partitionId, sessionId, attempt, token, systemProperties, workUnits, testLogFile);
    }

    private static List<WorkUnitSpec> readWorkUnits(JsonParser json) throws IOException {
        List<WorkUnitSpec> units = new ArrayList<>();
        expect(json, JsonToken.START_ARRAY);
        while (json.nextToken() != JsonToken.END_ARRAY) {
            units.add(readWorkUnit(json));
        }
        return units;
    }

    private static WorkUnitSpec readWorkUnit(JsonParser json) throws IOException {
        String key = null;
        String className = null;
        String methodName = null;
        String testFactoryShard = null;
        Map<String, String> requiredCapabilities = null;
        long estimatedDurationMs = 0;
        List<String> enclosingClassNames = null;
        boolean isolated = false;
        expect(json, JsonToken.START_OBJECT);
        while (json.nextToken() != JsonToken.END_OBJECT) {
            String field = json.currentName();
            json.nextToken();
            switch (field) {
                case "key" -> key = readText(json);
                case "className" -> className = readText(json);
                case "methodName" -> methodName = readText(json);
                case "testFactoryShard" -> testFactoryShard = readText(json);
                case "requiredCapabilities" -> requiredCapabilities = readMap(json);
                case "estimatedDurationMs" -> estimatedDurationMs = json.getLongValue();
                case "enclosingClassNames" -> enclosingClassNames = readTexts(json);
                case "isolated" -> isolated = json.currentToken() != JsonToken.VALUE_NULL && json.getBooleanValue();
                default -> json.skipChildren();
            }
        }
        return new WorkUnitSpec(key, className, methodName, testFactoryShard, requiredCapabilities, estimatedDurationMs,
                enclosingClassNames, isolated);
    }

    private static Map<String, String> readMap(JsonParser json) throws IOException {
        if (json.currentToken() == JsonToken.VALUE_NULL) {
            return null;
        }
        Map<String, String> values = new LinkedHashMap<>();
        expect(json, JsonToken.START_OBJECT);
        while (json.nextToken() != JsonToken.END_OBJECT) {
            String name = json.currentName();
            json.nextToken();
            values.put(name, readText(json));
        }
        return values;
    }

    private static List<String> readTexts(JsonParser json) throws IOException {
        if (json.currentToken() == JsonToken.VALUE_NULL) {
            return null;
        }
        List<String> values = new ArrayList<>();
        expect(json, JsonToken.START_ARRAY);
        while (json.nextToken() != JsonToken.END_ARRAY) {
            values.add(readText(json));
        }
        return values;
    }

    private static String readText(JsonParser json) throws IOException {
        if (json.currentToken() == JsonToken.VALUE_NULL) {
            return null;
        }
        expect(json, JsonToken.VALUE_STRING);
        return json.getString();
    }

    private static void expect(JsonParser json, JsonToken expected) throws IOException {
        if (json.currentToken() != expected) {
            throw new IOException("Expected " + expected + " but found " + json.currentToken() + " for '"
                    + json.currentName() + "' in the request file");
        }
    }
}
