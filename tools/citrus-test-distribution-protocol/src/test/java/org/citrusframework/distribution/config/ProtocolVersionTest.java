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

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ProtocolVersionTest {

    @Test
    void mismatchNamesBothSidesAndTheOneToUpgrade() {
        assertThat(ProtocolVersion.mismatch("2", "5.4.0", "worker", "1", "5.3.0"))
                .contains("coordinator uses protocol 2 (version 5.4.0)")
                .contains("worker uses protocol 1 (version 5.3.0)")
                .endsWith("Upgrade the worker.");
        assertThat(ProtocolVersion.mismatch("1", "5.3.0", "build", "2", "5.4.0")).endsWith("Upgrade the coordinator.");
    }

    @Test
    void missingOrUnreadableNumberCountsAsTheOlderSide() {
        assertThat(ProtocolVersion.mismatch("1", "5.3.0", "worker", null, null))
                .contains("worker uses no protocol number")
                .endsWith("Upgrade the worker.");
        assertThat(ProtocolVersion.mismatch(null, null, "build", "1", "5.3.0"))
                .contains("coordinator uses no protocol number")
                .endsWith("Upgrade the coordinator.");
        assertThat(ProtocolVersion.mismatch("1", "5.3.0", "build", "abc", null)).endsWith("Upgrade the build.");
    }

    @Test
    void mismatchKeepsAPeersVersionOnOneShortLine() {
        String message = ProtocolVersion.mismatch("1", "5.3.0", "worker", "2",
                "5.4.0\r\n2026-01-01 INFO forged\u2028\u001b[31m" + "x".repeat(10_000));

        assertThat(message).contains("(version 5.4.0  2026-01-01 INFO forged").hasSizeLessThan(250);
        assertThat(message.chars()).allMatch(c -> c >= ' ' && c <= '~');
    }

    @Test
    void workersAreComparedWithTheirOwnNumber() {
        assertThat(ProtocolVersion.matchesWorker(ProtocolVersion.WORKER)).isTrue();
        assertThat(ProtocolVersion.matchesWorker(Integer.toString(ProtocolVersion.WORKER))).isTrue();
        assertThat(ProtocolVersion.matchesWorker(2)).as("workers from before the separate number").isFalse();
        assertThat(ProtocolVersion.matchesWorker(null)).isFalse();
    }

    @Test
    void releaseVersionIsNeverBlank() {
        assertThat(ProtocolVersion.releaseVersion()).isNotBlank();
    }
}
