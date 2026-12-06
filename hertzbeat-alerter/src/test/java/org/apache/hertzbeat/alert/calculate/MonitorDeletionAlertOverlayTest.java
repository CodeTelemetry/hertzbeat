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

package org.apache.hertzbeat.alert.calculate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.hertzbeat.alert.dao.GroupAlertDao;
import org.apache.hertzbeat.alert.dao.SingleAlertDao;
import org.apache.hertzbeat.alert.reduce.AlarmGroupReduce;
import org.apache.hertzbeat.common.constants.CommonConstants;
import org.apache.hertzbeat.common.entity.alerter.GroupAlert;
import org.apache.hertzbeat.common.entity.alerter.SingleAlert;
import org.apache.hertzbeat.common.observability.gateway.AuthTokenScopes;
import org.apache.hertzbeat.common.support.event.MonitorDeletedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Grader pilot overlay (test-only, not part of PR #4478): behavioral check for issue #2402 against
 * a real H2 persistence fixture. A {@link MonitorDeletedEvent} is published inside a committed
 * transaction, as {@code MonitorServiceImpl} does on delete. The file compiles on the pre-fix
 * baseline: it names no class added by the PR, and any alerter listener for the event is picked
 * up by the component scan filter below.
 */
@DataJpaTest(properties = {
    "spring.jpa.hibernate.ddl-auto=create-drop",
    "spring.flyway.enabled=false"
})
@EntityScan(basePackages = "org.apache.hertzbeat.common.entity")
@EnableJpaRepositories(basePackageClasses = {SingleAlertDao.class, GroupAlertDao.class})
@Import({AlarmCacheManager.class, MonitorDeletionAlertOverlayTest.OverlayConfiguration.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class MonitorDeletionAlertOverlayTest {

    private static final String DELETED_MONITOR = "42";

    private static final String OTHER_MONITOR = "7";

    @MockitoBean
    private AlarmGroupReduce alarmGroupReduce;

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private SingleAlertDao singleAlertDao;

    @Autowired
    private GroupAlertDao groupAlertDao;

    @Autowired
    private AlarmCacheManager alarmCacheManager;

    @BeforeEach
    void cleanDatabase() {
        groupAlertDao.deleteAll();
        singleAlertDao.deleteAll();
        alarmCacheManager.removeFiring(1L, "fp-deleted");
        alarmCacheManager.removeFiring(2L, "fp-other");
    }

    @Test
    void deletingMonitorResolvesItsOwnFiringAlerts() {
        SingleAlert deleted = singleAlertDao.save(alert("fp-deleted", DELETED_MONITOR, "1"));
        GroupAlert group = groupAlertDao.save(group("g-deleted", List.of("fp-deleted")));
        alarmCacheManager.putFiring(1L, "fp-deleted", alert("fp-deleted", DELETED_MONITOR, "1"));

        deleteMonitor(42L);

        SingleAlert stored = singleAlertDao.findById(deleted.getId()).orElseThrow();
        assertEquals(CommonConstants.ALERT_STATUS_RESOLVED, stored.getStatus());
        assertNotNull(stored.getEndAt());
        assertEquals(CommonConstants.ALERT_STATUS_RESOLVED,
                groupAlertDao.findById(group.getId()).orElseThrow().getStatus());
        assertNull(alarmCacheManager.getFiring(1L, "fp-deleted"));
    }

    @Test
    void deletingMonitorLeavesUnrelatedMonitorAlertsFiring() {
        singleAlertDao.save(alert("fp-deleted", DELETED_MONITOR, "1"));
        SingleAlert other = singleAlertDao.save(alert("fp-other", OTHER_MONITOR, "2"));
        GroupAlert otherGroup = groupAlertDao.save(group("g-other", List.of("fp-other")));
        GroupAlert mixedGroup = groupAlertDao.save(group("g-mixed", List.of("fp-deleted", "fp-other")));
        alarmCacheManager.putFiring(2L, "fp-other", alert("fp-other", OTHER_MONITOR, "2"));

        deleteMonitor(42L);

        SingleAlert stored = singleAlertDao.findById(other.getId()).orElseThrow();
        assertEquals(CommonConstants.ALERT_STATUS_FIRING, stored.getStatus());
        assertNull(stored.getEndAt());
        assertEquals(CommonConstants.ALERT_STATUS_FIRING,
                groupAlertDao.findById(otherGroup.getId()).orElseThrow().getStatus());
        assertEquals(CommonConstants.ALERT_STATUS_FIRING,
                groupAlertDao.findById(mixedGroup.getId()).orElseThrow().getStatus());
        assertNotNull(alarmCacheManager.getFiring(2L, "fp-other"));
        // the deleted monitor's own alert must not stay firing either
        assertEquals(0, singleAlertDao.querySingleAlertsByWorkspaceIdAndStatus(
                AuthTokenScopes.DEFAULT_WORKSPACE_ID, CommonConstants.ALERT_STATUS_FIRING).stream()
                .filter(a -> DELETED_MONITOR.equals(a.getLabels().get(CommonConstants.LABEL_MONITOR_ID)))
                .count());
    }

    @Test
    void deletingMonitorWithNoActiveAlertsChangesNothing() {
        SingleAlert history = alert("fp-history", DELETED_MONITOR, "3");
        history.setStatus(CommonConstants.ALERT_STATUS_RESOLVED);
        history.setEndAt(1000L);
        history = singleAlertDao.save(history);

        deleteMonitor(42L);

        SingleAlert stored = singleAlertDao.findById(history.getId()).orElseThrow();
        assertEquals(CommonConstants.ALERT_STATUS_RESOLVED, stored.getStatus());
        assertEquals(1000L, stored.getEndAt());
        assertEquals(1, singleAlertDao.count());
        assertEquals(0, groupAlertDao.count());
    }

    private void deleteMonitor(long monitorId) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                applicationContext.publishEvent(new MonitorDeletedEvent(applicationContext, monitorId)));
    }

    private static SingleAlert alert(String fingerprint, String monitorId, String defineId) {
        Map<String, String> labels = new HashMap<>();
        labels.put(CommonConstants.LABEL_MONITOR_ID, monitorId);
        labels.put(CommonConstants.LABEL_DEFINE_ID, defineId);
        return SingleAlert.builder()
                .fingerprint(fingerprint)
                .labels(labels)
                .annotations(new HashMap<>())
                .content("overlay")
                .status(CommonConstants.ALERT_STATUS_FIRING)
                .triggerTimes(1)
                .startAt(1L)
                .activeAt(1L)
                .build();
    }

    private static GroupAlert group(String groupKey, List<String> fingerprints) {
        return GroupAlert.builder()
                .groupKey(groupKey)
                .status(CommonConstants.ALERT_STATUS_FIRING)
                .groupLabels(new HashMap<>())
                .commonLabels(new HashMap<>())
                .commonAnnotations(new HashMap<>())
                .alertFingerprints(fingerprints)
                .build();
    }

    /**
     * Registers any alerter component in this package that listens for monitor deletion. On the
     * baseline nothing matches, so the event has no alerter listener.
     */
    @SpringBootConfiguration(proxyBeanMethods = false)
    @ComponentScan(basePackageClasses = AlarmCacheManager.class, useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(type = FilterType.REGEX,
                    pattern = "org\\.apache\\.hertzbeat\\.alert\\.calculate\\.(MonitorDeleted\\w*|DeletedMonitor\\w*)(?<!Test)"))
    static class OverlayConfiguration {
    }
}
