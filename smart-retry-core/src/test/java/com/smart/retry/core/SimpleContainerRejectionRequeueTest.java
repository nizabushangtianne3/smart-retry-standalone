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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.DelayQueue;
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
 * <p>第一个用例刻意走完整链路（真实 SchedulerThread + 饱和线程池），而不是
 * 直接反射调用 requeueAfterRejection：后者绕过了 catch 接线，无法证明
 * "被拒后重投"真的接在 SchedulerThread 上，改动回归时不会变红。
 */
class SimpleContainerRejectionRequeueTest {

    private SmartExecutorConfigure configure;
    private SimpleContainer container;

    @BeforeEach
    void setUp() throws Exception {
        configure = new SmartExecutorConfigure();
        configure.setMaxInMemory(100);
        container = new SimpleContainer(new NoopConfiguration(), configure);
        // 分片归属是 SchedulerThread 提交前的第一道检查，为空会走 release 分支
        // 而不是走线程池拒绝分支。ShardingContextHolder 是静态的，其他测试类
        // 的 tearDown 会把它重置为空列表，因此必须在本类 setUp 显式声明归属。
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));


        Field running = SimpleContainer.class.getDeclaredField("running");
        running.setAccessible(true);
        running.setBoolean(null, true);

        delayQueue().clear();
        EXECUTION_OWNERS().clear();
        RetryTaskCache.clear();
    }

    @AfterEach
    void tearDown() throws Exception {
        container.destroy();
        delayQueue().clear();
        EXECUTION_OWNERS().clear();
        RetryTaskCache.clear();
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
    }

    @Test
    void rejectionRequeuesTaskThroughSchedulerThread() throws Exception {
        CountDownLatch blocked = new CountDownLatch(1);
        installSaturatedExecutor(blocked);
        Thread schedulerThread = startSchedulerThread();
        try {
            assertTrue(SimpleContainer.enqueue(expiredTask()), "入队必须成功");

            // 入队的这一条会被 SchedulerThread take() 取走并提交，随后因线程池饱和被拒。
            // 因此不能简单断言"队列非空"——刚入队时它本来就非空。这里等到队列被取空，
            // 再检测是否有新的重投项出现，才能真正证明"被拒后重投"发生在调度链路上。
            awaitDrained();

            assertTrue(awaitRequeued(),
                    "线程池饱和被拒后，任务必须重新回到 delayQueue，而非只释放占位");
            assertEquals(1, RetryTaskCache.size(), "重投必须保留内存占位，不得就地丢弃任务");
            assertTrue(schedulerThread.isAlive(), "重投不得让调度线程退出");
        } finally {
                schedulerThread.interrupt();
                schedulerThread.join(2_000L);
                blocked.countDown();
            }
        }

    private void awaitDrained() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (delayQueueSize() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
        assertTrue(delayQueueSize() == 0, "调度线程必须取走入队的任务");
    }

    @SuppressWarnings("unchecked")
    private static java.util.concurrent.ConcurrentMap<String, Object> EXECUTION_OWNERS() throws Exception {
        Field field = SimpleContainer.class.getDeclaredField("EXECUTION_OWNERS");
        field.setAccessible(true);
        return (java.util.concurrent.ConcurrentMap<String, Object>) field.get(null);
    }

    private boolean awaitRequeued() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline) {
            if (delayQueueSize() > 0) {
                return true;
            }
            Thread.sleep(10L);
        }
        return false;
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

    /** 构造饱和线程池：占用唯一工作线程并填满容量为 1 的队列，使任何提交都被拒绝。 */
    private void installSaturatedExecutor(CountDownLatch blocked) throws Exception {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
        CountDownLatch workerStarted = new CountDownLatch(1);
        setStaticField("consumerExecutor", executor);
        // 占住唯一线程，并把容量为 1 的队列也填满：此后 execute() 必然走 AbortPolicy。
        // workerStarted 保证工作线程确实已被占住（而不是还在启动中），否则调度线程
        // 可能在线程未忙时提交成功，导致本次测试根本不会走到拒绝分支。
        executor.execute(() -> {
            workerStarted.countDown();
            try {
                blocked.await();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(workerStarted.await(2, TimeUnit.SECONDS), "工作线程必须已被占住");
        // 第二条只用于填满容量为 1 的队列。它自身要等 worker 空闲才会运行，
        // 因此不能在其 lambda 内计数；只要能成功入队（未抛 RejectedExecutionException），
        // 队列即已填满。
        executor.execute(() -> {
        });
        assertEquals(1, executor.getQueue().size(), "饱和状态必须已建立：工作线程占用中且队列已满");
        assertEquals(1, executor.getQueue().size(), "饱和状态必须已建立");
    }

    private Thread startSchedulerThread() {
        Thread schedulerThread = new Thread(container.new SchedulerThread(), "rejection-requeue-scheduler");
        schedulerThread.start();
        return schedulerThread;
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
    private DelayQueue delayQueue() {
        try {
            Field queue = SimpleContainer.class.getDeclaredField("delayQueue");
            queue.setAccessible(true);
            return (DelayQueue) queue.get(null);
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private int delayQueueSize() {
        return delayQueue().size();
    }

    private void setStaticField(String name, Object value) throws Exception {
        Field field = SimpleContainer.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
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
