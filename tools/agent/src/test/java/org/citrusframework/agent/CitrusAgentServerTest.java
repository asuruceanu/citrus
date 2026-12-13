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

package org.citrusframework.agent;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.vertx.core.Context;
import io.vertx.core.Vertx;
import org.citrusframework.api.agent.CitrusAgentConfiguration;
import org.citrusframework.exceptions.CitrusRuntimeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CitrusAgentServerTest {

    private static CitrusAgentConfiguration parse(String... args) {
        return new CitrusAgentOptions().apply(args);
    }

    @Test
    void shouldReportOtherInvalidOptionsTheSameWay() {
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        PrintStream err = new PrintStream(errors, true, StandardCharsets.UTF_8);

        assertThat(CitrusAgentServer.parseOptions(new String[] {"--port"}, err)).isEmpty();

        assertThat(errors.toString(StandardCharsets.UTF_8))
                .isEqualTo("Invalid Citrus agent options: Missing parameter value for -P/--port option"
                        + System.lineSeparator());
    }

    @Test
    void shouldReturnParsedOptionsWithoutOperatorError() {
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        PrintStream err = new PrintStream(errors, true, StandardCharsets.UTF_8);

        assertThat(CitrusAgentServer.parseOptions(new String[] {"--port", "8181", "--skipTests", "true"}, err))
                .hasValueSatisfying(options -> assertThat(options.configuration().getPort()).isEqualTo(8181));
        assertThat(errors.toString(StandardCharsets.UTF_8)).isEmpty();
    }

    @Test
    void shouldExitNonZeroWithoutStartingServerOnInvalidOptions() {
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        PrintStream err = new PrintStream(errors, true, StandardCharsets.UTF_8);
        List<Integer> exitCodes = new ArrayList<>();
        AtomicInteger routesCreated = new AtomicInteger();

        CitrusAgentServer.entrypoint(new String[] {"--port"}, List.of(router -> routesCreated.incrementAndGet()),
                System.out, err, exitCodes::add);

        assertThat(exitCodes).containsExactly(CitrusAgentServer.STARTUP_FAILURE_EXIT_CODE);
        assertThat(CitrusAgentServer.STARTUP_FAILURE_EXIT_CODE).isNotZero();
        assertThat(routesCreated).hasValue(0);
        assertThat(errors.toString(StandardCharsets.UTF_8))
                .startsWith("Invalid Citrus agent options: Missing parameter value for -P/--port option")
                .doesNotContain("\tat ")
                .hasLineCount(1);
    }

    @Test
    void shouldPrintHelpWithoutStartingServer() {
        List<String[]> cases = List.of(
                new String[] {"--help", "--port", "0", "--duration", "-1"},
                new String[] {"--port", "0", "--duration", "-1", "-h"});

        for (String[] args : cases) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            ByteArrayOutputStream errors = new ByteArrayOutputStream();
            List<Integer> exitCodes = new ArrayList<>();
            CitrusAgentServer.entrypoint(args, List.of(router -> {
                throw new AssertionError("Help should not start the HTTP application");
            }), new PrintStream(output, true, StandardCharsets.UTF_8),
                    new PrintStream(errors, true, StandardCharsets.UTF_8), exitCodes::add);

            assertThat(output.toString(StandardCharsets.UTF_8)).contains("Citrus application option usage:",
                    "-t or --test", "-P or --port");
            assertThat(errors.toString(StandardCharsets.UTF_8)).isEmpty();
            assertThat(exitCodes).isEmpty();
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_OUT)
    void shouldCompleteAndStayStoppedWhenHttpListenerCannotBind() throws Exception {
        PrintStream originalOutput = System.out;

        try (ServerSocket occupiedPort = new ServerSocket(0, 1, InetAddress.getByName("0.0.0.0"))) {
            CitrusAgentConfiguration configuration = parse("--port", Integer.toString(occupiedPort.getLocalPort()),
                    "--skipTests", "true");
            CitrusAgentServer server = new CitrusAgentServer(configuration);
            try {
                assertThatThrownBy(server::start).isInstanceOf(CitrusRuntimeException.class)
                        .hasMessageContaining("Could not start HTTP listener on port " + occupiedPort.getLocalPort());
                assertThat(server.completed.get(5, TimeUnit.SECONDS)).isTrue();
                assertThat(server.isRunning()).isFalse();
            } finally {
                server.stop();
            }
        } finally {
            System.setOut(originalOutput);
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_OUT)
    void shouldKeepOneListenerAcrossConcurrentStarts() throws Exception {
        PrintStream originalOutput = System.out;
        CitrusAgentConfiguration configuration = parse("--port", "0", "--duration", "-1", "--skipTests", "true");
        AtomicInteger routesCreated = new AtomicInteger();
        CountDownLatch buildingRoutes = new CountDownLatch(1);
        CompletableFuture<Void> allowListen = new CompletableFuture<>();
        CitrusAgentServer server = new CitrusAgentServer(configuration, List.of(router -> {
            routesCreated.incrementAndGet();
            buildingRoutes.countDown();
            allowListen.orTimeout(5, TimeUnit.SECONDS).join();
        }));
        try {
            CompletableFuture<Void> firstStart = CompletableFuture.runAsync(server::start);
            assertThat(buildingRoutes.await(5, TimeUnit.SECONDS)).isTrue();
            CompletableFuture.runAsync(server::start).get(5, TimeUnit.SECONDS);
            allowListen.complete(null);
            firstStart.get(5, TimeUnit.SECONDS);
            server.start();

            assertThat(routesCreated.get()).isEqualTo(1);
            assertThat(server.isRunning()).isTrue();

            server.stop();
            assertThat(server.completed.get(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            allowListen.complete(null);
            server.stop();
            System.setOut(originalOutput);
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_OUT)
    void shouldCompleteOnlyAfterShutdownOnTheHttpEventLoop() throws Exception {
        PrintStream originalOutput = System.out;
        CitrusAgentConfiguration configuration = parse("--port", "0", "--duration", "-1", "--skipTests", "true");
        CompletableFuture<Context> httpContext = new CompletableFuture<>();
        CompletableFuture<Void> allowEventLoopToExit = new CompletableFuture<>();
        CountDownLatch stopReturned = new CountDownLatch(1);
        CitrusAgentServer server = new CitrusAgentServer(configuration,
                List.of(router -> httpContext.complete(Vertx.currentContext())));

        try {
            server.start();
            httpContext.get(5, TimeUnit.SECONDS).runOnContext(ignored -> {
                server.stop();
                stopReturned.countDown();
                allowEventLoopToExit.orTimeout(5, TimeUnit.SECONDS).join();
            });
            assertThat(stopReturned.await(5, TimeUnit.SECONDS)).isTrue();
            server.stop();
            assertThat(server.completed).isNotDone();

            allowEventLoopToExit.complete(null);
            assertThat(server.completed.get(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            allowEventLoopToExit.complete(null);
            server.stop();
            System.setOut(originalOutput);
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_OUT)
    void shouldReportInterruptedStartupWhileHttpSetupIsStillBlocked() throws Exception {
        CountDownLatch configuringRoutes = new CountDownLatch(1);
        CompletableFuture<Void> releaseRoutes = new CompletableFuture<>();
        CompletableFuture<Integer> exitCode = new CompletableFuture<>();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        PrintStream originalOutput = System.out;
        try (PrintStream err = new PrintStream(errors, true, StandardCharsets.UTF_8)) {
            Thread startup = Thread.ofVirtual().start(() -> CitrusAgentServer.entrypoint(
                    new String[] {"--port", "0", "--duration", "-1", "--skipTests", "true"},
                    List.of(router -> {
                        configuringRoutes.countDown();
                        releaseRoutes.orTimeout(10, TimeUnit.SECONDS).join();
                    }), originalOutput, err, exitCode::complete));
            try {
                assertThat(configuringRoutes.await(5, TimeUnit.SECONDS)).isTrue();
                startup.interrupt();

                assertThat(exitCode.get(2, TimeUnit.SECONDS)).isEqualTo(CitrusAgentServer.STARTUP_FAILURE_EXIT_CODE);
                assertThat(errors.toString(StandardCharsets.UTF_8))
                        .contains("Interrupted while starting the Citrus agent HTTP listener");
                assertThat(releaseRoutes).isNotDone();
            } finally {
                releaseRoutes.complete(null);
                assertThat(startup.join(Duration.ofSeconds(5))).isTrue();
            }
        } finally {
            System.setOut(originalOutput);
        }
    }
}
