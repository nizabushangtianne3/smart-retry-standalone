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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 守卫兜底扫描 ProducerTask 的游标分页契约。
 *
 * <p>全部用例用同步 {@code scanAvailableTasks} 驱动，不启动真实线程，
 * 也不依赖扫描间隔时序。翻页只在「本页拉满 pageSize 且仍有剩余槽位」时发生，
 * 因此每条中止分支的用例都必须让第一页用尽本轮分配的 pageSize 并把入队数
 * 压到小于它（典型手段是预置一条已占用的记录），否则循环会先被
 * {@code page.size() < pageSize} 中止，被测分支根本没被执行到。
 *
 * <p>这些中止分支若失效，扫描会反复读回首页同一条记录，兜底加载退化为
 * 原地空转，且 Producer 会持续把同一任务重复入队。
 */
class SimpleContainerProducerScanTest {

    private SmartExecutorConfigure configure;
    private SimpleContainer container;

    @BeforeEach
    void setUp() throws Exception {
        configure = new SmartExecutorConfigure();
        configure.setTaskFindInterval(1);
        configure.setMaxInMemory(100);
        container = new SimpleContainer(new TestConfiguration(new TestAccess()), configure);
        container.destroy();
        // 上一个测试类可能在 delayQueue / RetryTaskCache 留下占位（shutdown() 的
        // early-return 会跳过清理），本类断言直接依赖 RetryTaskCache.size()，必须自清。
        clearStaticState();
        setRunning(true);
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));
    }

    @AfterEach
    void tearDown() throws Exception {
        setRunning(false);
        container.destroy();
        clearStaticState();
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
    }

    /**
     * 页大小不足剩余槽位时必须中止，不得再查一页。
     *
     * <p>这是唯一的「无游标参与」中止分支：持久层一页给不满，继续翻页只会
     * 重复读回同一批记录。
     */
    @Test
    void partialPage_stopsScanInsteadOfQueryingNextPage() throws Exception {
        AtomicInteger scans = new AtomicInteger();
        RetryTaskAccess access = new TestAccess() {
            @Override
            public List<RetryTask> listRetryTaskAfter(Date maxNextPlanTime, Date cursorNextPlanTime,
                                                      Long cursorId, int limit) {
                assertEquals(4, limit, "首页拉取量必须等于剩余槽位");
                scans.incrementAndGet();
                return List.of(newTask(101L, 5_000L), newTask(102L, 6_000L));
            }
        };
        SimpleContainer.ProducerTask producer = containerFor(access).new ProducerTask();

        int enqueued = producer.scanAvailableTasks(new Date(10_000L), 4);

        assertEquals(2, enqueued, "首页可入队任务必须全部入队");
        assertEquals(1, scans.get(), "页大小不足剩余槽位时必须中止，不得再查一页");
        assertEquals(2, RetryTaskCache.size(), "入队任务必须全部登记占位");
    }

    /**
     * 单页拉取量必须封顶 500，同时游标必须取上一页末条。
     *
     * <p>剩余槽位 600 时若不分页封顶，单次 SQL 会一次性捞 600 行；而游标取错
     * 会让下一页从同一条记录重新开始，兜底扫描永远扫不到后面的任务。
     */
    @Test
    void pageSizeCappedAt500_andCursorCarriesLastRow() throws Exception {
        configure.setMaxInMemory(1_000);
        AtomicInteger scans = new AtomicInteger();
        RetryTaskAccess access = new TestAccess() {
            @Override
            public List<RetryTask> listRetryTaskAfter(Date maxNextPlanTime, Date cursorNextPlanTime,
                                                      Long cursorId, int limit) {
                int scan = scans.incrementAndGet();
                if (scan == 1) {
                    assertEquals(500, limit, "单页拉取量必须封顶 500，剩余槽位更多也不得超过");
                    return pageOf(1L, 500L, 20_000L);
                }
                assertEquals(100, limit, "第二页拉取量必须等于扣减后的剩余槽位");
                assertEquals(new Date(20_000L), cursorNextPlanTime, "游标时间必须是上一页末条");
                assertEquals(500L, cursorId.longValue(), "游标 id 必须是上一页末条");
                return pageOf(501L, 600L, 30_000L);
            }
        };
        SimpleContainer.ProducerTask producer = containerFor(access).new ProducerTask();

        int enqueued = producer.scanAvailableTasks(new Date(40_000L), 600);

        assertEquals(600, enqueued, "两页任务必须全部入队");
        assertEquals(2, scans.get(), "第二页入队后槽位归零，必须自然结束而非继续翻页");
        assertEquals(600, RetryTaskCache.size(), "入队任务必须全部登记占位");
    }

    /**
     * 页内记录缺少排序依据（id 为 null）时必须中止。
     *
     * <p>没有这两列就无法推进游标；放任过去会让同一批记录被反复加载。
     * <p>槽位固定为 2、首页给满 2 条但只有 1 条可入队，剩余槽位才会是 1
     * 并继续查第二页；step 2 才有「缺 id 即缺排序依据」。
     */
    @Test
    void missingOrderingKey_stopsScan() throws Exception {
        RetryTask occupied = newTask(202L, 6_000L);
        assertTrue(SimpleContainer.enqueue(occupied), "预置占位任务必须入队成功");
        AtomicInteger scans = new AtomicInteger();
        RetryTaskAccess access = new TestAccess() {
            @Override
            public List<RetryTask> listRetryTaskAfter(Date maxNextPlanTime, Date cursorNextPlanTime,
                                                      Long cursorId, int limit) {
                if (scans.get() == 0) {
                    assertEquals(2, limit, "首页拉取量必须等于初始剩余槽位");
                } else {
                    assertEquals(1, limit, "第二页拉取量必须等于扣减后的剩余槽位");
                }
                if (scans.incrementAndGet() == 1) {
                    return List.of(newTask(201L, 5_000L), occupied);
                }
                RetryTask broken = newTask(0L, 7_000L);
                broken.setId(null);
                return List.of(broken);
            }
        };
        SimpleContainer.ProducerTask producer = containerFor(access).new ProducerTask();

        int enqueued = producer.scanAvailableTasks(new Date(10_000L), 2);

        assertEquals(1, enqueued, "首页可入队任务必须正常入队");
        assertEquals(2, scans.get(), "第二页缺少排序依据时必须中止，不得继续翻页");
        assertEquals(2, RetryTaskCache.size(), "预置占位必须仍计入内存任务数");
    }

    /**
     * 持久层游标不被支持（第二页读回同时间、同 id 的记录）时必须中止。
     *
     * <p>否则扫描会无限读回首页，兜底加载退化为原地空转。
     */
    @Test
    void unsupportedCursor_stopsScanInsteadOfLoopingFirstPage() throws Exception {
        RetryTask occupied = newTask(202L, 6_000L);
        assertTrue(SimpleContainer.enqueue(occupied), "预置占位任务必须入队成功");
        AtomicInteger scans = new AtomicInteger();
        RetryTaskAccess access = new TestAccess() {
            @Override
            public List<RetryTask> listRetryTaskAfter(Date maxNextPlanTime, Date cursorNextPlanTime,
                                                      Long cursorId, int limit) {
                if (scans.incrementAndGet() == 1) {
                    return List.of(newTask(201L, 5_000L), occupied);
                }
                // 无视游标：读回与游标同时同 id 的记录
                return List.of(newTask(202L, 6_000L));
            }
        };
        SimpleContainer.ProducerTask producer = containerFor(access).new ProducerTask();

        int enqueued = producer.scanAvailableTasks(new Date(10_000L), 2);

        assertEquals(1, enqueued, "首页数据必须正常入队");
        assertEquals(2, scans.get(),
                "游标不被支持时必须立即中止第二轮扫描，不得反复读首页");
        assertEquals(2, RetryTaskCache.size(), "预置占位必须仍计入内存任务数");
    }

    /**
     * 页内计划时间倒退时必须中止。
     *
     * <p>时间倒退说明持久层排序不可信，放任过去会让同一批记录被反复加载。
     */
    @Test
    void timeRolledBack_stopsScan() throws Exception {
        RetryTask occupied = newTask(202L, 6_000L);
        assertTrue(SimpleContainer.enqueue(occupied), "预置占位任务必须入队成功");
        AtomicInteger scans = new AtomicInteger();
        RetryTaskAccess access = new TestAccess() {
            @Override
            public List<RetryTask> listRetryTaskAfter(Date maxNextPlanTime, Date cursorNextPlanTime,
                                                      Long cursorId, int limit) {
                if (scans.incrementAndGet() == 1) {
                    return List.of(newTask(201L, 5_000L), occupied);
                }
                // 时间倒退到游标之前
                return List.of(newTask(203L, 5_500L));
            }
        };
        SimpleContainer.ProducerTask producer = containerFor(access).new ProducerTask();

        int enqueued = producer.scanAvailableTasks(new Date(10_000L), 2);

        assertEquals(1, enqueued, "首页数据必须正常入队");
        assertEquals(2, scans.get(), "计划时间倒退时必须中止扫描");
        assertEquals(2, RetryTaskCache.size(), "预置占位必须仍计入内存任务数");
    }

    /**
     * 同时刻下 id 必须严格递增：isAfterCursor 的第四子句 {@code timeComparison == 0 && task.getId() <= previousId}。
     *
     * <p>把 {@code <=} 改成 {@code <} 后，本类其余用例仍然全绿——"读回同一行"这种持久层
     * 游标失效此前无人守护。第二页必须是多行形态：首行违反同刻 id 递增（被目标子句拦住），
     * 末行与游标不同（不被 824 行"末行等于游标"的兜底先一步中止），
     * 否则中止发生在外层兜底，变异测不到目标守卫。
     */
    @Test
    void samePlanTimeWithRolledBackId_stopsScan() throws Exception {
        RetryTask occupied = newTask(202L, 6_000L);
        assertTrue(SimpleContainer.enqueue(occupied), "预置占位任务必须入队成功");
        AtomicInteger scans = new AtomicInteger();
        RetryTaskAccess access = new TestAccess() {
            @Override
            public List<RetryTask> listRetryTaskAfter(Date maxNextPlanTime, Date cursorNextPlanTime,
                                                      Long cursorId, int limit) {
                if (scans.incrementAndGet() == 1) {
                    return List.of(newTask(201L, 5_000L), occupied);
                }
                // 首行同时刻但 id 回退（150 < 游标 202）→ isAfterCursor 拒绝；
                // 末行 300 与游标不同 → 824 行兜底不会先中止
                return List.of(newTask(150L, 6_000L), newTask(300L, 6_000L));
            }
        };
        SimpleContainer.ProducerTask producer = containerFor(access).new ProducerTask();

        int enqueued = producer.scanAvailableTasks(new Date(10_000L), 2);

        assertEquals(1, enqueued, "首页数据必须正常入队");
        assertEquals(2, scans.get(), "同时刻 id 回退时必须由 isAfterCursor 中止扫描");
        assertEquals(2, RetryTaskCache.size(), "预置占位必须仍计入内存任务数");
    }

    /**
     * 同时刻读到与游标完全相同的行（同 next_plan_time 同 id）也必须中止。
     *
     * <p>这是持久层游标失效最常见的形式：第二页原样读回游标所在那一行。
     * {@code <=} 里的等号就是为它准备的，只写 {@code <} 会放任循环反复入队同一任务。
     * 同样用多行形态，让中止只能来自目标子句而非 824 行兜底。
     */
    @Test
    void samePlanTimeWithSameId_stopsScan() throws Exception {
        RetryTask occupied = newTask(202L, 6_000L);
        assertTrue(SimpleContainer.enqueue(occupied), "预置占位任务必须入队成功");
        AtomicInteger scans = new AtomicInteger();
        RetryTaskAccess access = new TestAccess() {
            @Override
            public List<RetryTask> listRetryTaskAfter(Date maxNextPlanTime, Date cursorNextPlanTime,
                                                      Long cursorId, int limit) {
                if (scans.incrementAndGet() == 1) {
                    return List.of(newTask(201L, 5_000L), occupied);
                }
                // 首行与游标同时同 id（原样读回游标行）→ 等号分支拒绝；
                // 末行 300 与游标不同 → 824 行兜底不会先中止
                return List.of(newTask(202L, 6_000L), newTask(300L, 6_000L));
            }
        };
        SimpleContainer.ProducerTask producer = containerFor(access).new ProducerTask();

        int enqueued = producer.scanAvailableTasks(new Date(10_000L), 2);

        assertEquals(1, enqueued, "首页数据必须正常入队");
        assertEquals(2, scans.get(), "同 id 读回游标行时必须由 isAfterCursor 中止扫描");
        assertEquals(2, RetryTaskCache.size(), "预置占位必须仍计入内存任务数");
    }

    /**
     * 放行侧：同时刻 id 严格递增是合法键集顺序，不得被守卫误拒。
     *
     * <p>没有这一条，把守卫写成"同时刻一律拒绝"也能让上面两条全绿。
     */
    @Test
    void samePlanTimeWithAscendingIds_continuesPaging() throws Exception {
        AtomicInteger scans = new AtomicInteger();
        RetryTaskAccess access = new TestAccess() {
            @Override
            public List<RetryTask> listRetryTaskAfter(Date maxNextPlanTime, Date cursorNextPlanTime,
                                                      Long cursorId, int limit) {
                scans.incrementAndGet();
                // 全部同时刻、id 连续递增：合法的键集顺序
                return pageOf(301L, 302L, 6_000L);
            }
        };
        SimpleContainer.ProducerTask producer = containerFor(access).new ProducerTask();

        int enqueued = producer.scanAvailableTasks(new Date(10_000L), 2);

        assertEquals(2, enqueued, "同时刻 id 严格递增是合法顺序，必须全部入队");
        assertEquals(1, scans.get(), "第二页未拉满 pageSize 时应正常结束，不得被守卫误拒");
    }

    /**
     * 死信复活主路径：查到的死信必须被逐个复活，且用统一的超时判定时间点。
     *
     * <p>DeadLetterTask 此前完全没被覆盖，它负责把「执行中超时」的任务重新置为
     * 待执行；这条路径失效意味着卡死的任务永远不会被捞回，只能靠人工介入。
     * 这里直接同步驱动 run()：它先 sleep 15s，故用极短超时值并在独立线程调用，
     * 以 interrupt 提前结束循环。
     */
    @Test
    void deadLetterTask_revivesEveryDeadTask() throws Exception {
        configure.getDeadTask().setDeadTaskCheck(true);
        configure.getDeadTask().setTaskMaxExecuteTimeout(60);

        AtomicInteger revivedIds = new AtomicInteger();
        RetryTask dead = newTask(900L, System.currentTimeMillis() - 3_600_000L);
        RetryTaskAccess access = new TestAccess() {
            @Override
            public List<RetryTask> listDeadTask(int maxExecuteTime) {
                assertEquals(60, maxExecuteTime, "超时阈值必须取自配置");
                return List.of(dead);
            }

            @Override
            public int reviveDeadRetryTask(Long id, Date deadTaskTime) {
                revivedIds.incrementAndGet();
                assertEquals(900L, id.longValue(), "必须复活查询返回的死信任务");
                // 判定时间点必须是「当前时间 - 超时秒数」，而不是 listDeadTask 的调用时刻
                long expected = System.currentTimeMillis() - 60 * 1000L;
                assertTrue(Math.abs(deadTaskTime.getTime() - expected) < 5_000L,
                        "死信判定时间点必须由配置超时值推导，实际偏离 " + (deadTaskTime.getTime() - expected) + "ms");
                return 1;
            }
        };
        SimpleContainer.DeadLetterTask deadLetter = containerFor(access).new DeadLetterTask();

        setRunning(true);
        Thread thread = new Thread(deadLetter, "dead-letter-test");
        thread.start();
        try {
            // 首轮必然先 sleep 15s，这里只验证循环体能走到复活调用；
            // 用 interrupt 结束，避免用例被 15s 拖住。
            assertTrue(awaitUntil(revivedIds, 1, 20_000L), "死信任务必须被复活");
        } finally {
            setRunning(false);
            thread.interrupt();
            thread.join(5_000L);
        }
        assertEquals(1, revivedIds.get(), "每个死信任务都必须恰好复活一次");
    }

    private static boolean awaitUntil(AtomicInteger counter, int expected, long timeoutMillis)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (counter.get() >= expected) {
                return true;
            }
            TimeUnit.MILLISECONDS.sleep(20L);
        }
        return counter.get() >= expected;
    }

    // ========== helpers ==========

    private SimpleContainer containerFor(RetryTaskAccess access) {
        container = new SimpleContainer(new TestConfiguration(access), configure);
        return container;
    }

    private static RetryTask newTask(long id, long nextPlanTimeMillis) {
        RetryTask task = new RetryTask();
        task.setId(id);
        task.setTaskCode("producer-scan-test");
        task.setStatus(com.smart.retry.common.constant.RetryTaskStatus.WAITING.getCode());
        task.setRetryNum(3);
        task.setOriginRetryNum(3);
        task.setIntervalSecond(1);
        task.setShardingKey(0L);
        task.setNextPlanTime(new Date(nextPlanTimeMillis));
        return task;
    }

    /**
     * 生成 id 从 from 到 to、计划时间统一的满页数据。
     *
     * <p>同一计划时间下 id 严格递增，满足 {@code isAfterCursor} 的排序要求。
     */
    private static List<RetryTask> pageOf(long from, long to, long nextPlanTimeMillis) {
        List<RetryTask> page = new ArrayList<>();
        for (long id = from; id <= to; id++) {
            page.add(newTask(id, nextPlanTimeMillis));
        }
        return page;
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
        RetryTaskCache.clear();
    }

    private static class TestConfiguration implements RetryConfiguration {

        private final RetryTaskAccess access;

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
            return newTask(taskId, System.currentTimeMillis() - 1_000L);
        }

        @Override
        public long saveRetryTask(RetryTask retryTask) {
            return 0;
        }

        @Override
        public void updateRetryTask(RetryTask retryTask) {
        }

        @Override
        public int claimRetryTask(Long id, String executor, Date nextPlanTime,
                                  Long shardingKey, Integer expectedRetryNum) {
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
