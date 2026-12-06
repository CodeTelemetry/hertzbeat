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

package org.apache.hertzbeat.collector.dispatch;

import java.util.List;
import org.apache.hertzbeat.collector.timer.WheelTimerTask;
import org.apache.hertzbeat.common.constants.CommonConstants;
import org.apache.hertzbeat.common.entity.job.Job;
import org.apache.hertzbeat.common.entity.job.Metrics;
import org.apache.hertzbeat.common.entity.message.CollectRep;
import org.apache.hertzbeat.common.timer.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Test-only verification overlay for PR #4421 (issue #3533), not part of the PR.
 * Maps the idle values produced by the fixture samples through the templates'
 * {@code usage=100-idle} calculate, including the "0" printed for unchanged samples.
 */
class CpuUsageMappingOverlayTest {

    @ParameterizedTest(name = "idle {0} -> usage {1}")
    @CsvSource({"44.14, 55.86", "44.95, 55.05", "98.47, 1.53", "51, 49", "0, 100"})
    void usageIsHundredMinusIdle(String idle, double expectedUsage) {
        Metrics metrics = Metrics.builder()
                .name("cpu")
                .priority((byte) 1)
                .fields(List.of(
                        Metrics.Field.builder().field("usage").type(CommonConstants.TYPE_NUMBER).unit("%").build()))
                .aliasFields(List.of("idle"))
                .calculates(List.of("usage=100-idle"))
                .build();
        Timeout timeout = mock(Timeout.class);
        WheelTimerTask timerTask = mock(WheelTimerTask.class);
        when(timeout.task()).thenReturn(timerTask);
        when(timerTask.getJob()).thenReturn(Job.builder().build());
        MetricsCollect metricsCollect = new MetricsCollect(metrics, timeout, null, "test", List.of());

        CollectRep.MetricsData.Builder collectData = CollectRep.MetricsData.newBuilder();
        collectData.addValueRow(CollectRep.ValueRow.newBuilder().addColumn(idle).build());
        metricsCollect.calculateFields(metrics, collectData);

        List<CollectRep.ValueRow> rows = collectData.getValuesList();
        assertEquals(1, rows.size());
        assertEquals(expectedUsage, Double.parseDouble(rows.get(0).getColumns(0)), 0.001);
    }
}
