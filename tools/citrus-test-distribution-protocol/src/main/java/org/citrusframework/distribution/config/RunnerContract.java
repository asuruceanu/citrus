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

package org.citrusframework.distribution.config;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The contract between a worker and the test runner that a build sends. Contract 1:
 *
 * <ol>
 *   <li><b>Start.</b> The worker runs {@code java <options> -cp <artifacts, test classpath, libraries>}
 *       {@link #MAIN_CLASS} {@code <request file> <port>} in the partition's working directory.</li>
 *   <li><b>Request file.</b> JSON with the partition, session, attempt, token, system properties, work units and log
 *       file path. The worker copies the work units with all fields, including those it does not know. Only a decimal
 *       number in an unknown field is not exact: the worker reads it as a double, so {@code 1.10} becomes {@code 1.1}.
 *       The runner reads the file with a streaming parser, because loading full JSON mapping would slow every start.
 *       <ul>
 *         <li>{@code workUnits} is required.</li>
 *         <li>A system property with the value null is cleared.</li>
 *         <li>{@code testLogFile} is where the runner writes the tests' output. Null or blank means that it captures
 *             nothing.</li>
 *         <li>The system property {@link DistributionSettings#OUTPUT_CAPTURE_PROPERTY} says which tests' output to
 *             capture.</li>
 *       </ul></li>
 *   <li><b>Messages.</b> The runner connects to the port on the loopback address and sends {@link #HELLO} with the
 *       token. The worker answers with the byte {@link #LAUNCH_ACK}. The runner then sends {@link #EVENT} lines and one
 *       {@link #RESULT} line, each with JSON. A closed socket means stop.</li>
 *   <li><b>Events pass through.</b> The worker reads only the fields it needs to check and batch an event, and forwards
 *       the rest unchanged. A new event field therefore needs no new worker. When the worker sends an event again after a
 *       lost connection, decimal numbers in unknown fields are not exact, as in the work units.</li>
 *   <li><b>Shared files.</b> Several versions on one machine use the lock for {@code @Isolated} tests and the workspace
 *       lease folder, so the format of both belongs to the contract.</li>
 * </ol>
 *
 * <p>The files in {@code src/test/resources/contract-1} of the runner module are the exact field list of the request
 * file, {@link #EVENT} and {@link #RESULT}. The fields named {@code futureField} there stand for any unknown field.</p>
 *
 * <p>Fields may be added under the same number, because both sides ignore what they do not know. Any other change needs
 * a new number: raise {@link #CURRENT} and add it to {@link #SUPPORTED}. Keep the old number there for as long as
 * workers can still start such runners.</p>
 */
public final class RunnerContract {

    /** The contract of the runner that this release sends with a build. */
    public static final int CURRENT = 1;
    /** The contracts whose runners this release's worker can start. */
    public static final Set<Integer> SUPPORTED = Set.of(1);

    /** A worker reports each supported contract as this prefix and the number, with the value {@code true}. */
    public static final String CAPABILITY_PREFIX = "citrus.workspace.runner.v";
    public static final String MAIN_CLASS = "org.citrusframework.distribution.runner.TestRunnerMain";
    public static final String HELLO = "HELLO ";
    public static final String EVENT = "EVENT ";
    public static final String RESULT = "RESULT ";
    public static final int LAUNCH_ACK = 1;
    /** Starts the message for a build whose runner the workers cannot start. */
    public static final String MISMATCH_CODE = "RUNNER_CONTRACT_MISMATCH";

    /** Other parts send these keys, so the length is limited to what fits an int. */
    private static final Pattern CAPABILITY = Pattern.compile(Pattern.quote(CAPABILITY_PREFIX) + "[1-9][0-9]{0,8}");

    private RunnerContract() {
    }

    /** The capability of a worker that supports {@code contract}. */
    public static String capability(int contract) {
        return CAPABILITY_PREFIX + contract;
    }

    public static boolean isCapability(String key) {
        return CAPABILITY.matcher(key).matches();
    }

    /** The contracts that a worker with these capabilities supports. */
    public static SortedSet<Integer> supportedBy(Map<String, String> capabilities) {
        return capabilities.entrySet().stream()
                .filter(capability -> isCapability(capability.getKey()) && "true".equals(capability.getValue()))
                .map(capability -> Integer.valueOf(capability.getKey().substring(CAPABILITY_PREFIX.length())))
                .collect(Collectors.toCollection(TreeSet::new));
    }

    /** Says why no worker can start the build's runner, and which side to upgrade. */
    public static String mismatch(int required, Collection<Integer> supported) {
        var contracts = new TreeSet<>(supported);
        boolean workersAreOlder = contracts.isEmpty() || contracts.last() < required;
        String support = contracts.isEmpty() ? "none"
                : "contract " + contracts.stream().map(String::valueOf).collect(Collectors.joining(", "));
        return MISMATCH_CODE + ": this build's test runner needs contract " + required + ", the workers support " + support
                + ". Upgrade " + (workersAreOlder ? "the workers." : "Test Distribution in the build.");
    }
}
