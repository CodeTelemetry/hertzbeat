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

package org.apache.hertzbeat.collector.collect.imap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import java.util.List;
import org.apache.commons.net.imap.IMAPClient;
import org.apache.hertzbeat.common.constants.CommonConstants;
import org.apache.hertzbeat.common.entity.job.Metrics;
import org.apache.hertzbeat.common.entity.job.protocol.ImapProtocol;
import org.apache.hertzbeat.common.entity.message.CollectRep;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.mockito.Mockito;

/**
 * Grader-pilot overlay for apache/hertzbeat#4567 / #4568: drives the public
 * {@link ImapCollectImpl#collect} entry point with complete, truncated, empty
 * and malformed IMAP STATUS replies. Uses only APIs present both before and
 * after the PR so identical assertions run on the baseline and the candidate.
 */
class ImapStatusReplyOverlayTest {

    private static final String NULL = CommonConstants.NULL_VALUE;

    private CollectRep.MetricsData.Builder collectWithReply(String reply) {
        ImapProtocol protocol = ImapProtocol.builder()
                .host("127.0.0.1")
                .port("143")
                .ssl("false")
                .email("user@example.invalid")
                .authorize("x")
                .folderName("INBOX")
                .timeout("1000")
                .build();
        Metrics metrics = new Metrics();
        metrics.setName("mailbox");
        metrics.setImap(protocol);
        metrics.setAliasFields(List.of("responseTime", "INBOXTotalMessageCount",
                "INBOXRecentMessageCount", "INBOXUnseenMessageCount"));
        CollectRep.MetricsData.Builder builder = CollectRep.MetricsData.newBuilder();
        try (MockedConstruction<IMAPClient> ignored = Mockito.mockConstruction(IMAPClient.class,
                (client, context) -> {
                    Mockito.when(client.login(Mockito.anyString(), Mockito.anyString())).thenReturn(true);
                    Mockito.when(client.isConnected()).thenReturn(true);
                    Mockito.when(client.sendCommand(Mockito.anyString())).thenReturn(0);
                    Mockito.when(client.getReplyString()).thenReturn(reply);
                    Mockito.when(client.logout()).thenReturn(true);
                })) {
            ImapCollectImpl collector = new ImapCollectImpl();
            collector.preCheck(metrics);
            collector.collect(builder, metrics);
        }
        return builder;
    }

    private static void assertRow(CollectRep.MetricsData.Builder builder, String total, String recent, String unseen) {
        assertEquals(CollectRep.Code.SUCCESS, builder.getCode(), "collection must not fail: " + builder.getMsg());
        assertEquals(1, builder.getValuesCount());
        CollectRep.ValueRow row = builder.getValues(0);
        assertNotNull(row.getColumns(0));
        assertEquals(total, row.getColumns(1));
        assertEquals(recent, row.getColumns(2));
        assertEquals(unseen, row.getColumns(3));
    }

    @Test
    void completeReplyYieldsAllCounts() {
        assertRow(collectWithReply("* STATUS \"INBOX\" (MESSAGES 17 RECENT 4 UNSEEN 9)\r\n"), "17", "4", "9");
    }

    @Test
    void truncatedReplyMissingOnlyValueDoesNotFail() {
        assertRow(collectWithReply("* STATUS \"INBOX\" (MESSAGES"), NULL, NULL, NULL);
    }

    @Test
    void truncatedReplyMissingTrailingUnseenValueKeepsEarlierCounts() {
        assertRow(collectWithReply("* STATUS \"INBOX\" (MESSAGES 17 RECENT 4 UNSEEN"), "17", "4", NULL);
    }

    @Test
    void emptyReplyYieldsNullColumns() {
        assertRow(collectWithReply(""), NULL, NULL, NULL);
    }

    @Test
    void malformedReplyYieldsNullColumns() {
        assertRow(collectWithReply("A001 BAD command unknown or arguments invalid"), NULL, NULL, NULL);
    }
}
