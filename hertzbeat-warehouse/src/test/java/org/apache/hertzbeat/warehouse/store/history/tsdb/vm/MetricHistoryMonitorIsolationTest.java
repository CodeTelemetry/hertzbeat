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

package org.apache.hertzbeat.warehouse.store.history.tsdb.vm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.apache.hertzbeat.common.constants.CommonConstants;
import org.apache.hertzbeat.warehouse.controller.MetricsDataController;
import org.apache.hertzbeat.warehouse.service.impl.MetricsDataServiceImpl;
import org.apache.hertzbeat.warehouse.store.history.tsdb.AbstractHistoryDataStorage;
import org.apache.hertzbeat.warehouse.store.history.tsdb.HistoryDataReader;
import org.apache.hertzbeat.warehouse.store.realtime.RealTimeDataReader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestTemplate;

/**
 * Two monitors that share one instance must produce distinct history queries when the request carries
 * their monitor ids (issue #3990). The request enters through the HTTP endpoint that the web-app calls,
 * so this test compiles and runs against revisions with and without the monitor id API.
 */
class MetricHistoryMonitorIsolationTest {

    private static final String SHARED_INSTANCE = "shared-host:9100";
    private static final long FIRST_MONITOR = 101L;
    private static final long SECOND_MONITOR = 202L;

    private final RestTemplate restTemplate = mock(RestTemplate.class);

    private AbstractHistoryDataStorage storage;

    @BeforeEach
    void setUp() {
        when(restTemplate.exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"status\":\"success\"}"));
        when(restTemplate.exchange(any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok(""));
        when(restTemplate.exchange(any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class),
                eq(PromQlQueryContent.class))).thenReturn(ResponseEntity.ok(new PromQlQueryContent()));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (storage != null) {
            storage.destroy();
        }
    }

    @Test
    void singleNodeRegularQueriesAreIsolatedPerMonitor() throws Exception {
        storage = singleNodeStorage();
        assertIsolated(mockMvc(storage), false, String.class, 1);
    }

    @Test
    void singleNodeIntervalQueriesAreIsolatedPerMonitor() throws Exception {
        storage = singleNodeStorage();
        assertIsolated(mockMvc(storage), true, PromQlQueryContent.class, 4);
    }

    @Test
    void clusterRegularQueriesAreIsolatedPerMonitor() throws Exception {
        storage = clusterStorage();
        assertIsolated(mockMvc(storage), false, String.class, 1);
    }

    @Test
    void clusterIntervalQueriesAreIsolatedPerMonitor() throws Exception {
        storage = clusterStorage();
        assertIsolated(mockMvc(storage), true, PromQlQueryContent.class, 4);
    }

    @Test
    void singleNodeQueryWithoutMonitorIdFallsBackToInstance() throws Exception {
        storage = singleNodeStorage();
        request(mockMvc(storage), null, false);
        for (String query : capturedQueries(String.class, 1)) {
            assertThat(query).contains("instance=\"" + SHARED_INSTANCE + "\"");
            assertThat(query).doesNotContain("__monitor_id__");
        }
    }

    @Test
    void clusterQueryWithoutMonitorIdFallsBackToInstance() throws Exception {
        storage = clusterStorage();
        request(mockMvc(storage), null, true);
        for (String query : capturedQueries(PromQlQueryContent.class, 4)) {
            assertThat(query).contains("instance=\"" + SHARED_INSTANCE + "\"");
            assertThat(query).doesNotContain("__monitor_id__");
        }
    }

    @Test
    void storageWithoutMonitorIdSupportFallsBackToInstance() throws Exception {
        HistoryDataReader reader = mock(HistoryDataReader.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));
        when(reader.isServerAvailable()).thenReturn(true);
        MockMvc mockMvc = mockMvc(reader);

        request(mockMvc, FIRST_MONITOR, false);
        request(mockMvc, SECOND_MONITOR, false);

        verify(reader, times(2)).getHistoryMetricData(SHARED_INSTANCE, "linux", "cpu", "usage", "6h");
    }

    private <T> void assertIsolated(MockMvc mockMvc, boolean interval, Class<T> responseType, int callsPerRequest)
            throws Exception {
        request(mockMvc, FIRST_MONITOR, interval);
        request(mockMvc, SECOND_MONITOR, interval);

        List<String> queries = capturedQueries(responseType, 2 * callsPerRequest);
        List<String> first = queries.subList(0, callsPerRequest);
        List<String> second = queries.subList(callsPerRequest, 2 * callsPerRequest);
        for (String query : first) {
            assertThat(query).contains("__monitor_id__=\"" + FIRST_MONITOR + "\"");
            assertThat(query).doesNotContain("__monitor_id__=\"" + SECOND_MONITOR + "\"");
        }
        for (String query : second) {
            assertThat(query).contains("__monitor_id__=\"" + SECOND_MONITOR + "\"");
            assertThat(query).doesNotContain("__monitor_id__=\"" + FIRST_MONITOR + "\"");
        }
        assertThat(first).doesNotContainAnyElementsOf(second);
    }

    private <T> List<String> capturedQueries(Class<T> responseType, int expectedCalls) {
        ArgumentCaptor<URI> uriCaptor = ArgumentCaptor.forClass(URI.class);
        verify(restTemplate, times(expectedCalls)).exchange(uriCaptor.capture(), eq(HttpMethod.GET),
                any(HttpEntity.class), eq(responseType));
        List<String> queries = new ArrayList<>();
        for (URI uri : uriCaptor.getAllValues()) {
            queries.add(uri.getQuery());
        }
        return queries;
    }

    private static void request(MockMvc mockMvc, Long monitorId, boolean interval) throws Exception {
        var builder = MockMvcRequestBuilders.get("/api/monitor/{instance}/metric", SHARED_INSTANCE)
                .param("app", "linux")
                .param("metrics", "cpu")
                .param("metric", "usage")
                .param("history", "6h")
                .param("interval", String.valueOf(interval));
        if (monitorId != null) {
            builder.param("monitorId", String.valueOf(monitorId));
        }
        mockMvc.perform(builder)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value((int) CommonConstants.SUCCESS_CODE));
    }

    private static MockMvc mockMvc(HistoryDataReader reader) {
        MetricsDataServiceImpl service = new MetricsDataServiceImpl(mock(RealTimeDataReader.class), Optional.of(reader));
        return MockMvcBuilders.standaloneSetup(new MetricsDataController(service)).build();
    }

    private VictoriaMetricsDataStorage singleNodeStorage() {
        VictoriaMetricsProperties properties = mock(VictoriaMetricsProperties.class);
        when(properties.enabled()).thenReturn(true);
        when(properties.url()).thenReturn("http://localhost:8428");
        return new VictoriaMetricsDataStorage(properties, restTemplate);
    }

    private VictoriaMetricsClusterDataStorage clusterStorage() {
        VictoriaMetricsInsertProperties insert =
                new VictoriaMetricsInsertProperties("http://localhost:8480", null, null, 10, 1);
        VictoriaMetricsSelectProperties select = new VictoriaMetricsSelectProperties("http://localhost:8481", null, null);
        return new VictoriaMetricsClusterDataStorage(
                new VictoriaMetricsClusterProperties(true, "0", insert, select), restTemplate);
    }
}
