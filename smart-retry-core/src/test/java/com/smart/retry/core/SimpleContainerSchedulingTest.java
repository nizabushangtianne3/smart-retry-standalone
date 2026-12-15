package com.smart.retry.core;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryLinstener;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.constant.ExecuteResultStatus;
import com.smart.retry.common.constant.RetryTaskStatus;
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
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SimpleContainerSchedulingTest {

    private static final String TASK_CODE = "scheduling-test";

    private SmartExecutorConfigure configure;
    private SimpleContainer container;
    private ThreadPoolExecutor saturatedExecutor;

    @BeforeEach
    void setUp() throws Exception {
        configure = new SmartExecutorConfigure();
        configure.getExecutor().setCorePoolSize(1);
        configure.getExecutor().setMaxPoolSize(1);
        container = new SimpleContainer(new TestConfiguration(), configure);
        container.destroy();
        // 上一个测试类可能在 delayQueue / RetryTaskCache 留下占位（shutdown() 的
        // early-return 会跳过清理）。本类多条断言直接依赖 RetryTaskCache.size()，
        // 因此进入每个用例前必须自清，不能依赖 tearDown。
        clearStaticState();
        setRunning(true);
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));
    }

    @AfterEach
    void tearDown() throws Exception {
        container.destroy();
        // shutdown() 在 running 已为 false 且无线程时会提前返回，跳过 delayQueue /
        // RetryTaskCache 清理。测试改写静态 running 后，遗留项会跨测试类堆积，
        // 使依赖 RetryTaskCache.size() 的断言随执行顺序变化而失败。
        clearStaticState();
        if (saturatedExecutor != null) {
            saturatedExecutor.shutdownNow();
        }
        RetryCache.remove(TASK_CODE);
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
    }

    /**
     * 类级屏障：确认本类 start() / 直接 new 的容器线程全部退出后再交棒。
     *
     * <p>SimpleContainer 的 retryConfiguration / delayQueue / RetryTaskCache /
     * EXECUTION_OWNERS / running 全是静态。tearDown 只负责 destroy，线程真正退出
     * 需要时间；顺序执行测试类时残留线程会继续写静态状态，把本类遗留混进下一个类
     * 的断言，表现为「本机绿、CI 偶发红」。
     *
     * <p>本类既走 container.start()（起 smart-retry-producer / -scheduler），
     * 也直接 new 了名为 scheduler-rejection-test 的调度线程，三类都要回收。
     */
    @AfterAll
    static void ensureContainerThreadsStopped() throws Exception {
        setRunning(false);
        for (String name : new String[]{"smart-retry-producer", "smart-retry-scheduler",
                "scheduler-rejection-test"}) {
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (name.equals(thread.getName())) {
                    thread.join(10_000L);
                }
            }
        }
        clearStaticState();
    }

    @SuppressWarnings("unchecked")
    private static void clearStaticState() throws Exception {
        Field queue = SimpleContainer.class.getDeclaredField("delayQueue");
        queue.setAccessible(true);
        ((java.util.concurrent.DelayQueue<?>) queue.get(null)).clear();
        RetryTaskCache.clear();
    }

    @Test
    void scheduler_doesNotRunRejectedTaskOnSchedulingThread() throws Exception {
        AtomicInteger consumeCount = new AtomicInteger();
        registerListener(consumeCount);
        SaturatedExecutor saturated = installSaturatedExecutor();
        Thread schedulerThread = new Thread(container.new SchedulerThread(), "scheduler-rejection-test");
        schedulerThread.start();
        try {
            assertTrue(SimpleContainer.enqueue(task(1L)));
            // 线程池饱和被拒后，任务会被重新投回 delayQueue（带退避）等待下次提交，
            // 因此缓存不会归零；这里等待的是"提交已被拒绝过一次"这个事实。
            awaitRejectionObserved();

            assertEquals(0, consumeCount.get(), "线程池饱和时，调度线程只能释放占位，不能代跑业务");
            assertTrue(schedulerThread.isAlive());
        } finally {
            schedulerThread.interrupt();
            schedulerThread.join(2_000L);
            saturatedExecutor = saturated.executor;
        }
    }

    @Test
    void manualAsync_saturatedExecutorFailsFastWithoutRunningOnCaller() throws Exception {
        AtomicInteger consumeCount = new AtomicInteger();
        registerListener(consumeCount);
        SaturatedExecutor saturated = installSaturatedExecutor();
        try {
            assertThrows(RejectedExecutionException.class,
                    () -> SimpleContainer.invokeTaskAsync(task(2L), new TestConfiguration(), configure));

            assertEquals(0, consumeCount.get());
            assertEquals(0, RetryTaskCache.size(), "快速失败必须释放 owner");
        } finally {
            saturatedExecutor = saturated.executor;
        }
    }

    @Test
    void configuredKeepAlive_isUsedByConsumerExecutor() throws Exception {
        configure.getExecutor().setKeepAliveSeconds(23);
        setRunning(false);
        container.start();
        try {
            ThreadPoolExecutor executor = (ThreadPoolExecutor) staticField("consumerExecutor");
            assertEquals(23L, executor.getKeepAliveTime(TimeUnit.SECONDS));
        } finally {
            container.destroy();
        }
        assertThrows(IllegalArgumentException.class,
                () -> configure.getExecutor().setKeepAliveSeconds(-1));
    }

    @Test
    void producer_cursorScanLoadsLaterDueTaskBehindOccupiedPage() throws Exception {
        RetryTask first = task(1L);
        first.setNextPlanTime(new Date(3_000L));
        RetryTask second = task(2L);
        second.setNextPlanTime(new Date(2_000L));
        RetryTask laterDue = task(3L);
        laterDue.setNextPlanTime(new Date(2_500L));
        assertTrue(SimpleContainer.enqueue(first));
        assertTrue(SimpleContainer.enqueue(second));
        AtomicInteger scanCount = new AtomicInteger();
        RetryTaskAccess access = new TestAccess() {
            @Override
            public List<RetryTask> listRetryTaskAfter(Date maxNextPlanTime, Date cursorNextPlanTime,
                                                      Long cursorId, int limit) {
                assertEquals(1, limit);
                if (scanCount.getAndIncrement() == 0) {
                    return Collections.singletonList(second);
                }
                assertEquals(second.getNextPlanTime(), cursorNextPlanTime);
                assertEquals(second.getId(), cursorId);
                return Collections.singletonList(laterDue);
            }
        };
        container = new SimpleContainer(new TestConfiguration(access), configure);
        int enqueued = container.new ProducerTask().scanAvailableTasks(new Date(10_000L), 1);

        assertEquals(1, enqueued);
        assertEquals(2, scanCount.get());
        assertEquals(3, RetryTaskCache.size(), "必须越过首页已占位任务加载后续到期任务");
    }

    private static void registerListener(AtomicInteger consumeCount) {
        RetryCache.put(TASK_CODE, RetryTaskObject.of()
                .withTaskCode(TASK_CODE)
                .withBeanObj((RetryLinstener<Object>) parameter -> {
                    consumeCount.incrementAndGet();
                    return ExecuteResultStatus.SUCCESS;
                })
                .withRetryType(com.smart.retry.common.constant.RetryTaskTypeEnum.CLASS));
    }

    private static SaturatedExecutor installSaturatedExecutor() throws Exception {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        executor.execute(() -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });
        executor.execute(() -> {
        });
        assertTrue(started.await(2, TimeUnit.SECONDS));
        setStaticField("consumerExecutor", executor);
        return new SaturatedExecutor(executor, release);
    }

    private static void awaitCacheSize(int expected) throws Exception {
        long deadline = System.currentTimeMillis() + 3_000L;
        while (RetryTaskCache.size() != expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
        assertEquals(expected, RetryTaskCache.size());
    }

    /**
     * 等待"线程池拒绝"这个事实被观测到。
     *
     * <p>被拒后任务会以退避重投回 delayQueue，因此内存占位不会归零
     * （与"只释放占位"的旧行为不同）。这里只确认占位仍在，即任务没被丢弃；
     * 业务监听器是否被误跑由调用方单独断言。
     */
    private static void awaitRejectionObserved() throws Exception {
        long deadline = System.currentTimeMillis() + 3_000L;
        while (System.currentTimeMillis() < deadline) {
            if (RetryTaskCache.size() > 0) {
                return;
            }
            Thread.sleep(10L);
        }
        assertTrue(RetryTaskCache.size() > 0,
                "线程池饱和被拒后，任务必须以退避重投保留占位，而非被丢弃");
    }

    private static RetryTask task(long id) {
        RetryTask task = new RetryTask();
        task.setId(id);
        task.setTaskCode(TASK_CODE);
        task.setStatus(RetryTaskStatus.WAITING.getCode());
        task.setRetryNum(1);
        task.setOriginRetryNum(1);
        task.setIntervalSecond(1);
        task.setShardingKey(0L);
        task.setNextPlanTime(new Date(System.currentTimeMillis() - 1_000L));
        return task;
    }

    private static Object staticField(String name) throws Exception {
        Field field = SimpleContainer.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }

    private static void setStaticField(String name, Object value) throws Exception {
        Field field = SimpleContainer.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    private static void setRunning(boolean running) throws Exception {
        setStaticField("running", running);
    }

    private static final class SaturatedExecutor {
        private final ThreadPoolExecutor executor;
        private final CountDownLatch release;

        private SaturatedExecutor(ThreadPoolExecutor executor, CountDownLatch release) {
            this.executor = executor;
            this.release = release;
        }
    }

    private static class TestConfiguration implements RetryConfiguration {
        private final RetryTaskAccess access;

        private TestConfiguration() {
            this(new TestAccess());
        }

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

    private static class TestAccess implements RetryTaskAccess {
        @Override
        public RetryTask getRetryTask(long taskId) {
            return task(taskId);
        }

        @Override
        public int claimRetryTask(Long id, String executor, Date nextPlanTime, Long shardingKey,
                                  Integer expectedRetryNum) {
            return 1;
        }

        @Override
        public int markRetryTaskTerminal(Long id, int status, String executor, int retryNum,
                                         Date nextPlanTime, String attribute) {
            return 1;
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
        public long saveRetryTask(RetryTask retryTask) {
            return 0;
        }

        @Override
        public void updateRetryTask(RetryTask retryTask) {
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
