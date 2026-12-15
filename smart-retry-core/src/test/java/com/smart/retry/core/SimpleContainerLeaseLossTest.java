package com.smart.retry.core;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryLinstener;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.constant.ExecuteResultStatus;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.constant.RetryTaskTypeEnum;
import com.smart.retry.common.exception.RetryTaskPersistenceException;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.model.RetryTaskObject;
import com.smart.retry.common.serializer.SmartSerializer;
import com.smart.retry.core.cache.RetryCache;
import com.smart.retry.core.config.SmartExecutorConfigure;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SimpleContainerLeaseLossTest {

    private static final String TASK_CODE = "lease-loss-test";

    private SimpleContainer container;

    @BeforeEach
    void setUp() throws Exception {
        SmartExecutorConfigure configure = new SmartExecutorConfigure();
        configure.setTaskFindInterval(1);
        configure.getExecutor().setCorePoolSize(1);
        configure.getExecutor().setMaxPoolSize(1);
        container = new SimpleContainer(new EmptyRetryConfiguration(), configure);
        container.destroy();
        setRunning(true);
        RetryTaskCache.clear();
        clearDelayQueue();
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));
    }

    @AfterEach
    void tearDown() {
        container.destroy();
        RetryCache.remove(TASK_CODE);
    }

    /**
     * 类级屏障：确认本类 start() / 直接 new 的线程全部退出后再交棒。
     *
     * <p>SimpleContainer 的 retryConfiguration / delayQueue / RetryTaskCache /
     * EXECUTION_OWNERS / running 全是静态，线程生命周期跨越测试类。tearDown 只负责
     * destroy，且用例内的 join(2000) 在上限内未退出时不会报错；残留线程会继续写
     * 静态状态，把本类遗留混进下一个类的断言，表现为「本机绿、CI 偶发红」。
     *
     * <p>本类既走 container.start()（起 smart-retry-producer / -scheduler），也直接
     * new Thread 包 ConsumerTask 与 SchedulerThread 驱动，全部在此回收。
     */
    @AfterAll
    static void ensureContainerThreadsStopped() throws Exception {
        Field running = SimpleContainer.class.getDeclaredField("running");
        running.setAccessible(true);
        running.setBoolean(null, false);
        for (String name : new String[]{"smart-retry-producer", "smart-retry-scheduler"}) {
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (name.equals(thread.getName())) {
                    thread.join(10_000L);
                }
            }
        }
    }

    @Test
    void terminalWriteRejected_doesNotRescheduleStaleTask() throws Exception {
        AtomicInteger consumeCount = new AtomicInteger();
        RetryLinstener<TestParam> listener = param -> {
            consumeCount.incrementAndGet();
            return ExecuteResultStatus.FAIL;
        };
        assertLeaseLossSkipsReschedule(listener, consumeCount);
    }

    @Test
    void businessFailureAndTerminalWriteRejected_doesNotRescheduleStaleTask() throws Exception {
        AtomicInteger consumeCount = new AtomicInteger();
        RetryLinstener<TestParam> listener = param -> {
            consumeCount.incrementAndGet();
            throw new IllegalStateException("business failure");
        };
        assertLeaseLossSkipsReschedule(listener, consumeCount);
    }

    @Test
    void nullTaskObjectWriteRejected_doesNotRescheduleStaleTask() throws Exception {
        RetryTask task = newTask();
        RetryCache.remove(TASK_CODE);
        LeaseLosingRetryTaskAccess access = new LeaseLosingRetryTaskAccess(task) {
            @Override
            public int markRetryTaskTerminal(Long id, int status, String executor, int retryNum,
                                             Date nextPlanTime, String attribute) {
                RetryCache.put(TASK_CODE, RetryTaskObject.of()
                        .withTaskCode(TASK_CODE)
                        .withBeanObj((RetryLinstener<TestParam>) param -> ExecuteResultStatus.SUCCESS)
                        .withRetryType(RetryTaskTypeEnum.CLASS));
                return 0;
            }
        };

        SimpleContainer.ConsumerTask consumer = new SimpleContainer.ConsumerTask(task,
                new EmptyRetryConfiguration(access));
        consumer.run();

        assertNull(consumer.getResult());
        assertEquals(0, RetryTaskCache.size());
        assertEquals(0, delayQueueSize());
    }

    @Test
    void staleConsumerDoesNotReleaseNewerOwnersPlaceholder() throws Exception {
        RetryTask task = newTask();
        RetryTaskCache.tryMark(SimpleContainer.getUniqueKey(task));

        CountDownLatch businessStarted = new CountDownLatch(1);
        CountDownLatch allowBusinessReturn = new CountDownLatch(1);
        CountDownLatch newerOwnerMarked = new CountDownLatch(1);
        RetryCache.put(TASK_CODE, RetryTaskObject.of()
                .withTaskCode(TASK_CODE)
                .withBeanObj((RetryLinstener<TestParam>) param -> {
                    businessStarted.countDown();
                    await(allowBusinessReturn);
                    RetryTaskCache.unmark(SimpleContainer.getUniqueKey(task));
                    assertTrue(RetryTaskCache.tryMark(SimpleContainer.getUniqueKey(task)));
                    newerOwnerMarked.countDown();
                    return ExecuteResultStatus.FAIL;
                })
                .withRetryType(RetryTaskTypeEnum.CLASS));

        LeaseLosingRetryConfiguration configuration = new LeaseLosingRetryConfiguration(task);
        Thread consumer = new Thread(new SimpleContainer.ConsumerTask(task, configuration));
        consumer.start();
        assertTrue(businessStarted.await(2, TimeUnit.SECONDS));
        allowBusinessReturn.countDown();
        assertTrue(newerOwnerMarked.await(2, TimeUnit.SECONDS));
        consumer.join(2000);

        assertFalse(consumer.isAlive());
        assertEquals(1, RetryTaskCache.size(),
                "失去租约的旧执行方不能释放新执行方刚建立的占位");
    }

    @Test
    void stoppedExecutorSubmissionWithMissingTaskDoesNotLeakExecutionPlaceholder() throws Exception {
        RetryTaskCache.clear();
        RetryTask task = newTask();
        RetryCache.put(TASK_CODE, RetryTaskObject.of()
                .withTaskCode(TASK_CODE)
                .withBeanObj((RetryLinstener<TestParam>) param -> ExecuteResultStatus.SUCCESS)
                .withRetryType(RetryTaskTypeEnum.CLASS));
        SmartExecutorConfigure configure = new SmartExecutorConfigure();
        configure.getExecutor().setCorePoolSize(1);
        configure.getExecutor().setMaxPoolSize(1);
        Field executorField = SimpleContainer.class.getDeclaredField("consumerExecutor");
        executorField.setAccessible(true);
        ThreadPoolExecutor stoppedExecutor = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
        stoppedExecutor.shutdown();
        executorField.set(null, stoppedExecutor);
        assertThrows(RejectedExecutionException.class,
                () -> SimpleContainer.invokeTaskAsync(task, new EmptyRetryConfiguration(), configure));

        assertEquals(0, RetryTaskCache.size(), "已关闭线程池拒绝执行时必须释放已认领的内存占位");
    }

    @Test
    void manualAsyncWithStoppedExecutorRejectsWithoutRunningOnCaller() throws Exception {
        RetryTaskCache.clear();
        RetryTask task = newTask();
        AtomicInteger consumeCount = new AtomicInteger();
        RetryCache.put(TASK_CODE, RetryTaskObject.of()
                .withTaskCode(TASK_CODE)
                .withBeanObj((RetryLinstener<TestParam>) param -> {
                    consumeCount.incrementAndGet();
                    return ExecuteResultStatus.SUCCESS;
                })
                .withRetryType(RetryTaskTypeEnum.CLASS));
        SmartExecutorConfigure configure = new SmartExecutorConfigure();
        Field executorField = SimpleContainer.class.getDeclaredField("consumerExecutor");
        executorField.setAccessible(true);
        ThreadPoolExecutor stoppedExecutor = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
        stoppedExecutor.shutdown();
        executorField.set(null, stoppedExecutor);

        assertThrows(RejectedExecutionException.class, () -> SimpleContainer.invokeTaskAsync(
                task, new LeaseLosingRetryConfiguration(task), configure));

        assertEquals(0, consumeCount.get(), "关闭线程池后不得在调用线程执行手动补偿");
        assertEquals(0, RetryTaskCache.size(), "快速失败后必须释放执行占位");
    }

    @Test
    void terminalWriteFailure_releasesOwnerAndDoesNotReturnSuccessOrRequeue() throws Exception {
        RetryTask task = newTask();
        RetryCache.put(TASK_CODE, RetryTaskObject.of()
                .withTaskCode(TASK_CODE)
                .withBeanObj((RetryLinstener<TestParam>) param -> ExecuteResultStatus.SUCCESS)
                .withRetryType(RetryTaskTypeEnum.CLASS));
        IllegalStateException databaseFailure = new IllegalStateException("database unavailable");
        LeaseLosingRetryTaskAccess access = new LeaseLosingRetryTaskAccess(task) {
            @Override
            public int markRetryTaskTerminal(Long id, int status, String executor, int retryNum,
                                             Date nextPlanTime, String attribute) {
                throw databaseFailure;
            }
        };

        SimpleContainer.ConsumerTask consumer = new SimpleContainer.ConsumerTask(
                task, new EmptyRetryConfiguration(access));

        RetryTaskPersistenceException failure = assertThrows(RetryTaskPersistenceException.class, consumer::run);
        assertSameCause(databaseFailure, failure);
        assertNull(consumer.getResult());
        assertEquals(0, RetryTaskCache.size());
        assertEquals(0, delayQueueSize());
    }

    private static void assertSameCause(Throwable expected, Throwable actual) {
        org.junit.jupiter.api.Assertions.assertSame(expected, actual.getCause());
    }

    @Test
    void staleScheduledEntryDoesNotConsumeOrReleaseNewerExecution() throws Exception {
        RetryTask task = newTask();
        assertTrue(SimpleContainer.enqueue(task));
        CountDownLatch businessStarted = new CountDownLatch(1);
        CountDownLatch allowBusinessReturn = new CountDownLatch(1);
        AtomicInteger consumeCount = new AtomicInteger();
        RetryCache.put(TASK_CODE, RetryTaskObject.of()
                .withTaskCode(TASK_CODE)
                .withBeanObj((RetryLinstener<TestParam>) param -> {
                    consumeCount.incrementAndGet();
                    businessStarted.countDown();
                    await(allowBusinessReturn);
                    return ExecuteResultStatus.SUCCESS;
                })
                .withRetryType(RetryTaskTypeEnum.CLASS));
        LeaseLosingRetryConfiguration configuration = new LeaseLosingRetryConfiguration(task);
        Thread consumer = new Thread(new SimpleContainer.ConsumerTask(task, configuration));
        consumer.start();
        assertTrue(businessStarted.await(2, TimeUnit.SECONDS));
        SimpleContainer.SchedulerThread scheduler = container.new SchedulerThread();
        Field executorField = SimpleContainer.class.getDeclaredField("consumerExecutor");
        executorField.setAccessible(true);
        executorField.set(null, null);
        Thread schedulerRunner = new Thread(scheduler);
        schedulerRunner.start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (delayQueueSize() != 0 && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertEquals(0, delayQueueSize(), "调度线程应已消费旧队列项");
            assertEquals(1, RetryTaskCache.size(), "旧调度项不得释放正在执行的新占位");
            RetryTaskCache.unmark(SimpleContainer.getUniqueKey(task));
            assertTrue(RetryTaskCache.tryMark(SimpleContainer.getUniqueKey(task)),
                    "模拟后续执行方建立新占位");
            allowBusinessReturn.countDown();
            consumer.join(2000);

            assertFalse(consumer.isAlive());
            assertEquals(1, RetryTaskCache.size(),
                    "被手动接管后留下的旧调度项不得清理新执行方的占位");
            assertEquals(1, consumeCount.get());
        } finally {
            allowBusinessReturn.countDown();
            container.destroy();
            schedulerRunner.interrupt();
            consumer.interrupt();
            schedulerRunner.join(2000);
            consumer.join(2000);
        }
    }

    private RetryTask newTask() {
        RetryTask task = new RetryTask();
        task.setId(42L);
        task.setTaskCode(TASK_CODE);
        task.setUniqueKey("same-task");
        task.setStatus(RetryTaskStatus.WAITING.getCode());
        task.setRetryNum(3);
        task.setIntervalSecond(10);
        task.setNextPlanTime(new Date());
        task.setShardingKey(0L);
        return task;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(2, TimeUnit.SECONDS));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError(ex);
        }
    }

    private void assertLeaseLossSkipsReschedule(RetryLinstener<TestParam> listener,
                                                AtomicInteger consumeCount) throws Exception {
        RetryCache.put(TASK_CODE, RetryTaskObject.of()
                .withTaskCode(TASK_CODE)
                .withBeanObj(listener)
                .withRetryType(RetryTaskTypeEnum.CLASS));

        RetryTask task = newTask();
        RetryTaskCache.tryMark(SimpleContainer.getUniqueKey(task));

        LeaseLosingRetryConfiguration configuration = new LeaseLosingRetryConfiguration(task);
        SimpleContainer.ConsumerTask consumer = new SimpleContainer.ConsumerTask(task, configuration);
        consumer.run();

        assertEquals(1, consumeCount.get());
        assertNull(consumer.getResult());
        assertEquals(0, RetryTaskCache.size());
        assertEquals(0, delayQueueSize());
    }

    private static int delayQueueSize() throws Exception {
        Field field = SimpleContainer.class.getDeclaredField("delayQueue");
        field.setAccessible(true);
        return ((DelayQueue<?>) field.get(null)).size();
    }

    private static void clearDelayQueue() throws Exception {
        Field field = SimpleContainer.class.getDeclaredField("delayQueue");
        field.setAccessible(true);
        ((DelayQueue<?>) field.get(null)).clear();
    }

    private static void setRunning(boolean value) throws Exception {
        Field field = SimpleContainer.class.getDeclaredField("running");
        field.setAccessible(true);
        field.setBoolean(null, value);
    }

    private static final class TestParam {
    }

    private static class EmptyRetryConfiguration implements RetryConfiguration {
        private final RetryTaskAccess access;

        EmptyRetryConfiguration() {
            this(new EmptyRetryTaskAccess());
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
            return null;
        }

        @Override
        public SmartSerializer getSmartSerializer() {
            return null;
        }
    }

    private static final class LeaseLosingRetryConfiguration extends EmptyRetryConfiguration {
        LeaseLosingRetryConfiguration(RetryTask task) {
            super(new LeaseLosingRetryTaskAccess(task));
        }
    }

    private static class EmptyRetryTaskAccess implements RetryTaskAccess {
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

    private static class LeaseLosingRetryTaskAccess extends EmptyRetryTaskAccess {
        private final RetryTask task;

        LeaseLosingRetryTaskAccess(RetryTask task) {
            this.task = task;
        }

        @Override
        public RetryTask getRetryTask(long taskId) {
            return task;
        }

        @Override
        public int claimRetryTask(Long id, String executor, Date nextPlanTime, Long shardingKey, Integer expectedRetryNum) {
            return 1;
        }
    }
}
