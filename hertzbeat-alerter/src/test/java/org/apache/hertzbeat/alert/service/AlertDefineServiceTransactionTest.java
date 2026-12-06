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

package org.apache.hertzbeat.alert.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;
import org.apache.hertzbeat.alert.calculate.periodic.PeriodicAlertRuleScheduler;
import org.apache.hertzbeat.alert.dao.AlertDefineDao;
import org.apache.hertzbeat.alert.service.impl.AlertDefineServiceImpl;
import org.apache.hertzbeat.base.dao.LabelDao;
import org.apache.hertzbeat.base.service.LabelService;
import org.apache.hertzbeat.common.cache.CacheFactory;
import org.apache.hertzbeat.common.entity.alerter.AlertDefine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Drives {@link AlertDefineServiceImpl} through a real Spring {@link TransactionTemplate}
 * commit and rollback (a resource-less transaction manager, no database), and through
 * the nontransactional path, to check when periodic scheduling and the alert define
 * cache are touched (issue #4549).
 */
@ExtendWith(MockitoExtension.class)
class AlertDefineServiceTransactionTest {

    @Mock
    private AlertDefineDao alertDefineDao;

    @Mock
    private LabelService labelService;

    @Mock
    private LabelDao labelDao;

    @Mock
    private PeriodicAlertRuleScheduler periodicAlertRuleScheduler;

    @Mock
    private DataSourceService dataSourceService;

    private AlertDefineServiceImpl alertDefineService;

    private TransactionTemplate transactionTemplate;

    private MockedStatic<CacheFactory> cacheFactory;

    private AlertDefine alertDefine;

    @BeforeEach
    void setUp() {
        alertDefineService = new AlertDefineServiceImpl(List.of(), dataSourceService);
        ReflectionTestUtils.setField(alertDefineService, "alertDefineDao", alertDefineDao);
        ReflectionTestUtils.setField(alertDefineService, "periodicAlertRuleScheduler", periodicAlertRuleScheduler);
        ReflectionTestUtils.setField(alertDefineService, "labelService", labelService);
        ReflectionTestUtils.setField(alertDefineService, "labelDao", labelDao);
        transactionTemplate = new TransactionTemplate(new ResourcelessTransactionManager());
        cacheFactory = Mockito.mockStatic(CacheFactory.class);
        alertDefine = AlertDefine.builder()
                .id(1L)
                .expr("1 > 0")
                .times(1)
                .template("template")
                .build();
    }

    @AfterEach
    void tearDown() {
        cacheFactory.close();
    }

    @Test
    void committedCreateSchedulesAfterCommit() {
        when(alertDefineDao.saveAndFlush(alertDefine)).thenReturn(alertDefine);

        transactionTemplate.executeWithoutResult(status -> {
            alertDefineService.addAlertDefine(alertDefine);
            verify(periodicAlertRuleScheduler, never()).updateSchedule(any());
        });

        verify(periodicAlertRuleScheduler, times(1)).updateSchedule(alertDefine);
        cacheFactory.verify(CacheFactory::clearAlertDefineCache, times(1));
    }

    @Test
    void rolledBackCreateLeavesNoEvaluation() {
        when(alertDefineDao.saveAndFlush(alertDefine)).thenReturn(alertDefine);

        assertThrows(IllegalStateException.class, () -> transactionTemplate.executeWithoutResult(status -> {
            alertDefineService.addAlertDefine(alertDefine);
            throw new IllegalStateException("simulated failure of a later rule in the same import");
        }));

        verify(periodicAlertRuleScheduler, never()).updateSchedule(any());
        cacheFactory.verify(CacheFactory::clearAlertDefineCache, never());
    }

    @Test
    void rolledBackModifyLeavesScheduleUntouched() {
        when(alertDefineDao.saveAndFlush(alertDefine)).thenReturn(alertDefine);

        transactionTemplate.executeWithoutResult(status -> {
            alertDefineService.modifyAlertDefine(alertDefine);
            status.setRollbackOnly();
        });

        verify(periodicAlertRuleScheduler, never()).updateSchedule(any());
        cacheFactory.verify(CacheFactory::clearAlertDefineCache, never());
    }

    @Test
    void committedDeleteCancelsAfterCommit() {
        transactionTemplate.executeWithoutResult(status -> {
            alertDefineService.deleteAlertDefine(1L);
            verify(periodicAlertRuleScheduler, never()).cancelSchedule(anyLong());
        });

        verify(periodicAlertRuleScheduler, times(1)).cancelSchedule(1L);
        cacheFactory.verify(CacheFactory::clearAlertDefineCache, times(1));
    }

    @Test
    void rolledBackBatchDeleteKeepsSchedules() {
        transactionTemplate.executeWithoutResult(status -> {
            alertDefineService.deleteAlertDefines(Set.of(1L, 2L));
            status.setRollbackOnly();
        });

        verify(periodicAlertRuleScheduler, never()).cancelSchedule(anyLong());
        cacheFactory.verify(CacheFactory::clearAlertDefineCache, never());
    }

    @Test
    void createWithoutTransactionSchedulesImmediately() {
        assertFalse(TransactionSynchronizationManager.isSynchronizationActive());
        when(alertDefineDao.saveAndFlush(alertDefine)).thenReturn(alertDefine);

        alertDefineService.addAlertDefine(alertDefine);

        verify(periodicAlertRuleScheduler, times(1)).updateSchedule(alertDefine);
        cacheFactory.verify(CacheFactory::clearAlertDefineCache, times(1));
    }

    @Test
    void deleteWithoutTransactionCancelsImmediately() {
        assertFalse(TransactionSynchronizationManager.isSynchronizationActive());

        alertDefineService.deleteAlertDefine(1L);
        alertDefineService.deleteAlertDefines(Set.of(2L, 3L));

        verify(periodicAlertRuleScheduler, times(1)).cancelSchedule(1L);
        verify(periodicAlertRuleScheduler, times(1)).cancelSchedule(2L);
        verify(periodicAlertRuleScheduler, times(1)).cancelSchedule(3L);
        cacheFactory.verify(CacheFactory::clearAlertDefineCache, times(2));
    }

    /**
     * Transaction manager without a resource: Spring still runs the full
     * begin / commit / rollback lifecycle and its synchronization callbacks.
     */
    private static final class ResourcelessTransactionManager extends AbstractPlatformTransactionManager {

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }
}
