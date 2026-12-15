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

import java.lang.reflect.Field;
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
 * 守卫 SchedulerThread.dispatchOnce() 中除"被拒后重投"之外的分支。
 *
 * <p>SimpleContainerRejectionRequeueTest 只覆盖单任务被拒后的重投，本类补齐
 * 同一轮派发中其余三条此前零覆盖的路径：
 * <ul>
 *   <li>drainTo 批量：一轮里多个到期任务必须全部被提交，不能只提交 take() 取到的那一个；</li>
 *   <li>分片不归属：checkShardingInMemory 返回 false 时只释放占位，不得提交；</li>
 *   <li>consumerExecutor 为 null：同样只释放占位，不得抛空指针。</li>
 * </ul>
 *
 * <p>与守卫用例一致地用同步 dispatchOnce() 驱动，不依赖真实线程的 take() 时序。
 */
class SimpleContainerDispatchBatchTest {

    private SmartExecutorConfigure configure;
    private SimpleContainer container;

    @BeforeEach
    void setUp() throws Exception {
        configure = new SmartExecutorConfigure();
        configure.setMaxInMemory(100);
        container = new SimpleContainer(new NoopConfiguration(), configure);

        Field running = SimpleContainer.class.getDeclaredField("running");
        running.setAccessible(true);
        running.setBoolean(null, true);

        // setUp 必须显式声明分片归属，否则第一个任务就因分片为空走 release 分支。
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));

        clearStaticState();
    }

    @AfterEach
    void tearDown() throws Exception {
        container.destroy();
        clearStaticState();
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
    }

    /**
     * 一轮派发必须把 drainTo 捞到的所有到期任务都提交给线程池。
     *
     * <p>这是 dispatchOnce 的核心行为：take() 只取一个，其余靠 drainTo 补齐。
     * 若实现漏掉 drainTo 或写错上限，一次饱和后就只有第一个任务被处理。
     */
    @Test
    void oneDispatchSubmitsAllDrainedTasks() throws Exception {
        RecordingExecutor executor = new RecordingExecutor();
        setStaticField("consumerExecutor", executor);

        for (int i = 0; i < 5; i++) {
            assertTrue(SimpleContainer.enqueue(expiredTask(2000L + i, "batch-" + i, 0L)),
                    "入队必须成功: " + i);
        }
        assertEquals(5, delayQueueSize(), "入队后 5 个任务都应在 delayQueue");

        container.new SchedulerThread().dispatchOnce();

        assertEquals(5, executor.submitted,
                "一轮派发必须提交 drainTo 捞到的全部 5 个到期任务，不能只提交 take() 取到的那一个");
        assertEquals(0, delayQueueSize(), "全部提交后 delayQueue 应被取空");
    }

    /**
     * 分片不归属的任务只释放占位，不提交执行。
     *
     * <p>checkShardingInMemory 是调度线程提交前的第一道闸门。当前实例不负责该分片时
     * 必须放过去由其他实例处理；若错投，两个实例会执行同一任务。
     */
    @Test
    void taskNotOwnedByCurrentShardIsReleasedNotSubmitted() throws Exception {
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));
        RecordingExecutor executor = new RecordingExecutor();
        setStaticField("consumerExecutor", executor);

        // 一个归属分片 0（应提交），一个归属分片 99（不应提交）
        assertTrue(SimpleContainer.enqueue(expiredTask(2010L, "mine", 0L)));
        assertTrue(SimpleContainer.enqueue(expiredTask(2011L, "not-mine", 99L)));
        assertEquals(2, delayQueueSize());

        container.new SchedulerThread().dispatchOnce();

        assertEquals(1, executor.submitted,
                "只有分片归属当前实例的任务才应被提交");
        assertEquals(0, delayQueueSize(),
        "分片不归属的任务必须连同占位一起释放，不能被 continue 留下悬空占位");
        assertEquals(1, RetryTaskCache.size(),
        "只应释放分片不归属那一个任务的占位，归属本实例的任务占位必须保留");
    }

    /**
     * 容器已停止（consumerExecutor 为 null）时只释放占位，不得抛空指针。
     *
     * <p>destroy() 把 consumerExecutor 置 null，此时调度线程可能仍在途。实现必须先判空
     * 再 execute，否则在途轮次会抛 NPE 或把任务卡死在"已取走"状态。
     */
    @Test
    void nullExecutorReleasesInsteadOfThrowing() throws Exception {
        setStaticField("consumerExecutor", null);
        assertTrue(SimpleContainer.enqueue(expiredTask(2020L, "stopped-container", 0L)));
        assertEquals(1, delayQueueSize());
        assertEquals(1, RetryTaskCache.size());

        container.new SchedulerThread().dispatchOnce();

        assertEquals(0, delayQueueSize(), "任务已被 take 走且未重投");
        assertEquals(0, RetryTaskCache.size(),
                "consumerExecutor 为 null 时必须释放内存占位，不得残留导致后续无法再入队");
    }

    /**
     * 构造已过期的任务。
     *
     * <p>{@code id} 必须互不相同：调度队列的唯一键就是 {@code getUniqueKey(task)}
     * 即 {@code String.valueOf(id)}，id 全为 null 时第二个任务的入队会被
     * {@code RetryTaskCache.trySchedule} 判重拒绝，返回 false。
     */
    private RetryTask expiredTask(long id, String taskCode, long shardingKey) {
        RetryTask task = new RetryTask();
        task.setId(id);
        task.setTaskCode(taskCode);
        task.setRetryNum(1);
        task.setShardingKey(shardingKey);
        task.setStatus(com.smart.retry.common.constant.RetryTaskStatus.WAITING.getCode());
        task.setNextPlanTime(new Date(System.currentTimeMillis() - 60_000L));
        return task;
    }

    /** 记录被提交次数，不真正执行任务，让断言聚焦派发行为本身。 */
    private static final class RecordingExecutor extends ThreadPoolExecutor {
        private int submitted;

        private RecordingExecutor() {
            super(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1),
                    new RejectedExecutionHandlerImpl());
        }

        @Override
        public void execute(Runnable command) {
            submitted++;
        }
    }

    private static final class RejectedExecutionHandlerImpl implements java.util.concurrent.RejectedExecutionHandler {
        @Override
        public void rejectedExecution(Runnable r, ThreadPoolExecutor executor) {
            throw new RejectedExecutionException("should not reject in this test");
        }
    }

    @SuppressWarnings("unchecked")
    private static DelayQueue delayQueue() throws Exception {
        Field queue = SimpleContainer.class.getDeclaredField("delayQueue");
        queue.setAccessible(true);
        return (DelayQueue) queue.get(null);
    }

    private static int delayQueueSize() throws Exception {
        return delayQueue().size();
    }

    private static void setStaticField(String name, Object value) throws Exception {
        Field field = SimpleContainer.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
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

    private static final class NoopConfiguration implements RetryConfiguration {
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

    private static final class NoopAccess implements RetryTaskAccess {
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
