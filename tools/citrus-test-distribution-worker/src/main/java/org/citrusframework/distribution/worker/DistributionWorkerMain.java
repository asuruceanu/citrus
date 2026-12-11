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
import java.io.PrintStream;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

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

    static final String DEFAULT_COORDINATOR_URL = "https://localhost:8765";

    static final String OVERFLOW_SLOT = "citrus.test.distribution.worker.overflowSlot";
    static final String PARENT_PIPE = "citrus.test.distribution.worker.parentPipe";

    /** Exit status of a hosted worker whose test Docker was lost. */
    static final int SANDBOX_LOST = 3;

    private static final CommandLineOptions OPTIONS = CommandLineOptions
            .builder("Usage: java -jar citrus-test-distribution-worker.jar [options]")
            .value("coordinator-url", 'u', "Coordinator base URL (default: " + DEFAULT_COORDINATOR_URL + ")")
            .value("worker-id", 'w', "Unique worker identifier")
            .value("registration-key-id", null, "ID of the pool registration key")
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
                .registrationKeyId(parsed.value("registration-key-id"))
                .registrationKey(parsed.value("registration-key"))
                .addCapabilitiesCsv(parsed.value("capabilities"));
        String workerId = parsed.value("worker-id");
        if (workerId != null && !workerId.isBlank()) {
            builder.workerId(workerId);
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
        return runWorker(config, durationSeconds, out, DistributionWorkerClient::new);
    }

    /**
     * Runs the worker until it is stopped. Returns 0 after a regular stop, 1 on a failure or a rejected registration
     * and {@value #SANDBOX_LOST} when a hosted worker lost its test Docker.
     */
    static int runWorker(DistributionWorkerConfig config, int durationSeconds, PrintStream out,
                         Function<DistributionWorkerConfig, DistributionWorkerClient> clients) {
        var stopped = new CompletableFuture<Void>();
        Runnable stop = () -> stopped.complete(null);
        CountDownLatch closedLatch = new CountDownLatch(1);
        Thread hook = shutdownHook(stop, closedLatch, config.drainTimeout().toMillis());
        Runtime.getRuntime().addShutdownHook(hook);
        // SIGTERM/SIGINT stop the worker without starting JVM shutdown, so main exits with the returned code;
        // the hook stays as the fallback for other shutdown paths
        LauncherSignals.onTermination(stop);
        if (Boolean.getBoolean(PARENT_PIPE)) {
            // The parent closes this private pipe on drain. Its unexpected exit also closes the pipe.
            Thread.startVirtualThread(() -> {
                try {
                    System.in.read();
                } catch (IOException ignored) {
                    // A broken parent pipe also means this slot should drain.
                } finally {
                    stop.run();
                }
            });
        }
        Process overflow = null;

        try (DistributionWorkerClient client = clients.apply(config)) {
            client.onRejection(stop);
            client.onDrainRequested(stop);
            client.onSandboxLost(stop);
            client.start();
            out.println("Citrus Test Distribution Worker " + config.workerId() + " connected to " + config.coordinatorUrl());
            if (durationSeconds > 0) {
                stopped.completeOnTimeout(null, durationSeconds, TimeUnit.SECONDS);
            }
            if (config.hosted() == null && !Boolean.getBoolean(OVERFLOW_SLOT)) {
                var policy = client.firstRegistrationSlotCount();
                CompletableFuture.anyOf(stopped, policy).get();
                if (!stopped.isDone() && slotCount(policy.get(), System.getenv("CITRUS_DIST_WORKER_MAX_SLOTS")) == 2) {
                    overflow = IndependentOverflowSlot.start(config);
                    overflow.onExit().thenRun(stop);
                }
            }
            stopped.get();
            if (overflow != null) {
                overflow.getOutputStream().close();
            }
            if (client.sandboxLost()) {
                // Closing the client ends the connection, so the coordinator retries the partition elsewhere.
                out.println("Test Docker unavailable; worker " + config.workerId() + " stops so that its partition "
                        + "is retried elsewhere");
                return SANDBOX_LOST;
            }
            var rejection = client.rejectionReason();
            if (rejection.isPresent()) {
                var reason = rejection.get();
                String message = "Worker registration rejected (" + reason.code() + "): " + reason.message();
                String key = config.registrationKey();
                out.println(key == null || key.isEmpty() ? message : message.replace(key, "[redacted]"));
            } else {
                client.drain(config.effectiveDrainWait().toMillis(), TimeUnit.MILLISECONDS);
            }
            if (overflow != null) {
                if (!overflow.waitFor(config.drainTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
                    out.println("Overflow slot timed out while draining");
                    return 1;
                }
                if (overflow.exitValue() != 0) return overflow.exitValue();
            }
            return rejection.isPresent() ? 1 : 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (Exception e) {
            out.println("Failed to run Citrus Test Distribution Worker: " + e.getMessage());
            return 1;
        } finally {
            if (overflow != null && overflow.isAlive()) {
                overflow.destroyForcibly().onExit().join();
            }
            // The client (and with it the cache lock) is closed by now; let a pending shutdown hook finish.
            closedLatch.countDown();
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // JVM already shutting down
            }
        }
    }

    static int slotCount(Object advertised, String fallback) {
        if (advertised != null) {
            if (advertised instanceof Integer count && (count == 1 || count == 2)) return count;
            throw new IllegalArgumentException("Coordinator supplied an invalid maxSlotsPerWorker");
        }
        if (fallback == null || fallback.isEmpty() || fallback.equals("1")) return 1;
        if (fallback.equals("2")) return 2;
        throw new IllegalArgumentException("CITRUS_DIST_WORKER_MAX_SLOTS must be 1 or 2");
    }

    /**
     * Shutdown hook that asks the running worker to stop and then holds JVM exit until the worker client has been
     * closed (releasing the cache lock) or the timeout elapses.
     */
    static Thread shutdownHook(Runnable stop, CountDownLatch closedLatch, long timeoutMillis) {
        return new Thread(() -> {
            stop.run();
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
