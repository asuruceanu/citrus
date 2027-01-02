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

package org.citrusframework.agent.listener;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import org.citrusframework.CitrusContext;
import org.citrusframework.TestAction;
import org.citrusframework.actions.AbstractTestAction;
import org.citrusframework.actions.CreateVariablesAction;
import org.citrusframework.actions.EchoAction;
import org.citrusframework.agent.util.JsonSupport;
import org.citrusframework.base.DefaultTestCase;
import org.citrusframework.base.report.TestFlowReporter;
import org.citrusframework.container.Iterate;
import org.citrusframework.context.TestContext;
import org.citrusframework.context.TestContextFactory;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

public class AgentTestListenerTest {

    @Test
    public void forwardsFlowReportCallbacks() {
        AgentTestListener listener = new AgentTestListener();
        TestContext context = CitrusContext.create().createTestContext();
        context.getTestListeners().addTestListener(listener);
        context.getTestActionListeners().addTestActionListener(listener);

        DefaultTestCase test = new DefaultTestCase();
        test.setName("agent-flow");
        test.addTestAction(step("run"));
        test.addTestAction(new TestAction() {
            @Override
            public void execute(TestContext context) {
            }

            @Override
            public boolean isDisabled(TestContext context) {
                return true;
            }

            @Override
            public String getName() {
                return "off";
            }
        });

        test.execute(context);
        test.finish(context);

        JsonNode report = JsonSupport.json().readTree(listener.getJsonReport());
        JsonNode actions = report.get(0).get("actions");
        Assertions.assertEquals(2, actions.size());
        Assertions.assertEquals("SUCCESS", actions.get(0).get("status").stringValue());
        Assertions.assertTrue(actions.get(0).get("startTime").isString());
        Assertions.assertTrue(actions.get(0).get("duration").isNumber());
        Assertions.assertEquals("SKIP", actions.get(1).get("status").stringValue());
        Assertions.assertFalse(actions.get(1).has("startTime"));
        Assertions.assertFalse(actions.get(1).has("duration"));
    }

    @Test
    public void reportsVariablesAndMasksSecrets() {
        AgentTestListener listener = new AgentTestListener();

        JsonNode actions = run(listener, newContext(listener),
                new CreateVariablesAction.Builder().variable("orderId", "42").variable("password", "topsecret1").build(),
                echo("value topsecret1"));

        Assertions.assertEquals(List.of("variables.orderId=42", "variables.password=****"), details(actions.get(0)));
        Assertions.assertEquals(List.of("message=value ****"), details(actions.get(1)));
        Assertions.assertFalse(listener.getJsonReport().contains("topsecret1"));
        Assertions.assertFalse(listener.getYamlReport().contains("topsecret1"));
    }

    @Test
    public void reportsIndexOfIteration() {
        AgentTestListener listener = new AgentTestListener();

        JsonNode actions = run(listener, newContext(listener), new Iterate.Builder()
                .condition((index, context) -> index <= 2)
                .actions(step("run"))
                .build());

        JsonNode iterations = actions.get(0).get("iterations");
        Assertions.assertEquals(2, iterations.size());
        Assertions.assertEquals(List.of("variables.i=1"), details(iterations.get(0)));
        Assertions.assertEquals(List.of("variables.i=2"), details(iterations.get(1)));
    }

    @Test
    public void masksVariableThatExistsBeforeTest() {
        AgentTestListener listener = new AgentTestListener();
        TestContext context = newContext(listener);
        context.setVariable("password", "topsecret1");

        JsonNode actions = run(listener, context, echo("value topsecret1"));

        Assertions.assertEquals(List.of("message=value ****"), details(actions.get(0)));
    }

    @Test
    public void masksWithLogModifierOfContext() {
        AgentTestListener listener = new AgentTestListener();
        TestContext context = newContext(listener);
        context.setLogModifier(statement -> statement.replace("joe", "<user>"));

        JsonNode actions = run(listener, context, echo("Hello joe"));

        Assertions.assertEquals(List.of("message=Hello <user>"), details(actions.get(0)));
    }

    @Test
    public void logsTestStartOnce() {
        AgentTestListener listener = new AgentTestListener();

        run(listener, newContext(listener), step("run"));

        Assertions.assertEquals(1, listener.getLogs().lines().filter(line -> line.contains("TEST START: agent-flow")).count());
    }

    @Test
    public void masksVariableThatActionMarks() {
        AgentTestListener listener = new AgentTestListener();

        assertMasksMarkedVariable(listener, newContext(listener));
    }

    /** The agent adds its listener to a Citrus instance that already has the default flow reporter. */
    @Test
    public void masksVariableThatActionMarksNextToDefaultReporter() {
        AgentTestListener listener = new AgentTestListener();
        TestFlowReporter reporter = new TestFlowReporter();
        TestContext context = TestContextFactory.newInstance().getObject();
        context.getTestListeners().addTestListener(reporter);
        context.getTestActionListeners().addTestActionListener(reporter);
        register(listener, context);

        assertMasksMarkedVariable(listener, context);
        Assertions.assertFalse(reporter.getJsonReport().contains("cookie-1"));
    }

    /** Fails when the flow reporter handles a new callback that the agent does not pass on. */
    @Test
    public void overridesAllCallbacksOfFlowReporter() {
        List<String> missing = Arrays.stream(TestFlowReporter.class.getDeclaredMethods())
                .filter(method -> method.getName().startsWith("on") && !method.isSynthetic())
                .filter(method -> Stream.of(AgentTestListener.class.getDeclaredMethods())
                        .noneMatch(candidate -> isSameCallback(candidate, method)))
                .map(Method::toString)
                .toList();

        Assertions.assertEquals(List.of(), missing);
    }

    /** An action can know that a value is a secret, although the name of the variable does not tell. */
    private static void assertMasksMarkedVariable(AgentTestListener listener, TestContext context) {
        JsonNode actions = run(listener, context, new AbstractTestAction() {
            @Override
            public void doExecute(TestContext context) {
                context.setVariable("session", "cookie-1");
                reportDetails().maskVariable("session");
            }
        }, echo("Session cookie-1"));

        Assertions.assertEquals(List.of("variables.session=****"), details(actions.get(0)));
        Assertions.assertEquals(List.of("message=Session ****"), details(actions.get(1)));
    }

    private static boolean isSameCallback(Method candidate, Method method) {
        return candidate.getName().equals(method.getName())
                && Arrays.equals(candidate.getParameterTypes(), method.getParameterTypes());
    }

    /** Creates a context that has no other reporter than the given listener. */
    private static TestContext newContext(AgentTestListener listener) {
        TestContext context = TestContextFactory.newInstance().getObject();
        register(listener, context);
        return context;
    }

    private static void register(AgentTestListener listener, TestContext context) {
        context.getTestListeners().addTestListener(listener);
        context.getTestActionListeners().addTestActionListener(listener);
    }

    private static JsonNode run(AgentTestListener listener, TestContext context, TestAction... actions) {
        DefaultTestCase test = new DefaultTestCase();
        test.setName("agent-flow");
        for (TestAction action : actions) {
            test.addTestAction(action);
        }
        test.execute(context);
        test.finish(context);
        return JsonSupport.json().readTree(listener.getJsonReport()).get(0).get("actions");
    }

    private static List<String> details(JsonNode step) {
        return StreamSupport.stream(step.path("details").spliterator(), false)
                .map(detail -> detail.get("name").stringValue() + "=" + detail.get("value").stringValue())
                .toList();
    }

    private static TestAction echo(String message) {
        return new EchoAction.Builder().message(message).build();
    }

    private static TestAction step(String name) {
        return new TestAction() {
            @Override
            public void execute(TestContext context) {
            }

            @Override
            public String getName() {
                return name;
            }
        };
    }
}
