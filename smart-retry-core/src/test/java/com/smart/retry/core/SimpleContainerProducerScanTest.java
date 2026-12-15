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
