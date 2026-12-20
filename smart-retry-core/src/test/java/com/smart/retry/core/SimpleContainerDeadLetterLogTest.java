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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SimpleContainerDeadLetterLogTest {

    private SmartExecutorConfigure configure;
    private SimpleContainer container;
    private static final AtomicInteger reviveCalls = new AtomicInteger();
    private static final AtomicBoolean throwOnFirstRevive = new AtomicBoolean(false);

    @BeforeEach
    void setUp() throws Exception {
        configure = new SmartExecutorConfigure();
        configure.setLogger(false);
        configure.getDeadTask().setDeadTaskCheck(true);
        configure.getDeadTask().setTaskMaxExecuteTimeout(60);
        container = new SimpleContainer(new TestConfiguration(new ThrowingDeadLetterAccess()), configure);
        container.destroy();
        clearStaticState();
        throwOnFirstRevive.set(false);
        setRunning(true);
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));
    }

    @AfterEach
    void tearDown() throws Exception {
        setRunning(false);
        container.destroy();
        clearStaticState();
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
    }

    @Test
    void run_keepsSkipSilentWhenInfoDisabled() throws Exception {
        configure.setLogger(false);
        ListAppender<ILoggingEvent> appender = attachListAppender();
        SimpleContainer.DeadLetterTask deadLetter = container.new DeadLetterTask();
        Thread thread = new Thread(deadLetter, "dead-letter-skip-test");

        try {
            thread.start();
            long deadline = System.currentTimeMillis() + 20_000L;
            while (System.currentTimeMillis() < deadline && reviveCalls.get() == 0) {
                Thread.sleep(20L);
            }
            Thread.sleep(100L);
        } finally {
            setRunning(false);
            thread.interrupt();
            thread.join(5_000L);
            detachListAppender(appender);
        }

        assertEquals(1, reviveCalls.get());
        assertEquals(0, appender.list.size(), "logger=false 时跳过日志必须被吞掉");
    }

    @Test
    void run_alwaysLogsFailureAsError() throws Exception {
        configure.setLogger(true);
        throwOnFirstRevive.set(true);
        ListAppender<ILoggingEvent> appender = attachListAppender();
        SimpleContainer.DeadLetterTask deadLetter = container.new DeadLetterTask();
        Thread thread = new Thread(deadLetter, "dead-letter-failure-test");

        try {
            thread.start();
            long deadline = System.currentTimeMillis() + 20_000L;
            while (System.currentTimeMillis() < deadline && reviveCalls.get() < 2) {
                Thread.sleep(20L);
            }
        } finally {
            setRunning(false);
            thread.interrupt();
            thread.join(5_000L);
            detachListAppender(appender);
        }

        assertEquals(1, appender.list.size());
        ILoggingEvent failure = appender.list.get(0);
        assertEquals(Level.ERROR, failure.getLevel());
        assertTrue(failure.getFormattedMessage().contains("[SimpleContainer#DeadLetterTask]run error"));
        assertEquals("dead-letter processing failed", failure.getThrowableProxy().getMessage());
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

    private void setRunning(boolean value) throws Exception {
        Field field = SimpleContainer.class.getDeclaredField("running");
        field.setAccessible(true);
        field.setBoolean(null, value);
    }

    @SuppressWarnings("unchecked")
    private static void clearStaticState() throws Exception {
        Field queue = SimpleContainer.class.getDeclaredField("delayQueue");
        queue.setAccessible(true);
        ((DelayQueue<?>) queue.get(null)).clear();
        Field owners = SimpleContainer.class.getDeclaredField("EXECUTION_OWNERS");
        owners.setAccessible(true);
        ((java.util.concurrent.ConcurrentMap<String, Object>) owners.get(null)).clear();
        RetryTaskCache.clear();
    }

    private static RetryTask task(long id) {
        RetryTask task = new RetryTask();
        task.setId(id);
        task.setTaskCode("dead-letter-log-test");
        task.setShardingKey(0L);
        task.setNextPlanTime(new Date());
        return task;
    }

    private static final class ThrowingDeadLetterAccess implements RetryTaskAccess {
        private final AtomicInteger innerReviveCalls = new AtomicInteger();

        @Override
        public List<RetryTask> listDeadTask(int maxExecuteTime) {
            reviveCalls.set(0);
            return List.of(task(100L));
        }

        @Override
        public int reviveDeadRetryTask(Long id, Date deadTaskTime) {
            reviveCalls.incrementAndGet();
            if (throwOnFirstRevive.get()) {
                throw new IllegalStateException("dead-letter processing failed");
            }
            return 0;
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
        public List<RetryTask> listRetryTaskAfter(Date maxNextPlanTime, Date cursorNextPlanTime,
                                                  Long cursorId, int limit) {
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
        public int deleteHistoryRetryTask(int clearBeforeDays, int limitRows) {
            return 0;
        }

        @Override
        public void deleteRetryTask(long taskId) {
        }

        @Override
        public void stopRetryTask(long taskId) {
        }
    }

    private static final class TestConfiguration implements RetryConfiguration {
        private final RetryTaskAccess access;

        private TestConfiguration(RetryTaskAccess access) {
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
}
