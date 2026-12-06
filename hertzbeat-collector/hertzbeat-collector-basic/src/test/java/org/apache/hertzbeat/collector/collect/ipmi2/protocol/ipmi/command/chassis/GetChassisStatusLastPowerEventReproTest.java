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

package org.apache.hertzbeat.collector.collect.ipmi2.protocol.ipmi.command.chassis;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

/**
 * Baseline-compatible reproducer for issue #4551 (Last Power Event is a bitfield).
 * Uses only fields that exist before and after PR #4558, so the baseline fails at
 * runtime rather than at compile time.
 */
class GetChassisStatusLastPowerEventReproTest {

    @Test
    void issueBytesParseAsPowerControlFault() {
        GetChassisStatusResponse response = assertDoesNotThrow(() -> parse(0x01, 0x10));
        assertTrue(response.isPowerOn);
        assertEquals("Power Control Fault", response.lastPowerEvent);
    }

    @Test
    void singleAcFailedFlag() {
        assertEquals("AC Failed", parse(0x00, 0x01).lastPowerEvent);
    }

    @Test
    void combinedFlagsAreListedInBitOrder() {
        GetChassisStatusResponse response = assertDoesNotThrow(() -> parse(0x00, 0x18));
        assertEquals("Power Fault, Power Control Fault", response.lastPowerEvent);
    }

    @Test
    void zeroFlagsIsNone() {
        assertEquals("None", parse(0x00, 0x00).lastPowerEvent);
    }

    @Test
    void reservedBitsAloneAreIgnored() {
        assertEquals("None", parse(0x00, 0xE0).lastPowerEvent);
    }

    @Test
    void reservedBitsDoNotMaskDefinedFlag() {
        GetChassisStatusResponse response = assertDoesNotThrow(() -> parse(0x00, 0xE8));
        assertEquals("Power Fault", response.lastPowerEvent);
    }

    private static GetChassisStatusResponse parse(int firstByte, int lastPowerEventByte) {
        GetChassisStatusResponse response = new GetChassisStatusResponse();
        ByteBuffer buffer = ByteBuffer.wrap(
                new byte[] {(byte) firstByte, (byte) lastPowerEventByte, 0x00, 0x00});
        response.fromResponseData(null, buffer);
        return response;
    }
}
