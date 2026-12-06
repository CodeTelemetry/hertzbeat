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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;

import com.google.gson.Gson;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.apache.hertzbeat.common.entity.job.protocol.KafkaProtocol;
import org.apache.kafka.clients.admin.AdminClient;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

/**
 * Grader pilot overlay (test-only) for apache/hertzbeat PR #4320.
 * Uses only API present on both the baseline and the candidate: KafkaProtocol is built from JSON
 * with Gson (as the collector does), and the AdminClient factory is mocked, so no Kafka broker
 * or credentials are needed. All credentials below are fake.
 */
class KafkaScramPilotOverlayTest {

    private static final Gson GSON = new Gson();

    private static final String FAKE_PASSWORD = "fake-pilot-pw-7f3a";

    private final KafkaCollectImpl collect = new KafkaCollectImpl();

    private static KafkaProtocol protocol(String host, String securityProtocol, String mechanism,
                                          String username, String password) {
        StringBuilder json = new StringBuilder("{\"host\":\"" + host + "\",\"port\":\"9092\"");
        if (securityProtocol != null) {
            json.append(",\"securityProtocol\":\"").append(securityProtocol).append('"');
        }
        if (mechanism != null) {
            json.append(",\"saslMechanism\":\"").append(mechanism).append('"');
        }
        if (username != null) {
            json.append(",\"username\":\"").append(username).append('"');
        }
        if (password != null) {
            json.append(",\"password\":\"").append(password).append('"');
        }
        json.append('}');
        return GSON.fromJson(json.toString(), KafkaProtocol.class);
    }

    /**
     * Calls getAdminClient for each protocol with the AdminClient factory mocked; returns the
     * captured factory Properties and the returned clients.
     */
    private List<Object[]> createClients(KafkaProtocol... protocols) {
        List<Properties> captured = new ArrayList<>();
        List<Object[]> results = new ArrayList<>();
        try (MockedStatic<AdminClient> factory = Mockito.mockStatic(AdminClient.class)) {
            factory.when(() -> AdminClient.create(any(Properties.class))).thenAnswer(invocation -> {
                captured.add(invocation.getArgument(0));
                return Mockito.mock(AdminClient.class);
            });
            for (KafkaProtocol protocol : protocols) {
                AdminClient client = collect.getAdminClient(protocol);
                Properties props = captured.isEmpty() ? null : captured.get(captured.size() - 1);
                results.add(new Object[]{client, props, captured.size()});
            }
        }
        return results;
    }

    @Test
    void defaultPlaintextKeepsOnlyBootstrapServers() {
        List<Object[]> results = createClients(protocol("10.42.0.1", null, null, null, null));
        Properties props = (Properties) results.get(0)[1];
        assertEquals(1, results.get(0)[2]);
        assertEquals("10.42.0.1:9092", props.get("bootstrap.servers"));
        assertFalse(props.containsKey("security.protocol"));
        assertFalse(props.containsKey("sasl.mechanism"));
        assertFalse(props.containsKey("sasl.jaas.config"));
    }

    @Test
    void explicitPlaintextKeepsOnlyBootstrapServersAndReusesClient() {
        List<Object[]> results = createClients(
                protocol("10.42.0.2", "PLAINTEXT", null, null, null),
                protocol("10.42.0.2", "PLAINTEXT", null, null, null));
        Properties props = (Properties) results.get(0)[1];
        assertEquals(1, props.size());
        assertEquals("10.42.0.2:9092", props.get("bootstrap.servers"));
        assertSame(results.get(0)[0], results.get(1)[0]);
        assertEquals(1, results.get(1)[2]);
    }

    @Test
    void scramSha256OverSaslPlaintext() {
        List<Object[]> results = createClients(
                protocol("10.42.0.3", "SASL_PLAINTEXT", "SCRAM-SHA-256", "monitor", FAKE_PASSWORD));
        Properties props = (Properties) results.get(0)[1];
        assertEquals("SASL_PLAINTEXT", props.get("security.protocol"));
        assertEquals("SCRAM-SHA-256", props.get("sasl.mechanism"));
        String jaas = String.valueOf(props.get("sasl.jaas.config"));
        assertTrue(jaas.startsWith("org.apache.kafka.common.security.scram.ScramLoginModule required"));
        assertTrue(jaas.contains("username=\"monitor\""));
    }

    @Test
    void scramSha512OverSaslSsl() {
        List<Object[]> results = createClients(
                protocol("10.42.0.4", "SASL_SSL", "SCRAM-SHA-512", "monitor", FAKE_PASSWORD));
        Properties props = (Properties) results.get(0)[1];
        assertEquals("SASL_SSL", props.get("security.protocol"));
        assertEquals("SCRAM-SHA-512", props.get("sasl.mechanism"));
        assertTrue(String.valueOf(props.get("sasl.jaas.config"))
                .startsWith("org.apache.kafka.common.security.scram.ScramLoginModule required"));
    }

    @Test
    void distinctAuthenticationDoesNotReuseCachedClient() {
        List<Object[]> results = createClients(
                protocol("10.42.0.5", "SASL_PLAINTEXT", "SCRAM-SHA-256", "monitor", FAKE_PASSWORD + "-a"),
                protocol("10.42.0.5", "SASL_PLAINTEXT", "SCRAM-SHA-256", "monitor", FAKE_PASSWORD + "-b"),
                protocol("10.42.0.5", "SASL_SSL", "SCRAM-SHA-512", "monitor", FAKE_PASSWORD + "-a"));
        assertNotSame(results.get(0)[0], results.get(1)[0]);
        assertNotSame(results.get(0)[0], results.get(2)[0]);
        assertEquals(3, results.get(2)[2]);
    }

    @Test
    void protocolDiagnosticStringOmitsPassword() {
        KafkaProtocol scram = protocol("10.42.0.6", "SASL_SSL", "SCRAM-SHA-512", "monitor", FAKE_PASSWORD);
        assertTrue(scram.toString().contains("KafkaProtocol"));
        assertFalse(scram.toString().contains(FAKE_PASSWORD));
    }
}
