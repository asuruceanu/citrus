/*
 * Copyright the original author or authors.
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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;

import org.citrusframework.distribution.model.ResultJournal;
import org.citrusframework.distribution.model.WorkerWsMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class WorkerResultOutboxTest {

    @TempDir
    Path cache;

    @Test
    void shouldReplayUnacknowledgedResultsAndCompletionInOrderFromDisk() {
        var first = new ResultJournal(cache);
        var result = first.persist(WorkerWsMessage.TEST_EVENT, Map.of("partitionId", "partition"));
        var completion = first.persist(WorkerWsMessage.PARTITION_COMPLETED, Map.of("partitionId", "partition"));
        var restarted = new ResultJournal(cache);
        var replayed = new ArrayList<WorkerWsMessage>();
        restarted.replay(replayed::add);
        assertThat(replayed).containsExactly(result, completion);
        restarted.acknowledge((String) result.payload().get(WorkerWsMessage.DELIVERY_ID));
        replayed.clear();
        new ResultJournal(cache).replay(replayed::add);
        assertThat(replayed).containsExactly(completion);
    }

    private static Map<String, Object> batch() {
        return Map.of("events", java.util.List.of(
                Map.of("partitionId", "partition", "name", "a"),
                Map.of("partitionId", "partition", "name", "b"),
                Map.of("partitionId", "partition", "name", "c")));
    }

    @Test
    void shouldReplayBatchesUnchangedToABatchCapableCoordinator() {
        var journal = new ResultJournal(cache);
        var batch = journal.persist(WorkerWsMessage.TEST_EVENTS, batch());
        var completion = journal.persist(WorkerWsMessage.PARTITION_COMPLETED, Map.of("partitionId", "partition"));
        var replayed = new ArrayList<WorkerWsMessage>();
        journal.replay(replayed::add, true);
        assertThat(replayed).containsExactly(batch, completion);
    }

    @Test
    void shouldSplitBatchesIntoAcknowledgeableSingleEventsForALegacyCoordinator() {
        var journal = new ResultJournal(cache);
        journal.persist(WorkerWsMessage.TEST_EVENTS, batch());
        var completion = journal.persist(WorkerWsMessage.PARTITION_COMPLETED, Map.of("partitionId", "partition"));
        var replayed = new ArrayList<WorkerWsMessage>();
        journal.replay(replayed::add, false);

        assertThat(replayed).hasSize(4);
        assertThat(replayed.subList(0, 3)).allSatisfy(message -> assertThat(message.type()).isEqualTo(WorkerWsMessage.TEST_EVENT));
        assertThat(replayed.subList(0, 3)).extracting(message -> message.payload().get("name")).containsExactly("a", "b", "c");
        assertThat(replayed.get(3)).isEqualTo(completion);

        // Acknowledging every single event leaves only the completion, even after a restart.
        replayed.subList(0, 3).forEach(message -> journal.acknowledge((String) message.payload().get(WorkerWsMessage.DELIVERY_ID)));
        var remaining = new ArrayList<WorkerWsMessage>();
        new ResultJournal(cache).replay(remaining::add, true);
        assertThat(remaining).containsExactly(completion);
        assertThat(journal.isEmpty()).isFalse();
        journal.acknowledge((String) completion.payload().get(WorkerWsMessage.DELIVERY_ID));
        assertThat(new ResultJournal(cache).isEmpty()).isTrue();
    }

    @Test
    void shouldKeepMalformedBatchesAsTheyAreForALegacyCoordinator() {
        var journal = new ResultJournal(cache);
        var malformed = journal.persist(WorkerWsMessage.TEST_EVENTS, Map.of("events", "not-a-list"));
        var replayed = new ArrayList<WorkerWsMessage>();
        journal.replay(replayed::add, false);
        assertThat(replayed).containsExactly(malformed);
    }

    @Test
    void shouldStripOutputFromReplayedEventsForACoordinatorWithoutOutputSupport() {
        var journal = new ResultJournal(cache);
        var output = Map.of("state", "CAPTURED", "chunks", java.util.List.of(Map.of("text", "kept-in-journal")));
        var single = journal.persist(WorkerWsMessage.TEST_EVENT, Map.of("partitionId", "partition", "name", "x",
                "output", output));
        journal.persist(WorkerWsMessage.TEST_EVENTS, Map.of("events", java.util.List.of(
                Map.of("partitionId", "partition", "name", "a", "output", output),
                Map.of("partitionId", "partition", "name", "b"))));

        var legacy = new ArrayList<WorkerWsMessage>();
        journal.replay(legacy::add, true, false);
        assertThat(legacy).hasSize(2);
        assertThat(legacy.get(0).payload()).doesNotContainKey("output")
                .containsEntry(WorkerWsMessage.DELIVERY_ID, single.payload().get(WorkerWsMessage.DELIVERY_ID));
        assertThat((java.util.List<?>) legacy.get(1).payload().get("events")).allSatisfy(event ->
                {
            assertThat(((Map<?, ?>) event).containsKey("output")).isFalse();
            assertThat(((Map<?, ?>) event).containsKey("name")).isTrue();
        });

        var unbatched = new ArrayList<WorkerWsMessage>();
        journal.replay(unbatched::add, false, false);
        assertThat(unbatched).hasSize(3).allSatisfy(message -> assertThat(message.payload()).doesNotContainKey("output"));

        var current = new ArrayList<WorkerWsMessage>();
        journal.replay(current::add, true, true);
        assertThat(current).anySatisfy(message -> assertThat(message.payload()).containsKey("output"));
    }
}
