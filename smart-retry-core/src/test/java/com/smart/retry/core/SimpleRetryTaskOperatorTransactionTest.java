package com.smart.retry.core;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.RetryTaskOperator;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.constant.RetryTaskTypeEnum;
import com.smart.retry.common.RetryLinstener;
import com.smart.retry.common.constant.ExecuteResultStatus;
import com.smart.retry.common.exception.DuplicateActiveRetryTaskException;
import com.smart.retry.common.exception.RetryTaskPersistenceException;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.model.RetryTaskBuilder;
import com.smart.retry.common.model.RetryTaskObject;
import com.smart.retry.core.cache.RetryCache;
import com.smart.retry.common.serializer.SmartSerializer;
import com.smart.retry.core.config.SmartExecutorConfigure;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.SmartTransactionObject;

import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SimpleRetryTaskOperatorTransactionTest {

    private SimpleContainer container;
    private RecordingTransactionManager transactionManager;
    private RecordingRetryTaskAccess access;
    private RetryTaskOperator<Object> operator;

    @BeforeEach
    void setUp() {
        transactionManager = new RecordingTransactionManager();
        access = new RecordingRetryTaskAccess(transactionManager);
        RetryConfiguration configuration = new TestRetryConfiguration(access);
        container = new SimpleContainer(configuration, new SmartExecutorConfigure());
        container.destroy();
        SimpleRetryTaskOperator<Object> target = new SimpleRetryTaskOperator<>(
                configuration, new SmartExecutorConfigure());
        ProxyFactory proxyFactory = new ProxyFactory(target);
        proxyFactory.addAdvice(new TransactionInterceptor(
                transactionManager, new AnnotationTransactionAttributeSource()));
        operator = (RetryTaskOperator<Object>) proxyFactory.getProxy();
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));
        RetryTaskCache.clear();
    }

    @AfterEach
    void tearDown() {
        container.destroy();
        TransactionSynchronizationManager.unbindResourceIfPossible("caller-resource");
        RetryCache.remove("transaction-test");
        RetryTaskCache.clear();
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
    }

    @Test
    void invokeTaskOnceSync_suspendsCallerAndCommitsIndependently() {
        TransactionTemplate callerTransaction = new TransactionTemplate(transactionManager);
        callerTransaction.executeWithoutResult(callerStatus -> {
            TransactionSynchronizationManager.bindResource("caller-resource", new Object());
            access.assertIndependentTransaction = true;
            operator.invokeTaskOnceSync(1L);
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            assertTrue(TransactionSynchronizationManager.hasResource("caller-resource"));
            assertEquals(1, transactionManager.suspendCount.get());
            assertEquals(1, transactionManager.commitCount.get());
            callerStatus.setRollbackOnly();
        });

        assertEquals(2, transactionManager.beginCount.get());
        assertEquals(1, transactionManager.commitCount.get());
        assertEquals(1, transactionManager.rollbackCount.get());
        assertEquals(1, transactionManager.resumeCount.get());
    }

    @Test
    void invokeTaskOnceSync_withoutCaller_stillUsesIndependentTransaction() {
        access.assertIndependentTransaction = true;

        operator.invokeTaskOnceSync(1L);

        assertEquals(1, transactionManager.beginCount.get());
        assertEquals(1, transactionManager.commitCount.get());
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
    }

    @Test
    void invokeTaskAsync_defersWorkerSubmissionUntilCallerCommit() throws Exception {
        TransactionTemplate callerTransaction = new TransactionTemplate(transactionManager);
        callerTransaction.executeWithoutResult(callerStatus -> {
            operator.invokeTaskAsync(1L);

            assertEquals(1, access.readCount.get());
            assertEquals(0, RetryTaskCache.size());
            assertEquals(1, TransactionSynchronizationManager.getSynchronizations().size());
            assertFalse(TransactionSynchronizationManager.isCurrentTransactionReadOnly());
        });
        assertFalse(access.workerStartedBeforeCommit.get(),
                "事务提交前不得启动异步工作线程");

        assertTrue(access.workerRead.await(5, TimeUnit.SECONDS),
                "事务提交后必须启动异步工作线程");
    }

    @Test
    void invokeTaskAsync_whenCallerRollsBack_doesNotSubmitWorker() {
        TransactionTemplate callerTransaction = new TransactionTemplate(transactionManager);
        callerTransaction.executeWithoutResult(callerStatus -> {
            operator.invokeTaskAsync(1L);
            callerStatus.setRollbackOnly();
        });

        assertEquals(0, RetryTaskCache.size());
        assertEquals(1, transactionManager.rollbackCount.get());
    }

    @Test
    void invokeTaskAsync_missingTask_doesNotRegisterWorker() {
        access.task = null;

        operator.invokeTaskAsync(1L);

        assertEquals(0, RetryTaskCache.size());
        assertFalse(TransactionSynchronizationManager.isSynchronizationActive());
    }

    @Test
    void createTask_whenActiveTaskConflictOccurs_rollsBackWithoutScheduling() {
        IllegalStateException databaseCause = new IllegalStateException("duplicate active_dedup_key");
        access.saveFailure = new DuplicateActiveRetryTaskException(
                "transaction-test", "transaction-key", databaseCause);
        RetryTaskBuilder<Object> builder = RetryTaskBuilder.<Object>of()
                .withTaskCode("transaction-test")
                .withParam("payload")
                .withRetryNum(1)
                .withDelaySecond(1)
                .withIntervalSecond(1);

        DuplicateActiveRetryTaskException failure = assertThrows(DuplicateActiveRetryTaskException.class,
                () -> operator.createTask(builder));

        assertSame(access.saveFailure, failure);
        assertSame(databaseCause, failure.getCause());
        assertEquals(1, transactionManager.beginCount.get());
        assertEquals(0, transactionManager.commitCount.get());
        assertEquals(1, transactionManager.rollbackCount.get());
        assertEquals(0, RetryTaskCache.size());
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        assertFalse(TransactionSynchronizationManager.isSynchronizationActive());
    }

    @Test
    void invokeTaskOnceSync_whenTerminalPersistenceFails_propagatesButCommits() {
        // 注意：这里是"提交而非回滚"。invokeTaskOnceSync 声明了
        // noRollbackFor = RetryTaskPersistenceException.class，为的是保住事务内
        // 已落库的 RUNNING 认领与 retry_num 扣减，交由 DeadLetterTask 复活。
        // 不要因为名字看起来像异常就"顺手"改成回滚。
        access.terminalPersistenceFailure = new IllegalStateException("database unavailable");
        RetryCache.put("transaction-test", RetryTaskObject.of()
                .withTaskCode("transaction-test")
                .withBeanObj((RetryLinstener<Object>) parameter -> ExecuteResultStatus.SUCCESS)
                .withRetryType(RetryTaskTypeEnum.CLASS));

        RetryTaskPersistenceException failure = assertThrows(RetryTaskPersistenceException.class,
                () -> operator.invokeTaskOnceSync(1L));

        assertSame(access.terminalPersistenceFailure, failure.getCause());
        assertEquals(1, transactionManager.beginCount.get());
        assertEquals(1, transactionManager.commitCount.get());
        assertEquals(0, transactionManager.rollbackCount.get());
        assertEquals(0, RetryTaskCache.size());
    }

    private static final class RecordingTransactionManager extends AbstractPlatformTransactionManager {
        private final AtomicInteger beginCount = new AtomicInteger();
        private final AtomicInteger commitCount = new AtomicInteger();
        private final AtomicInteger rollbackCount = new AtomicInteger();
        private final AtomicInteger suspendCount = new AtomicInteger();
        private final AtomicInteger resumeCount = new AtomicInteger();

        @Override
        protected Object doGetTransaction() {
            return new RecordingTransactionObject();
        }

        @Override
        protected boolean isExistingTransaction(Object transaction) {
            return TransactionSynchronizationManager.isActualTransactionActive();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            beginCount.incrementAndGet();
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            commitCount.incrementAndGet();
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            rollbackCount.incrementAndGet();
        }

        @Override
        protected Object doSuspend(Object transaction) {
            suspendCount.incrementAndGet();
            return TransactionSynchronizationManager.unbindResourceIfPossible("caller-resource");
        }

        @Override
        protected void doResume(Object transaction, Object suspendedResources) {
            resumeCount.incrementAndGet();
            if (suspendedResources != null) {
                TransactionSynchronizationManager.bindResource("caller-resource", suspendedResources);
            }
        }

        private static final class RecordingTransactionObject implements SmartTransactionObject {
            @Override
            public boolean isRollbackOnly() {
                return false;
            }

            @Override
            public void flush() {
            }
        }
    }

    private static final class TestRetryConfiguration implements RetryConfiguration {
        private final RetryTaskAccess access;

        TestRetryConfiguration(RetryTaskAccess access) {
            this.access = access;
        }

        @Override
        public RetryTaskAccess getRetryTaskAcess() {
            return access;
        }

        @Override
        public Identifier getIdentifier() {
            return (taskCode, parameters) -> "transaction-key";
        }

        @Override
        public SmartSerializer getSmartSerializer() {
            return null;
        }
    }

    private static final class RecordingRetryTaskAccess implements RetryTaskAccess {
        private RetryTask task = task();
        private final AtomicInteger readCount = new AtomicInteger();
        private final RecordingTransactionManager transactionManager;
        private final AtomicBoolean workerStartedBeforeCommit = new AtomicBoolean();
        private final CountDownLatch workerRead = new CountDownLatch(1);
        private boolean assertIndependentTransaction;
        private RuntimeException saveFailure;
        private RuntimeException terminalPersistenceFailure;

        private RecordingRetryTaskAccess(RecordingTransactionManager transactionManager) {
            this.transactionManager = transactionManager;
        }

        @Override
        public RetryTask getRetryTask(long taskId) {
            if (readCount.incrementAndGet() > 1) {
                if (transactionManager.commitCount.get() == 0) {
                    workerStartedBeforeCommit.set(true);
                }
                workerRead.countDown();
            }
            if (assertIndependentTransaction) {
                assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
                assertNull(TransactionSynchronizationManager.getResourceMap().get("caller-resource"));
            }
            return task;
        }

        @Override
        public long saveRetryTask(RetryTask retryTask) {
            if (saveFailure != null) {
                throw saveFailure;
            }
            return 1L;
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
        public void updateRetryTask(RetryTask retryTask) {
        }

        @Override
        public int claimRetryTask(Long id, String executor, Date nextPlanTime, Long shardingKey, Integer expectedRetryNum) {
            return 1;
        }

        @Override
        public int markRetryTaskTerminal(Long id, int status, String executor, int retryNum,
                                         Date nextPlanTime, String attribute) {
            if (terminalPersistenceFailure != null) {
                throw terminalPersistenceFailure;
            }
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

        private static RetryTask task() {
            RetryTask task = new RetryTask();
            task.setId(1L);
            task.setTaskCode("transaction-test");
            task.setUniqueKey("transaction-key");
            task.setStatus(RetryTaskStatus.WAITING.getCode());
            task.setRetryNum(1);
            task.setOriginRetryNum(1);
            task.setIntervalSecond(1);
            task.setShardingKey(0L);
            task.setNextPlanTime(new Date());
            return task;
        }
    }
}
