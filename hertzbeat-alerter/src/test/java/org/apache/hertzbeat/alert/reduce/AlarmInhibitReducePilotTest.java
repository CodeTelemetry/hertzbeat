/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.hertzbeat.alert.reduce;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.hertzbeat.alert.AlerterProperties;
import org.apache.hertzbeat.alert.dao.AlertInhibitDao;
import org.apache.hertzbeat.common.config.VirtualThreadProperties;
import org.apache.hertzbeat.common.entity.alerter.AlertInhibit;
import org.apache.hertzbeat.common.entity.alerter.GroupAlert;
import org.apache.hertzbeat.common.entity.alerter.SingleAlert;
import org.apache.hertzbeat.common.observability.gateway.AuthTokenScopes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

/**
 * Grader pilot overlay for apache/hertzbeat#3733 / PR #4531.
 * The same file runs unchanged on the baseline and the candidate revision.
 * Tests marked "candidate semantics" are expected to fail on the baseline.
 */
class AlarmInhibitReducePilotTest {

    @Mock
    private AlertInhibitDao alertInhibitDao;

    @Mock
    private AlarmSilenceReduce alarmSilenceReduce;

    @Mock
    private AlerterProperties alerterProperties;

    private AlarmInhibitReduce reduce;

    private int fingerprintSeq;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        when(alertInhibitDao.findAlertInhibitsByEnableIsTrue()).thenReturn(Collections.emptyList());
        AlerterProperties.InhibitProperties inhibitProperties = new AlerterProperties.InhibitProperties();
        inhibitProperties.setTtl(60000);
        when(alerterProperties.getInhibit()).thenReturn(inhibitProperties);
        reduce = new AlarmInhibitReduce(alarmSilenceReduce, alertInhibitDao, alerterProperties,
                new VirtualThreadProperties());
        reduce.start();
    }

    @AfterEach
    void tearDown() {
        reduce.destroy();
    }

    /** Both revisions: an ordinary exact value matches only itself. */
    @Test
    void exactTargetValueStillMatchesOnlyItself() {
        useRule(labels("alertname", "NodeDown"), labels("severity", "warning"));
        fireSource(labels("alertname", "NodeDown"));
        assertTrue(isInhibited(labels("alertname", "Cpu", "severity", "warning")));
        assertFalse(isInhibited(labels("alertname", "Cpu", "severity", "info")));
    }

    /** Candidate semantics: each pipe-separated value matches; others do not. */
    @Test
    void pipeSeparatedTargetValuesMatchEachListedValue() {
        useRule(labels("alertname", "NodeDown"), labels("severity", "warning|info"));
        fireSource(labels("alertname", "NodeDown"));
        assertTrue(isInhibited(labels("alertname", "Cpu", "severity", "warning")));
        assertTrue(isInhibited(labels("alertname", "Cpu", "severity", "info")));
        assertFalse(isInhibited(labels("alertname", "Cpu", "severity", "notice")));
    }

    /** Candidate semantics: comma-separated values are trimmed; others do not match. */
    @Test
    void commaSeparatedTargetValuesAreTrimmed() {
        useRule(labels("alertname", "NodeDown"), labels("severity", "warning , info"));
        fireSource(labels("alertname", "NodeDown"));
        assertTrue(isInhibited(labels("alertname", "Cpu", "severity", "info")));
        assertTrue(isInhibited(labels("alertname", "Cpu", "severity", "warning")));
        assertFalse(isInhibited(labels("alertname", "Cpu", "severity", "critical")));
    }

    /** Candidate semantics: a regex value must match the whole label value. */
    @Test
    void regexTargetValueIsAnchoredToWholeValue() {
        useRule(labels("alertname", "NodeDown"), labels("instance", "web-0[1-9]"));
        fireSource(labels("alertname", "NodeDown"));
        assertTrue(isInhibited(labels("alertname", "Cpu", "instance", "web-03")));
        assertFalse(isInhibited(labels("alertname", "Cpu", "instance", "web-031")));
        assertFalse(isInhibited(labels("alertname", "Cpu", "instance", "xweb-03")));
        assertFalse(isInhibited(labels("alertname", "Cpu", "instance", "db-01")));
    }

    /** Both revisions: an invalid pattern neither throws nor overmatches, and still matches exactly. */
    @Test
    void invalidRegexTargetValueMatchesOnlyExactly() {
        useRule(labels("alertname", "NodeDown"), labels("instance", "web-[0-9"));
        fireSource(labels("alertname", "NodeDown"));
        GroupAlert other = group(labels("alertname", "Cpu", "instance", "web-1"));
        reduce.inhibitAlarm(other);
        assertFalse(other.getAlerts().isEmpty());
        verify(alarmSilenceReduce).silenceAlarm(other);
        assertTrue(isInhibited(labels("alertname", "Cpu", "instance", "web-[0-9")));
    }

    /** Both revisions: a missing target label never matches a multi-value rule. */
    @Test
    void missingTargetLabelNeverMatches() {
        useRule(labels("alertname", "NodeDown"), labels("severity", "warning|critical"));
        fireSource(labels("alertname", "NodeDown"));
        assertFalse(isInhibited(labels("alertname", "Cpu")));
    }

    /** Candidate semantics: the same matcher also applies to source labels (not stated in the PR text). */
    @Test
    void sourceLabelsAlsoAcceptMultipleValues() {
        useRule(labels("severity", "critical|emergency"), labels("alertname", "Cpu"));
        fireSource(labels("severity", "emergency"));
        assertTrue(isInhibited(labels("alertname", "Cpu")));
    }

    /**
     * Candidate semantics (characterization, not endorsement): a stored value containing
     * regex metacharacters, such as an IP address, is also treated as a pattern.
     */
    @Test
    void literalDottedValueIsAlsoTreatedAsPattern() {
        useRule(labels("alertname", "NodeDown"), labels("instance", "10.0.0.1"));
        fireSource(labels("alertname", "NodeDown"));
        assertTrue(isInhibited(labels("alertname", "Cpu", "instance", "10.0.0.1")));
        assertTrue(isInhibited(labels("alertname", "Cpu", "instance", "10x0y0z1")));
    }

    private void useRule(Map<String, String> sourceLabels, Map<String, String> targetLabels) {
        AlertInhibit rule = AlertInhibit.builder()
                .id(4531L)
                .name("pilot_rule")
                .enable(true)
                .sourceLabels(sourceLabels)
                .targetLabels(targetLabels)
                .equalLabels(Collections.emptyList())
                .build();
        reduce.refreshInhibitRules(List.of(rule));
    }

    private void fireSource(Map<String, String> alertLabels) {
        reduce.inhibitAlarm(group(alertLabels));
    }

    private boolean isInhibited(Map<String, String> alertLabels) {
        GroupAlert groupAlert = group(alertLabels);
        reduce.inhibitAlarm(groupAlert);
        return groupAlert.getAlerts().isEmpty();
    }

    private GroupAlert group(Map<String, String> alertLabels) {
        SingleAlert alert = SingleAlert.builder()
                .workspaceId(AuthTokenScopes.DEFAULT_WORKSPACE_ID)
                .status("firing")
                .fingerprint("pilot-fp-" + (fingerprintSeq++))
                .labels(alertLabels)
                .build();
        List<SingleAlert> alerts = new ArrayList<>();
        alerts.add(alert);
        return GroupAlert.builder()
                .workspaceId(AuthTokenScopes.DEFAULT_WORKSPACE_ID)
                .status("firing")
                .commonLabels(alertLabels)
                .alerts(alerts)
                .build();
    }

    private Map<String, String> labels(String... keyValues) {
        Map<String, String> labels = new HashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            labels.put(keyValues[i], keyValues[i + 1]);
        }
        return labels;
    }
}
