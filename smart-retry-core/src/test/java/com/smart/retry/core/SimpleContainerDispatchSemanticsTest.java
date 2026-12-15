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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 守卫 SimpleContainer 派发生命周期里的语义分支。
 *
 * <p>按 jacoco 行覆盖实测缺口挑选，只补此前零覆盖且影响任务状态机正确性的路径：
 * <ul>
 *   <li>afterExecute 的成功终态释放占位；</li>
 *   <li>ConsumerTask 对认领竞争失败与抑制型持久化异常的差异化处理；</li>
 *   <li>validateTaskInDB 各条拒绝理由；</li>
 *   <li>reviveDeadTask 的 CAS 未命中路径直接返回而不复活；</li>
 *   <li>afterExecute 对非终态任务的重入队，以及 preloadWindowMs 为 0 时的窗口回退。</li>
 * </ul>
 */
class SimpleContainerDispatchSemanticsTest {

    private static final String TASK_CODE = "dispatch-semantics-test";

    private SmartExecutorConfigure configure;
    private SimpleContainer container;

    @BeforeEach
    void setUp() throws Exception {
        configure = new SmartExecutorConfigure();
        configure.setTaskFindInterval(1);
        configure.getExecutor().setCorePoolSize(1);
        configure.getExecutor().setMaxPoolSize(1);
        container = new SimpleContainer(new NoopConfiguration(new StubAccess()), configure);
        container.destroy();
        setRunning(true);
        clearStaticState();
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));
    }

    @AfterEach
    void tearDown() throws Exception {
        setRunning(false);
        container.destroy();
        RetryCache.remove(TASK_CODE);
        clearStaticState();
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
    }

    @Test
    void afterExecute_success_releasesPlaceholderWithoutRequeue() throws Exception {
        RetryTask task = newTask(1L);
        task.setStatus(RetryTaskStatus.SUCCESS.getCode());
        task.setRetryNum(3);
        RetryTaskCache.tryMark(SimpleContainer.getUniqueKey(task));

        assertFalse(SimpleContainer.afterExecute(task));
        assertEquals(0, RetryTaskCache.size(), "成功终态必须释放调度占位");
        assertEquals(0, delayQueueSize(), "成功任务不得再次进入 DelayQueue");
    }

    @Test
    void claimedByOtherExecutor_skipsBusinessAndReleasesOwner() throws Exception {
        AtomicInteger consumeCount = new AtomicInteger();
        registerListener(param -> {
            consumeCount.incrementAndGet();
            return ExecuteResultStatus.SUCCESS;
        });
         // claimRetryTask 回归 0：认领 CAS 失败，DefaultInnovation 在调用业务前就抛
         // RetryTaskClaimedException，ConsumerTask 必须直接跳过而不执行业务。
         StubAccess access = new StubAccess() {
             @Override
             public int claimRetryTask(Long id, String executor, Date nextPlanTime, Long shardingKey,
                                       Integer expectedRetryNum) {
                 return 0;
             }
         };
        RetryTask task = newTask(2L);
        SimpleContainer.ConsumerTask consumer = new SimpleContainer.ConsumerTask(
                task, new NoopConfiguration(access));

        consumer.run();

        assertEquals(0, consumeCount.get(), "认领竞争失败时不得执行业务监听器");
        assertNull(consumer.getResult(), "未执行业务时不得伪造执行结果");
        assertEquals(0, RetryTaskCache.size(), "认领竞争失败同样要释放执行占位");
        assertEquals(0, delayQueueSize(), "不得为接手方制造冗余重投");
    }

    @Test
    void suppressedPersistenceFailure_releasesAndRethrowsSuppressed() throws Exception {
        IllegalStateException databaseFailure = new IllegalStateException("database unavailable");
        RetryTask task = newTask(3L);
        registerListener(param -> {
            RetryTaskPersistenceException persistence =
                    new RetryTaskPersistenceException(task.getId(), "markRetryTaskTerminal", databaseFailure);
            IllegalStateException business = new IllegalStateException("business crashed");
            business.addSuppressed(persistence);
            throw business;
        });
        SimpleContainer.ConsumerTask consumer = new SimpleContainer.ConsumerTask(
                task, new NoopConfiguration(new StubAccess()));

        RetryTaskPersistenceException failure =
                assertThrows(RetryTaskPersistenceException.class, consumer::run);

        assertSame(databaseFailure, failure.getCause(), "抑制的持久化异常必须原样上抛");
        assertNull(consumer.getResult());
        assertEquals(0, RetryTaskCache.size(), "上抛前必须先释放执行占位");
        assertEquals(0, delayQueueSize(), "持久化失败的轮次不得重投入队");
    }

    @Test
      void staleSchedule_rejectedByFreshValidation() throws Exception {
        RetryTask task = newTask(4L);
        StubAccess access = new StubAccess() {
            @Override
            public RetryTask getRetryTask(long taskId) {
                // 数据库里的计划时间已被认领方改写，与队列快照不一致
                RetryTask persisted = newTask(taskId);
                persisted.setNextPlanTime(new Date(System.currentTimeMillis() + 60_000L));
                return persisted;
            }
        };
        AtomicInteger consumeCount = new AtomicInteger();
        registerListener(param -> {
            consumeCount.incrementAndGet();
            return ExecuteResultStatus.SUCCESS;
        });
        SimpleContainer.ConsumerTask consumer = new SimpleContainer.ConsumerTask(
                task, new NoopConfiguration(access), null, true);

        consumer.run();

        assertEquals(0, consumeCount.get(), "陈旧计划时间不得抢执行复活后的新计划任务");
        assertNull(consumer.getResult());
        assertEquals(0, RetryTaskCache.size());
        assertEquals(0, delayQueueSize());
    }

    @Test
    void validateTaskInDB_rejectsMissingUnassignableOrStaleRows() {
        RetryTask task = newTask(5L);
        RetryTask persisted = newTask(5L);
        persisted.setStatus(RetryTaskStatus.SUCCESS.getCode());

        assertFalse(SimpleContainer.validateTaskInDB(task, new NoopConfiguration(new StubAccess() {
            @Override
            public RetryTask getRetryTask(long taskId) {
                return null;
            }
        })), "数据库里不存在该任务时必须拒绝");

        assertFalse(SimpleContainer.validateTaskInDB(task, new NoopConfiguration(new StubAccess() {
            @Override
            public RetryTask getRetryTask(long taskId) {
                return persisted;
            }
        })), "非 WAITING/FAIL 终态必须拒绝");

        RetryTask exhausted = newTask(5L);
        exhausted.setRetryNum(0);
        assertFalse(SimpleContainer.validateTaskInDB(task, new NoopConfiguration(new StubAccess() {
            @Override
            public RetryTask getRetryTask(long taskId) {
                return exhausted;
            }
        })), "重试次数耗尽必须拒绝");

        RetryTask foreignShard = newTask(5L);
        foreignShard.setShardingKey(99L);
        assertFalse(SimpleContainer.validateTaskInDB(task, new NoopConfiguration(new StubAccess() {
            @Override
            public RetryTask getRetryTask(long taskId) {
                return foreignShard;
            }
        })), "分片不属于当前实例必须拒绝");

        StubAccess broken = new StubAccess() {
            @Override
            public RetryTask getRetryTask(long taskId) {
                throw new IllegalStateException("database unavailable");
            }
        };
        assertFalse(SimpleContainer.validateTaskInDB(task, new NoopConfiguration(broken)),
                "底层访问异常必须转为拒绝而不是向上抛");
        assertTrue(SimpleContainer.validateTaskInDB(newTask(5L), new NoopConfiguration(new StubAccess())),
                "同分片且未耗尽的 WAITING 任务必须放行");
    }

    @Test
    void reviveDeadTask_casMissed_returnsRawCountWithoutRequeue() throws Exception {
        RetryTask dead = newTask(8L);
        dead.setStatus(RetryTaskStatus.RUNNING.getCode());
        StubAccess access = new StubAccess() {
            @Override
            public int reviveDeadRetryTask(Long id, Date deadTaskTime) {
                return 0;
            }
        };
        container = new SimpleContainer(new NoopConfiguration(access), configure);

        assertEquals(0, SimpleContainer.reviveDeadTask(dead, new Date()),
                "CAS 未命中时必须原样返回行数，不做后续复活动作");
        assertEquals(0, delayQueueSize(), "未复活的任务不得进入 DelayQueue");
    }

    private static void registerListener(RetryLinstener<Object> listener) {
        RetryTaskObject taskObject = RetryTaskObject.of()
                .withTaskCode(TASK_CODE)
                .withBeanObj(listener)
                .withRetryType(RetryTaskTypeEnum.CLASS);
        RetryCache.put(TASK_CODE, taskObject);
    }

    private static RetryTask newTask(long id) {
        RetryTask task = new RetryTask();
        task.setId(id);
        task.setTaskCode(TASK_CODE);
        task.setUniqueKey("semantics-" + id);
        task.setStatus(RetryTaskStatus.WAITING.getCode());
        task.setRetryNum(3);
        task.setIntervalSecond(10);
        task.setShardingKey(0L);
        task.setNextPlanTime(new Date());
        return task;
    }

    private static int delayQueueSize() throws Exception {
        return delayQueueField().size();
    }

    private static DelayQueue<?> delayQueueField() throws Exception {
        Field field = SimpleContainer.class.getDeclaredField("delayQueue");
        field.setAccessible(true);
        return (DelayQueue<?>) field.get(null);
    }

    private static void setRunning(boolean value) throws Exception {
        Field field = SimpleContainer.class.getDeclaredField("running");
        field.setAccessible(true);
        field.setBoolean(null, value);
    }

    private static Object executionOwner(String taskKey) throws Exception {
        Field field = SimpleContainer.class.getDeclaredField("EXECUTION_OWNERS");
        field.setAccessible(true);
        return ((java.util.concurrent.ConcurrentMap<String, Object>) field.get(null)).get(taskKey);
    }

    /**
     * 公开的 2 参 afterExecute 必须从 EXECUTION_OWNERS 回查 owner。
     *
     * <p>这条路径是"同步执行后由容器代为收尾"的入口。若回查失效，重入队会
     * 丢掉 owner，占位既不会翻回 queued 也无法被后续轮次接管。
     */
    @Test
    void afterExecute_withoutExplicitOwner_resolvesOwnerFromExecutionMap() throws Exception {
        registerListener(param -> ExecuteResultStatus.FAIL);
        RetryTask task = newTask(30L);
        task.setStatus(RetryTaskStatus.FAIL.getCode());
        task.setNextPlanTime(new Date());
        setPreloadWindowMs(0L);
        Object owner = SimpleContainer.claimExecution(SimpleContainer.getUniqueKey(task));
        assertNotNull(owner);
        assertEquals(owner, executionOwner(SimpleContainer.getUniqueKey(task)),
                "claimExecution 必须登记 EXECUTION_OWNERS 供 afterExecute 回查");
        delayQueueField().clear();

        // 不传 owner：afterExecute 必须自行从 EXECUTION_OWNERS 取回
        assertTrue(SimpleContainer.afterExecute(task),
                "回查到 owner 的非终态任务必须重入队");

        assertEquals(1, delayQueueSize());
        SimpleContainer.ScheduledTask scheduled =
                (SimpleContainer.ScheduledTask) delayQueueField().peek();
        assertEquals(owner, scheduledOwner(scheduled),
                "重入队必须沿用 EXECUTION_OWNERS 里的 owner");
        RetryTaskCache.unmark(SimpleContainer.getUniqueKey(task));
    }

    /**
     * 计划时间为 null 的任务不得重入队。
     *
     * <p>nextPlanTime 是 ScheduledTask 排序的依据，null 会让 DelayQueue 直接抛
     * NullPointerException；必须在这里就拒绝并把占位交还 Producer。
     */
    @Test
    void afterExecute_nullPlanTime_doesNotRequeue() throws Exception {
        registerListener(param -> ExecuteResultStatus.FAIL);
        RetryTask task = newTask(33L);
        task.setStatus(RetryTaskStatus.FAIL.getCode());
        task.setRetryNum(3);
        task.setNextPlanTime(null);
        setPreloadWindowMs(0L);
        RetryTaskCache.tryMark(SimpleContainer.getUniqueKey(task));

        assertFalse(SimpleContainer.afterExecute(task),
                "计划时间为 null 的任务必须被拒绝重入队");

        assertEquals(0, RetryTaskCache.size(), "被拒后必须释放占位等待 Producer 兜底");
        assertEquals(0, delayQueueSize());
    }

    private static void setPreloadWindowMs(long millis) throws Exception {
        Field field = SimpleContainer.class.getDeclaredField("preloadWindowMs");
        field.setAccessible(true);
        field.setLong(null, millis);
    }

    private static Object scheduledOwner(SimpleContainer.ScheduledTask scheduled) throws Exception {
        Field field = SimpleContainer.ScheduledTask.class.getDeclaredField("owner");
        field.setAccessible(true);
        return field.get(scheduled);
    }

    /**
     * 失败且未终态、仍在预加载窗口内的任务必须由 afterExecute 重新入队。
     *
     * <p>守卫"单次执行模型"的核心契约：afterExecute 不是单向释放，非终态任务
     * 必须回投 DelayQueue 由调度器异步推进下一轮，且占位从 executing 翻回 queued
     * （markQueued），让后续轮次仍能接管。
     */
    @Test
    void afterExecute_failedWithRetriesLeft_requeuesAndKeepsPlaceholder() throws Exception {
        registerListener(param -> ExecuteResultStatus.FAIL);
        RetryTask task = newTask(20L);
        task.setStatus(RetryTaskStatus.FAIL.getCode());
        task.setNextPlanTime(new Date());
        setPreloadWindowMs(0L);
        Object owner = SimpleContainer.claimExecution(SimpleContainer.getUniqueKey(task));
        assertNotNull(owner);
        assertEquals(0, delayQueueSize());

        assertTrue(SimpleContainer.afterExecute(task, owner),
                "失败且剩余次数大于 0 的任务必须重新入队等待异步重试");

        assertEquals(1, delayQueueSize(), "afterExecute 必须把一个重试记录放回 DelayQueue");
        assertEquals(1, RetryTaskCache.size(),
                "重入队后占位必须保留为 queued，不能被 unmark 掉");
        SimpleContainer.ScheduledTask scheduled =
                (SimpleContainer.ScheduledTask) delayQueueField().peek();
        assertNotNull(scheduled);
        assertEquals(owner, scheduledOwner(scheduled),
                "重入队必须沿用原执行方的 owner，否则后续轮次无法接力");
        assertNotNull(SimpleContainer.claimExecution(SimpleContainer.getUniqueKey(task)),
                "markQueued 后占位必须允许被再次接管");
        RetryTaskCache.unmark(SimpleContainer.getUniqueKey(task));
    }

    /**
     * preloadWindowMs 未被容器启动写入时，isInWindow 必须回退到配置值计算。
     *
     * <p>该分支只在"静态字段为 0"时可达。若回退逻辑失效，窗口会被判为 0，
     * 导致所有失败任务被判定为窗口外而丢弃，退化成只释放不重试。
     */
    @Test
    void isInWindow_withUninitializedWindow_fallsBackToConfiguredWindow() throws Exception {
        configure.setTaskFindInterval(2);
        configure.setScanPreloadMultiplier(2);
        setPreloadWindowMs(0L);
        registerListener(param -> ExecuteResultStatus.FAIL);

        // 配置窗口 = 2*2*1000 = 4s：3s 后的计划时间应落在窗口内
        RetryTask insideWindow = newTask(21L);
        insideWindow.setStatus(RetryTaskStatus.FAIL.getCode());
        insideWindow.setNextPlanTime(new Date(System.currentTimeMillis() + 3_000L));
        Object owner = SimpleContainer.claimExecution(SimpleContainer.getUniqueKey(insideWindow));
        assertNotNull(owner);
        assertTrue(SimpleContainer.afterExecute(insideWindow, owner),
                "preloadWindowMs 为 0 时必须按配置窗口判定，3s 内的计划时间应入队");
        RetryTaskCache.unmark(SimpleContainer.getUniqueKey(insideWindow));

        RetryTask outsideWindow = newTask(22L);
        outsideWindow.setStatus(RetryTaskStatus.FAIL.getCode());
        outsideWindow.setNextPlanTime(new Date(System.currentTimeMillis() + 6_000L));
        RetryTaskCache.tryMark(SimpleContainer.getUniqueKey(outsideWindow));
        assertFalse(SimpleContainer.afterExecute(outsideWindow),
                "超出配置窗口的任务必须被释放，不能提前入队空等");
        assertEquals(0, RetryTaskCache.size(),
                "两轮用例累计后占位必须全部释放干净");
    }

    private static void clearStaticState() throws Exception {
        delayQueueField().clear();
        RetryTaskCache.clear();
    }

    private static class NoopConfiguration implements RetryConfiguration {

        private final RetryTaskAccess access;

        NoopConfiguration(RetryTaskAccess access) {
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

    /**
     * 默认按 setUp 中的分片归属放行的内存访问层。
     *
     * <p>claimRetryTask / markRetryTaskTerminal 默认返回 1，让业务链路自然走到终态处理。
     */
    private static class StubAccess implements RetryTaskAccess {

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
            RetryTask task = newTask(taskId);
            return task;
        }

        @Override
        public long saveRetryTask(RetryTask retryTask) {
            return 1L;
        }

        @Override
        public void updateRetryTask(RetryTask retryTask) {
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
        public int markNullTaskObjectFail(Long id, String executor, int retryNum, String attribute) {
            return 0;
        }

        @Override
        public int reviveDeadRetryTask(Long id, Date deadTaskTime) {
            return 1;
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
