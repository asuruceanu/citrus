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

import java.io.PrintStream;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.citrusframework.distribution.config.CommandLineOptions;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.config.LauncherLogging;
import org.citrusframework.distribution.config.LauncherSignals;
import org.citrusframework.distribution.config.WorkerCacheCliOptions;

/**
 * Command line entry point of the Citrus Test Distribution worker. Owns the worker lifecycle: stop on
 * Ctrl+C/SIGTERM, on a coordinator drain request or after the bounded duration, and fail on a registration or
 * renewal rejection.
 */
public final class DistributionWorkerMain {

    static final String DEFAULT_COORDINATOR_URL = "http://localhost:8765";

    private static final CommandLineOptions OPTIONS = CommandLineOptions
            .builder("Usage: java -jar citrus-test-distribution-worker.jar [options]")
            .value("coordinator-url", 'u', "Coordinator base URL (default: " + DEFAULT_COORDINATOR_URL + ")")
            .value("worker-id", 'w', "Unique worker identifier")
            .value("auth-token", null, "Shared Bearer authentication token")
            .value("pool", 'p', "Agent pool ID used for worker registration")
            .value("registration-key", 'k', "Registration key used to join the worker pool")
            .value("capabilities", 'C', "Comma-separated capability tags (e.g. docker=true,gpu=true)")
            .value("duration-seconds", null, "Optional bounded run duration in seconds (default: 0, runs until stopped)")
            .flag("help", 'h', "Print this help and exit")
            .build();

    /** The cache options are parsed by {@link WorkerCacheCliOptions}, so their usage lines are rendered here. */
    private static final List<String> CACHE_OPTION_USAGE = List.of(
            "      " + WorkerCacheCliOptions.CACHE_DIR + " <value>  Local file cache directory",
            "      " + WorkerCacheCliOptions.CACHE_CLEANUP_SOURCE + "[=true|false]  Enable (--cache-cleanup) or disable"
                    + " (--no-cache-cleanup) cleanup of the local file cache",
            "      " + WorkerCacheCliOptions.CACHE_FREE_SPACE_BUFFER_SIZE + " <value>  Minimum free space to keep on the"
                    + " cache drive (e.g. 2GiB, 512MiB, or bytes)");

    private DistributionWorkerMain() {
    }

    public static void main(String[] args) {
        LauncherLogging.initialize(DistributionWorkerMain.class.getClassLoader());
        System.exit(run(args, System.out));
    }

    static int run(String[] args, PrintStream out) {
        CommandLine commandLine;
        try {
            commandLine = parse(args);
        } catch (IllegalArgumentException e) {
            out.println("Invalid Citrus Test Distribution Worker options: " + e.getMessage());
            out.print(usage());
            return 1;
        }

        if (commandLine.help()) {
            out.print(usage());
            return 0;
        }
        return runWorker(commandLine.config(), commandLine.durationSeconds(), out);
    }

    /**
     * Parses the command line. The cache options are validated first, even when help is requested.
     *
     * @throws IllegalArgumentException on invalid options or an invalid resulting worker configuration
     */
    static CommandLine parse(String[] args) {
        WorkerCacheCliOptions.Result cache = WorkerCacheCliOptions.parse(List.of(args), OPTIONS.valueOptionTokens());
        CommandLineOptions.Parsed parsed = OPTIONS.parse(cache.remainingArgs());
        if (parsed.flag("help")) {
            return new CommandLine(true, 0, null);
        }

        String coordinatorUrl = parsed.value("coordinator-url");
        String effectiveUrl = coordinatorUrl != null && !coordinatorUrl.isBlank()
                ? coordinatorUrl : DistributionSettings.resolveCoordinatorUrl(DEFAULT_COORDINATOR_URL);
        DistributionWorkerConfig.Builder builder = DistributionWorkerConfig.builder()
                .coordinatorUrl(effectiveUrl)
                .poolId(parsed.value("pool"))
                .registrationKey(parsed.value("registration-key"))
                .addCapabilitiesCsv(parsed.value("capabilities"));
        String workerId = parsed.value("worker-id");
        if (workerId != null && !workerId.isBlank()) {
            builder.workerId(workerId);
        }
        String authToken = parsed.value("auth-token");
        if (authToken != null && !authToken.isBlank()) {
            builder.authToken(authToken);
        }
        if (cache.cacheDir() != null && !cache.cacheDir().isBlank()) {
            builder.cacheDir(Paths.get(cache.cacheDir()));
        }
        if (cache.cacheCleanup() != null) {
            builder.cacheCleanup(cache.cacheCleanup());
        }
        if (cache.cacheFreeSpaceBufferBytes() != null) {
            builder.cacheFreeSpaceBufferBytes(cache.cacheFreeSpaceBufferBytes());
        }

        return new CommandLine(false, parsed.intValue("duration-seconds", 0), builder.build());
    }

    static int runWorker(DistributionWorkerConfig config, int durationSeconds, PrintStream out) {
        CountDownLatch stopLatch = new CountDownLatch(1);
        CountDownLatch closedLatch = new CountDownLatch(1);
        Thread hook = shutdownHook(stopLatch, closedLatch, config.drainTimeout().toMillis());
        Runtime.getRuntime().addShutdownHook(hook);
        // SIGTERM/SIGINT stop the worker without starting JVM shutdown, so main exits with the returned code;
        // the hook stays as the fallback for other shutdown paths
        LauncherSignals.onTermination(stopLatch::countDown);

        try (DistributionWorkerClient client = new DistributionWorkerClient(config)) {
            client.onRejection(stopLatch::countDown);
            client.onDrainRequested(stopLatch::countDown);
            client.start();
            out.println("Citrus Test Distribution Worker " + config.workerId() + " connected to " + config.coordinatorUrl());
            if (durationSeconds > 0) {
                stopLatch.await(durationSeconds, TimeUnit.SECONDS);
            } else {
                stopLatch.await();
            }
            var rejection = client.rejectionReason();
            if (rejection.isPresent()) {
                var reason = rejection.get();
                String message = "Worker registration rejected (" + reason.code() + "): " + reason.message();
                String key = config.registrationKey();
                out.println(key == null || key.isEmpty() ? message : message.replace(key, "[redacted]"));
                return 1;
            }
            client.drain(config.effectiveDrainWait().toMillis(), TimeUnit.MILLISECONDS);
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (Exception e) {
            out.println("Failed to run Citrus Test Distribution Worker: " + e.getMessage());
            return 1;
        } finally {
            // The client (and with it the cache lock) is closed by now; let a pending shutdown hook finish.
            closedLatch.countDown();
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // JVM already shutting down
            }
        }
    }

    /**
     * Shutdown hook that asks the running worker to stop and then holds JVM exit until the worker client has been
     * closed (releasing the cache lock) or the timeout elapses.
     */
    static Thread shutdownHook(CountDownLatch stopLatch, CountDownLatch closedLatch, long timeoutMillis) {
        return new Thread(() -> {
            stopLatch.countDown();
            try {
                closedLatch.await(timeoutMillis, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "citrus-dist-worker-shutdown");
    }

    private static String usage() {
        StringBuilder usage = new StringBuilder(OPTIONS.usage());
        CACHE_OPTION_USAGE.forEach(line -> usage.append(line).append(System.lineSeparator()));
        return usage.toString();
    }

    record CommandLine(boolean help, int durationSeconds, DistributionWorkerConfig config) {
    }
}
