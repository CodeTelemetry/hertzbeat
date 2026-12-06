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

package org.apache.hertzbeat.alert.notice.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import org.apache.hertzbeat.alert.AlerterProperties;
import org.apache.hertzbeat.alert.dto.NoticeReceiverRequest;
import org.apache.hertzbeat.alert.dto.NoticeReceiverResponse;
import org.apache.hertzbeat.alert.notice.AlertNoticeException;
import org.apache.hertzbeat.alert.notice.AlertNotifyHandler;
import org.apache.hertzbeat.alert.service.NoticeReceiverContractMapper;
import org.apache.hertzbeat.alert.util.NoticeReceiverMaskUtil;
import org.apache.hertzbeat.common.entity.alerter.GroupAlert;
import org.apache.hertzbeat.common.entity.alerter.NoticeReceiver;
import org.apache.hertzbeat.common.entity.alerter.NoticeTemplate;
import org.apache.hertzbeat.common.entity.alerter.SingleAlert;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.BeanWrapper;
import org.springframework.beans.PropertyAccessorFactory;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.objenesis.ObjenesisStd;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

/**
 * Grader pilot harness for PR #4347 (Microsoft Teams channel, type 17).
 * Compiles against both the pre-PR baseline and the PR head: it only uses types that exist on both and
 * reaches the Teams handler and the teamsWebHookUrl property reflectively. On the baseline every test is
 * expected to fail because channel 17 is unsupported; on the candidate every test is expected to pass.
 * No real Teams endpoint is contacted: requests go to MockRestServiceServer.
 */
class TeamsChannelContractHarnessTest {

    private static final byte TEAMS_TYPE = 17;
    private static final String SECRET_SIG = "abc%2Bdef%2Fxyz%3D";
    private static final String WEBHOOK_URL = "https://prod-00.westus.logic.azure.com/workflows/xxx/triggers/manual/paths/invoke"
            + "?api-version=2016-06-01&sp=%2Ftriggers%2Fmanual%2Frun&sig=" + SECRET_SIG;

    @Test
    void handlerForChannel17IsRegistered() {
        AlertNotifyHandler handler = findHandler(TEAMS_TYPE);
        assertNotNull(handler, "no AlertNotifyHandler implementation returns type 17 (channel unsupported)");
    }

    @Test
    void postsAdaptiveCardAndKeepsPreEncodedQuery() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        server.expect(request -> {
            assertEquals(WEBHOOK_URL, request.getURI().toString());
            assertTrue(request.getURI().getRawQuery().endsWith("sig=" + SECRET_SIG), request.getURI().getRawQuery());
            assertFalse(request.getURI().toString().contains("%25"), "query was re-encoded: " + request.getURI());
        })
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.type").value("message"))
                .andExpect(jsonPath("$.attachments.length()").value(1))
                .andExpect(jsonPath("$.attachments[0].contentType").value("application/vnd.microsoft.card.adaptive"))
                .andExpect(jsonPath("$.attachments[0].content.type").value("AdaptiveCard"))
                .andExpect(jsonPath("$.attachments[0].content['$schema']").value("http://adaptivecards.io/schemas/adaptive-card.json"))
                .andExpect(jsonPath("$.attachments[0].content.body[0].text").value("HertzBeat Alert"))
                .andExpect(jsonPath("$.attachments[0].content.body[*].text").value(org.hamcrest.Matchers.hasItem("harness alert body")))
                .andRespond(withStatus(HttpStatus.ACCEPTED));

        sendWith(restTemplate);
        server.verify();
    }

    @Test
    void httpErrorStatusBecomesAlertNoticeException() {
        for (HttpStatus status : List.of(HttpStatus.BAD_REQUEST, HttpStatus.INTERNAL_SERVER_ERROR)) {
            RestTemplate restTemplate = new RestTemplate();
            MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
            server.expect(request -> assertEquals(WEBHOOK_URL, request.getURI().toString()))
                    .andRespond(withStatus(status).body("{\"error\":\"rejected\"}").contentType(MediaType.APPLICATION_JSON));
            AlertNoticeException exception = assertThrows(AlertNoticeException.class, () -> sendWith(restTemplate));
            assertTrue(exception.getMessage().contains(String.valueOf(status.value())), exception.getMessage());
            assertFalse(exception.getMessage().contains(SECRET_SIG), "secret signature leaked: " + exception.getMessage());
            server.verify();
        }
    }

    @Test
    void ioErrorBecomesAlertNoticeException() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        server.expect(request -> assertEquals(WEBHOOK_URL, request.getURI().toString()))
                .andRespond(withException(new SocketTimeoutException("harness timeout")));
        AlertNoticeException exception = assertThrows(AlertNoticeException.class, () -> sendWith(restTemplate));
        // Observation only (not asserted): whether the webhook signature appears in the exception message.
        System.out.println("HARNESS-OBSERVATION io-error message contains webhook sig (encoded): "
                + exception.getMessage().contains(SECRET_SIG) + ", (decoded): " + exception.getMessage().contains("abc+def/xyz=")
                + ", contains 'sig=': " + exception.getMessage().contains("sig="));
        server.verify();
    }

    @Test
    void contractMapperAcceptsChannel17AndHidesUrl() throws IOException {
        ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
        String json = "{\"name\":\"teams-harness\",\"type\":17,\"teamsWebHookUrl\":\"" + WEBHOOK_URL + "\"}";
        NoticeReceiverRequest request = objectMapper.readValue(json, NoticeReceiverRequest.class);
        NoticeReceiverContractMapper mapper = new NoticeReceiverContractMapper();

        NoticeReceiver entity = mapper.toEntity(request, null);
        assertEquals(TEAMS_TYPE, entity.getType());
        assertEquals(WEBHOOK_URL, wrap(entity).getPropertyValue("teamsWebHookUrl"));

        NoticeReceiverResponse response = mapper.toResponse(entity);
        assertEquals("microsoft-teams", response.typeKey());
        assertTrue(response.configuredSecrets().contains("teamsWebHookUrl"), String.valueOf(response.configuredSecrets()));
        String responseJson = objectMapper.writeValueAsString(response);
        assertFalse(responseJson.contains(SECRET_SIG), "webhook URL leaked in response: " + responseJson);
    }

    @Test
    void maskUtilMasksAndRestoresTeamsUrl() {
        NoticeReceiver stored = new NoticeReceiver();
        stored.setId(7L);
        stored.setName("teams-harness");
        stored.setType(TEAMS_TYPE);
        wrap(stored).setPropertyValue("teamsWebHookUrl", WEBHOOK_URL);

        NoticeReceiver masked = NoticeReceiverMaskUtil.mask(stored);
        Object maskedUrl = wrap(masked).getPropertyValue("teamsWebHookUrl");
        assertNotEquals(WEBHOOK_URL, maskedUrl);
        assertTrue(String.valueOf(maskedUrl).startsWith(NoticeReceiverMaskUtil.SECRET_MASK), String.valueOf(maskedUrl));
        assertFalse(String.valueOf(maskedUrl).contains(SECRET_SIG), String.valueOf(maskedUrl));
        assertEquals(WEBHOOK_URL, wrap(stored).getPropertyValue("teamsWebHookUrl"));

        NoticeReceiverMaskUtil.resolveMask(masked, stored);
        assertEquals(WEBHOOK_URL, wrap(masked).getPropertyValue("teamsWebHookUrl"));
    }

    private void sendWith(RestTemplate restTemplate) {
        AlertNotifyHandler handler = findHandler(TEAMS_TYPE);
        assertNotNull(handler, "no AlertNotifyHandler implementation returns type 17 (channel unsupported)");
        ResourceBundle bundle = Mockito.mock(ResourceBundle.class);
        Mockito.lenient().when(bundle.getString("alerter.notify.title")).thenReturn("HertzBeat Alert");
        AlerterProperties properties = Mockito.mock(AlerterProperties.class);
        Mockito.lenient().when(properties.getConsoleUrl()).thenReturn("https://console.example.invalid");
        ReflectionTestUtils.setField(handler, "restTemplate", restTemplate);
        ReflectionTestUtils.setField(handler, "bundle", bundle);
        ReflectionTestUtils.setField(handler, "alerterProperties", properties);

        NoticeReceiver receiver = new NoticeReceiver();
        receiver.setId(1L);
        receiver.setName("teams-harness");
        receiver.setType(TEAMS_TYPE);
        wrap(receiver).setPropertyValue("teamsWebHookUrl", WEBHOOK_URL);
        NoticeTemplate template = new NoticeTemplate();
        template.setId(1L);
        template.setName("harness-template");
        template.setContent("harness alert body");
        handler.send(receiver, template, groupAlert());
    }

    private static AlertNotifyHandler findHandler(byte type) {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AssignableTypeFilter(AlertNotifyHandler.class));
        ObjenesisStd objenesis = new ObjenesisStd();
        for (BeanDefinition definition : scanner.findCandidateComponents("org.apache.hertzbeat.alert.notice")) {
            try {
                Class<?> clazz = Class.forName(definition.getBeanClassName());
                AlertNotifyHandler handler = (AlertNotifyHandler) objenesis.newInstance(clazz);
                if (handler.type() == type) {
                    return handler;
                }
            } catch (ClassNotFoundException | RuntimeException ignored) {
                // a handler whose type() needs injected state is not the one we are looking for
            }
        }
        return null;
    }

    private static BeanWrapper wrap(NoticeReceiver receiver) {
        return PropertyAccessorFactory.forBeanPropertyAccess(receiver);
    }

    private static GroupAlert groupAlert() {
        Map<String, String> labels = new HashMap<>();
        labels.put("severity", "critical");
        GroupAlert alert = new GroupAlert();
        alert.setStatus("firing");
        alert.setCommonLabels(labels);
        SingleAlert single = new SingleAlert();
        single.setLabels(new HashMap<>(labels));
        single.setContent("cpu high");
        List<SingleAlert> alerts = new ArrayList<>();
        alerts.add(single);
        alert.setAlerts(alerts);
        return alert;
    }
}
