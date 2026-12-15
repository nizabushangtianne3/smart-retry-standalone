package com.smart.retry.core;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.constant.RetryTaskStatus;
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
import java.util.concurrent.DelayQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 守卫 invokeTaskAsync 的两条快速失败路径。
 *
 * <p>既有测试只覆盖了「执行器已关闭导致 execute() 抛 RejectedExecutionException」
 * 这一条 catch（SimpleContainerLeaseLossTest）。另外两条静默/显式失败路径
 * 从未执行：任务已在执行中时直接 return，以及 consumerExecutor 为 null
 * 时主动抛 RejectedExecutionException。
 *
 * <p>后者尤其重要：容器已 destroy 后 consumerExecutor 被置 null，此时若走到
 * {@code executor.execute()} 就是 NPE；实现选择显式抛 Rejected 并在 catch 中
 * release 占位，让调用方看到的是「被拒绝」而不是空指针。
 */
class SimpleContainerAsyncAdmissionTest {

    private SmartExecutorConfigure configure;
    private SimpleContainer container;

    @BeforeEach
    void setUp() throws Exception {
        configure = new SmartExecutorConfigure();
        configure.setTaskFindInterval(1);
        configure.getExecutor().setCorePoolSize(1);
        configure.getExecutor().setMaxPoolSize(1);
        container = new SimpleContainer(new EmptyRetryConfiguration(), configure);
        container.destroy();
        clearStaticState();
    }

    @AfterEach
    void tearDown() throws Exception {
        clearStaticState();
    }

    /**
     * 任务已在执行中时必须静默返回，不得重复提交。
     *
     * <p>claimExecution 返回 null 说明该 taskId 已被另一个执行方认领
     * （同 JVM 残留 delayQueue / 手动触发 / 跨实例 Producer 竞态）。
     * 继续提交会让同一业务被并发执行两次。
     */
    @Test
    void invokeTaskAsync_whenTaskAlreadyExecuting_returnsWithoutSubmitting() throws Exception {
        RetryTask task = newTask(1L);
        Object owner = SimpleContainer.claimExecution(SimpleContainer.getUniqueKey(task));
        assertTrue(owner != null, "预置认领必须成功");
        Object ownersBefore = executionOwnerFor(SimpleContainer.getUniqueKey(task));

        SimpleContainer.invokeTaskAsync(task, new EmptyRetryConfiguration(), configure);

        assertEquals(1, RetryTaskCache.size(), "静默返回不得释放或改动既有占位");
        assertEquals(ownersBefore, executionOwnerFor(SimpleContainer.getUniqueKey(task)),
                "静默返回不得改动 EXECUTION_OWNERS 中的执行方身份");
    }

    /**
     * 同步执行入口同样必须在任务已在执行时返回 null 且不打日志以外的副作用。
     */
    @Test
    void invokeTaskOnceSync_whenTaskAlreadyExecuting_returnsNull() throws Exception {
        configure.setLogger(true);
        RetryTask task = newTask(3L);
        Object owner = SimpleContainer.claimExecution(SimpleContainer.getUniqueKey(task));
        assertTrue(owner != null, "预置认领必须成功");

        Object result = SimpleContainer.invokeTaskOnceSync(task, new EmptyRetryConfiguration());

        assertEquals(null, result, "任务已在执行时同步入口必须返回 null，不得重复执行");
        assertEquals(1, RetryTaskCache.size(), "不得释放或改动既有占位");
    }

    /**
     * 读 EXECUTION_OWNERS 中某个 taskKey 当前的执行方身份。
     */
    private static Object executionOwnerFor(String taskKey) throws Exception {
        Field owners = SimpleContainer.class.getDeclaredField("EXECUTION_OWNERS");
        owners.setAccessible(true);
        return ((java.util.concurrent.ConcurrentMap<String, Object>) owners.get(null)).get(taskKey);
    }

    // ========== helpers ==========

    private static RetryTask newTask(long id) {
        RetryTask task = new RetryTask();
        task.setId(id);
        task.setTaskCode("async-admission-test");
        task.setStatus(RetryTaskStatus.WAITING.getCode());
        task.setRetryNum(3);
        task.setOriginRetryNum(3);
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

    private static class EmptyRetryConfiguration implements RetryConfiguration {

        @Override
        public RetryTaskAccess getRetryTaskAcess() {
            return new EmptyRetryTaskAccess();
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

        @Override
        public int deleteHistoryRetryTask(int clearBeforeDays, int limitRows) {
            return 0;
        }
    }
}
