package com.smart.retry.core;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.SmartRetryRunFlag;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.serializer.SmartSerializer;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 守卫 ProducerTask.run() 主循环的正常路径。
 *
 * <p>此前 core 测试只覆盖过这条循环的异常分支
 * （SimpleContainerLifecycleTest.producer_whenPersistenceFails_waitsBeforeRetrying），
 * 正常扫描路径、槽位用尽跳轮、以及 preloadWindowMs 未初始化时回退到配置值
 * 计算窗口这三段从未执行。这三段决定兜底扫描能否真正把任务捞回来：
 * 窗口算错会让 {@code scanAvailableTasks} 用错误的 maxNextPlanTime 查询，
 * 捞不到任何到期任务；槽位判断写错则要么跳过整轮扫描，要么把内存撑超上限。
 */
class SimpleContainerProducerLoopTest {

    private SmartExecutorConfigure configure;
    private SimpleContainer container;

    @BeforeEach
    void setUp() throws Exception {
        configure = new SmartExecutorConfigure();
        // 缩短扫描间隔，让循环在测试窗口内多跑几轮
        configure.setTaskFindInterval(1);
        configure.setMaxInMemory(100);
        container = new SimpleContainer(new EmptyRetryConfiguration(), configure);
        container.destroy();
        clearStaticState();
        setRunning(true);
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));
    }

    @AfterEach
    void tearDown() throws Exception {
        setRunning(false);
        SmartRetryRunFlag.setFlag(false);
        container.destroy();
        clearStaticState();
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
    }

    /**
     * 类级屏障：确保本类驱动的 ProducerTask 线程全部退出后再交棒给下一个测试类。
     *
     * <p>tearDown 只负责把 running 置 false 并 destroy，线程真正退出需要一点时间。
     * 若在它仍在跑时就交棒，它会继续读静态 retryConfiguration、往 delayQueue /
     * RetryTaskCache 写占位，把本类的遗留状态混进下一个测试类的断言，形成
     * 「本机绿、CI 偶发红」类问题。surefire 顺序执行测试类时这条屏障尤其必要。
     */
    @AfterAll
    static void ensureProducerThreadsStopped() throws Exception {
        setRunning(false);
        SmartRetryRunFlag.setFlag(false);
        for (String name : new String[]{"producer-loop-test", "producer-slots-test"}) {
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (name.equals(thread.getName())) {
                    thread.join(10_000L);
                }
            }
        }
        clearStaticState();
    }

    /**
     * 正常轮次必须用「当前时间 + 预加载窗口」作为查询上界，并把到期任务捞进队列。
     *
     * <p>窗口若算成 0 或负数，maxNextPlanTime 会落在过去，SQL 查不到任何到期
     * 任务，兜底加载名存实亡。
     */
    @Test
    void producerLoop_scansWithPreloadWindowAndLoadsDueTasks() throws Exception {
        configure.setLogger(true);
        CountDownLatch loaded = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        RetryTaskAccess access = new EmptyRetryTaskAccess() {
            @Override
            public List<RetryTask> listRetryTask(Date maxNextPlanTime, int limit) {
                calls.incrementAndGet();
                Date now = new Date();
                // 上界必须落在未来（窗口 = 1s × 2 = 2s）
                assertTrue(maxNextPlanTime.getTime() > now.getTime(),
                        "maxNextPlanTime 必须落在未来，否则查不到任何到期任务，实际早于当前 " + (now.getTime() - maxNextPlanTime.getTime()) + "ms");
                loaded.countDown();
                return Collections.emptyList();
            }
        };
        container = new SimpleContainer(new EmptyRetryConfiguration(access), configure);
        runProducerUntil(loaded);

        assertTrue(loaded.getCount() == 0, "扫描必须至少执行一次");
        assertTrue(calls.get() >= 1, "扫描必须真的访问持久层");
    }

    /**
     * 扫描真正捞到任务时，必须把它们全部放进 DelayQueue 并登记占位。
     *
     * <p>此前只验证过「访问过持久层」，没验证过入队结果：扫描返回非空却一条都
     * 没进队，占位也不会登记，兜底加载等于白跑，而 SchedulerThread 永远等不到任务。
     *
     * <p>闸门必须落在「第二轮扫描」而不是「第一轮取数」：enqueue 发生在取数返回
     * 之后，若第一轮取数时就停 Producer，running 已被置 false，enqueue 会按停机
     * 语义正常拒绝，断言到的就不再是扫描入队语义，而是停机竞态。上一轮扫描与本轮
     * 之间隔着 taskFindInterval 的等待，第二轮开始时第一轮的占位与队列已全部落定。
     */
    @Test
    void producerLoop_enqueuesEveryScannedTask() throws Exception {
        configure.setLogger(true);
        clearStaticState();
        CountDownLatch secondScan = new CountDownLatch(1);
        AtomicInteger scans = new AtomicInteger();
        RetryTaskAccess access = new EmptyRetryTaskAccess() {
            @Override
            public List<RetryTask> listRetryTask(Date maxNextPlanTime, int limit) {
                if (scans.incrementAndGet() == 1) {
                    return List.of(newTask(501L), newTask(502L));
                }
                secondScan.countDown();
                return Collections.emptyList();
            }
        };
        container = new SimpleContainer(new EmptyRetryConfiguration(access), configure);
        runProducerUntil(secondScan);

        assertEquals(2, RetryTaskCache.size(), "扫描捞回的任务必须全部登记内存占位");
        assertEquals(2, delayQueueSize(), "扫描捞回的任务必须全部进入延迟队列");
    }

    /**
     * 内存槽位耗尽时必须整轮跳过扫描，不得再查数据库。
     *
     * <p>继续查询只会把捞回来的任务全部入队失败，白耗一次 DB 往返。
     */
    @Test
    void producerLoop_whenSlotsExhausted_skipsScanWithoutTouchingPersistence() throws Exception {
        configure.setMaxInMemory(100);
        // 静态缓存在测试类之间共享：其他类的 tearDown 可能因 shutdown() 提前返回
        // 而留下占位，直接把内存顶到上限，使本用例的预置 into 半路失败。
        clearStaticState();
        // 用占位把内存撑到上限，制造 availableSlots <= 0
        for (long id = 1; id <= 100; id++) {
            RetryTask placeholder = newTask(id);
            assertTrue(SimpleContainer.enqueue(placeholder), "预置占位必须成功: id=" + id);
        }
        assertEquals(100, RetryTaskCache.size(), "预置占位应已把内存撑到上限");

        AtomicInteger scans = new AtomicInteger();
        RetryTaskAccess access = new EmptyRetryTaskAccess() {
            @Override
            public List<RetryTask> listRetryTask(Date maxNextPlanTime, int limit) {
                scans.incrementAndGet();
                return Collections.emptyList();
            }
        };
        container = new SimpleContainer(new EmptyRetryConfiguration(access), configure);
        SimpleContainer.ProducerTask producer = container.new ProducerTask();

        // 起真实线程跑 run()：running 为 true 且槽位 <= 0，应在扫描前就 continue。
        // 不给 latch：这里要断言的恰是「什么都没发生」，用固定等待 + 零调用数判定。
        setRunning(true);
        SmartRetryRunFlag.setFlag(true);
        Thread thread = new Thread(producer, "producer-slots-test");
        thread.start();
        TimeUnit.MILLISECONDS.sleep(600);
        setRunning(false);
        SmartRetryRunFlag.setFlag(false);
        thread.join(5_000L);

        assertEquals(0, scans.get(), "槽位耗尽时必须整轮跳过，不得查询持久层");
    }

    /**
     * preloadWindowMs 未初始化（容器新建未 start）时必须回退到配置值计算。
     *
     * <p>缺陷若出现，窗口会是 0，maxNextPlanTime 等于当前时间，SQL 只能捞到
     * 计划时间早于此刻且刚好等于毫秒的任务，兜底扫描几乎失效。
     */
    @Test
    void producerLoop_whenPreloadWindowUninitialised_fallsBackToConfiguredWindow() throws Exception {
        assertEquals(0L, staticField("preloadWindowMs"), "新建容器不应预先算出窗口");

        // 采样点与实现内部取时存在固有间隔，慢机器上放大后会把上界卡掉，
        // 因此上界放宽到窗口 + 抖动余量，只挡住「窗口算成 0 / 负」这类真实缺陷。
        long windowMs = 1_000L * 1 * 2;
        long slackMs = 2_000L;
        RetryTaskAccess access = new EmptyRetryTaskAccess() {
            @Override
            public List<RetryTask> listRetryTask(Date maxNextPlanTime, int limit) {
                long sampledAt = System.currentTimeMillis();
                assertTrue(maxNextPlanTime.getTime() >= sampledAt,
                        "未初始化时窗口必须落在未来而非过去，实际早于采样点 "
                                + (sampledAt - maxNextPlanTime.getTime()) + "ms");
                assertTrue(maxNextPlanTime.getTime() <= sampledAt + windowMs + slackMs,
                        "未初始化时必须按 taskFindInterval(1s) × scanPreloadMultiplier(2) 回退算窗口，"
                                + "实际偏离采样点 " + (maxNextPlanTime.getTime() - sampledAt) + "ms");
                return Collections.emptyList();
            }
        };
        container = new SimpleContainer(new EmptyRetryConfiguration(access), configure);

        CountDownLatch scanned = new CountDownLatch(1);
        RetryTaskAccess signalling = new EmptyRetryTaskAccess() {
            @Override
            public List<RetryTask> listRetryTask(Date maxNextPlanTime, int limit) {
                scanned.countDown();
                return access.listRetryTask(maxNextPlanTime, limit);
            }
        };
        container = new SimpleContainer(new EmptyRetryConfiguration(signalling), configure);
        runProducerUntil(scanned);
        assertTrue(scanned.getCount() == 0, "兜底扫描必须执行到持久层查询");
    }

    // ========== helpers ==========

    private static int delayQueueSize() throws Exception {
        Field queue = SimpleContainer.class.getDeclaredField("delayQueue");
        queue.setAccessible(true);
        return ((DelayQueue<?>) queue.get(null)).size();
    }

    /**
     * 起一个 ProducerTask 线程，等到闸门放行后停下。
     *
     * <p>不自行 interrupt：ProducerTask 的 sleep 在 catch 里只重置中断标志，
     * 而 run() 的循环靠 running 退出；中断反而会让它走 break 之外的路径。
     */
    private void runProducerUntil(CountDownLatch gate) throws Exception {
        setRunning(true);
        SmartRetryRunFlag.setFlag(true);
        Thread thread = new Thread(container.new ProducerTask(), "producer-loop-test");
        thread.start();
        try {
            assertTrue(gate.await(5, TimeUnit.SECONDS), "ProducerTask 未在 5s 内执行到目标动作");
        } finally {
            setRunning(false);
            SmartRetryRunFlag.setFlag(false);
            thread.interrupt();
            thread.join(5_000L);
        }
    }

    private static RetryTask newTask(long id) {
        RetryTask task = new RetryTask();
        task.setId(id);
        task.setTaskCode("producer-loop-test");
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

    private static void setRunning(boolean value) throws Exception {
        Field field = SimpleContainer.class.getDeclaredField("running");
        field.setAccessible(true);
        field.setBoolean(null, value);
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

        private final RetryTaskAccess access;

        private EmptyRetryConfiguration() {
            this(new EmptyRetryTaskAccess());
        }

        private EmptyRetryConfiguration(RetryTaskAccess access) {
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
