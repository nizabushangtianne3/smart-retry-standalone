package com.smart.retry.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RetryTaskCache 去重集合的单元测试。
 *
 * <p>重点覆盖 {@link RetryTaskCache#tryMarkIfBelowLimit(String, int)}：
 * <ul>
 *     <li>未达上限时可标记；</li>
 *     <li>已达上限（含边界 size==max）时拒绝且不改变集合大小；</li>
 *     <li>已存在 key 重复标记被拒；</li>
 *     <li>并发下集合大小不超过 max（size 检查与 add 同锁原子的精确性）。</li>
 * </ul>
 */
class RetryTaskCacheTest {

    @BeforeEach
    void cleanState() {
        RetryTaskCache.clear();
    }

    @Test
    void tryMark_addsAndDedups() {
        assertTrue(RetryTaskCache.tryMark("k1"));
        assertEquals(1, RetryTaskCache.size());

        // 重复 key 返回 false，集合不增长
        assertFalse(RetryTaskCache.tryMark("k1"));
        assertEquals(1, RetryTaskCache.size());
    }

    @Test
    void unmark_removesKey() {
        RetryTaskCache.tryMark("k1");
        RetryTaskCache.unmark("k1");
        assertEquals(0, RetryTaskCache.size());

        // 释放后可再次成功标记
        assertTrue(RetryTaskCache.tryMark("k1"));
        assertEquals(1, RetryTaskCache.size());
    }

    @Test
    void tryMarkIfBelowLimit_belowLimit_succeeds() {
        assertTrue(RetryTaskCache.tryMarkIfBelowLimit("k1", 3));
        assertTrue(RetryTaskCache.tryMarkIfBelowLimit("k2", 3));
        assertTrue(RetryTaskCache.tryMarkIfBelowLimit("k3", 3));
        assertEquals(3, RetryTaskCache.size());
    }

    @Test
    void tryMarkIfBelowLimit_atLimit_rejectsAndKeepsSize() {
        RetryTaskCache.tryMark("k1");
        RetryTaskCache.tryMark("k2");
        RetryTaskCache.tryMark("k3");

        // size == max（3）时拒绝，且集合不变
        assertFalse(RetryTaskCache.tryMarkIfBelowLimit("k4", 3));
        assertEquals(3, RetryTaskCache.size());
    }

    @Test
    void tryMarkIfBelowLimit_aboveLimit_rejects() {
        RetryTaskCache.tryMark("k1");
        RetryTaskCache.tryMark("k2");
        RetryTaskCache.tryMark("k3");

        // 若 max 被调小到低于当前 size，同样拒绝
        assertFalse(RetryTaskCache.tryMarkIfBelowLimit("k4", 2));
        assertEquals(3, RetryTaskCache.size());
    }

    @Test
    void tryMarkIfBelowLimit_existingKey_rejectsEvenBelowLimit() {
        assertTrue(RetryTaskCache.tryMarkIfBelowLimit("k1", 5));
        assertFalse(RetryTaskCache.tryMarkIfBelowLimit("k1", 5));
        assertEquals(1, RetryTaskCache.size());
    }

    @Test
    void executionClaim_replacesOnlyQueuedPlaceholder() {
        Object queuedOwner = new Object();
        assertTrue(RetryTaskCache.trySchedule("k1", queuedOwner, 1));

        Object executionOwner = RetryTaskCache.claimExecution("k1");
        assertNotNull(executionOwner);
        assertNull(RetryTaskCache.claimExecution("k1"));
        assertTrue(RetryTaskCache.isOwner("k1", executionOwner));
        assertFalse(RetryTaskCache.isOwner("k1", queuedOwner));
        assertEquals(1, RetryTaskCache.size());
    }

    @Test
    void ownerRelease_doesNotRemoveReplacementPlaceholder() {
        Object previousOwner = new Object();
        Object replacementOwner = new Object();
        assertTrue(RetryTaskCache.trySchedule("k1", previousOwner, 1));
        RetryTaskCache.unmark("k1", previousOwner);
        assertTrue(RetryTaskCache.trySchedule("k1", replacementOwner, 1));

        RetryTaskCache.unmark("k1", previousOwner);

        assertTrue(RetryTaskCache.isOwner("k1", replacementOwner));
        assertEquals(1, RetryTaskCache.size());
        RetryTaskCache.unmark("k1", replacementOwner);
        assertEquals(0, RetryTaskCache.size());
    }

    /**
     * 并发下内存占位数不得超过 max，且恰好只有 max 个不同 key 成功。
     *
     * <p>用 CyclicBarrier 让 threads 个线程同时发起，竞争同一个上限。
     *
     * <p>局限（2026-12-15 反向验证确认）：本用例抓不到"把 size 检查移出 synchronized"这类
     * check-then-act 回归。实测把公开重载的 synchronized 去掉、线程数从 50 提到 256，
     * 三个断言依然全绿——因为 markIfAbsent 对 HashMap 的 containsKey+put 在实测时序下
     * 未暴露出越界，竞争被 CPU 串行化掩盖。要真正证明临界区原子性，需要能在锁内侧记的
     * 探针或 JCStress 这类并发测试框架，超出本仓库单测的可行范围。
     * 因此这里的断言只覆盖"结果与最终态正确"，不要把它当作原子性的证明。
     */
    @Test
    void tryMarkIfBelowLimit_concurrent_neverExceedsLimit() throws Exception {
        int max = 10;
        int threads = 50;
        AtomicInteger successCount = new AtomicInteger();
        AtomicInteger maxObservedSize = new AtomicInteger();
        CyclicBarrier barrier = new CyclicBarrier(threads);
        CountDownLatch done = new CountDownLatch(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int i = 0; i < threads; i++) {
                final String key = "concurrent-" + i;
                pool.submit(() -> {
                    try {
                        barrier.await();
                        if (RetryTaskCache.tryMarkIfBelowLimit(key, max)) {
                            successCount.incrementAndGet();
                        }
                        // 每次观测到的集合大小都必须不超过 max
                        maxObservedSize.accumulateAndGet(RetryTaskCache.size(), Math::max);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    } finally {
                        done.countDown();
                    }
                });
            }
            done.await();
        } finally {
            pool.shutdownNow();
        }

        assertEquals(max, successCount.get(),
                "并发下恰好只有 max 个不同 key 能成功标记，实际成功数: " + successCount.get());
        assertEquals(max, RetryTaskCache.size(),
                "最终集合大小应为 max，实际: " + RetryTaskCache.size());
        assertTrue(maxObservedSize.get() <= max,
                "任意观测时刻 size 不得超过 max，实际最大值: " + maxObservedSize.get());
    }
}
