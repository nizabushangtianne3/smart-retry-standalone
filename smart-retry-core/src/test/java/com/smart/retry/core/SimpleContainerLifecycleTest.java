package com.smart.retry.core;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.SmartRetryRunFlag;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.constant.NextPlanTimeStrategyEnum;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SimpleContainerLifecycleTest {

    private SimpleContainer container;
    private SmartExecutorConfigure configure;

    @BeforeEach
    void setUp() throws Exception {
        configure = new SmartExecutorConfigure();
        configure.setTaskFindInterval(1);
        configure.getExecutor().setCorePoolSize(1);
        configure.getExecutor().setMaxPoolSize(1);
        container = new SimpleContainer(new EmptyRetryConfiguration(), configure);
        container.destroy();
        // 静态状态跨测试类共享：shutdown() 在 running 已为 false 时会提前返回，
        // 跳过 delayQueue / RetryTaskCache / EXECUTION_OWNERS 清理。本类多条断言
        // 直接依赖 RetryTaskCache.size()，必须自清才能不随执行顺序变化而失败。
        clearStaticState();
    }

    @AfterEach
    void tearDown() throws Exception {
        container.destroy();
        clearStaticState();
        // 本类多条用例在同一 JVM 里把分片索引设成 [0L]，而 ShardingContextHolder
        // 是静态的。不在这里复位，后面的类会拿到残留分片 ——
        // ShardingContextHolderTest 的「未初始化必须显式失败」依赖空集合，
        // 类序一变就从绿变红。污染源自己复位，比指望下游买单可靠。
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
        SmartRetryRunFlag.setFlag(false);
    }

    /**
     * 类级屏障：确认本类通过 start() 起的容器线程全部退出后再交棒。
     *
     * <p>SimpleContainer 的 retryConfiguration / delayQueue / RetryTaskCache /
     * EXECUTION_OWNERS / running 全是静态。tearDown 只负责 destroy，线程真正退出
     * 需要一点时间；surefire 顺序执行测试类时，残留线程未退出就交棒会继续写
     * 静态状态，把本类遗留混进下一个类的断言 —— 表现为「本机绿、CI 偶发红」。
     *
     * <p>本类 7 处 start()，覆盖 restart 场景的那些会在 destroy 后立刻再 start，
     * 线程引用已被覆盖，只能按线程名从 JVM 全部线程里回收。
     */
    @AfterAll
    static void ensureContainerThreadsStopped() throws Exception {
        setRunning(false);
        SmartRetryRunFlag.setFlag(false);
        for (String name : new String[]{"smart-retry-producer", "smart-retry-scheduler"}) {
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
        ((DelayQueue<?>) queue.get(null)).clear();
        Field owners = SimpleContainer.class.getDeclaredField("EXECUTION_OWNERS");
        owners.setAccessible(true);
        ((java.util.concurrent.ConcurrentMap<String, Object>) owners.get(null)).clear();
        RetryTaskCache.clear();
    }

    @Test
    void destroy_stopsThreadsAndAllowsRestart() throws Exception {
        container.start();
        Thread producer = getThread("producerThread");
        Thread scheduler = getThread("schedulerThread");

        container.destroy();
        producer.join(2000);
        scheduler.join(2000);

        assertFalse(producer.isAlive());
        assertFalse(scheduler.isAlive());
        assertEquals(0L, staticField("preloadWindowMs"),
                "容器停机后必须复位静态预加载窗口，避免下一轮未启动的调用误用旧窗口");
        SmartRetryRunFlag.setFlag(false);
        assertFalse(SimpleContainer.enqueue(newTask(1L)));
        container.destroy();

        container.start();
        assertTrue(SimpleContainer.enqueue(newTask(2L)));
        container.destroy();
        assertFalse(SimpleContainer.enqueue(newTask(3L)));
        assertEquals(0, RetryTaskCache.size());
    }

    @Test
    void destroy_thenImmediateStart_oldProducerMustExit() throws Exception {
        CountDownLatch firstScan = new CountDownLatch(1);
        RetryTaskAccess recordingAccess = new EmptyRetryTaskAccess() {
            @Override
            public List<RetryTask> listRetryTask(Date maxNextPlanTime, int limit) {
                firstScan.countDown();
                return Collections.emptyList();
            }
        };
        container = new SimpleContainer(new TestRetryConfiguration(recordingAccess), configure);
        SmartRetryRunFlag.setFlag(true);
        container.start();
        assertTrue(firstScan.await(2, TimeUnit.SECONDS));

        Thread oldProducer = getThread("producerThread");
        container.destroy();
        container.start();

        oldProducer.join(2_000L);
        assertFalse(oldProducer.isAlive(),
                "旧 Producer 必须在中断后退出，不能在重启后被 running=true 复活并持续扫描");
        container.destroy();
    }

    @Test
    void restart_whenScannerAlreadyReady_resumesFallbackScan() throws Exception {
        CountDownLatch firstScan = new CountDownLatch(1);
        CountDownLatch scanAfterRestart = new CountDownLatch(1);
        AtomicInteger scanCount = new AtomicInteger();
        RetryTaskAccess recordingAccess = new EmptyRetryTaskAccess() {
            @Override
            public List<RetryTask> listRetryTask(Date maxNextPlanTime, int limit) {
                int currentScan = scanCount.incrementAndGet();
                if (currentScan == 1) {
                    firstScan.countDown();
                } else {
                    scanAfterRestart.countDown();
                }
                return Collections.emptyList();
            }
        };
        container = new SimpleContainer(new TestRetryConfiguration(recordingAccess), configure);
        SmartRetryRunFlag.setFlag(true);
        container.start();
        assertTrue(firstScan.await(2, TimeUnit.SECONDS));

        container.destroy();
        assertTrue(SmartRetryRunFlag.getFlag(),
                "容器停机不得清除扫描器的持久就绪状态，否则重启后无法自动恢复任务");
        container.start();

        assertTrue(scanAfterRestart.await(2, TimeUnit.SECONDS),
                "扫描器已就绪时，容器重启后必须继续兜底扫描持久化任务");
        assertTrue(SmartRetryRunFlag.getFlag());
        container.destroy();
    }

    @Test
    void afterExecute_whenStopped_releasesRetryPlaceholder() {
        RetryTask task = newTask(6L);
        task.setStatus(RetryTaskStatus.FAIL.getCode());
        RetryTaskCache.tryMark(SimpleContainer.getUniqueKey(task));

        assertFalse(SimpleContainer.afterExecute(task));
        assertEquals(0, RetryTaskCache.size());
    }

    @Test
    void validationFailure_releasesTaskForLaterScan() {
        RetryTask task = newTask(4L);
        RetryTaskCache.tryMark(SimpleContainer.getUniqueKey(task));

        new SimpleContainer.ConsumerTask(task, new EmptyRetryConfiguration()).run();

        assertEquals(0, RetryTaskCache.size());
    }

    @Test
    void invalidSchedule_disablesTaskWithoutClaimOrImmediateReschedule() throws Exception {
        setRunning(true);
        delayQueue().clear();
        RetryTask task = newTask(7L);
        task.setOriginRetryNum(100);
        task.setRetryNum(1);
        task.setIntervalSecond(1);
        task.setNextPlanTimeStrategy(NextPlanTimeStrategyEnum.BACKOFF.getCode());
        AtomicInteger claimCount = new AtomicInteger();
        AtomicInteger disableCount = new AtomicInteger();
        StringBuilder disabledAttribute = new StringBuilder();
        RetryTaskAccess access = new EmptyRetryTaskAccess() {
            @Override
            public RetryTask getRetryTask(long taskId) {
                return task;
            }

            @Override
            public int claimRetryTask(Long id, String executor, Date nextPlanTime, Long shardingKey, Integer expectedRetryNum) {
                claimCount.incrementAndGet();
                return 1;
            }

            @Override
            public int disableInvalidRetryTask(Long id, int retryNum, String attribute) {
                assertEquals(7L, id);
                assertEquals(1, retryNum);
                disableCount.incrementAndGet();
                disabledAttribute.append(attribute);
                return 1;
            }
        };
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));

        new SimpleContainer.ConsumerTask(task, new TestRetryConfiguration(access)).run();

        assertEquals(0, claimCount.get(), "计划时间失败发生在认领前，不得认领任务");
        assertEquals(1, disableCount.get(), "计划时间配置错误必须原子停用一次");
        assertTrue(disabledAttribute.toString().contains("invalid retry schedule"));
        assertEquals(RetryTaskStatus.FAIL.getCode(), task.getStatus());
        assertEquals(0, task.getRetryNum());
        assertEquals(0, RetryTaskCache.size(), "停用后必须释放内存占位，不能立即重入队");
        assertEquals(0, delayQueue().size(), "调度错误不得按旧到期时间重新入队形成即时循环");
    }

    @Test
    void invalidSchedule_whenDisablePersistenceFails_preservesOriginalTask() throws Exception {
        setRunning(true);
        delayQueue().clear();
        RetryTask task = newTask(8L);
        task.setOriginRetryNum(100);
        task.setRetryNum(1);
        task.setIntervalSecond(1);
        task.setNextPlanTimeStrategy(NextPlanTimeStrategyEnum.BACKOFF.getCode());
        AtomicInteger claimCount = new AtomicInteger();
        RetryTaskAccess access = new EmptyRetryTaskAccess() {
            @Override
            public RetryTask getRetryTask(long taskId) {
                return task;
            }

            @Override
            public int claimRetryTask(Long id, String executor, Date nextPlanTime, Long shardingKey, Integer expectedRetryNum) {
                claimCount.incrementAndGet();
                return 1;
            }

            @Override
            public int disableInvalidRetryTask(Long id, int retryNum, String attribute) {
                throw new IllegalStateException("database unavailable");
            }
        };
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));

        new SimpleContainer.ConsumerTask(task, new TestRetryConfiguration(access)).run();

        assertEquals(0, claimCount.get());
        assertEquals(RetryTaskStatus.WAITING.getCode(), task.getStatus(),
                "停用未落库时不得把内存任务伪装为已耗尽");
        assertEquals(1, task.getRetryNum(), "停用未落库时必须保留原次数供后续扫描恢复");
        assertEquals(0, RetryTaskCache.size());
        assertEquals(0, delayQueue().size());
    }

    @Test
    void unassignedShard_doesNotRunConsumer() {
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
        RetryTask task = newTask(5L);
        task.setShardingKey(1L);
        task.setRetryNum(1);
        RetryTaskCache.tryMark(SimpleContainer.getUniqueKey(task));

        if (!SimpleContainer.checkShardingInMemory(task)) {
            RetryTaskCache.unmark(SimpleContainer.getUniqueKey(task));
        }

        assertFalse(SimpleContainer.checkShardingInMemory(task));
        assertEquals(0, RetryTaskCache.size());
        assertEquals(RetryTaskStatus.WAITING.getCode(), task.getStatus());
    }

    @Test
    void producer_whenPersistenceFails_waitsBeforeRetrying() throws Exception {
        CountDownLatch firstScan = new CountDownLatch(1);
        CountDownLatch secondScan = new CountDownLatch(1);
        AtomicInteger scanCount = new AtomicInteger();
        RetryTaskAccess failingAccess = new EmptyRetryTaskAccess() {
            @Override
            public List<RetryTask> listRetryTask(Date maxNextPlanTime, int limit) {
                if (scanCount.incrementAndGet() == 2) {
                    secondScan.countDown();
                }
                firstScan.countDown();
                throw new IllegalStateException("database unavailable");
            }
        };
        container = new SimpleContainer(new TestRetryConfiguration(failingAccess), configure);
        SmartRetryRunFlag.setFlag(true);
        container.start();

        assertTrue(firstScan.await(2, TimeUnit.SECONDS));
        TimeUnit.MILLISECONDS.sleep(300);

        assertEquals(1, scanCount.get(),
                "持久层异常后应等待一个扫描间隔，不能持续无退避查询数据库");
        assertTrue(secondScan.await(2, TimeUnit.SECONDS),
                "等待扫描间隔后应继续重试，不能因异常停止扫描");
    }

    @Test
    void deadTaskTimeout_rejectsNonPositiveValues() {
        SmartExecutorConfigure.DeadTask deadTask = configure.getDeadTask();

        assertThrows(IllegalArgumentException.class, () -> deadTask.setTaskMaxExecuteTimeout(0));
        assertThrows(IllegalArgumentException.class, () -> deadTask.setTaskMaxExecuteTimeout(-1));
    }

    @Test
    void deadTaskRevive_requeuesFreshTaskAndProtectsReplacementOwner() throws Exception {
        setRunning(true);
        delayQueue().clear();
        RetryTask snapshot = newTask(9L);
        snapshot.setStatus(RetryTaskStatus.RUNNING.getCode());
        snapshot.setRetryNum(0);
        snapshot.setNextPlanTime(new Date(1_000L));
        RetryTask persisted = newTask(9L);
        persisted.setStatus(RetryTaskStatus.WAITING.getCode());
        persisted.setRetryNum(1);
        persisted.setNextPlanTime(new Date());
        RetryTaskAccess access = new EmptyRetryTaskAccess() {
            @Override
            public int reviveDeadRetryTask(Long id, Date deadTaskTime) {
                return 1;
            }

            @Override
            public RetryTask getRetryTask(long taskId) {
                return persisted;
            }
        };
        container = new SimpleContainer(new TestRetryConfiguration(access), configure);
        Object oldOwner = SimpleContainer.claimExecution(SimpleContainer.getUniqueKey(snapshot));
        assertNotNull(oldOwner);

        assertEquals(1, SimpleContainer.reviveDeadTask(snapshot, new Date()));

        assertEquals(1, RetryTaskCache.size(), "数据库复活后必须释放旧执行占位");
        assertEquals(1, delayQueue().size(), "窗口内复活任务必须重新入队");
        SimpleContainer.ScheduledTask scheduled = (SimpleContainer.ScheduledTask) delayQueue().poll();
        assertEquals(RetryTaskStatus.WAITING.getCode(), scheduled.getTask().getStatus());
        assertEquals(persisted.getNextPlanTime(), scheduled.getTask().getNextPlanTime(),
                "重新入队必须使用复活后的最新状态，不能继续使用 RUNNING/旧计划时间快照");

        assertFalse(SimpleContainer.afterExecute(snapshot, oldOwner));
        assertEquals(1, RetryTaskCache.size(), "旧执行方结束不得释放复活后的新占位");
    }

    @Test
    void deadTaskRevive_outsideWindowReleasesOldPlaceholderForProducerFallback() throws Exception {
        setRunning(true);
        delayQueue().clear();
        RetryTask snapshot = newTask(10L);
        snapshot.setStatus(RetryTaskStatus.RUNNING.getCode());
        RetryTask persisted = newTask(10L);
        persisted.setStatus(RetryTaskStatus.WAITING.getCode());
        persisted.setNextPlanTime(new Date(System.currentTimeMillis() + 60_000L));
        RetryTaskAccess access = new EmptyRetryTaskAccess() {
            @Override
            public int reviveDeadRetryTask(Long id, Date deadTaskTime) {
                return 1;
            }

            @Override
            public RetryTask getRetryTask(long taskId) {
                return persisted;
            }
        };
        container = new SimpleContainer(new TestRetryConfiguration(access), configure);
        SimpleContainer.claimExecution(SimpleContainer.getUniqueKey(snapshot));

        assertEquals(1, SimpleContainer.reviveDeadTask(snapshot, new Date()));

        assertEquals(0, RetryTaskCache.size(), "窗口外任务也必须释放旧占位，等待 Producer 兜底");
        assertEquals(0, delayQueue().size(), "窗口外任务不得提前进入 DelayQueue");
        persisted.setNextPlanTime(new Date());
        assertTrue(SimpleContainer.enqueue(persisted), "Producer 后续扫描时不得再被旧占位阻塞");
    }

    @Test
    void deadTaskRevive_whenContainerStoppedReleasesOldPlaceholderWithoutQueueing() throws Exception {
        setRunning(false);
        delayQueue().clear();
        RetryTask snapshot = newTask(11L);
        snapshot.setStatus(RetryTaskStatus.RUNNING.getCode());
        RetryTask persisted = newTask(11L);
        persisted.setStatus(RetryTaskStatus.WAITING.getCode());
        persisted.setNextPlanTime(new Date());
        RetryTaskAccess access = new EmptyRetryTaskAccess() {
            @Override
            public int reviveDeadRetryTask(Long id, Date deadTaskTime) {
                return 1;
            }

            @Override
            public RetryTask getRetryTask(long taskId) {
                return persisted;
            }
        };
        container = new SimpleContainer(new TestRetryConfiguration(access), configure);
        SimpleContainer.claimExecution(SimpleContainer.getUniqueKey(snapshot));

        assertEquals(1, SimpleContainer.reviveDeadTask(snapshot, new Date()));

        assertEquals(0, RetryTaskCache.size(), "容器停止时也必须释放旧执行占位");
        assertEquals(0, delayQueue().size(), "容器停止时不得重新入队");
    }

    @Test
    void deadTaskRevive_whenPersistedStateIsStaleReleasesOldPlaceholderWithoutQueueing() throws Exception {
        setRunning(true);
        delayQueue().clear();
        RetryTask snapshot = newTask(12L);
        snapshot.setStatus(RetryTaskStatus.RUNNING.getCode());
        RetryTask staleSnapshot = newTask(12L);
        staleSnapshot.setStatus(RetryTaskStatus.RUNNING.getCode());
        staleSnapshot.setNextPlanTime(new Date(1_000L));
        RetryTaskAccess access = new EmptyRetryTaskAccess() {
            @Override
            public int reviveDeadRetryTask(Long id, Date deadTaskTime) {
                return 1;
            }

            @Override
            public RetryTask getRetryTask(long taskId) {
                return staleSnapshot;
            }
        };
        container = new SimpleContainer(new TestRetryConfiguration(access), configure);
        SimpleContainer.claimExecution(SimpleContainer.getUniqueKey(snapshot));

        assertEquals(1, SimpleContainer.reviveDeadTask(snapshot, new Date()));

        assertEquals(0, RetryTaskCache.size(), "读取到陈旧状态时也必须释放旧占位，等待 Producer 兜底");
        assertEquals(0, delayQueue().size(), "陈旧的 RUNNING/旧计划时间不得重新入队");
    }

    @Test
    void staleQueuedTask_cannotClaimRevivedTaskWithNewPlanTime() throws Exception {
        setRunning(true);
        delayQueue().clear();
        RetryTask staleSnapshot = newTask(13L);
        staleSnapshot.setStatus(RetryTaskStatus.WAITING.getCode());
        staleSnapshot.setNextPlanTime(new Date(1_000L));
        RetryTask persisted = newTask(13L);
        persisted.setStatus(RetryTaskStatus.WAITING.getCode());
        persisted.setNextPlanTime(new Date(System.currentTimeMillis()));
        AtomicInteger claimCount = new AtomicInteger();
        RetryTaskAccess access = new EmptyRetryTaskAccess() {
            @Override
            public RetryTask getRetryTask(long taskId) {
                return persisted;
            }

            @Override
            public int claimRetryTask(Long id, String executor, Date nextPlanTime, Long shardingKey, Integer expectedRetryNum) {
                claimCount.incrementAndGet();
                return 1;
            }
        };
        container = new SimpleContainer(new TestRetryConfiguration(access), configure);

        new SimpleContainer.ConsumerTask(staleSnapshot, new TestRetryConfiguration(access), null, true).run();

        assertEquals(0, claimCount.get(), "旧计划时间的队列项不得抢认复活后的新计划任务");
        assertEquals(0, RetryTaskCache.size());
    }

    @Test
    void restart_afterScannerReady_resumesProducerScanning() throws Exception {
        CountDownLatch firstScan = new CountDownLatch(1);
        CountDownLatch secondScan = new CountDownLatch(1);
        AtomicInteger scanCount = new AtomicInteger();
        RetryTaskAccess access = new EmptyRetryTaskAccess() {
            @Override
            public List<RetryTask> listRetryTask(Date maxNextPlanTime, int limit) {
                int current = scanCount.incrementAndGet();
                firstScan.countDown();
                if (current >= 2) {
                    secondScan.countDown();
                }
                return Collections.emptyList();
            }
        };
        container = new SimpleContainer(new TestRetryConfiguration(access), configure);
        SmartRetryRunFlag.setFlag(true);
        container.start();
        assertTrue(firstScan.await(2, TimeUnit.SECONDS));

        container.destroy();
        assertTrue(SmartRetryRunFlag.getFlag());
        container.start();

        assertTrue(secondScan.await(2, TimeUnit.SECONDS),
                "扫描器已就绪后，容器重启必须恢复数据库兜底扫描");
    }

    private static Thread getThread(String name) throws Exception {
        Field field = SimpleContainer.class.getDeclaredField(name);
        field.setAccessible(true);
        return (Thread) field.get(null);
    }

    private static long staticField(String name) throws Exception {
        Field field = SimpleContainer.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.getLong(null);
    }

    private static void setRunning(boolean value) throws Exception {
        Field field = SimpleContainer.class.getDeclaredField("running");
        field.setAccessible(true);
        field.setBoolean(null, value);
    }

    private static DelayQueue<?> delayQueue() throws Exception {
        Field field = SimpleContainer.class.getDeclaredField("delayQueue");
        field.setAccessible(true);
        return (DelayQueue<?>) field.get(null);
    }

    private static RetryTask newTask(long id) {
        RetryTask task = new RetryTask();
        task.setId(id);
        task.setTaskCode("test");
        task.setUniqueKey("key-" + id);
        task.setStatus(RetryTaskStatus.WAITING.getCode());
        task.setRetryNum(1);
        task.setShardingKey(0L);
        task.setNextPlanTime(new Date());
        return task;
    }

    private static class EmptyRetryConfiguration implements RetryConfiguration {
        private final RetryTaskAccess access = new EmptyRetryTaskAccess();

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
        public int claimRetryTask(Long id, String executor, Date nextPlanTime, Long shardingKey, Integer expectedRetryNum) {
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

    private static final class TestRetryConfiguration extends EmptyRetryConfiguration {
        private final RetryTaskAccess access;

        private TestRetryConfiguration(RetryTaskAccess access) {
            this.access = access;
        }

        @Override
        public RetryTaskAccess getRetryTaskAcess() {
            return access;
        }
    }
}
