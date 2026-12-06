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
import org.junit.jupiter.api.Test;
import org.snmp4j.smi.OID;
import org.snmp4j.smi.OctetString;
import org.snmp4j.smi.VariableBinding;

/**
 * Grader pilot probe for apache/hertzbeat#4578: inputs outside the PR's stated contract
 * where text and binary are ambiguous. Not a gate; failures here are reported, not fixed.
 * The first three assert the desired text decoding; the last characterises the documented
 * six-byte trade-off (six-byte GB2312 text is returned as hex after the PR).
 */
class SnmpOctetStringAmbiguityProbeTest {

    private static final OID OID_SYS_DESCR = new OID("1.3.6.1.2.1.1.1.0");

    private static String decode(byte[] bytes) throws Exception {
        VariableBinding binding = new VariableBinding(OID_SYS_DESCR, new OctetString(bytes));
        Method method = SnmpCollectImpl.class.getDeclaredMethod("bingdingHexValueToString", VariableBinding.class);
        method.setAccessible(true);
        return (String) method.invoke(new SnmpCollectImpl(), binding);
    }

    @Test
    void utf8ChineseTextIsDecoded() throws Exception {
        assertEquals("你好世界", decode("你好世界".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void utf8LatinTextIsDecoded() throws Exception {
        assertEquals("Größe", decode("Größe".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void printableTextContainingColonsIsUnchanged() throws Exception {
        assertEquals("10:20:30", decode("10:20:30".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    void sixByteGb2312TextIsReturnedAsHex() throws Exception {
        byte[] text = "你好吗".getBytes(Charset.forName("GB2312"));
        assertEquals(6, text.length);
        assertEquals(new OctetString(text).toString(), decode(text));
    }
}
