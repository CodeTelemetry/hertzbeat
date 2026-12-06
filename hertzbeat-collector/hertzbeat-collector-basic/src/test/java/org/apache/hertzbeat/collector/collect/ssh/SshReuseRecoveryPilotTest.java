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

package org.apache.hertzbeat.collector.collect.ssh;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.hertzbeat.collector.collect.common.ssh.CommonSshClient;
import org.apache.hertzbeat.collector.collect.common.ssh.SshHelper;
import org.apache.hertzbeat.common.entity.job.Metrics;
import org.apache.hertzbeat.common.entity.job.protocol.SshProtocol;
import org.apache.hertzbeat.common.entity.message.CollectRep;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.future.AuthFuture;
import org.apache.sshd.client.future.ConnectFuture;
import org.apache.sshd.client.future.OpenFuture;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.SshException;
import org.apache.sshd.common.channel.exception.SshChannelOpenException;
import org.apache.sshd.common.future.CloseFuture;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

/**
 * Grader pilot reproducer for issue #1753, written only against APIs that exist both before and
 * after PR #4582 so the same assertions run on the baseline and the candidate. Mocked SSH only.
 */
class SshReuseRecoveryPilotTest {

    private final SshCollectImpl sshCollect = new SshCollectImpl();

    @Test
    void nextPollReconnectsAfterChannelOpenTimeout() throws Exception {
        String host = UUID.randomUUID() + ".example.com";
        Metrics metrics = metrics(host);

        ChannelExec timedOutChannel = mock(ChannelExec.class);
        OpenFuture failedOpen = mock(OpenFuture.class);
        CloseFuture closeFuture = mock(CloseFuture.class);
        when(timedOutChannel.open()).thenReturn(failedOpen);
        when(failedOpen.verify(1_000L)).thenThrow(new SshException("Channel opening failed while waiting 1000 msec."));
        when(timedOutChannel.close(false)).thenReturn(closeFuture);
        when(closeFuture.await(1_000L)).thenReturn(true);

        ChannelExec okChannel = channel("ok");
        ChannelExec recoveredChannel = channel("recovered");
        ClientSession firstSession = authenticatedSession();
        when(firstSession.createExecChannel("echo ok")).thenReturn(okChannel, timedOutChannel);
        ClientSession secondSession = authenticatedSession();
        when(secondSession.createExecChannel("echo ok")).thenReturn(recoveredChannel);
        ConnectFuture cf1 = connect(firstSession);
        ConnectFuture cf2 = connect(secondSession);
        SshClient sshClient = mock(SshClient.class);
        when(sshClient.connect("root", host, 22)).thenReturn(cf1, cf2);

        try (MockedStatic<CommonSshClient> common = mockStatic(CommonSshClient.class)) {
            common.when(CommonSshClient::getSshClient).thenReturn(sshClient);
            assertEquals(CollectRep.Code.SUCCESS, poll(metrics).getCode());
            assertEquals(CollectRep.Code.UN_CONNECTABLE, poll(metrics).getCode());
            CollectRep.MetricsData.Builder recovered = poll(metrics);
            assertEquals(CollectRep.Code.SUCCESS, recovered.getCode(), recovered.getMsg());
            assertEquals("recovered", recovered.getValues(0).getColumns(0));
        }
        verify(sshClient, times(2)).connect("root", host, 22);
    }

    @Test
    void channelOpenLimitKeepsCachedSession() throws Exception {
        String host = UUID.randomUUID() + ".example.com";
        Metrics metrics = metrics(host);

        ChannelExec rejectedChannel = mock(ChannelExec.class);
        OpenFuture rejectedOpen = mock(OpenFuture.class);
        CloseFuture closeFuture = mock(CloseFuture.class);
        when(rejectedChannel.open()).thenReturn(rejectedOpen);
        when(rejectedOpen.verify(1_000L)).thenThrow(
                new SshException("limit", new SshChannelOpenException(0L, 1, "MaxSessions")));
        when(rejectedChannel.close(false)).thenReturn(closeFuture);
        when(closeFuture.await(1_000L)).thenReturn(true);

        ClientSession session = authenticatedSession();
        ChannelExec okChannel = channel("ok");
        ChannelExec reusedChannel = channel("reused");
        when(session.createExecChannel("echo ok")).thenReturn(okChannel, rejectedChannel, reusedChannel);
        ConnectFuture cf1 = connect(session);
        SshClient sshClient = mock(SshClient.class);
        when(sshClient.connect("root", host, 22)).thenReturn(cf1);

        try (MockedStatic<CommonSshClient> common = mockStatic(CommonSshClient.class)) {
            common.when(CommonSshClient::getSshClient).thenReturn(sshClient);
            assertEquals(CollectRep.Code.SUCCESS, poll(metrics).getCode());
            assertEquals(CollectRep.Code.UN_CONNECTABLE, poll(metrics).getCode());
            CollectRep.MetricsData.Builder reused = poll(metrics);
            assertEquals(CollectRep.Code.SUCCESS, reused.getCode(), reused.getMsg());
            assertEquals("reused", reused.getValues(0).getColumns(0));
        }
        verify(sshClient, times(1)).connect("root", host, 22);
        verify(session, never()).close();
    }

    @Test
    void staleFailureDoesNotEvictReplacementSession() throws Exception {
        String host = UUID.randomUUID() + ".example.com";
        Metrics metrics = metrics(host);
        SshProtocol protocol = metrics.getSsh();

        AtomicBoolean firstClosed = new AtomicBoolean(false);
        ClientSession firstSession = authenticatedSession();
        when(firstSession.isClosed()).thenAnswer(inv -> firstClosed.get());
        ClientSession replacement = authenticatedSession();
        ChannelExec replacementChannel = channel("replacement");
        when(replacement.createExecChannel("echo ok")).thenReturn(replacementChannel);
        ConnectFuture cf1 = connect(firstSession);
        ConnectFuture cf2 = connect(replacement);
        SshClient sshClient = mock(SshClient.class);
        when(sshClient.connect("root", host, 22)).thenReturn(cf1, cf2);
        // While the stale poll is still running, another poll replaces the cached session.
        when(firstSession.createExecChannel("echo ok")).thenAnswer(inv -> {
            firstClosed.set(true);
            SshHelper.getConnectSession(protocol, 1_000, true, false);
            throw new SshException("stale session failed");
        });

        try (MockedStatic<CommonSshClient> common = mockStatic(CommonSshClient.class)) {
            common.when(CommonSshClient::getSshClient).thenReturn(sshClient);
            assertEquals(CollectRep.Code.UN_CONNECTABLE, poll(metrics).getCode());
            CollectRep.MetricsData.Builder next = poll(metrics);
            assertEquals(CollectRep.Code.SUCCESS, next.getCode(), next.getMsg());
            assertEquals("replacement", next.getValues(0).getColumns(0));
        }
        verify(sshClient, times(2)).connect("root", host, 22);
        verify(replacement, never()).close();
    }

    private CollectRep.MetricsData.Builder poll(Metrics metrics) {
        CollectRep.MetricsData.Builder builder = CollectRep.MetricsData.newBuilder();
        sshCollect.collect(builder, metrics);
        return builder;
    }

    private Metrics metrics(String host) {
        SshProtocol protocol = SshProtocol.builder()
                .host(host)
                .port("22")
                .username("root")
                .password("password")
                .timeout("1000")
                .reuseConnection("true")
                .useProxy("false")
                .script("echo ok")
                .parseType("oneRow")
                .build();
        Metrics metrics = Metrics.builder().ssh(protocol).build();
        metrics.setAliasFields(List.of("status"));
        return metrics;
    }

    private ClientSession authenticatedSession() throws IOException {
        ClientSession session = mock(ClientSession.class);
        AuthFuture authFuture = mock(AuthFuture.class);
        when(session.auth()).thenReturn(authFuture);
        when(authFuture.verify(1_000, TimeUnit.MILLISECONDS)).thenReturn(authFuture);
        return session;
    }

    private ConnectFuture connect(ClientSession session) throws IOException {
        ConnectFuture connectFuture = mock(ConnectFuture.class);
        when(connectFuture.verify(1_000, TimeUnit.MILLISECONDS)).thenReturn(connectFuture);
        when(connectFuture.getSession()).thenReturn(session);
        return connectFuture;
    }

    private ChannelExec channel(String stdout) throws IOException {
        ChannelExec channel = mock(ChannelExec.class);
        OpenFuture openFuture = mock(OpenFuture.class);
        CloseFuture closeFuture = mock(CloseFuture.class);
        AtomicReference<OutputStream> out = new AtomicReference<>();
        doAnswer(inv -> {
            out.set(inv.getArgument(0));
            return null;
        }).when(channel).setOut(any());
        when(channel.open()).thenReturn(openFuture);
        when(channel.waitFor(any(), anyLong())).thenAnswer(inv -> {
            out.get().write(stdout.getBytes(StandardCharsets.UTF_8));
            return Set.of(ClientChannelEvent.CLOSED);
        });
        when(channel.getExitStatus()).thenReturn(0);
        when(channel.close(false)).thenReturn(closeFuture);
        when(closeFuture.await(anyLong())).thenReturn(true);
        return channel;
    }
}
