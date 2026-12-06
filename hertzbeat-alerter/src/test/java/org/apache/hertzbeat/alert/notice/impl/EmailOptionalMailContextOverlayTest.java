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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import jakarta.mail.internet.MimeMessage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.hertzbeat.alert.AlerterProperties;
import org.apache.hertzbeat.alert.notice.AlertNoticeException;
import org.apache.hertzbeat.base.dao.GeneralConfigDao;
import org.apache.hertzbeat.common.entity.alerter.GroupAlert;
import org.apache.hertzbeat.common.entity.alerter.NoticeReceiver;
import org.apache.hertzbeat.common.entity.alerter.NoticeTemplate;
import org.apache.hertzbeat.common.entity.alerter.SingleAlert;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.web.client.RestTemplate;

/**
 * Grader-pilot overlay (test only, independent verification of apache/hertzbeat#4345).
 * The handler is registered as a class so Spring picks its constructor; the same file
 * compiles against the pre-fix baseline and the PR head. No real SMTP server is used:
 * the configured case supplies a JavaMailSenderImpl whose send() only captures the message.
 */
class EmailOptionalMailContextOverlayTest {

    @Test
    void handlerStartsWithoutMailSenderAndSendFailsWithActionableMessage() {
        try (AnnotationConfigApplicationContext context = newContext(Map.of(), NoMailConfiguration.class)) {
            assertTrue(context.getBeansOfType(JavaMailSender.class).isEmpty());
            EmailAlertNotifyHandlerImpl handler = context.getBean(EmailAlertNotifyHandlerImpl.class);
            AlertNoticeException exception = assertThrows(AlertNoticeException.class,
                    () -> handler.send(receiver(), template(), alert()));
            assertTrue(exception.getMessage().contains("Mail server is not configured"),
                    exception.getMessage());
        }
    }

    @Test
    void unauthenticatedRelayKeepsHostAndFromAndDisablesAuth() throws Exception {
        Map<String, Object> props = Map.of(
                "spring.mail.host", "smtp.relay.example",
                "spring.mail.port", "25",
                "hertzbeat.mail.from-address", "alerts@example.test");
        try (AnnotationConfigApplicationContext context = newContext(props, CapturingMailConfiguration.class)) {
            CapturingSender sender = context.getBean(CapturingSender.class);
            context.getBean(EmailAlertNotifyHandlerImpl.class).send(receiver(), template(), alert());

            assertNotNull(sender.sent);
            assertEquals("alerts@example.test", sender.sent.getFrom()[0].toString());
            assertEquals("smtp.relay.example", sender.getHost());
            assertEquals(25, sender.getPort());
            assertNull(sender.getUsername());
            assertEquals("false", sender.getJavaMailProperties().getProperty("mail.smtp.auth"));
        }
    }

    @Test
    void authenticatedConfigurationStillUsesCredentials() throws Exception {
        Map<String, Object> props = Map.of(
                "spring.mail.host", "smtp.example.test",
                "spring.mail.username", "smtp-user@example.test",
                "spring.mail.password", "not-a-real-password");
        try (AnnotationConfigApplicationContext context = newContext(props, CapturingMailConfiguration.class)) {
            CapturingSender sender = context.getBean(CapturingSender.class);
            context.getBean(EmailAlertNotifyHandlerImpl.class).send(receiver(), template(), alert());

            assertNotNull(sender.sent);
            assertEquals("smtp-user@example.test", sender.sent.getFrom()[0].toString());
            assertEquals("smtp.example.test", sender.getHost());
            assertEquals("smtp-user@example.test", sender.getUsername());
            assertEquals("not-a-real-password", sender.getPassword());
        }
    }

    private static AnnotationConfigApplicationContext newContext(Map<String, Object> props, Class<?> config) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("overlay", props));
        context.register(config, EmailAlertNotifyHandlerImpl.class);
        context.refresh();
        return context;
    }

    private static NoticeReceiver receiver() {
        NoticeReceiver receiver = new NoticeReceiver();
        receiver.setEmail("test@example.com");
        return receiver;
    }

    private static NoticeTemplate template() {
        NoticeTemplate template = new NoticeTemplate();
        template.setName("overlay-template");
        template.setContent("test content");
        return template;
    }

    private static GroupAlert alert() {
        SingleAlert singleAlert = new SingleAlert();
        singleAlert.setLabels(new HashMap<>());
        singleAlert.getLabels().put("alertname", "Overlay Alert");
        List<SingleAlert> alerts = new ArrayList<>();
        alerts.add(singleAlert);
        GroupAlert groupAlert = new GroupAlert();
        groupAlert.setAlerts(alerts);
        return groupAlert;
    }

    /**
     * Captures the outgoing message instead of connecting to an SMTP server.
     */
    static class CapturingSender extends JavaMailSenderImpl {
        private MimeMessage sent;

        @Override
        public void send(MimeMessage mimeMessage) {
            this.sent = mimeMessage;
        }
    }

    /**
     * Common beans; no JavaMailSender and no spring.mail properties.
     */
    @Configuration
    static class NoMailConfiguration {

        @Bean
        GeneralConfigDao generalConfigDao() {
            return mock(GeneralConfigDao.class);
        }

        @Bean
        RestTemplate restTemplate() {
            return mock(RestTemplate.class);
        }

        @Bean
        AlerterProperties alerterProperties() {
            return new AlerterProperties();
        }
    }

    /**
     * Same beans plus a capturing JavaMailSenderImpl, as Spring Boot would provide when spring.mail.host is set.
     */
    @Configuration
    static class CapturingMailConfiguration extends NoMailConfiguration {

        @Bean
        CapturingSender javaMailSender() {
            return new CapturingSender();
        }
    }
}
