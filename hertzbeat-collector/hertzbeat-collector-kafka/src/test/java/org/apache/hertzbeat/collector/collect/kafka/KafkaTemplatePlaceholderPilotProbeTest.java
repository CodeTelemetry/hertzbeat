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

package org.apache.hertzbeat.collector.collect.kafka;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import java.util.HashMap;
import java.util.Map;
import org.apache.hertzbeat.collector.util.CollectUtil;
import org.apache.hertzbeat.common.entity.job.Configmap;
import org.apache.hertzbeat.common.entity.job.Metrics;
import org.junit.jupiter.api.Test;

/**
 * Grader pilot probe (test-only) for apache/hertzbeat PR #4320.
 * The PR's app-kafka_client.yml passes ^_^saslMechanism^_^, ^_^username^_^ and ^_^password^_^ to the
 * collector. Those params have no defaultValue, so a monitor whose saved params do not include them
 * (for example one created before the upgrade) gets no Configmap entry for them, and
 * CollectUtil.replaceSmilingPlaceholder leaves the placeholder text in place. This probe checks
 * whether such a PLAINTEXT monitor still passes preCheck after the placeholder replacement the
 * collector performs in WheelTimerTask.
 */
class KafkaTemplatePlaceholderPilotProbeTest {

    private static final Gson GSON = new Gson();

    @Test
    void plaintextMonitorWithoutSaslParamsPassesPreCheck() {
        String metricsJson = "{\"name\":\"topic_list\",\"protocol\":\"kclient\",\"kclient\":{"
                + "\"host\":\"^_^host^_^\",\"port\":\"^_^port^_^\","
                + "\"securityProtocol\":\"^_^securityProtocol^_^\",\"saslMechanism\":\"^_^saslMechanism^_^\","
                + "\"username\":\"^_^username^_^\",\"password\":\"^_^password^_^\","
                + "\"monitorInternalTopic\":\"^_^monitorInternalTopic^_^\",\"command\":\"topic-list\"}}";
        Map<String, Configmap> configmap = new HashMap<>();
        configmap.put("host", new Configmap("host", "10.42.1.1", (byte) 1));
        configmap.put("port", new Configmap("port", "9092", (byte) 0));
        // defaultValue params are filled by the manager when missing (MonitorServiceImpl, SchedulerInit)
        configmap.put("securityProtocol", new Configmap("securityProtocol", "PLAINTEXT", (byte) 1));
        configmap.put("monitorInternalTopic", new Configmap("monitorInternalTopic", "false", (byte) 1));
        JsonElement tree = GSON.toJsonTree(GSON.fromJson(metricsJson, Metrics.class));
        CollectUtil.replaceSmilingPlaceholder(tree, configmap);
        Metrics metrics = GSON.fromJson(tree, Metrics.class);
        assertDoesNotThrow(() -> new KafkaCollectImpl().preCheck(metrics));
    }
}
