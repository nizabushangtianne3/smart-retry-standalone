package com.smart.retry.core;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.serializer.SmartSerializer;
import com.smart.retry.core.config.SmartExecutorConfigure;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

class SimpleContainerClearTaskTest {

    @Test
    void run_passesConfiguredHistoryWindowAndRowLimit() {
        RecordingHistoryAccess access = new RecordingHistoryAccess();
        SmartExecutorConfigure configure = new SmartExecutorConfigure();
        configure.getClearTask().setBeforeDays(7);
        configure.getClearTask().setLimitRows(50);
        SimpleContainer container = new SimpleContainer(new TestRetryConfiguration(access), configure);

        SimpleContainer.ClearTask clearTask = container.new ClearTask();
        assertDoesNotThrow(clearTask::run);

        assertEquals(1, access.callCount.get());
        assertEquals(7, access.beforeDays.get());
        assertEquals(50, access.limitRows.get());
    }

    @Test
    void run_swallowsHistoryCleanupFailure() {
        RecordingHistoryAccess access = new RecordingHistoryAccess();
        access.failure = new IllegalStateException("history cleanup failed");
        SimpleContainer container = new SimpleContainer(
                new TestRetryConfiguration(access), new SmartExecutorConfigure());

        SimpleContainer.ClearTask clearTask = container.new ClearTask();
        assertDoesNotThrow(clearTask::run);

        assertEquals(1, access.callCount.get());
    }

    private static final class TestRetryConfiguration implements RetryConfiguration {
        private final RecordingHistoryAccess access;

        private TestRetryConfiguration(RecordingHistoryAccess access) {
            this.access = access;
        }

        @Override
        public RetryTaskAccess getRetryTaskAcess() {
            return access;
        }

        @Override
        public Identifier getIdentifier() {
            return null;
        }

        @Override
        public SmartSerializer getSmartSerializer() {
            return null;
        }
    }

    private static final class RecordingHistoryAccess implements RetryTaskAccess {
        private final AtomicInteger callCount = new AtomicInteger();
        private final AtomicInteger beforeDays = new AtomicInteger();
        private final AtomicInteger limitRows = new AtomicInteger();
        private RuntimeException failure;

        @Override
        public int deleteHistoryRetryTask(int clearBeforeDays, int limitRows) {
            callCount.incrementAndGet();
            beforeDays.set(clearBeforeDays);
            this.limitRows.set(limitRows);
            if (failure != null) {
                throw failure;
            }
            return 3;
        }

        @Override
        public List<RetryTask> listDeadTask(int maxExecuteTime) {
            return Collections.emptyList();
        }

        @Override
        public List<RetryTask> listRetryTask() {
            return Collections.emptyList();
        }

        @Override
        public List<RetryTask> listRetryTask(Date maxNextPlanTime, int limit) {
            return Collections.emptyList();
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
        public int claimRetryTask(Long id, String executor, Date nextPlanTime, Long shardingKey,
                                  Integer expectedRetryNum) {
            return 0;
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
        public int reviveDeadRetryTask(Long id, Date deadTaskTime) {
            return 0;
        }

        @Override
        public void deleteRetryTask(long taskId) {
        }

        @Override
        public void stopRetryTask(long taskId) {
        }
    }
}
