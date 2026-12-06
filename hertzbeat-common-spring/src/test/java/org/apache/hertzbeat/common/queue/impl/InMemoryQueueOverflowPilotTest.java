/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.hertzbeat.common.queue.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import org.apache.hertzbeat.common.entity.log.LogEntry;
import org.apache.hertzbeat.common.entity.message.CollectRep;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * Grader pilot overlay (test-only, not part of PR #4443): capacity behaviour
 * checks applied identically to the baseline and the candidate. The capacity
 * is a literal so the class also compiles against the pre-fix baseline.
 */
@ExtendWith(OutputCaptureExtension.class)
class InMemoryQueueOverflowPilotTest {

    private static final int CAPACITY = 10_000;

    private static final Duration SEND_TIMEOUT = Duration.ofSeconds(10);

    private InMemoryCommonDataQueue queue;

    @BeforeEach
    void setUp() {
        queue = new InMemoryCommonDataQueue();
    }

    @Test
    void firstOverflowWarningReportsCapacityAndOneDiscard(CapturedOutput output) {
        LogEntry kept = LogEntry.builder().body("kept").build();
        LogEntry extra = LogEntry.builder().body("extra-payload-91c2").build();
        assertTimeoutPreemptively(SEND_TIMEOUT, () -> {
            for (int i = 0; i < CAPACITY; i++) {
                queue.sendLogEntryToStorage(kept);
            }
            for (int i = 0; i < 25; i++) {
                queue.sendLogEntryToStorage(extra);
            }
        });
        assertEquals(CAPACITY, queue.getQueueSizeMetricsInfo().get("logEntryToStorageQueue"));
        String logs = output.getAll();
        String warning = "queue=logEntryToStorageQueue capacity=10000 discarded=1;";
        assertEquals(1, countOf(logs, warning), logs);
        assertEquals(1, countOf(logs, "queue=logEntryToStorageQueue "));
        assertTrue(!logs.contains("extra-payload-91c2"));
    }

    @Test
    void alertQueueOverflowReleasesRejectedBuffers() throws Exception {
        assertRejectedReleased(queue::sendMetricsData, "metricsDataToAlertQueue");
    }

    @Test
    void storageQueueOverflowReleasesRejectedBuffers() throws Exception {
        assertRejectedReleased(queue::sendMetricsDataToStorage, "metricsDataToStorageQueue");
    }

    private void assertRejectedReleased(Consumer<CollectRep.MetricsData> send, String sizeKey) throws Exception {
        try (RootAllocator allocator = new RootAllocator()) {
            List<CollectRep.MetricsData> entries = new ArrayList<>();
            Schema schema = new Schema(List.of(Field.nullable("value", new ArrowType.Int(32, true))));
            try {
                long acceptedBytes = 0;
                for (int i = 0; i <= CAPACITY; i++) {
                    try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, allocator)) {
                        IntVector vector = (IntVector) root.getVector("value");
                        vector.allocateNew(1);
                        vector.set(0, i);
                        root.setRowCount(1);
                        CollectRep.MetricsData entry = new CollectRep.MetricsData(root);
                        entries.add(entry);
                        assertTimeoutPreemptively(SEND_TIMEOUT, () -> send.accept(entry));
                        if (i < CAPACITY) {
                            acceptedBytes = allocator.getAllocatedMemory();
                        }
                    }
                }
                assertEquals(CAPACITY, queue.getQueueSizeMetricsInfo().get(sizeKey));
                assertEquals(acceptedBytes, allocator.getAllocatedMemory());
                assertSame(entries.get(0), firstQueued(sizeKey));
            } finally {
                queue.destroy();
                entries.forEach(CollectRep.MetricsData::close);
            }
            assertEquals(0, allocator.getAllocatedMemory());
        }
    }

    private CollectRep.MetricsData firstQueued(String sizeKey) throws InterruptedException {
        return "metricsDataToAlertQueue".equals(sizeKey)
                ? queue.pollMetricsDataToAlerter()
                : queue.pollMetricsDataToStorage();
    }

    private static int countOf(String text, String token) {
        int count = 0;
        int from = 0;
        while (true) {
            int found = text.indexOf(token, from);
            if (found < 0) {
                return count;
            }
            count++;
            from = found + token.length();
        }
    }
}
