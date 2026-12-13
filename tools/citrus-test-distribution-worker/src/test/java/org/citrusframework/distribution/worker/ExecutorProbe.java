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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Runs the executor command that {@link HostedPartitionRunner#command} builds with a probe in place of the partition
 * runner, for integration tests against a real Docker engine.
 */
final class ExecutorProbe {

    private ExecutorProbe() {
    }

    /**
     * The product command up to its {@code --entrypoint=java}, then {@code entrypoint}, the image and
     * {@code arguments}; every flag before the entrypoint is kept as the product built it.
     */
    static List<String> replaceRunner(List<String> product, String image, String entrypoint, List<String> arguments) {
        int at = product.indexOf("--entrypoint=java");
        if (at <= 0 || !image.equals(product.get(at + 1))) {
            throw new AssertionError("The command no longer ends with the java entrypoint and the image: " + product);
        }
        List<String> command = new ArrayList<>(product.subList(0, at));
        command.add("--entrypoint=" + entrypoint);
        command.add(image);
        command.addAll(arguments);
        return command;
    }

    /**
     * Runs {@code command} and returns its exit code and combined output. A command still running after
     * {@code timeout} is killed and fails the test with the output it wrote so far.
     */
    static Result run(List<String> command, Duration timeout) throws IOException, InterruptedException {
        Path log = Files.createTempFile("ctd-probe-", ".log");
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile())
                    .start();
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly().waitFor();
                throw new AssertionError("Timed out after " + timeout + ": " + command + "\n" + read(log));
            }
            return new Result(process.exitValue(), read(log));
        } finally {
            Files.deleteIfExists(log);
        }
    }

    private static String read(Path log) throws IOException {
        return new String(Files.readAllBytes(log), StandardCharsets.UTF_8);
    }

    record Result(int exit, String output) {
    }
}
