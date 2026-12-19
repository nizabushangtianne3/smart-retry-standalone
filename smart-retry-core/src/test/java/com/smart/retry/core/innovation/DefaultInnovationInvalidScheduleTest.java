package com.smart.retry.core.innovation;

import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.exception.RetryException;
import com.smart.retry.common.exception.RetryScheduleException;
import com.smart.retry.common.exception.RetryTaskOwnershipLostException;
import com.smart.retry.common.model.RetryTask;
import org.junit.jupiter.api.Test;

import java.util.Date;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DefaultInnovationInvalidScheduleTest {

    @Test
    void invalidSchedule_disablesTaskAndWrapsScheduleFailure() {
        RetryTask task = task();
        AtomicInteger disabledCalls = new AtomicInteger();
        AtomicReference<Integer> disabledRetryNum = new AtomicReference<>();
        RetryTaskAccess access = access(new InvalidDisable() {
            @Override
            public int disable(Long id, Integer retryNum, String attribute) {
                disabledCalls.incrementAndGet();
                disabledRetryNum.set(0);
                return 1;
            }
        });

        RetryScheduleException failure = assertThrows(RetryScheduleException.class,
                () -> invokeWithInvalidSchedule(task, access, 0));

        assertEquals(1, disabledCalls.get());
        assertEquals(0, disabledRetryNum.get());
        assertEquals("invalid retry schedule: invalid retry schedule, taskId: 54",
                failure.getMessage());
        assertSame(RetryTaskStatus.FAIL.getCode(), task.getStatus());
        assertEquals(0, task.getRetryNum());
        assertEquals("invalid retry schedule: invalid retry schedule, taskId: 54",
                task.getAttribute());
    }

    @Test
    void invalidSchedule_whenDisableWriteFails_keepsOriginalTaskAndSuppressesWriteFailure() {
        RetryTask task = task();
        IllegalStateException databaseFailure = new IllegalStateException("database unavailable");
        RetryTaskAccess access = access(new InvalidDisable() {
            @Override
            public int disable(Long id, Integer retryNum, String attribute) {
                throw databaseFailure;
            }
        });

        RetryException failure = assertThrows(RetryException.class,
                () -> invokeWithInvalidSchedule(task, access, 0));

        assertEquals("invalid retry schedule, taskId: 54", failure.getMessage());
        assertEquals(1, failure.getSuppressed().length);
        assertSame(databaseFailure, failure.getSuppressed()[0]);
        assertEquals(RetryTaskStatus.WAITING.getCode(), task.getStatus());
        assertEquals(0, task.getRetryNum());
    }

    @Test
    void invalidSchedule_whenCasLoses_ownershipIsLostWithoutMutatingTask() {
        RetryTask task = task();
        AtomicInteger disabledCalls = new AtomicInteger();
        RetryTaskAccess access = access(new InvalidDisable() {
            @Override
            public int disable(Long id, Integer retryNum, String attribute) {
                disabledCalls.incrementAndGet();
                return 0;
            }
        });

        assertThrows(RetryTaskOwnershipLostException.class,
                () -> invokeWithInvalidSchedule(task, access, 0));

        assertEquals(1, disabledCalls.get());
        assertEquals(RetryTaskStatus.WAITING.getCode(), task.getStatus());
        assertEquals(0, task.getRetryNum());
    }

    @Test
    void nullRetryCount_disablesWithZeroInsteadOfUnboxing() {
        RetryTask task = task();
        task.setRetryNum(null);
        AtomicInteger disabledCalls = new AtomicInteger();
        AtomicReference<Integer> disabledRetryNum = new AtomicReference<>();
        RetryTaskAccess access = access(new InvalidDisable() {
            @Override
            public int disable(Long id, Integer retryNum, String attribute) {
                disabledCalls.incrementAndGet();
                disabledRetryNum.set(0);
                return 1;
            }
        });

        assertThrows(RetryScheduleException.class,
                () -> invokeWithInvalidSchedule(task, access, null));

        assertEquals(1, disabledCalls.get());
        assertEquals(0, disabledRetryNum.get());
        assertEquals(0, task.getRetryNum());
    }

    private void invokeWithInvalidSchedule(RetryTask task, RetryTaskAccess access,
                                           Integer retryNum) throws Throwable {
        task.setRetryNum(retryNum);
        new DefaultInnovation(task, configuration(access)).invoke();
    }

    private RetryTask task() {
        RetryTask task = new RetryTask();
        task.setId(54L);
        task.setTaskCode("invalid-schedule-test");
        task.setStatus(RetryTaskStatus.WAITING.getCode());
        task.setRetryNum(2);
        task.setNextPlanTime(new Date());
        return task;
    }

    private RetryTaskAccess access(InvalidDisable disable) {
        return new RetryTaskAccess() {
            @Override
            public java.util.List<RetryTask> listDeadTask(int maxExecuteTime) {
                return java.util.Collections.emptyList();
            }

            @Override
            public java.util.List<RetryTask> listRetryTask() {
                return java.util.Collections.emptyList();
            }

            @Override
            public java.util.List<RetryTask> listRetryTask(Date maxNextPlanTime, int limit) {
                return java.util.Collections.emptyList();
            }

            @Override
            public RetryTask getRetryTask(long taskId) {
                return null;
            }

            @Override
            public long saveRetryTask(RetryTask retryTask) {
                return 0;
            }

            @Override
            public void updateRetryTask(RetryTask retryTask) {
            }

            @Override
            public int markRetryTaskTerminal(Long id, int status, String executor, int retryNum,
                                             Date nextPlanTime, String attribute) {
                return 0;
            }

            @Override
            public int markNullTaskObjectFail(Long id, String executor, int retryNum, String attribute) {
                return 0;
            }

            @Override
            public int disableInvalidRetryTask(Long id, int retryNum, String attribute) {
                return disable.disable(id, Integer.valueOf(retryNum), attribute);
            }

            @Override
            public int reviveDeadRetryTask(Long id, Date deadTaskTime) {
                return 0;
            }

            @Override
            public void deleteRetryTask(long taskId) {
            }

            @Override
            public void stopRetryTask(long taskId) {
            }

            @Override
            public int deleteHistoryRetryTask(int clearBeforeDays, int limitRows) {
                return 0;
            }
        };
    }

    private com.smart.retry.common.RetryConfiguration configuration(RetryTaskAccess access) {
        return new com.smart.retry.common.RetryConfiguration() {
            @Override
            public RetryTaskAccess getRetryTaskAcess() {
                return access;
            }

            @Override
            public com.smart.retry.common.identifier.Identifier getIdentifier() {
                return null;
            }

            @Override
            public com.smart.retry.common.serializer.SmartSerializer getSmartSerializer() {
                return null;
            }
        };
    }

    @FunctionalInterface
    private interface InvalidDisable {
        int disable(Long id, Integer retryNum, String attribute);
    }
}
