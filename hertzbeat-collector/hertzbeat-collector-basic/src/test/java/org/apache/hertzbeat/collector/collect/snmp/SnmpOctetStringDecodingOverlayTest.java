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

package org.apache.hertzbeat.collector.collect.snmp;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.snmp4j.smi.OID;
import org.snmp4j.smi.OctetString;
import org.snmp4j.smi.VariableBinding;

/**
 * Grader pilot overlay for apache/hertzbeat#4578 (issue #2840).
 * The method under test is private before the PR and package-private after it,
 * so it is invoked reflectively to apply identical assertions to both revisions.
 */
class SnmpOctetStringDecodingOverlayTest {

    private static final OID OID_ARP_PHYS = new OID("1.3.6.1.2.1.4.22.1.2");

    private static String decode(byte[] bytes) throws Exception {
        VariableBinding binding = new VariableBinding(OID_ARP_PHYS, new OctetString(bytes));
        Method method = SnmpCollectImpl.class.getDeclaredMethod("bingdingHexValueToString", VariableBinding.class);
        method.setAccessible(true);
        return (String) method.invoke(new SnmpCollectImpl(), binding);
    }

    private static String rawValue(byte[] bytes) {
        return new OctetString(bytes).toString();
    }

    @Test
    void plainMacAddressStaysHex() throws Exception {
        byte[] mac = HexFormat.of().parseHex("001122334455");
        assertEquals("00:11:22:33:44:55", decode(mac));
    }

    @Test
    void macWithGb2312BytePairsStaysHex() throws Exception {
        // b0a1, c2d3, e4f5 are each valid GB2312 double-byte characters
        byte[] mac = HexFormat.of().parseHex("b0a1c2d3e4f5");
        assertEquals("b0:a1:c2:d3:e4:f5", decode(mac));
    }

    @Test
    void h3cStyleMacWithHighBytesStaysHex() throws Exception {
        byte[] mac = HexFormat.of().parseHex("bcd0e1f2a3b4");
        assertEquals("bc:d0:e1:f2:a3:b4", decode(mac));
    }

    @Test
    void macReturnedAsPrintableTextIsUnchanged() throws Exception {
        byte[] text = "00:11:22:33:44:55".getBytes(StandardCharsets.US_ASCII);
        assertEquals("00:11:22:33:44:55", decode(text));
    }

    @Test
    void nonTextBinaryStaysHex() throws Exception {
        byte[] binary = HexFormat.of().parseHex("8081828384");
        assertEquals(rawValue(binary), decode(binary));
        assertEquals("80:81:82:83:84", decode(binary));
    }

    @Test
    void gb2312ChineseTextIsDecoded() throws Exception {
        Charset gb2312 = Charset.forName("GB2312");
        assertEquals("你好", decode("你好".getBytes(gb2312)));
        assertEquals("中文测试", decode("中文测试".getBytes(gb2312)));
        assertEquals("交换机端口", decode("交换机端口".getBytes(gb2312)));
    }

    @Test
    void dateAndTimeEightBytesIsFormatted() throws Exception {
        byte[] date = HexFormat.of().parseHex("07ea0b18161e0f00");
        assertEquals("2026-11-24,22:30:15.0", decode(date));
    }

    @Test
    void dateAndTimeElevenBytesWithZoneIsFormatted() throws Exception {
        byte[] date = HexFormat.of().parseHex("07ea0b18161e0f002b051e");
        assertEquals("2026-11-24,22:30:15.0 +05:30", decode(date));
    }

    @Test
    void dateAndTimeWithAsciiRangeBytesIsFormatted() throws Exception {
        // 2048-01-02,03:04:05.6: every byte is below 0x80, so it is also valid GB2312
        byte[] date = HexFormat.of().parseHex("0800010203040506");
        assertEquals("2048-01-02,03:04:05.6", decode(date));
    }
}
