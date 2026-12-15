package com.smart.retry.core;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.serializer.SmartSerializer;
import com.smart.retry.core.config.SmartExecutorConfigure;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.DelayQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 守卫 start() 的清理线程装配与 enqueueAfterCommit 的早退契约。
 *
 * <p>这两处此前在 core 测试中完全未被触及：clearTask 默认关闭，没有任何
 * 用例把它打开过，因此 {@code initTaskScheduler()} + CronTrigger 排程这段
 * 装配逻辑（含启动失败时的 shutdown 回滚）从未执行；enqueueAfterCommit 则
 * 只被间接调用过，其「不可调度任务必须原样丢弃」的守卫没有直接断言。
 */
class SimpleContainerStartupGuardsTest {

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
        container.destroy();
        clearStaticState();
    }

    /**
     * 类级屏障：确认 start() 起的 producer / scheduler 线程已退出再交棒。
     *
     * <p>这两条线程读的是静态 retryConfiguration，生命周期跨越测试类。顺序执行下
     * 若残留线程未停就交棒，它会继续写静态状态，把失败扩散成后续测试类的偶发失败。
     */
    @AfterAll
    static void ensureContainerThreadsStopped() throws Exception {
        Field runningField = SimpleContainer.class.getDeclaredField("running");
        runningField.setAccessible(true);
        runningField.setBoolean(null, false);
        for (String name : new String[]{"smart-retry-producer", "smart-retry-scheduler"}) {
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (name.equals(thread.getName())) {
                    thread.join(10_000L);
                }
            }
        }
        clearStaticState();
    }

    /**
     * clearTask 启用时，start() 必须真正建出 ThreadPoolTaskScheduler 并按 cron 排程。
     *
     * <p>cron 缺省为每天凌晨三点；若 cron 非法，CronTrigger 构造会抛异常，
     * 而 start() 的 catch 必须 shutdown() 后原样抛出，不能留下半启动状态。
     */
    @Test
    void clearTaskEnabled_installsSchedulerAndSchedulesClearJob() throws Exception {
        configure.getClearTask().setEnabled(true);
        container.start();
        try {
            Object scheduler = staticField("taskScheduler");
            assertNotNull(scheduler, "clearTask 启用时必须初始化 taskScheduler");
            assertTrue(scheduler instanceof ThreadPoolTaskScheduler,
                    "清理线程池必须是 ThreadPoolTaskScheduler，实际为 " + scheduler.getClass().getName());
            assertEquals("clear-task-scheduler-", ((ThreadPoolTaskScheduler) scheduler).getThreadNamePrefix(),
                    "清理线程池必须带专用前缀，便于识别");
        } finally {
            container.destroy();
        }
        assertNull(staticField("taskScheduler"), "destroy 后 taskScheduler 必须被清空");
    }

    /**
     * 非法 cron 必须让 start() 抛异常，并把已初始化的调度器关掉。
     *
     * <p>只断言「抛异常」不够：异常路径若跳过 shutdown()，任务执行器线程会
     * 泄漏，且 running 停留在 true 使后续 start() 直接 return，整条重试链路静默失效。
     */
    @Test
    void invalidCron_failsStartupAndShutsDownAlreadyInitialisedExecutor() throws Exception {
        configure.getClearTask().setEnabled(true);
        configure.getClearTask().setCron("not-a-cron");

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> container.start(),
                "非法 cron 必须让 start() 失败，而不是静默忽略");
        assertNotNull(failure.getMessage(), "异常必须带上原始失败信息");
        assertFalse((Boolean) staticField("running"),
                "启动失败后 running 必须回到 false，否则后续 start() 将直接 return");
        assertNull(staticField("taskScheduler"), "失败路径必须关闭并清空已建的 taskScheduler");
        assertNull(staticField("consumerExecutor"), "失败路径必须关闭并清空任务执行器");
    }

    /**
     * 不可调度任务必须被 enqueueAfterCommit 原样丢弃。
     *
     * <p>id 为 null / 非正、状态既非 WAITING 也非 FAIL、retryNum 为 null 或
     * 非正，都是「这个任务此刻不该被放进延迟队列」的情形。放任过去会让
     * 无效任务占用内存槽位，并把调度线程拖进空转。
     */
    @Test
    void enqueueAfterCommit_rejectsUnschedulableTaskWithoutQueuing() throws Exception {
        for (Object[] broken : new Object[][]{
                {null, com.smart.retry.common.constant.RetryTaskStatus.WAITING.getCode(), 3},
                {-1L, com.smart.retry.common.constant.RetryTaskStatus.WAITING.getCode(), 3},
                {0L, com.smart.retry.common.constant.RetryTaskStatus.WAITING.getCode(), 3},
                {1L, com.smart.retry.common.constant.RetryTaskStatus.RUNNING.getCode(), 3},
                {1L, com.smart.retry.common.constant.RetryTaskStatus.SUCCESS.getCode(), 3},
                {1L, com.smart.retry.common.constant.RetryTaskStatus.WAITING.getCode(), null},
                {1L, com.smart.retry.common.constant.RetryTaskStatus.WAITING.getCode(), 0},
                {1L, com.smart.retry.common.constant.RetryTaskStatus.FAIL.getCode(), -2},
        }) {
            clearStaticState();
            Long id = (Long) broken[0];
            RetryTask task = new RetryTask();
            if (id != null) {
                task.setId(id);
            }
            task.setStatus((Integer) broken[1]);
            task.setRetryNum((Integer) broken[2]);
            task.setNextPlanTime(new Date(System.currentTimeMillis() - 1_000L));

            SimpleContainer.enqueueAfterCommit(task);

            assertEquals(0, RetryTaskCache.size(),
                    "不可调度任务不得登记占位, id=" + id + ", status=" + broken[1] + ", retryNum=" + broken[2]);
            assertEquals(0, delayQueueSize(), "不可调度任务不得进入延迟队列");
        }
    }

    private static int delayQueueSize() throws Exception {
        Field queue = SimpleContainer.class.getDeclaredField("delayQueue");
        queue.setAccessible(true);
        return ((DelayQueue<?>) queue.get(null)).size();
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
