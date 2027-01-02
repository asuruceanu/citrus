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

package org.citrusframework.base.report;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.citrusframework.TestAction;
import org.citrusframework.TestIdentity;
import org.citrusframework.TestResource;
import org.citrusframework.TestResourceAware;
import org.citrusframework.TestSourceLocation;
import org.citrusframework.actions.AbstractTestAction;
import org.citrusframework.actions.EchoAction;
import org.citrusframework.actions.ReceiveMessageAction;
import org.citrusframework.actions.SendMessageAction;
import org.citrusframework.container.Iterate;
import org.citrusframework.container.SequenceAfterTest;
import org.citrusframework.container.SequenceBeforeTest;
import org.citrusframework.context.TestContext;
import org.citrusframework.message.DefaultMessage;
import org.citrusframework.report.TestResults;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The flow report and its JSON schema have to match, because tools outside of Citrus read the report.
 * <p>
 * When a test fails after a change of the report, add a new property to the schema. Removing or renaming a property, or
 * changing its type, unit or meaning, breaks these tools: keep the old property or raise the format version.
 */
class TestFlowReportSchemaTest {

    private static final String SCHEMA = "/org/citrusframework/schema/report/citrus-flow-report.json";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final JsonNode schema = readSchema();

    @Test
    void shouldMatchSchema() {
        JsonNode report = json(everyProperty());

        assertThat(validate(report)).isEmpty();

        Set<String> declared = new TreeSet<>();
        collectDeclared(schema, "report", new HashSet<>(), declared);
        Set<String> written = new TreeSet<>();
        collectWritten(report, schema, "report", written);

        assertThat(written)
                .as("Properties in the report compared with those in %s", SCHEMA)
                .containsExactlyInAnyOrderElementsOf(declared);
    }

    @Test
    void shouldMatchSchemaWithFewProperties() {
        assertThat(validate(json(new FlowReportFixture("emptyTest").execute()))).isEmpty();
        assertThat(validate(MAPPER.readTree(new TestFlowReporter.ReportEntry("startedTest").toJson()))).isEmpty();
    }

    @Test
    void shouldStartWithFormatVersion() {
        FlowReportFixture fixture = new FlowReportFixture("versionTest").execute();

        for (Map<String, Object> report : List.of(fixture.json(), fixture.yaml())) {
            assertThat(report.keySet()).first().isEqualTo("formatVersion");
            assertThat(report).containsEntry("formatVersion", 1);
        }
    }

    /** Runs a failing test whose report has every property of the format. */
    private static FlowReportFixture everyProperty() {
        FlowReportFixture fixture = new FlowReportFixture("everyPropertyTest",
                new StartResource(TestResource.Kind.INTEGRATION),
                new StartResource(TestResource.Kind.CONTAINER),
                Iterate.Builder.iterate().condition("i lt 2").index("i").actions(echo("iteration")).build(),
                new SendMessageAction.Builder()
                        .endpoint("direct:orders")
                        .message(new DefaultMessage("sent").addHeaderData("<trace/>"))
                        .build(),
                new ReceiveMessageAction.Builder()
                        .endpoint("direct:orders")
                        .message(new DefaultMessage("expected"))
                        .build());

        // the failed action tells the source location of the failure
        ((AbstractTestAction) fixture.test.getActions().get(4)).setSourceLocation(new TestSourceLocation("OrderIT.java", 42, 9));

        fixture.test.setTestIdentity(TestIdentity.builder("junit-jupiter")
                .className("org.sample.OrderIT")
                .methodName("createOrder")
                .displayName("Create order")
                .uniqueId("[engine:junit-jupiter]/[class:org.sample.OrderIT]/[method:createOrder()]")
                .build());
        fixture.test.setParameters(new String[] {"region"}, new Object[] {"EU"});
        fixture.test.addFinalAction(() -> echo("finally"));
        fixture.context.setBeforeTest(List.of(new SequenceBeforeTest.Builder().actions(echo("before")).build()));
        fixture.context.setAfterTest(List.of(new SequenceAfterTest.Builder().actions(echo("after")).build()));

        fixture.execute();

        // completes the report with the duration of the failed test and the output files of the resources
        TestResults results = new TestResults();
        results.addResult(fixture.test.getTestResult());
        fixture.reporter.generate(results);
        return fixture;
    }

    private static EchoAction echo(String message) {
        return new EchoAction.Builder().message(message).build();
    }

    private static JsonNode json(FlowReportFixture fixture) {
        return MAPPER.readTree(fixture.entry().toJson());
    }

    private static JsonNode readSchema() {
        try (InputStream content = TestFlowReporter.class.getResourceAsStream(SCHEMA)) {
            return MAPPER.readTree(content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private List<String> validate(JsonNode report) {
        Schema validator = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_7).getSchema(schema);
        return validator.validate(report).stream()
                .map(error -> error.getInstanceLocation() + " " + error.getMessage())
                .toList();
    }

    /** Collects the properties in the schema. Those of a definition are named after the definition, for example {@code action.name}. */
    private void collectDeclared(JsonNode reference, String location, Set<String> visited, Set<String> properties) {
        String owner = owner(reference, location);
        if (!visited.add(owner)) {
            return;
        }

        JsonNode node = resolve(reference);
        if (node.has("items")) {
            collectDeclared(node.get("items"), owner + "[]", visited, properties);
        }
        node.path("properties").properties().forEach(property -> {
            String name = owner + "." + property.getKey();
            properties.add(name);
            collectDeclared(property.getValue(), name, visited, properties);
        });
    }

    /** Collects the properties in the report, named in the same way as those in the schema. */
    private void collectWritten(JsonNode value, JsonNode reference, String location, Set<String> properties) {
        String owner = owner(reference, location);
        JsonNode node = resolve(reference);
        if (value.isArray()) {
            value.forEach(item -> collectWritten(item, node.path("items"), owner + "[]", properties));
        } else if (value.isObject()) {
            value.properties().forEach(property -> {
                String name = owner + "." + property.getKey();
                properties.add(name);
                collectWritten(property.getValue(), node.path("properties").path(property.getKey()), name, properties);
            });
        }
    }

    private static String owner(JsonNode reference, String location) {
        return reference.has("$ref") ? reference.get("$ref").asString().replace("#/definitions/", "") : location;
    }

    private JsonNode resolve(JsonNode reference) {
        return reference.has("$ref") ? schema.at(reference.get("$ref").asString().substring(1)) : reference;
    }

    private record StartResource(TestResource.Kind kind) implements TestAction, TestResourceAware {

        @Override
        public void execute(TestContext context) {
            // the resource only has to be in the report
        }

        @Override
        public List<TestResource> getTestResources() {
            return List.of(new TestResource() {
                @Override
                public Kind getKind() {
                    return kind;
                }

                @Override
                public String getName() {
                    return "order-route";
                }

                @Override
                public String getId() {
                    return "32885";
                }

                @Override
                public String getStatus() {
                    return "exited with code 1";
                }

                @Override
                public String getError() {
                    return "Unknown component: orders";
                }

                @Override
                public String getOutputTail(int lines) {
                    return "Caused by: Unknown component: orders";
                }

                @Override
                public String getOutput() {
                    return getOutputTail(1);
                }
            });
        }
    }
}
