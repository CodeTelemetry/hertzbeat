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

package org.apache.hertzbeat.ai.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import com.usthe.sureness.subject.SubjectSum;
import com.usthe.sureness.util.SurenessContextHolder;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.hertzbeat.ai.dao.ChatConversationDao;
import org.apache.hertzbeat.ai.dao.ChatMessageDao;
import org.apache.hertzbeat.ai.pojo.dto.ChatResponseChunk;
import org.apache.hertzbeat.ai.service.ChatClientProviderService;
import org.apache.hertzbeat.ai.service.impl.ConversationServiceImpl;
import org.apache.hertzbeat.base.dao.GeneralConfigDao;
import org.apache.hertzbeat.common.entity.ai.ChatConversation;
import org.apache.hertzbeat.common.entity.ai.ChatMessage;
import org.apache.hertzbeat.common.entity.dto.ModelProviderConfig;
import org.apache.hertzbeat.common.entity.manager.GeneralConfig;
import org.apache.hertzbeat.common.util.JsonUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;

/**
 * Verification overlay for apache/hertzbeat#4537 (issue #3991). A local HTTP server stands in for an
 * OpenAI-compatible provider, so no real API key or network access is needed. Any non-loopback connection
 * is routed to a closed local port, so a request that ignores the configured base URL fails locally.
 */
class LlmProviderFixtureTest {

    private static final String PROVIDER_ERROR =
            "fixture-provider-detail: deepseek-reasoner does not support the parameter temperature";

    private final List<String> requestBodies = new CopyOnWriteArrayList<>();

    private HttpServer server;

    private ProxySelector originalProxySelector;

    private volatile int responseStatus = 200;

    @BeforeEach
    void startFixture() throws IOException {
        originalProxySelector = ProxySelector.getDefault();
        ProxySelector.setDefault(new LoopbackOnlyProxySelector());
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requestBodies.add(body);
            String model = JsonUtil.fromJson(body).path("model").asString();
            byte[] response;
            if (responseStatus == 200) {
                response = ("{\"id\":\"chatcmpl-fixture\",\"object\":\"chat.completion\",\"created\":1700000000,"
                        + "\"model\":\"" + model + "\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
                        + "\"content\":\"fixture-ok\"},\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}")
                        .getBytes(StandardCharsets.UTF_8);
            } else {
                response = ("{\"error\":{\"message\":\"" + PROVIDER_ERROR + "\",\"type\":\"invalid_request_error\","
                        + "\"param\":\"temperature\",\"code\":\"invalid_parameter\"}}")
                        .getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(responseStatus, response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        });
        server.start();
    }

    @AfterEach
    void stopFixture() {
        server.stop(0);
        ProxySelector.setDefault(originalProxySelector);
        SurenessContextHolder.clear();
    }

    @ParameterizedTest
    @ValueSource(strings = {"deepseek-reasoner", "o1-mini", "o3-mini", "deepseek-r1"})
    void reasoningModelRequestOmitsTemperature(String model) {
        String content = chatClient(model).prompt().user("hello").call().content();

        assertThat(content).isEqualTo("fixture-ok");
        JsonNode request = singleRequest();
        assertThat(request.path("model").asString()).isEqualTo(model);
        assertThat(request.has("temperature")).as("temperature sent for %s: %s", model, request).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"deepseek-chat", "gpt-4o"})
    void standardModelRequestKeepsTemperature(String model) {
        String content = chatClient(model).prompt().user("hello").call().content();

        assertThat(content).isEqualTo("fixture-ok");
        JsonNode request = singleRequest();
        assertThat(request.path("model").asString()).isEqualTo(model);
        assertThat(request.path("temperature").asDouble()).isEqualTo(0.3);
    }

    @Test
    void providerErrorBodySurvivesInThrownException() {
        responseStatus = 400;

        RuntimeException error = assertThrows(RuntimeException.class,
                () -> chatClient("deepseek-reasoner").prompt().user("hello").call().content());

        assertThat(requestBodies).hasSize(1);
        assertThat(causalMessages(error)).as("exception %s", error.getClass().getName()).contains(PROVIDER_ERROR);
    }

    @Test
    void providerErrorBodyReachesConversationErrorEvent() {
        responseStatus = 400;
        RuntimeException providerError = assertThrows(RuntimeException.class,
                () -> chatClient("deepseek-reasoner").prompt().user("hello").call().content());

        List<ServerSentEvent<ChatResponseChunk>> events = conversationEvents(Flux.error(providerError));

        assertThat(events).hasSize(1);
        assertThat(events.get(0).event()).isEqualTo("error");
        assertThat(events.get(0).data().getResponse()).contains(PROVIDER_ERROR);
    }

    /**
     * Probe outside the scope of #4537: LlmConfig passes the base URL only to the sync OpenAI client, and
     * Spring AI builds the streaming client from OpenAiChatOptions, which carry no base URL. Observed failing on
     * both the baseline and the PR head, so it is disabled here; run it with
     * -Djunit.jupiter.conditions.deactivate=org.junit.*DisabledCondition.
     */
    @Disabled("Pre-existing: streaming request does not use the configured provider base URL")
    @Test
    void streamingRequestReachesConfiguredBaseUrl() {
        responseStatus = 400;

        List<ServerSentEvent<ChatResponseChunk>> events = conversationEvents(
                chatClient("deepseek-reasoner").prompt().user("hello").stream().content());

        assertThat(events).hasSize(1);
        assertThat(events.get(0).data().getResponse()).contains(PROVIDER_ERROR);
        assertThat(requestBodies).hasSize(1);
        assertThat(JsonUtil.fromJson(requestBodies.get(0)).has("temperature")).isFalse();
    }

    private ChatClient chatClient(String model) {
        ModelProviderConfig providerConfig = new ModelProviderConfig();
        providerConfig.setCode("custom");
        providerConfig.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        providerConfig.setApiKey("sk-local-fixture");
        providerConfig.setModel(model);
        GeneralConfigDao generalConfigDao = mock(GeneralConfigDao.class);
        when(generalConfigDao.findByType("provider")).thenReturn(GeneralConfig.builder()
                .type("provider")
                .content(JsonUtil.toJson(providerConfig))
                .build());
        ChatClient client = new LlmConfig(generalConfigDao, new GenericApplicationContext()).openAiChatClient();
        assertNotNull(client);
        return client;
    }

    private JsonNode singleRequest() {
        assertThat(requestBodies).hasSize(1);
        return JsonUtil.fromJson(requestBodies.get(0));
    }

    private static String causalMessages(Throwable error) {
        StringBuilder messages = new StringBuilder();
        for (Throwable current = error; current != null; current = current.getCause()) {
            messages.append(current.getClass().getName()).append(": ").append(current.getMessage()).append('\n');
        }
        return messages.toString();
    }

    private static List<ServerSentEvent<ChatResponseChunk>> conversationEvents(Flux<String> providerStream) {
        SubjectSum subject = mock(SubjectSum.class);
        when(subject.getPrincipal()).thenReturn("alice");
        SurenessContextHolder.bindSubject(subject);
        ChatConversationDao conversations = mock(ChatConversationDao.class);
        ChatMessageDao messages = mock(ChatMessageDao.class);
        ChatClientProviderService provider = mock(ChatClientProviderService.class);
        ConversationServiceImpl service = new ConversationServiceImpl();
        ReflectionTestUtils.setField(service, "conversationDao", conversations);
        ReflectionTestUtils.setField(service, "messageDao", messages);
        ReflectionTestUtils.setField(service, "chatClientProviderService", provider);
        ChatConversation conversation = new ChatConversation();
        conversation.setId(9L);
        conversation.setTitle("Fixture error");
        when(provider.isConfigured()).thenReturn(true);
        when(conversations.findByIdAndCreator(9L, "alice")).thenReturn(Optional.of(conversation));
        when(messages.findByConversationIdOrderByGmtCreateAsc(9L)).thenReturn(List.of());
        when(messages.save(any(ChatMessage.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(provider.streamChat(any())).thenReturn(providerStream);
        return service.streamChat("hello", 9L).collectList().block();
    }

    /**
     * Sends every non-loopback connection to a closed local port so the test never reaches a real provider.
     */
    private static final class LoopbackOnlyProxySelector extends ProxySelector {

        @Override
        public List<Proxy> select(URI uri) {
            String host = uri.getHost();
            if ("127.0.0.1".equals(host) || "localhost".equals(host)) {
                return List.of(Proxy.NO_PROXY);
            }
            return List.of(new Proxy(Proxy.Type.HTTP, new InetSocketAddress(InetAddress.getLoopbackAddress(), 9)));
        }

        @Override
        public void connectFailed(URI uri, SocketAddress address, IOException error) {
            // nothing to do: failing closed is intended
        }
    }
}
