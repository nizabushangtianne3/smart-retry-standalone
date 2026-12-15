package com.smart.retry.mybatis.heart;

import com.smart.retry.common.RetryTaskHeart;
import com.smart.retry.common.SmartRetryExit;
import com.smart.retry.core.ShardingContextHolder;
import com.smart.retry.core.config.SmartExecutorConfigure;
import com.smart.retry.mybatis.entity.RetryShardingDO;
import com.smart.retry.mybatis.repo.RetryShardingRepo;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.CollectionUtils;

import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * @Author xiaoqiang
 * @Version MybatisHeart.java, v 0.1 2025年02月15日 22:19 xiaoqiang
 * @Description: 基于 MyBatis 的心跳实现：上报心跳并争抢不活跃分区
 */
public class MybatisHeart implements RetryTaskHeart {

    private static final Logger LOGGER = LoggerFactory.getLogger(MybatisHeart.class);

    private RetryShardingRepo retryShardingRepo;

    private String instanceId;

    private SmartExecutorConfigure smartExecutorConfigure;

    private final Object lifecycleMonitor = new Object();

    private final Object shardingRefreshMonitor = new Object();

    private final AtomicBoolean stopped = new AtomicBoolean(false);

    private volatile Thread heartbeatThread;

    private volatile Thread scrambleDeadShardingThread;




    public MybatisHeart(RetryShardingRepo retryShardingRepo,
                        String instanceId,
                        SmartExecutorConfigure smartExecutorConfigure) {
        this.retryShardingRepo = retryShardingRepo;

        this.instanceId = instanceId;
        this.smartExecutorConfigure = smartExecutorConfigure;
    }


    /**
     * 初始化心跳
     */
    @Override
    public void initHeart() {
        if (stopped.get()) {
            return;
        }
        String instanceId = getInstanceId();
        //1.初始化时先更新当前实例的心跳
        retryShardingRepo.updateLastHeartbeat(instanceId, 1);

        //2.初始化sharding
        List<RetryShardingDO> retryShardingDOS = retryShardingRepo.selectByInstanceId(instanceId);
        if (CollectionUtils.isEmpty(retryShardingDOS)) {
            RetryShardingDO retryShardingDO = new RetryShardingDO();
            retryShardingDO.setCreatorId(instanceId);
            retryShardingDO.setInstanceId(instanceId);
            retryShardingDO.setLastHeartbeat(new Date());
            retryShardingRepo.saveRetrySharding(retryShardingDO);
            retryShardingDOS = retryShardingRepo.selectByInstanceId(instanceId);
        }
        List<Long> existShardingIds = retryShardingDOS.stream()
                .map(RetryShardingDO::getId)
                .collect(Collectors.toList());
        ShardingContextHolder.initShardingIndex(existShardingIds);
    }


    class HeartbeatTask implements Runnable {
        @Override
        public void run() {
            String instanceId = getInstanceId();

            int interval = smartExecutorConfigure.getHealth().getInterval();

            while (SmartRetryExit.isRunning() && !stopped.get()) {
                try {
                    TimeUnit.SECONDS.sleep(interval);
                    if (stopped.get()) {
                        return;
                    }
                    int heartBeatCount = retryShardingRepo.updateLastHeartbeat(instanceId, 1);
                    if (LOGGER.isDebugEnabled()) {
                        LOGGER.debug("[MybatisHeart#heartBeat] heart beat success, instanceId:{}, heartBeatCount:{}", instanceId, heartBeatCount);
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception e) {
                    LOGGER.error("[MybatisHeart#heartBeat] heart beat error，instanceId:{}", instanceId, e);
                }
            }
        }
    }

    class ScrambleDeadShardingTask implements Runnable {
        @Override
        public void run() {
            String instanceId = getInstanceId();

            int timeout = smartExecutorConfigure.getHealth().getTimeout();
            int scanInterval = smartExecutorConfigure.getHealth().getScanInterval();
            while (SmartRetryExit.isRunning() && !stopped.get()) {
                try {
                    TimeUnit.SECONDS.sleep(scanInterval);
                    if (stopped.get()) {
                        return;
                    }
                    refreshShardings(instanceId, timeout);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception e) {
                    LOGGER.error("[MybatisHeart#scrambleDeadSharding] scrambleDeadSharding error，instanceId:{}", instanceId, e);
                }
            }
        }
    }

    private void refreshShardings(String instanceId, int timeout) {
        synchronized (shardingRefreshMonitor) {
            if (stopped.get()) {
                return;
            }
            int shardingCount = retryShardingRepo.scrambleDeadSharding(instanceId, 1, timeout);
            List<RetryShardingDO> retryShardingDOS = retryShardingRepo.selectByInstanceId(instanceId);
            if (stopped.get()) {
                return;
            }
            if (CollectionUtils.isEmpty(retryShardingDOS)) {
                initHeart();
                return;
            }
            List<Long> existShardingIds = retryShardingDOS.stream()
                    .map(RetryShardingDO::getId)
                    .collect(Collectors.toList());
            ShardingContextHolder.initShardingIndex(existShardingIds);
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("[MybatisHeart#scrambleDeadSharding] scrambleDeadSharding success, instanceId:{}, shardingCount:{}", instanceId, shardingCount);
            }
        }
    }

    private String getInstanceId() {
        //String instanceId = IpUtils.getIp()+":"+port;
        return instanceId;
    }

    @Override
    public void heartBeat() {
        if (stopped.get()) {
            return;
        }
        Thread thread = new Thread(new HeartbeatTask(), "smart-retry-heartbeat-" + getInstanceId());
        thread.setDaemon(true);
        synchronized (lifecycleMonitor) {
            if (stopped.get() || heartbeatThread != null) {
                return;
            }
            heartbeatThread = thread;
            thread.start();
        }

    }

    /**
     *
     */
    @Override
    public void scrambleDeadSharding() {
        if (stopped.get()) {
            return;
        }
        Thread thread = new Thread(new ScrambleDeadShardingTask(),
                "smart-retry-sharding-scan-" + getInstanceId());
        thread.setDaemon(true);
        synchronized (lifecycleMonitor) {
            if (stopped.get() || scrambleDeadShardingThread != null) {
                return;
            }
            scrambleDeadShardingThread = thread;
            thread.start();
        }
    }

    @Override
    public void destroy() {
        stopped.set(true);
        Thread scrambleThread;
        Thread beatThread;
        synchronized (lifecycleMonitor) {
            scrambleThread = scrambleDeadShardingThread;
            beatThread = heartbeatThread;
        }
        if (scrambleThread != null) {
            scrambleThread.interrupt();
        }
        if (beatThread != null) {
            beatThread.interrupt();
        }
        awaitTermination(scrambleThread);
        awaitTermination(beatThread);
        synchronized (lifecycleMonitor) {
            scrambleDeadShardingThread = null;
            heartbeatThread = null;
        }
    }

    private static void awaitTermination(Thread thread) {
        if (thread == null || thread == Thread.currentThread()) {
            return;
        }
        boolean interrupted = false;
        try {
            while (thread.isAlive()) {
                try {
                    thread.join();
                } catch (InterruptedException exception) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

}
