package com.smart.retry.mybatis.heart;

import com.smart.retry.core.HeartbeatContainer;
import com.smart.retry.core.ShardingContextHolder;
import com.smart.retry.core.config.SmartExecutorConfigure;
import com.smart.retry.mybatis.entity.RetryShardingDO;
import com.smart.retry.mybatis.repo.RetryShardingRepo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MybatisHeartLifecycleTest {

    @AfterEach
    void tearDown() {
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
    }

    @Test
    void destroy_stopsOldInstanceAndNewInstanceCanStart() throws Exception {
        RecordingShardingRepo repo = new RecordingShardingRepo();
        repo.addSharding("instance-a", 11L);
        repo.addSharding("instance-b", 22L);
        SmartExecutorConfigure configure = configure();

        HeartbeatContainer first = new HeartbeatContainer(
                new MybatisHeart(repo, "instance-a", configure));
        first.start();
        assertTrue(repo.awaitHeartbeat("instance-a"), "旧实例心跳线程应已运行");
        assertTrue(repo.awaitScramble("instance-a"), "旧实例分片扫描线程应已运行");

        first.destroy();
        assertFalse(isAlive("smart-retry-heartbeat-instance-a"),
                "销毁后的旧心跳线程必须退出");
        assertFalse(isAlive("smart-retry-sharding-scan-instance-a"),
                "销毁后的旧分片扫描线程必须退出");
        int firstHeartbeatCount = repo.heartbeatCount("instance-a");
        int firstScrambleCount = repo.scrambleCount("instance-a");

        HeartbeatContainer second = new HeartbeatContainer(
                new MybatisHeart(repo, "instance-b", configure));
        second.start();
        assertTrue(repo.awaitHeartbeat("instance-b"), "新实例心跳线程应正常运行");
        assertTrue(repo.awaitScramble("instance-b"), "新实例分片扫描线程应正常运行");

        Thread.sleep(1200L);

        assertEquals(firstHeartbeatCount, repo.heartbeatCount("instance-a"),
                "销毁后的旧实例不得继续更新心跳");
        assertEquals(firstScrambleCount, repo.scrambleCount("instance-a"),
                "销毁后的旧实例不得继续接管分片");
        assertEquals(Collections.singletonList(22L), ShardingContextHolder.shardingIndex(),
                "销毁后的旧实例不得改写新实例分片集合");

        second.destroy();
        first.destroy();
    }

    @Test
    void shardingRefresh_removesTransferredShardWithoutNewAcquisition() throws Exception {
        RecordingShardingRepo repo = new RecordingShardingRepo();
        repo.addSharding("instance-a", 11L);
        repo.addSharding("instance-a", 12L);
        SmartExecutorConfigure configure = configure();
        HeartbeatContainer container = new HeartbeatContainer(
                new MybatisHeart(repo, "instance-a", configure));
        container.start();
        try {
            assertEquals(Arrays.asList(11L, 12L), ShardingContextHolder.shardingIndex());

            repo.transferShardToOtherOwner("instance-a", 11L);
            assertTrue(repo.awaitScramble("instance-a"));

            assertEquals(Collections.singletonList(12L), ShardingContextHolder.shardingIndex(),
                    "没有新抢到分片时也必须移除已失所有权的分片");
        } finally {
            container.destroy();
        }
    }

    @Test
    void repeatedStartCalls_doNotCreateDuplicateHeartbeatThreads() throws Exception {
        RecordingShardingRepo repo = new RecordingShardingRepo();
        repo.addSharding("instance-a", 11L);
        SmartExecutorConfigure configure = configure();
        MybatisHeart heart = new MybatisHeart(repo, "instance-a", configure);

        heart.heartBeat();
        heart.heartBeat();
        heart.scrambleDeadSharding();
        heart.scrambleDeadSharding();

        try {
            assertEquals(1, countThreads("smart-retry-heartbeat-instance-a"));
            assertEquals(1, countThreads("smart-retry-sharding-scan-instance-a"));
        } finally {
            heart.destroy();
        }
    }

    @Test
    void slowShardTakeover_doesNotBlockHeartbeat() throws Exception {
        BlockingScrambleShardingRepo repo = new BlockingScrambleShardingRepo();
        repo.addSharding("instance-a", 11L);
        SmartExecutorConfigure configure = configure();
        HeartbeatContainer container = new HeartbeatContainer(
                new MybatisHeart(repo, "instance-a", configure));

        try {
            container.start();
            assertTrue(repo.awaitScrambleStarted(),
                    "分片接管线程应进入数据库调用");
            assertTrue(repo.awaitHeartbeatDuringScramble(),
                    "分片接管阻塞时心跳更新不应被同一生命周期锁阻塞");
        } finally {
            repo.releaseScramble();
            container.destroy();
        }
    }

    @Test
    void interruptibleSlowShardTakeover_allowsDestroyToFinish() throws Exception {
        BlockingScrambleShardingRepo repo = new BlockingScrambleShardingRepo();
        repo.addSharding("instance-a", 11L);
        SmartExecutorConfigure configure = configure();
        HeartbeatContainer container = new HeartbeatContainer(
                new MybatisHeart(repo, "instance-a", configure));
        container.start();
        assertTrue(repo.awaitScrambleStarted());

        FutureTask<Void> destruction = new FutureTask<>(() -> {
            container.destroy();
            return null;
        });
        Thread destroyThread = new Thread(destruction, "test-heart-destroy");
        destroyThread.start();
        try {
            assertTrue(repo.awaitDestroyInterrupt(), "销毁应中断正在执行接管的数据库线程");
            destruction.get(3, TimeUnit.SECONDS);
            assertFalse(isAlive("smart-retry-sharding-scan-instance-a"));
        } finally {
            repo.releaseScramble();
            destroyThread.join(3000L);
            container.destroy();
        }
    }

    private static SmartExecutorConfigure configure() {
        SmartExecutorConfigure configure = new SmartExecutorConfigure();
        configure.getHealth().setInterval(1);
        configure.getHealth().setScanInterval(1);
        return configure;
    }

    private static boolean isAlive(String threadName) {
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (threadName.equals(thread.getName()) && thread.isAlive()) {
                return true;
            }
        }
        return false;
    }

    private static int countThreads(String threadName) {
        int count = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (threadName.equals(thread.getName()) && thread.isAlive()) {
                count++;
            }
        }
        return count;
    }

    private static final class RecordingShardingRepo implements RetryShardingRepo {
        private final Map<String, AtomicInteger> heartbeatCounts = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> scrambleCounts = new ConcurrentHashMap<>();
        private final Map<String, List<RetryShardingDO>> shardings = new ConcurrentHashMap<>();
        private final Map<String, CountDownLatch> heartbeatSignals = new ConcurrentHashMap<>();
        private final Map<String, CountDownLatch> scrambleSignals = new ConcurrentHashMap<>();

        private void addSharding(String instanceId, Long id) {
            RetryShardingDO sharding = new RetryShardingDO();
            sharding.setId(id);
            sharding.setInstanceId(instanceId);
            sharding.setCreatorId(instanceId);
            shardings.computeIfAbsent(instanceId, key -> new CopyOnWriteArrayList<>()).add(sharding);
        }

        private void transferShardToOtherOwner(String instanceId, Long id) {
            List<RetryShardingDO> owned = shardings.get(instanceId);
            owned.removeIf(sharding -> id.equals(sharding.getId()));
            RetryShardingDO transferred = new RetryShardingDO();
            transferred.setId(id);
            transferred.setInstanceId("instance-b");
            shardings.put("instance-b", Collections.singletonList(transferred));
        }

        private boolean awaitHeartbeat(String instanceId) throws InterruptedException {
            return heartbeatSignal(instanceId).await(3, TimeUnit.SECONDS);
        }

        private boolean awaitScramble(String instanceId) throws InterruptedException {
            return scrambleSignal(instanceId).await(3, TimeUnit.SECONDS);
        }

        private int heartbeatCount(String instanceId) {
            AtomicInteger count = heartbeatCounts.get(instanceId);
            return count == null ? 0 : count.get();
        }

        private int scrambleCount(String instanceId) {
            AtomicInteger count = scrambleCounts.get(instanceId);
            return count == null ? 0 : count.get();
        }

        private CountDownLatch heartbeatSignal(String instanceId) {
            return heartbeatSignals.computeIfAbsent(instanceId, key -> new CountDownLatch(1));
        }

        private CountDownLatch scrambleSignal(String instanceId) {
            return scrambleSignals.computeIfAbsent(instanceId, key -> new CountDownLatch(1));
        }

        @Override
        public long saveRetrySharding(RetryShardingDO retrySharding) {
            return 1L;
        }

        @Override
        public int updateLastHeartbeat(String instanceId, int status) {
            AtomicInteger count = heartbeatCounts.computeIfAbsent(instanceId,
                    key -> new AtomicInteger());
            count.incrementAndGet();
            heartbeatSignal(instanceId).countDown();
            return 1;
        }

        @Override
        public int scrambleDeadSharding(String instanceId, int status, int timeout) {
            AtomicInteger count = scrambleCounts.computeIfAbsent(instanceId,
                    key -> new AtomicInteger());
            count.incrementAndGet();
            if (count.get() > 1) {
                scrambleSignal(instanceId).countDown();
            }
            return 1;
        }

        @Override
        public List<RetryShardingDO> selectByInstanceId(String instanceId) {
            List<RetryShardingDO> result = shardings.get(instanceId);
            return result == null ? new ArrayList<>() : result;
        }
    }

    private static final class BlockingScrambleShardingRepo implements RetryShardingRepo {
        private final List<RetryShardingDO> shardings = new CopyOnWriteArrayList<>();
        private final CountDownLatch scrambleStarted = new CountDownLatch(1);
        private final CountDownLatch releaseScramble = new CountDownLatch(1);
        private final CountDownLatch destroyInterrupt = new CountDownLatch(1);
        private final CountDownLatch heartbeatDuringScramble = new CountDownLatch(1);
        private final AtomicBoolean scrambleInProgress = new AtomicBoolean(false);

        private void addSharding(String instanceId, Long id) {
            RetryShardingDO sharding = new RetryShardingDO();
            sharding.setId(id);
            sharding.setInstanceId(instanceId);
            sharding.setCreatorId(instanceId);
            shardings.add(sharding);
        }

        private boolean awaitScrambleStarted() throws InterruptedException {
            return scrambleStarted.await(3, TimeUnit.SECONDS);
        }

        private boolean awaitHeartbeatDuringScramble() throws InterruptedException {
            return heartbeatDuringScramble.await(3, TimeUnit.SECONDS);
        }

        private void releaseScramble() {
            releaseScramble.countDown();
        }

        private boolean awaitDestroyInterrupt() throws InterruptedException {
            return destroyInterrupt.await(3, TimeUnit.SECONDS);
        }

        @Override
        public long saveRetrySharding(RetryShardingDO retrySharding) {
            return 1L;
        }

        @Override
        public int updateLastHeartbeat(String instanceId, int status) {
            if (scrambleInProgress.get()) {
                heartbeatDuringScramble.countDown();
            }
            return 1;
        }

        @Override
        public int scrambleDeadSharding(String instanceId, int status, int timeout) {
            scrambleInProgress.set(true);
            scrambleStarted.countDown();
            try {
                releaseScramble.await();
            } catch (InterruptedException exception) {
                destroyInterrupt.countDown();
                throw new IllegalStateException("interrupted while scrambling dead shardings");
            }
            return 1;
        }

        @Override
        public List<RetryShardingDO> selectByInstanceId(String instanceId) {
            return new ArrayList<>(shardings);
        }
    }
}
