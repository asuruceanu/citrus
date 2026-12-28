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

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * The protocols spoken with the coordinator: one number for build hosts, one for workers. Both sides of a connection
 * must use the same number.
 *
 * <p>Raise {@link #CURRENT} with every change that an older build or coordinator cannot work with, and {@link #WORKER}
 * with every change that an older worker or coordinator cannot work with. What a worker and the build's test runner
 * agree on has its own number, see {@link RunnerContract}.</p>
 */
public final class ProtocolVersion {

    /** Between a build and the coordinator. */
    public static final int CURRENT = 3;
    /** Between a worker and the coordinator. It starts at 3, because older workers send 2 and must be refused. */
    public static final int WORKER = 3;

    /** HTTP header carrying the protocol number of the sender. */
    public static final String PROTOCOL_HEADER = "X-CTD-Protocol";
    /** HTTP header carrying the release version of the sender, used in messages only. */
    public static final String VERSION_HEADER = "X-CTD-Version";
    /** Rejection code for a part whose protocol number differs. */
    public static final String MISMATCH_CODE = "PROTOCOL_MISMATCH";

    private static final int MAX_VERSION_LENGTH = 64;
    private static final String RELEASE_VERSION = resolveReleaseVersion();

    private ProtocolVersion() {
    }

    /** The release version of this installation, or {@code dev} when the build recorded none. */
    public static String releaseVersion() {
        return RELEASE_VERSION;
    }

    /** Whether {@code protocol}, as received from a build or by a build, is the number of this installation. */
    public static boolean matches(Object protocol) {
        return matches(CURRENT, protocol);
    }

    /** Whether {@code protocol}, as received from a worker or by a worker, is the number of this installation. */
    public static boolean matchesWorker(Object protocol) {
        return matches(WORKER, protocol);
    }

    private static boolean matches(int expected, Object protocol) {
        return protocol != null && Integer.toString(expected).equals(protocol.toString());
    }

    /**
     * Says why the coordinator and a {@code peer} ({@code worker} or {@code build}) cannot work together.
     * A missing or unreadable number belongs to a part from before the numbers, so to the older one.
     */
    public static String mismatch(String coordinatorProtocol, String coordinatorVersion, String peer,
                                  String peerProtocol, String peerVersion) {
        String older = number(coordinatorProtocol) < number(peerProtocol) ? "coordinator" : peer;
        return "Protocol mismatch: the coordinator uses " + describe(coordinatorProtocol, coordinatorVersion)
                + ", this " + peer + " uses " + describe(peerProtocol, peerVersion) + ". Upgrade the " + older + ".";
    }

    private static int number(String protocol) {
        try {
            return protocol == null ? 0 : Integer.parseInt(protocol);
        } catch (NumberFormatException unreadable) {
            return 0;
        }
    }

    private static String describe(String protocol, String version) {
        String number = number(protocol) > 0 ? "protocol " + number(protocol) : "no protocol number";
        return version == null || version.isBlank() ? number : number + " (version " + printable(version) + ")";
    }

    /** The other part chose this text, so it must not add lines or control codes to a log, nor fill it. */
    private static String printable(String version) {
        String shown = version.length() > MAX_VERSION_LENGTH ? version.substring(0, MAX_VERSION_LENGTH) : version;
        return shown.replaceAll("[^ -~]", " ");
    }

    private static String resolveReleaseVersion() {
        String implementationVersion = ProtocolVersion.class.getPackage().getImplementationVersion();
        if (implementationVersion != null && !implementationVersion.isBlank()) {
            return implementationVersion;
        }
        try (InputStream resource = ProtocolVersion.class.getResourceAsStream(
                "/META-INF/maven/org.citrusframework/citrus-test-distribution-protocol/pom.properties")) {
            if (resource != null) {
                Properties properties = new Properties();
                properties.load(resource);
                String mavenVersion = properties.getProperty("version");
                if (mavenVersion != null && !mavenVersion.isBlank()) {
                    return mavenVersion;
                }
            }
        } catch (IOException ignored) {
            // Development builds may have no readable Maven metadata.
        }
        return "dev";
    }
}
