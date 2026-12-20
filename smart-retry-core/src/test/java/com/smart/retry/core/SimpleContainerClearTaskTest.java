package com.smart.retry.core;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.serializer.SmartSerializer;
import com.smart.retry.core.config.SmartExecutorConfigure;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    @Test
    void run_logsInfoWhenEnabledAndNothingWhenDisabled() {
        RecordingHistoryAccess access = new RecordingHistoryAccess();
        SmartExecutorConfigure configure = new SmartExecutorConfigure();
        configure.getClearTask().setBeforeDays(9);
        configure.getClearTask().setLimitRows(20);
        SimpleContainer container = new SimpleContainer(new TestRetryConfiguration(access), configure);
        SimpleContainer.ClearTask clearTask = container.new ClearTask();

        configure.setLogger(false);
        ListAppender<ILoggingEvent> appender = attachListAppender();
        try {
            clearTask.run();
            assertEquals(0, appender.list.size(), "INFO 日志必须受 logger 开关控制");
        } finally {
            detachListAppender(appender);
        }

        access.callCount.set(0);
        configure.setLogger(true);
        appender = attachListAppender();
        try {
            clearTask.run();
            assertEquals(1, appender.list.size());
            ILoggingEvent event = appender.list.get(0);
            assertEquals(Level.INFO, event.getLevel());
            String message = event.getFormattedMessage();
            assertTrue(message.contains("delete expired retry task count 3"));
            assertTrue(message.contains("expire days 9"));
            assertTrue(message.contains("limit rows 20"));
        } finally {
            detachListAppender(appender);
        }
    }

    @Test
    void run_alwaysLogsCleanupFailureAsError() {
        RecordingHistoryAccess access = new RecordingHistoryAccess();
        access.failure = new IllegalStateException("cleanup error for assertion");
        SimpleContainer container = new SimpleContainer(
                new TestRetryConfiguration(access), new SmartExecutorConfigure());
        SimpleContainer.ClearTask clearTask = container.new ClearTask();
        ListAppender<ILoggingEvent> appender = attachListAppender();

        try {
            assertDoesNotThrow(clearTask::run);
            assertEquals(1, appender.list.size());
            ILoggingEvent event = appender.list.get(0);
            assertEquals(Level.ERROR, event.getLevel());
            assertTrue(event.getFormattedMessage().contains("[ClearTask#run] error"));
            assertEquals(access.failure.getMessage(), event.getThrowableProxy().getMessage());
        } finally {
            detachListAppender(appender);
        }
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

    private static ListAppender<ILoggingEvent> attachListAppender() {
        Logger logger = (Logger) LoggerFactory.getLogger(SimpleContainer.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private static void detachListAppender(ListAppender<ILoggingEvent> appender) {
        Logger logger = (Logger) LoggerFactory.getLogger(SimpleContainer.class);
        logger.detachAppender(appender);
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
