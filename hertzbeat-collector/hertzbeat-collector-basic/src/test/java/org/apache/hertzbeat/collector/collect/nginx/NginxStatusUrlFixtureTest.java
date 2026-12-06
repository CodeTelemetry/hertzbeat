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

package org.apache.hertzbeat.collector.collect.nginx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.hertzbeat.common.constants.CommonConstants;
import org.apache.hertzbeat.common.entity.job.Metrics;
import org.apache.hertzbeat.common.entity.job.protocol.NginxProtocol;
import org.apache.hertzbeat.common.entity.message.CollectRep;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * Exercises {@link NginxCollectImpl} against a local HTTP fixture (no mocks of the HTTP client).
 * The fixture serves a stub_status body only on {@code statusPath} and answers 404 elsewhere,
 * mirroring an nginx that exposes only its status location (issue #1529).
 */
class NginxStatusUrlFixtureTest {

    private static final String STUB_STATUS = "Active connections: 2 \n"
            + "server accepts handled requests\n"
            + " 7 6 5 \n"
            + "Reading: 0 Writing: 1 Waiting: 1 \n";

    private static final List<String> STATUS_ALIASES =
            List.of("accepts", "handled", "active", "dropped", "requests", "reading", "writing", "waiting");

    private final List<String> requestedPaths = new CopyOnWriteArrayList<>();
    private final NginxCollectImpl nginxCollect = new NginxCollectImpl();
    private HttpServer server;
    private volatile String statusPath;
    private volatile int statusCode;
    private volatile String statusBody;

    @BeforeEach
    void startFixture() throws IOException {
        statusPath = "/nginx-status";
        statusCode = 200;
        statusBody = STUB_STATUS;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            requestedPaths.add(path);
            boolean match = path.equals(statusPath);
            byte[] body = (match ? statusBody : "not found").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.sendResponseHeaders(match ? statusCode : 404, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
    }

    @AfterEach
    void stopFixture() {
        server.stop(0);
    }

    @Test
    void availableUsesConfiguredStatusUrl() {
        statusPath = "/custom-status";
        CollectRep.MetricsData.Builder builder = collect(availableMetrics("/custom-status"));
        assertEquals(CollectRep.Code.SUCCESS, builder.getCode(), builder.getMsg());
        assertEquals(List.of("/custom-status"), requestedPaths);
        assertEquals(1, builder.getValuesCount());
    }

    @Test
    void availableWithoutUrlDefaultsToNginxStatusPath() {
        CollectRep.MetricsData.Builder builder = collect(availableMetrics(null));
        assertEquals(List.of("/nginx-status"), requestedPaths);
        assertEquals(CollectRep.Code.SUCCESS, builder.getCode(), builder.getMsg());
    }

    @Test
    void customUrlIsTrimmedAndSlashPrefixed() {
        statusPath = "/custom-status";
        CollectRep.MetricsData.Builder builder = collect(availableMetrics("  custom-status  "));
        assertEquals(List.of("/custom-status"), requestedPaths);
        assertEquals(CollectRep.Code.SUCCESS, builder.getCode(), builder.getMsg());
    }

    @Test
    void nginxStatusOnDefaultPathParsesStubMetrics() {
        CollectRep.MetricsData.Builder builder = collect(statusMetrics("/nginx-status"));
        assertEquals(CollectRep.Code.SUCCESS, builder.getCode(), builder.getMsg());
        assertEquals(List.of("/nginx-status"), requestedPaths);
        assertEquals(1, builder.getValuesCount());
        List<String> row = builder.getValues(0).getColumnsList();
        assertEquals(List.of("7", "6", "2", CommonConstants.NULL_VALUE, "5", "0", "1", "1"), row);
    }

    @Test
    void nginxStatusOnCustomPathParsesStubMetrics() {
        statusPath = "/stub_status";
        CollectRep.MetricsData.Builder builder = collect(statusMetrics("/stub_status"));
        assertEquals(CollectRep.Code.SUCCESS, builder.getCode(), builder.getMsg());
        assertEquals(List.of("/stub_status"), requestedPaths);
        assertEquals("2", builder.getValues(0).getColumns(2));
    }

    @Test
    void forbiddenStatusRequestReportsFailureWithoutMetrics() {
        statusCode = 403;
        CollectRep.MetricsData.Builder builder = collect(statusMetrics("/nginx-status"));
        assertEquals(CollectRep.Code.FAIL, builder.getCode());
        assertTrue(builder.getMsg().contains("403"), builder.getMsg());
        assertEquals(0, builder.getValuesCount());
    }

    @Test
    void wrongStatusPathReportsFailureWithoutMetrics() {
        CollectRep.MetricsData.Builder builder = collect(availableMetrics("/not-the-status"));
        assertEquals(List.of("/not-the-status"), requestedPaths);
        assertEquals(CollectRep.Code.FAIL, builder.getCode());
        assertTrue(builder.getMsg().contains("404"), builder.getMsg());
        assertEquals(0, builder.getValuesCount());
    }

    @Test
    void unreachableServerReportsFailureWithoutMetrics() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }
        Metrics metrics = statusMetrics("/nginx-status");
        metrics.getNginx().setPort(String.valueOf(closedPort));
        CollectRep.MetricsData.Builder builder = collect(metrics);
        assertEquals(CollectRep.Code.FAIL, builder.getCode());
        assertEquals(0, builder.getValuesCount());
    }

    @Test
    void nonStubBodyDoesNotFabricateNumbers() {
        statusBody = "<html><body>welcome</body></html>";
        CollectRep.MetricsData.Builder builder = collect(statusMetrics("/nginx-status"));
        // characterization: a 200 response that is not stub_status yields no numeric values
        for (CollectRep.ValueRow row : builder.getValuesList()) {
            for (String column : row.getColumnsList()) {
                assertEquals(CommonConstants.NULL_VALUE, column);
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void templateWiresConfigurableUrlWithNginxStatusDefault() throws IOException {
        Path template = Path.of("..", "..", "hertzbeat-manager", "src", "main", "resources", "define",
                "app-nginx.yml");
        Map<String, Object> app;
        try (InputStream in = Files.newInputStream(template)) {
            app = new Yaml().load(in);
        }
        Map<String, Object> urlParam = ((List<Map<String, Object>>) app.get("params")).stream()
                .filter(p -> "url".equals(p.get("field"))).findFirst().orElse(null);
        assertNotNull(urlParam, "app-nginx.yml params must define url");
        assertEquals("/nginx-status", urlParam.get("defaultValue"));
        assertEquals(Boolean.FALSE, urlParam.get("required"));
        for (Map<String, Object> metric : (List<Map<String, Object>>) app.get("metrics")) {
            String name = (String) metric.get("name");
            if ("available".equals(name) || "nginx_status".equals(name)) {
                Map<String, Object> nginx = (Map<String, Object>) metric.get("nginx");
                assertEquals("^_^url^_^", nginx.get("url"), name + " must use the url param");
            }
        }
    }

    private CollectRep.MetricsData.Builder collect(Metrics metrics) {
        CollectRep.MetricsData.Builder builder = CollectRep.MetricsData.newBuilder();
        nginxCollect.preCheck(metrics);
        nginxCollect.collect(builder, metrics);
        return builder;
    }

    private NginxProtocol protocol(String url) {
        return NginxProtocol.builder()
                .host("127.0.0.1")
                .port(String.valueOf(server.getAddress().getPort()))
                .timeout("3000")
                .ssl("false")
                .url(url)
                .build();
    }

    private Metrics availableMetrics(String url) {
        Metrics metrics = new Metrics();
        metrics.setName("available");
        metrics.setAliasFields(List.of("responseTime"));
        metrics.setFields(List.of(Metrics.Field.builder().field("responseTime").type(CommonConstants.TYPE_NUMBER).build()));
        metrics.setNginx(protocol(url));
        return metrics;
    }

    private Metrics statusMetrics(String url) {
        Metrics metrics = new Metrics();
        metrics.setName("nginx_status");
        metrics.setAliasFields(new ArrayList<>(STATUS_ALIASES));
        List<Metrics.Field> fields = new ArrayList<>();
        for (String alias : STATUS_ALIASES) {
            fields.add(Metrics.Field.builder().field(alias).type(CommonConstants.TYPE_NUMBER).build());
        }
        metrics.setFields(fields);
        metrics.setNginx(protocol(url));
        return metrics;
    }
}
