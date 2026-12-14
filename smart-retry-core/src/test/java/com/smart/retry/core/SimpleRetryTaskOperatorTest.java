package com.smart.retry.core;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.exception.DuplicateActiveRetryTaskException;
import com.smart.retry.common.exception.RetryException;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.model.RetryTaskBuilder;
import com.smart.retry.common.serializer.SmartSerializer;
import com.smart.retry.core.config.SmartExecutorConfigure;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.DelayQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * @Author smart-retry
 * @Version SimpleRetryTaskOperatorTest.java, v 0.1 2026年12月13日 12:00 smart-retry
 * @Description: 校验重复任务防御及事务提交后的精准入队行为
 */
class SimpleRetryTaskOperatorTest {

    private SimpleContainer container;
    private RecordingRetryTaskAccess access;
    private SimpleRetryTaskOperator<String> operator;

    @BeforeEach
    void setUp() throws Exception {
        access = new RecordingRetryTaskAccess();
        RetryConfiguration configuration = new TestRetryConfiguration(access);
        SmartExecutorConfigure configure = new SmartExecutorConfigure();
        configure.setMaxInMemory(100);
        container = new SimpleContainer(configuration, configure);
        container.destroy();
        clearDelayQueue();
        RetryTaskCache.clear();
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));
        setRunning(true);
        operator = new SimpleRetryTaskOperator<>(configuration, configure);
    }

    @AfterEach
    void tearDown() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
        container.destroy();
        clearDelayQueueUnchecked();
        RetryTaskCache.clear();
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
    }

    @Test
    void createTask_whenAccessReturnsInvalidId_doesNotRegisterAfterCommit() {
        access.resultId = -1L;
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        assertThrows(RetryException.class, () -> operator.createTask(builder()));
        assertEquals(0, TransactionSynchronizationManager.getSynchronizations().size());

        for (org.springframework.transaction.support.TransactionSynchronization synchronization
                : TransactionSynchronizationManager.getSynchronizations()) {
            synchronization.afterCommit();
        }
        assertEquals(0, delayQueueSizeUnchecked());
    }

    @Test
    void createTask_whenActiveTaskConflictOccurs_propagatesWithoutScheduling() {
        IllegalStateException databaseCause = new IllegalStateException("duplicate active_dedup_key");
        access.saveFailure = new DuplicateActiveRetryTaskException("operator-test", "same-key", databaseCause);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        DuplicateActiveRetryTaskException failure = assertThrows(DuplicateActiveRetryTaskException.class,
                () -> operator.createTask(builder()));

        assertSame(access.saveFailure, failure);
        assertSame(databaseCause, failure.getCause());
        assertEquals("operator-test", failure.getTaskCode());
        assertEquals("same-key", failure.getUniqueKey());
        assertEquals(0, TransactionSynchronizationManager.getSynchronizations().size());
        assertEquals(0, delayQueueSizeUnchecked());
        assertEquals(0, RetryTaskCache.size());
    }

    @Test
    void createTask_duplicateId_enqueuesOnlyAfterCommitWithRealId() throws Exception {
        access.resultId = 42L;
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        assertEquals(42L, operator.createTask(builder()));
        assertEquals(1, TransactionSynchronizationManager.getSynchronizations().size());
        assertEquals(0, delayQueueSize());

        for (org.springframework.transaction.support.TransactionSynchronization synchronization
                : TransactionSynchronizationManager.getSynchronizations()) {
            synchronization.afterCommit();
        }

        assertEquals(1, delayQueueSize());
        assertEquals(42L, access.savedTask.getId());
    }

    @Test
    void createTask_whenPersistedTaskAlreadyRunning_doesNotRegisterScheduling() {
        access.resultId = 42L;
        access.persistedStatus = RetryTaskStatus.RUNNING.getCode();

        assertEquals(42L, operator.createTask(builder()));

        assertFalse(TransactionSynchronizationManager.isSynchronizationActive());
        assertEquals(0, delayQueueSizeUnchecked());
        assertEquals(0, RetryTaskCache.size());
    }

    private static RetryTaskBuilder<String> builder() {
        return RetryTaskBuilder.<String>of()
                .withTaskCode("operator-test")
                .withParam("payload")
                .withRetryNum(1)
                .withDelaySecond(1)
                .withIntervalSecond(1);
    }

    private static void setRunning(boolean value) throws Exception {
        Field field = SimpleContainer.class.getDeclaredField("running");
        field.setAccessible(true);
        field.setBoolean(null, value);
    }

    private static void clearDelayQueue() throws ReflectiveOperationException {
        delayQueue().clear();
    }

    private static int delayQueueSize() throws ReflectiveOperationException {
        return delayQueue().size();
    }

    private static DelayQueue<?> delayQueue() throws ReflectiveOperationException {
        Field field = SimpleContainer.class.getDeclaredField("delayQueue");
        field.setAccessible(true);
        return (DelayQueue<?>) field.get(null);
    }

    private static int delayQueueSizeUnchecked() {
        try {
            return delayQueueSize();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void clearDelayQueueUnchecked() {
        try {
            clearDelayQueue();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static final class TestRetryConfiguration implements RetryConfiguration {
        private final RetryTaskAccess access;

        private TestRetryConfiguration(RetryTaskAccess access) {
            this.access = access;
        }

        @Override
        public RetryTaskAccess getRetryTaskAcess() {
            return access;
        }

        @Override
        public Identifier getIdentifier() {
            return (taskCode, parameters) -> "same-key";
        }

        @Override
        public SmartSerializer getSmartSerializer() {
            return null;
        }
    }

    private static final class RecordingRetryTaskAccess implements RetryTaskAccess {
        private long resultId;
        private int persistedStatus = RetryTaskStatus.WAITING.getCode();
        private RetryTask savedTask;
        private RuntimeException saveFailure;

        @Override
        public long saveRetryTask(RetryTask retryTask) {
            savedTask = retryTask;
            if (saveFailure != null) {
                throw saveFailure;
            }
            retryTask.setStatus(persistedStatus);
            retryTask.setNextPlanTime(new Date());
            return resultId;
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
        public void updateRetryTask(RetryTask retryTask) {
        }

        @Override
        public int claimRetryTask(Long id, String executor, Date nextPlanTime, Long shardingKey, Integer expectedRetryNum) {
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

        @Override
        public int deleteHistoryRetryTask(int clearBeforeDays, int limitRows) {
            return 0;
        }
    }
}
