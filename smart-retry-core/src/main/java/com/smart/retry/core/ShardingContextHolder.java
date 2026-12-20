package com.smart.retry.core;

import com.smart.retry.common.exception.RetryException;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * @Author xiaoqiang
 * @Version ShardingIndex.java, v 0.1 2025年02月15日 21:42 xiaoqiang
 * @Description: 持有分片索引集合，任务创建时取最小索引分配分区
 */
public class ShardingContextHolder {


    private static Set<Long> shardingIndexSet = new TreeSet<>();
    //private static AtomicLong totalIndex = new AtomicLong(0);


    private static ReentrantReadWriteLock readWriteLock = new ReentrantReadWriteLock();

    private static ReentrantReadWriteLock.ReadLock readLock = readWriteLock.readLock();

    private static ReentrantReadWriteLock.WriteLock writeLock = readWriteLock.writeLock();


    public static List<Long> shardingIndex() {
        try {
            readLock.lock();
            return new ArrayList<>(shardingIndexSet);
        } finally {
            readLock.unlock();
        }
    }

    /**
     * 判断指定分片是否属于当前实例。
     *
     * @param shard  分片索引
     * @param onRead 命中读锁后的回调，用于验证真实读取路径；可为 null
     * @return true=当前实例负责该分片，false=不属于或未初始化
     */
    public static boolean containsShard(Long shard, Runnable onRead) {
        try {
            readLock.lock();
            boolean found = shardingIndexSet.contains(shard);
            if (found && onRead != null) {
                onRead.run();
            }
            return found;
        } finally {
            readLock.unlock();
        }
    }

    public static void initShardingIndex(List<Long> shardingIndexList) {
        try {
            writeLock.lock();
            shardingIndexSet.clear();
            shardingIndexSet.addAll(shardingIndexList);

        } finally {
            writeLock.unlock();
        }
    }

    /**
     * 默认只取最小的一个分区, 避免多个一个机器的任务分配到多个分区
     * @return
     */
    public static Long getRandomShardingIndex() {

        try {
            readLock.lock();
            if (shardingIndexSet.isEmpty()) {
                throw new RetryException("sharding index is not init");
            }
            return shardingIndexSet.iterator().next();
        } finally {
            readLock.unlock();
        }
    }

}
