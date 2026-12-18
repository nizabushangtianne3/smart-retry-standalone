package com.smart.retry.core;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.annotation.RetryOnMethod;
import com.smart.retry.common.constant.NextPlanTimeStrategyEnum;
import com.smart.retry.common.exception.DuplicateActiveRetryTaskException;
import com.smart.retry.common.exception.RetryException;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.model.RetryAttemptContext;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.serializer.SmartSerializer;
import com.smart.retry.core.config.SmartExecutorConfigure;
import com.smart.retry.core.retry.RemoteRetryer;
import org.aopalliance.intercept.MethodInvocation;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteRetryerTest {

    private SimpleContainer container;

    @BeforeEach
    void setUp() {
        SmartExecutorConfigure configure = new SmartExecutorConfigure();
        configure.setTaskFindInterval(1);
        configure.getExecutor().setCorePoolSize(1);
        configure.getExecutor().setMaxPoolSize(1);
        container = new SimpleContainer(new EmptyRetryConfiguration(), configure);
        container.destroy();
        container.start();
        RetryTaskCache.clear();
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));
    }

    @AfterEach
    void tearDown() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
        container.destroy();
        RetryTaskCache.clear();
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
    }

    /**
     * 类级屏障：确认本类 start() 起的容器线程退出后再交棒。
     *
     * <p>SimpleContainer 的 retryConfiguration / delayQueue / RetryTaskCache 全是静态，
     * 线程生命周期跨越测试类。tearDown 只负责 destroy，线程真正退出需要时间；
     * 顺序执行测试类时残留线程会继续写静态状态，把本类遗留混进下一个类的断言，
     * 表现为「本机绿、CI 偶发红」。
     */
    @AfterAll
    static void ensureContainerThreadsStopped() throws Exception {
        for (String name : new String[]{"smart-retry-producer", "smart-retry-scheduler"}) {
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (name.equals(thread.getName())) {
                    thread.join(10_000L);
                }
            }
        }
    }

    @Test
    void retry_registersTaskButEnqueuesOnlyAfterCommit() throws Throwable {
        RecordingRetryTaskAccess access = new RecordingRetryTaskAccess();
        RetryConfiguration configuration = new TestRetryConfiguration(access);
        Method method = RemoteRetryerTest.class.getDeclaredMethod("retryableMethod", String.class);
        RetryOnMethod retryOnMethod = method.getAnnotation(RetryOnMethod.class);
        RetryAttemptContext context = new RetryAttemptContext();
        context.setResult("original-result");
        RemoteRetryer retryer = new RemoteRetryer(configuration, new TestMethodInvocation(method),
                retryOnMethod, context);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        Object result = retryer.retry();

        assertEquals("original-result", result);
        assertEquals(1, access.saveCount);
        assertEquals(0, RetryTaskCache.size(), "事务提交前不应持有调度占位");
        assertEquals(1, TransactionSynchronizationManager.getSynchronizations().size());
        assertEquals(0, delayQueueSize());
        assertEquals(0, access.databaseReadCount.get());
        for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            synchronization.afterCommit();
        }
        assertEquals(1, RetryTaskCache.size(), "事务提交后应立即持有调度占位");
        assertEquals(88L, access.savedTask.getId());
    }

    @Test
    void retry_withoutActiveTransaction_enqueuesImmediately() throws Throwable {
        RecordingRetryTaskAccess access = new RecordingRetryTaskAccess();
        RemoteRetryer retryer = retryer(access);

        retryer.retry();

        assertEquals(1, RetryTaskCache.size());
        assertEquals(88L, access.savedTask.getId());
    }

    @Test
    void retry_afterRollback_doesNotEnqueue() throws Throwable {
        RecordingRetryTaskAccess access = new RecordingRetryTaskAccess();
        RemoteRetryer retryer = retryer(access);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        retryer.retry();
        for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        }

        assertEquals(0, RetryTaskCache.size());
        assertEquals(0, delayQueueSize());
    }

    @Test
    void retry_whenActiveTaskConflictOccurs_propagatesWithoutScheduling() throws Throwable {
        RecordingRetryTaskAccess access = new RecordingRetryTaskAccess();
        IllegalStateException databaseCause = new IllegalStateException("duplicate active_dedup_key");
        access.saveFailure = new DuplicateActiveRetryTaskException(
                RemoteRetryerTest.class.getName() + "#retryableMethod", "remote-retry-key", databaseCause);
        RemoteRetryer retryer = retryer(access);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        DuplicateActiveRetryTaskException failure = assertThrows(DuplicateActiveRetryTaskException.class,
                retryer::retry);

        assertSame(access.saveFailure, failure);
        assertSame(databaseCause, failure.getCause());
        assertEquals(1, access.saveCount);
        assertEquals(0, access.databaseReadCount.get());
        assertEquals(0, TransactionSynchronizationManager.getSynchronizations().size());
        assertEquals(0, RetryTaskCache.size());
        assertEquals(0, delayQueueSize());
    }

    @Test
    void retry_whenFirstDelayIsLarge_doesNotWrapIntoThePast() throws Throwable {
        RecordingRetryTaskAccess access = new RecordingRetryTaskAccess();
        RetryConfiguration configuration = new TestRetryConfiguration(access);
        Method method = RemoteRetryerTest.class.getDeclaredMethod("overflowDelayMethod");
        RetryAttemptContext context = new RetryAttemptContext();
        context.setResult("original-result");
        RemoteRetryer retryer = new RemoteRetryer(configuration, new TestMethodInvocation(method),
                method.getAnnotation(RetryOnMethod.class), context);

        retryer.retry();

        assertEquals(1, access.saveCount);
        assertTrue(access.savedTask.getNextPlanTime().getTime() > System.currentTimeMillis());
    }

    @Test
    void retry_withInvalidMaxAttempt_doesNotPersistTask() throws Throwable {
        RecordingRetryTaskAccess access = new RecordingRetryTaskAccess();
        RetryConfiguration configuration = new TestRetryConfiguration(access);
        Method method = RemoteRetryerTest.class.getDeclaredMethod("invalidMaxAttemptMethod");
        RetryAttemptContext context = new RetryAttemptContext();
        context.setResult("original-result");
        RemoteRetryer retryer = new RemoteRetryer(configuration, new TestMethodInvocation(method),
                method.getAnnotation(RetryOnMethod.class), context);

        assertThrows(RetryException.class, retryer::retry);
        assertEquals(0, access.saveCount);
    }

    @Test
    void retry_withInvalidInterval_doesNotPersistTask() throws Throwable {
        RecordingRetryTaskAccess access = new RecordingRetryTaskAccess();
        RetryConfiguration configuration = new TestRetryConfiguration(access);
        Method method = RemoteRetryerTest.class.getDeclaredMethod("invalidIntervalMethod");
        RetryAttemptContext context = new RetryAttemptContext();
        context.setResult("original-result");
        RemoteRetryer retryer = new RemoteRetryer(configuration, new TestMethodInvocation(method),
                method.getAnnotation(RetryOnMethod.class), context);

        assertThrows(RetryException.class, retryer::retry);
        assertEquals(0, access.saveCount);
    }

    @Test
    void retry_withInvalidFirstDelay_doesNotPersistTask() throws Throwable {
        // 三条校验分支之一：此前 maxAttempt 与 intervalSecond 各有用例，
        // 唯独 firstDelaySecond <= 0 这条没有，删掉它现有测试仍全绿
        RecordingRetryTaskAccess access = new RecordingRetryTaskAccess();
        RetryConfiguration configuration = new TestRetryConfiguration(access);
        Method method = RemoteRetryerTest.class.getDeclaredMethod("invalidFirstDelayMethod");
        RetryAttemptContext context = new RetryAttemptContext();
        context.setResult("original-result");
        RemoteRetryer retryer = new RemoteRetryer(configuration, new TestMethodInvocation(method),
                method.getAnnotation(RetryOnMethod.class), context);

        assertThrows(RetryException.class, retryer::retry);
        assertEquals(0, access.saveCount);
    }

    @Test
    void retry_withNegativeFirstDelay_doesNotPersistTask() throws Throwable {
        // 负数方向单独一条：与 0 分属校验表达式的不同取值语义
        RecordingRetryTaskAccess access = new RecordingRetryTaskAccess();
        RetryConfiguration configuration = new TestRetryConfiguration(access);
        Method method = RemoteRetryerTest.class.getDeclaredMethod("negativeFirstDelayMethod");
        RetryAttemptContext context = new RetryAttemptContext();
        context.setResult("original-result");
        RemoteRetryer retryer = new RemoteRetryer(configuration, new TestMethodInvocation(method),
                method.getAnnotation(RetryOnMethod.class), context);

        assertThrows(RetryException.class, retryer::retry);
        assertEquals(0, access.saveCount);
    }

    private static RemoteRetryer retryer(RecordingRetryTaskAccess access) throws NoSuchMethodException {
        RetryConfiguration configuration = new TestRetryConfiguration(access);
        Method method = RemoteRetryerTest.class.getDeclaredMethod("retryableMethod", String.class);
        RetryAttemptContext context = new RetryAttemptContext();
        context.setResult("original-result");
        return new RemoteRetryer(configuration, new TestMethodInvocation(method),
                method.getAnnotation(RetryOnMethod.class), context);
    }

    @SuppressWarnings("unused")
    @RetryOnMethod(maxAttempt = 3, firstDelaySecond = 1,
            nextPlanTimeStragy = NextPlanTimeStrategyEnum.FIXED)
    private void retryableMethod(String parameter) {
    }

    @SuppressWarnings("unused")
    @RetryOnMethod(maxAttempt = 1, firstDelaySecond = Integer.MAX_VALUE, intervalSecond = 1)
    private void overflowDelayMethod() {
    }

    @SuppressWarnings("unused")
    @RetryOnMethod(maxAttempt = 0, firstDelaySecond = 1, intervalSecond = 1)
    private void invalidMaxAttemptMethod() {
    }

    @SuppressWarnings("unused")
    @RetryOnMethod(maxAttempt = 1, firstDelaySecond = 1, intervalSecond = 0)
    private void invalidIntervalMethod() {
    }
    @SuppressWarnings("unused")
    @RetryOnMethod(maxAttempt = 1, firstDelaySecond = 0, intervalSecond = 1)
    private void invalidFirstDelayMethod() {
    }

    @SuppressWarnings("unused")
    @RetryOnMethod(maxAttempt = 1, firstDelaySecond = -5, intervalSecond = 1)
    private void negativeFirstDelayMethod() {
    }


    private static int delayQueueSize() throws ReflectiveOperationException {
        Field field = SimpleContainer.class.getDeclaredField("delayQueue");
        field.setAccessible(true);
        return ((DelayQueue<?>) field.get(null)).size();
    }

    private static final class TestMethodInvocation implements MethodInvocation {
        private final Method method;

        TestMethodInvocation(Method method) {
            this.method = method;
        }

        @Override
        public Method getMethod() {
            return method;
        }

        @Override
        public Object[] getArguments() {
            return new Object[]{"payload"};
        }

        @Override
        public Object proceed() {
            return null;
        }

        @Override
        public Object getThis() {
            return this;
        }

        @Override
        public AccessibleObject getStaticPart() {
            return method;
        }
    }

    private static class EmptyRetryConfiguration implements RetryConfiguration {
        private final RetryTaskAccess access;

        EmptyRetryConfiguration() {
            this(new RecordingRetryTaskAccess());
        }

        EmptyRetryConfiguration(RetryTaskAccess access) {
            this.access = access;
        }

        @Override
        public RetryTaskAccess getRetryTaskAcess() {
            return access;
        }

        @Override
        public Identifier getIdentifier() {
            return (taskCode, parameters) -> "remote-retry-key";
        }

        @Override
        public SmartSerializer getSmartSerializer() {
            return new SmartSerializer() {
                @Override
                public String serializer(Method method, Object[] args) {
                    return "serialized";
                }

                @Override
                public Object[] deSerializer(Method method, String value) {
                    return new Object[0];
                }
            };
        }
    }

    private static final class TestRetryConfiguration extends EmptyRetryConfiguration {
        TestRetryConfiguration(RetryTaskAccess access) {
            super(access);
        }
    }

    private static class RecordingRetryTaskAccess implements RetryTaskAccess {
        private int saveCount;
        private final AtomicInteger databaseReadCount = new AtomicInteger();
        private RetryTask savedTask;
        private RuntimeException saveFailure;

        @Override
        public long saveRetryTask(RetryTask retryTask) {
            saveCount++;
            savedTask = retryTask;
            if (saveFailure != null) {
                throw saveFailure;
            }
            return 88L;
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
            databaseReadCount.incrementAndGet();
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
