package com.smart.retry.core;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.serializer.SmartSerializer;
import com.smart.retry.core.config.SmartExecutorConfigure;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 守卫线程池拒绝后的重投行为。
 *
 * <p>SchedulerThread 从 delayQueue 取走任务后提交 consumerExecutor，被
 * RejectedExecutionException 拒绝时必须立即重投入队。若只释放占位，
 * 任务要等 ProducerTask 下一轮（taskFindInterval 默认 20s，且该轮可能因内存槽位
 * 不足整轮跳过）才被捞回，饱和场景下会形成延迟堆积。
 *
 * <p>第一个用例刻意让 SchedulerThread 真实跑起来并命中 catch 分支，而不是直接反射
 * 调用 requeueAfterRejection：后者绕过了 catch 接线，无法证明"被拒后重投"真的接在
 * SchedulerThread 上，改动回归时不会变红。
 */
class SimpleContainerRejectionRequeueTest {

    private SmartExecutorConfigure configure;
    private SimpleContainer container;

    @BeforeEach
    void setUp() throws Exception {
        configure = new SmartExecutorConfigure();
        configure.setMaxInMemory(100);
        container = new SimpleContainer(new NoopConfiguration(), configure);

        // enqueue() 与 SchedulerThread 循环都以静态 running 为闸门，必须显式打开
        Field running = SimpleContainer.class.getDeclaredField("running");
        running.setAccessible(true);
        running.setBoolean(null, true);

        // 分片归属是 SchedulerThread 提交前的第一道检查，为空会走 release 分支而不是
        // 线程池拒绝分支。ShardingContextHolder 是静态的，其他测试类的 tearDown 会把
        // 它重置为空列表，因此必须在本类 setUp 显式声明归属。
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));

        clearStaticState();
    }

    @AfterEach
    void tearDown() throws Exception {
        container.destroy();
        clearStaticState();
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
    }

    @Test
    void rejectionRequeuesTaskThroughSchedulerThread() throws Exception {
        // 用一个 execute() 必抛 RejectedExecutionException 的池来驱动 catch 分支。
        // 这等价于线程池真实饱和（提交被拒），但行为确定：不依赖真实线程池的排队时序，
        // 也不会因"队列恰好未满"而偶尔不触发拒绝。SchedulerThread 仍是真实线程，
        // 保证 catch 里的重投接线被真正执行。
        ThreadPoolExecutor rejecting = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1)) {
            @Override
            public void execute(Runnable command) {
                throw new RejectedExecutionException("saturated for test");
            }
        };
        setStaticField("consumerExecutor", rejecting);
        Thread schedulerThread = new Thread(container.new SchedulerThread(),
                "rejection-requeue-scheduler");
        schedulerThread.setDaemon(true);
        schedulerThread.start();
        try {
            assertTrue(SimpleContainer.enqueue(expiredTask()), "入队必须成功");

            // 先等 SchedulerThread 把入队的这一条 take 走并提交被拒，再检测是否有
            // 重投项出现。若跳过 drained 阶段直接断言"队列非空"，会被 enqueue()
            // 自己刚放进去的那一条骗过——那与"被拒后重投"无关。
            assertTrue(awaitDrained(), "调度线程必须取走入队的任务");
            assertTrue(awaitRequeued(),
                    "线程池拒绝后任务必须重新回到 delayQueue，而非只释放占位");
            assertEquals(1, RetryTaskCache.size(), "重投必须保留内存占位，不得就地丢弃任务");
        } finally {
            schedulerThread.interrupt();
            schedulerThread.join(2_000L);
            rejecting.shutdownNow();
            container.destroy();
        }
    }

    @Test
    void requeuedTaskGetsBackoffSoSaturatedPoolDoesNotSpinBusy() throws Exception {
        RetryTask task = expiredTask();
        Object scheduled = scheduledTask(task);

        invokeRequeueAfterRejection(String.valueOf(task.getId()), scheduled);

        Object requeued = delayQueue().peek();
        assertTrue(requeued != null, "重投后 delayQueue 必须非空");
        long delayMillis = getDelayMillis(requeued);
        assertTrue(delayMillis > 0,
                "已过期任务原样重投会让 delay<=0 导致 take() 立刻返回并空转；"
                        + "重投必须带退避，实际 delay=" + delayMillis + "ms");
        assertTrue(delayMillis <= 60_000L,
                "退避不应长到失去即时恢复的意义，实际 delay=" + delayMillis + "ms");
    }

    private boolean awaitDrained() throws Exception {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (delayQueueSize() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
        return delayQueueSize() == 0;
    }

    private boolean awaitRequeued() throws Exception {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            if (delayQueueSize() > 0) {
                return true;
            }
            Thread.sleep(10L);
        }
        return false;
    }

    private void invokeRequeueAfterRejection(String key, Object scheduled) throws Exception {
        Method requeue = SimpleContainer.class.getDeclaredMethod(
                "requeueAfterRejection", String.class, scheduledTaskClass());
        requeue.setAccessible(true);
        try {
            requeue.invoke(null, key, scheduled);
        } catch (java.lang.reflect.InvocationTargetException wrapped) {
            throw (Exception) wrapped.getCause();
        }
    }

    private Class<?> scheduledTaskClass() throws ClassNotFoundException {
        return Class.forName("com.smart.retry.core.SimpleContainer$ScheduledTask");
    }

    private Object scheduledTask(RetryTask task) throws Exception {
        Constructor<?> ctor = scheduledTaskClass().getDeclaredConstructor(RetryTask.class, Object.class);
        ctor.setAccessible(true);
        return ctor.newInstance(task, new Object());
    }

    private long getDelayMillis(Object scheduledTask) throws Exception {
        Method getDelay = scheduledTaskClass().getMethod("getDelay", TimeUnit.class);
        return (Long) getDelay.invoke(scheduledTask, TimeUnit.MILLISECONDS);
    }

    @SuppressWarnings("unchecked")
    private DelayQueue delayQueue() throws Exception {
        Field queue = SimpleContainer.class.getDeclaredField("delayQueue");
        queue.setAccessible(true);
        return (DelayQueue) queue.get(null);
    }

    private int delayQueueSize() throws Exception {
        return delayQueue().size();
    }

    private void setStaticField(String name, Object value) throws Exception {
        Field field = SimpleContainer.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    /**
     * 清理跨测试类共享的静态状态。
     *
     * <p>shutdown() 在 running 已为 false 且无线程池时会提前 return，跳过
     * delayQueue / RetryTaskCache / EXECUTION_OWNERS 清理，遗留项会跨测试类堆积，
     * 使依赖 RetryTaskCache.size() 的断言随执行顺序变化而失败。
     */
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

    /** next_plan_time 已过期：这正是线程池饱和时被拒任务的典型状态 */
    private RetryTask expiredTask() {
        RetryTask task = new RetryTask();
        task.setTaskCode("rejection-requeue-test");
        task.setRetryNum(1);
        task.setShardingKey(0L);
        task.setStatus(com.smart.retry.common.constant.RetryTaskStatus.WAITING.getCode());
        task.setNextPlanTime(new Date(System.currentTimeMillis() - 60_000L));
        return task;
    }

    private static class NoopConfiguration implements RetryConfiguration {
        @Override
        public RetryTaskAccess getRetryTaskAcess() {
            return new NoopAccess();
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

    private static class NoopAccess implements RetryTaskAccess {
        @Override
        public RetryTask getRetryTask(long taskId) {
            return null;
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
