package com.smart.retry.mybatis.heart;

import com.smart.retry.core.HeartbeatContainer;
import com.smart.retry.core.ShardingContextHolder;
import com.smart.retry.core.config.SmartExecutorConfigure;
import com.smart.retry.mybatis.entity.RetryShardingDO;
import com.smart.retry.mybatis.repo.RetryShardingRepo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MybatisHeartColdStartTest {

    @AfterEach
    void tearDown() {
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
    }

    @Test
    void coldStart_savesOneShardingAndReloadsPersistedId() {
        ColdStartShardingRepo repo = new ColdStartShardingRepo();
        MybatisHeart heart = new MybatisHeart(repo, "cold-instance", configure());

        heart.initHeart();

        assertEquals(1, repo.saveCount.get(), "首次无分片记录时必须补一条分片记录");
        assertEquals(2, repo.selectCount.get(), "补录后必须重新查询以取得持久化分片 id");
        assertEquals(1, repo.heartbeatCount.get(), "初始化必须先更新当前实例心跳");
        RetryShardingDO saved = repo.saved.get(0);
        assertEquals("cold-instance", saved.getInstanceId(), "补录分片必须归属当前实例");
        assertEquals("cold-instance", saved.getCreatorId(), "补录分片必须记录创建者");
        assertNotNull(saved.getLastHeartbeat(), "补录分片必须记录首次心跳时间");
        assertEquals(Collections.singletonList(77L), ShardingContextHolder.shardingIndex(),
                "冷启动必须使用重新查询到的持久化分片 id");
    }

    @Test
    void stoppedHeart_initHeartDoesNotTouchShardingRepository() {
        ColdStartShardingRepo repo = new ColdStartShardingRepo();
        MybatisHeart heart = new MybatisHeart(repo, "stopped-instance", configure());

        heart.destroy();
        heart.initHeart();

        assertEquals(0, repo.heartbeatCount.get(), "停止后初始化不得更新心跳");
        assertEquals(0, repo.selectCount.get(), "停止后初始化不得查询分片");
        assertEquals(0, repo.saveCount.get(), "停止后初始化不得补录分片");
        assertEquals(Collections.emptyList(), ShardingContextHolder.shardingIndex(),
                "停止后初始化不得改写分片上下文");
    }

    @Test
    void emptyShardRefresh_reinitializesColdStartWithPersistedId() throws Exception {
        ColdStartShardingRepo repo = new ColdStartShardingRepo();
        repo.addSharding("refresh-instance", 77L);
        HeartbeatContainer container = new HeartbeatContainer(
                new MybatisHeart(repo, "refresh-instance", configure()));
        container.start();
        try {
            assertEquals(Collections.singletonList(77L), ShardingContextHolder.shardingIndex());

            repo.transferOnlyShardingAway("refresh-instance");
            assertTrue(repo.awaitScramble("refresh-instance"), "分片清空后应触发一次接管扫描");
            assertTrue(repo.awaitColdStartReload(), "清空后的接管扫描应进入冷启动重查路径");

            assertEquals(1, repo.saveCount.get(), "清空后的分片刷新必须补录一条分片记录");
            assertEquals(77L, repo.saved.get(0).getId(), "补录分片必须复用重查到的持久化 id");
            assertEquals(Collections.singletonList(77L), ShardingContextHolder.shardingIndex(),
                    "清空后的分片刷新必须恢复上下文分片集合");
        } finally {
            container.destroy();
        }
    }

    private static SmartExecutorConfigure configure() {
        SmartExecutorConfigure configure = new SmartExecutorConfigure();
        configure.getHealth().setInterval(1);
        configure.getHealth().setScanInterval(1);
        return configure;
    }

    private static final class ColdStartShardingRepo implements RetryShardingRepo {
        private final Map<String, AtomicInteger> heartbeatCounts = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> scrambleCounts = new ConcurrentHashMap<>();
        private final Map<String, CountDownLatch> scrambleSignals = new ConcurrentHashMap<>();
        private final List<RetryShardingDO> shardings = new CopyOnWriteArrayList<>();
        private final List<RetryShardingDO> saved = new CopyOnWriteArrayList<>();
        private final AtomicInteger heartbeatCount = new AtomicInteger();
        private final AtomicInteger selectCount = new AtomicInteger();
        private final AtomicInteger saveCount = new AtomicInteger();
        private final CountDownLatch coldStartReload = new CountDownLatch(1);

        private void addSharding(String instanceId, Long id) {
            RetryShardingDO sharding = new RetryShardingDO();
            sharding.setId(id);
            sharding.setInstanceId(instanceId);
            sharding.setCreatorId(instanceId);
            shardings.add(sharding);
        }

        private void transferOnlyShardingAway(String instanceId) {
            List<RetryShardingDO> owned = new ArrayList<>();
            shardings.removeIf(sharding -> {
                if (instanceId.equals(sharding.getInstanceId())) {
                    owned.add(sharding);
                    return true;
                }
                return false;
            });
            RetryShardingDO transferred = owned.get(0);
            transferred.setInstanceId("other-instance");
            shardings.add(transferred);
        }

        private boolean awaitScramble(String instanceId) throws InterruptedException {
            return scrambleSignals.computeIfAbsent(instanceId, key -> new CountDownLatch(1))
                    .await(3, TimeUnit.SECONDS);
        }

        private boolean awaitColdStartReload() throws InterruptedException {
            return coldStartReload.await(3, TimeUnit.SECONDS);
        }

        @Override
        public long saveRetrySharding(RetryShardingDO retrySharding) {
            retrySharding.setId(77L);
            saved.add(retrySharding);
            saveCount.incrementAndGet();
            shardings.add(retrySharding);
            return 77L;
        }

        @Override
        public int updateLastHeartbeat(String instanceId, int status) {
            heartbeatCounts.computeIfAbsent(instanceId, key -> new AtomicInteger())
                    .incrementAndGet();
            heartbeatCount.incrementAndGet();
            return 1;
        }

        @Override
        public int scrambleDeadSharding(String instanceId, int status, int timeout) {
            AtomicInteger count = scrambleCounts.computeIfAbsent(instanceId,
                    key -> new AtomicInteger());
            int currentCount = count.incrementAndGet();
            if (currentCount > 1) {
                scrambleSignals.computeIfAbsent(instanceId, key -> new CountDownLatch(1))
                        .countDown();
            }
            return 1;
        }

        @Override
        public List<RetryShardingDO> selectByInstanceId(String instanceId) {
            selectCount.incrementAndGet();
            List<RetryShardingDO> result = new ArrayList<>();
            for (RetryShardingDO sharding : shardings) {
                if (instanceId.equals(sharding.getInstanceId())) {
                    result.add(copyWithIdentity(sharding));
                }
            }
            if (saveCount.get() > 0) {
                coldStartReload.countDown();
            }
            return result;
        }

        private RetryShardingDO copyWithIdentity(RetryShardingDO source) {
            RetryShardingDO target = new RetryShardingDO();
            target.setId(source.getId());
            target.setInstanceId(source.getInstanceId());
            target.setCreatorId(source.getCreatorId());
            target.setLastHeartbeat(source.getLastHeartbeat() == null
                    ? new Date() : source.getLastHeartbeat());
            return target;
        }
    }
}
