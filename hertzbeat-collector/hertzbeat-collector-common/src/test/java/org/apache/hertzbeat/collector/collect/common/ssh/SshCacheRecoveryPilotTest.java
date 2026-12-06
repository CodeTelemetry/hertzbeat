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

package org.apache.hertzbeat.collector.collect.common.ssh;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.hertzbeat.common.entity.job.SshTunnel;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.future.AuthFuture;
import org.apache.sshd.client.future.ConnectFuture;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.client.session.forward.ExplicitPortForwardingTracker;
import org.apache.sshd.common.io.IoSession;
import org.apache.sshd.common.util.net.SshdSocketAddress;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

/**
 * Grader pilot reproducer for issue #1753 at the SSH cache layer, using only APIs present before and
 * after PR #4582 (real SshHelper cache, mocked SshClient). No SSH server is contacted.
 */
class SshCacheRecoveryPilotTest {

    private static final int TIMEOUT = 1_000;

    @Test
    void reconnectsWhenCachedIoSessionIsClosed() throws Exception {
        String host = UUID.randomUUID() + ".example.com";
        ClientSession first = authenticatedSession();
        ClientSession second = authenticatedSession();
        IoSession closedIo = mock(IoSession.class);
        when(closedIo.isClosed()).thenReturn(true);
        when(first.getIoSession()).thenReturn(closedIo);
        ConnectFuture cf1 = connect(first);
        ConnectFuture cf2 = connect(second);
        SshClient sshClient = mock(SshClient.class);
        when(sshClient.connect("root", host, 22)).thenReturn(cf1, cf2);

        try (MockedStatic<CommonSshClient> common = mockStatic(CommonSshClient.class)) {
            common.when(CommonSshClient::getSshClient).thenReturn(sshClient);
            assertSame(first, SshHelper.getConnectSession(host, "22", "root", "password", null, null, TIMEOUT, true));
            assertSame(second, SshHelper.getConnectSession(host, "22", "root", "password", null, null, TIMEOUT, true));
        }
        verify(sshClient, times(2)).connect("root", host, 22);
    }

    @Test
    void sharedTunnelReconnectsAfterForwardingFailure() throws Exception {
        String host = UUID.randomUUID() + ".example.com";
        SshTunnel tunnel = SshTunnel.builder()
                .enable("true")
                .host(host)
                .port("22")
                .username("root")
                .password("password")
                .timeout("1000")
                .shareConnection("true")
                .build();

        ClientSession broken = authenticatedSession();
        when(broken.getConnectAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 22));
        when(broken.createLocalPortForwardingTracker(any(SshdSocketAddress.class), any(SshdSocketAddress.class)))
                .thenThrow(new IOException("session dead"));
        ClientSession healthy = authenticatedSession();
        when(healthy.getConnectAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 22));
        ExplicitPortForwardingTracker tracker = mock(ExplicitPortForwardingTracker.class);
        when(tracker.isOpen()).thenReturn(true);
        when(tracker.getLocalAddress()).thenReturn(new SshdSocketAddress("localhost", 12345));
        when(tracker.getRemoteAddress()).thenReturn(new SshdSocketAddress("db.internal", 3306));
        when(tracker.getClientSession()).thenReturn(healthy);
        when(tracker.getSession()).thenReturn(healthy);
        when(healthy.createLocalPortForwardingTracker(any(SshdSocketAddress.class), any(SshdSocketAddress.class)))
                .thenReturn(tracker);
        ConnectFuture cf1 = connect(broken);
        ConnectFuture cf2 = connect(healthy);
        SshClient sshClient = mock(SshClient.class);
        when(sshClient.connect("root", host, 22)).thenReturn(cf1, cf2);

        try (MockedStatic<CommonSshClient> common = mockStatic(CommonSshClient.class)) {
            common.when(CommonSshClient::getSshClient).thenReturn(sshClient);
            assertThrows(IOException.class, () -> SshTunnelHelper.localPortForward(tunnel, "db.internal", "3306"));
            assertTrue(SshTunnelHelper.localPortForward(tunnel, "db.internal", "3306") > 0);
        }
        verify(sshClient, times(2)).connect("root", host, 22);
        verify(healthy).createLocalPortForwardingTracker(any(SshdSocketAddress.class), any(SshdSocketAddress.class));
    }

    private ClientSession authenticatedSession() throws IOException {
        ClientSession session = mock(ClientSession.class);
        AuthFuture authFuture = mock(AuthFuture.class);
        when(session.auth()).thenReturn(authFuture);
        when(authFuture.verify(TIMEOUT, TimeUnit.MILLISECONDS)).thenReturn(authFuture);
        return session;
    }

    private ConnectFuture connect(ClientSession session) throws IOException {
        ConnectFuture connectFuture = mock(ConnectFuture.class);
        when(connectFuture.verify(TIMEOUT, TimeUnit.MILLISECONDS)).thenReturn(connectFuture);
        when(connectFuture.getSession()).thenReturn(session);
        return connectFuture;
    }
}
