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

import java.io.PrintStream;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.citrusframework.distribution.config.CommandLineOptions;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.config.LauncherLogging;
import org.citrusframework.distribution.config.LauncherSignals;

/**
 * Command line entry point of the Citrus Test Distribution coordinator.
 */
public final class DistributionCoordinatorMain {

    private static final CommandLineOptions OPTIONS = CommandLineOptions
            .builder("Usage: java -jar citrus-test-distribution-coordinator.jar [options]")
            .value("host", null, "Bind host (default: 0.0.0.0)")
            .value("port", 'p', "HTTP/WebSocket port (default: 8765)")
            .value("jdbc-url", null, "JDBC URL for session/history persistence (default: embedded HSQLDB)")
            .value("cache-dir", null, "Content-addressed blob cache directory")
            .value("max-partition-size", null, "Maximum tests per partition (default: 10)")
            .value("max-retries", null, "Maximum partition requeue retries (default: 1)")
            .value("duration-seconds", null, "Optional bounded run duration in seconds (default: 0, runs until stopped)")
            .flag("help", 'h', "Print this help and exit")
            .build();

    private DistributionCoordinatorMain() {
    }

    /** The failure message followed by its root cause, which usually says what to fix. */
    static String describeFailure(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        if (root == failure || root.getMessage() == null || root.getMessage().equals(failure.getMessage())) {
            return failure.getMessage();
        }
        return failure.getMessage() + ": " + root.getMessage();
    }

    public static void main(String[] args) {
        LauncherLogging.initialize(DistributionCoordinatorMain.class.getClassLoader());
        System.exit(run(args, System.out));
    }

    static int run(String[] args, PrintStream out) {
        CommandLine commandLine;
        try {
            commandLine = parse(args);
        } catch (IllegalArgumentException e) {
            out.println("Invalid Citrus Test Distribution Coordinator options: " + e.getMessage());
            out.print(OPTIONS.usage());
            return 1;
        }

        if (commandLine.help()) {
            out.print(OPTIONS.usage());
            return 0;
        }
        return runCoordinator(commandLine.config(), commandLine.durationSeconds(), out);
    }

    static CommandLine parse(String[] args) {
        CommandLineOptions.Parsed parsed = OPTIONS.parse(List.of(args));
        if (parsed.flag("help")) {
            return new CommandLine(true, 0, null);
        }

        DistributionCoordinatorConfig.Builder builder = DistributionCoordinatorConfig.builder()
                .host(parsed.value("host") != null ? parsed.value("host") : "0.0.0.0")
                .port(parsed.intValue("port", 8765))
                .jdbcUsername(DistributionSettings.getJdbcUser())
                .jdbcPassword(DistributionSettings.getJdbcPassword())
                .defaultMaxPartitionSize(parsed.intValue("max-partition-size", 10))
                .defaultMaxRetries(parsed.intValue("max-retries", 1));

        String jdbcUrl = parsed.value("jdbc-url");
        if (jdbcUrl != null && !jdbcUrl.isBlank()) {
            builder.jdbcUrl(jdbcUrl);
        }
        String cacheDir = parsed.value("cache-dir");
        if (cacheDir != null && !cacheDir.isBlank()) {
            builder.cacheDir(Paths.get(cacheDir));
        }
        return new CommandLine(false, parsed.intValue("duration-seconds", 0), builder.build());
    }

    static int runCoordinator(DistributionCoordinatorConfig config, int durationSeconds, PrintStream out) {
        CountDownLatch stopLatch = new CountDownLatch(1);
        Thread hook = new Thread(stopLatch::countDown, "citrus-dist-coordinator-shutdown");
        Runtime.getRuntime().addShutdownHook(hook);
        // SIGTERM/SIGINT stop the coordinator without starting JVM shutdown, so main exits with the returned code;
        // the hook stays as the fallback for other shutdown paths
        LauncherSignals.onTermination(stopLatch::countDown);

        try (DistributionCoordinatorServer server = new DistributionCoordinatorServer(config)) {
            server.start();
            out.println("Citrus Test Distribution Coordinator listening on " + server.baseUrl() + " (UI: " + server.baseUrl() + "/ui/)");
            if (durationSeconds > 0) {
                stopLatch.await(durationSeconds, TimeUnit.SECONDS);
            } else {
                stopLatch.await();
            }
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (Exception e) {
            out.println("Failed to start Citrus Test Distribution Coordinator: " + describeFailure(e));
            return 1;
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // JVM already shutting down
            }
        }
    }

    record CommandLine(boolean help, int durationSeconds, DistributionCoordinatorConfig config) {
    }
}
