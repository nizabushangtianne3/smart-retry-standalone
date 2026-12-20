package com.smart.retry.core;

import com.smart.retry.common.exception.RetryException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ShardingContextHolder 的静态分片集合契约。
 *
 * <p>{@code shardingIndexSet} 是 static 可变状态，跨测试类残留会让后续类的
 * {@code checkShardingInMemory}/{@code validateTaskInDB} 放行本应被拒的分片，
 * 表现为「本机绿、CI 偶发红」的顺序依赖故障。本测试既固定集合自身语义，
 * 也作为「任何测试类都必须自行复位」的参照写法。
 *
 * <p>四条契约中只有「空集合」这条的前提是全局状态，因此 setUp() 在每个用例前
 * 显式把集合复位为空；另外三条各自在用例体内初始化，不依赖执行顺序。
 */
class ShardingContextHolderTest {

    @AfterEach
    void tearDown() {
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
    }

    @BeforeEach
    void setUp() {
        // 「未初始化」这条用例读的是静态集合，前提必须由本测试自己建立。
        // 依赖别的类是否复位 = 顺序依赖，类序一变就假红（CI 上已发生过一次）。
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
    }

    @Test
    void initialisedIndexesAreExposedInSortedOrder() {
        ShardingContextHolder.initShardingIndex(Arrays.asList(2L, 0L, 1L));

        assertEquals(List.of(0L, 1L, 2L), ShardingContextHolder.shardingIndex(),
                "分片索引必须按升序暴露，TreeSet 的去重与排序不能丢");
    }

    @Test
    void reinitialisingReplacesRatherThanMerges() {
        ShardingContextHolder.initShardingIndex(List.of(0L, 1L));
        ShardingContextHolder.initShardingIndex(List.of(3L));

        assertEquals(List.of(3L), ShardingContextHolder.shardingIndex(),
                "再次初始化必须整体替换而非并集，否则残留旧分片会让任务投递到已下线的分区");
    }

    @Test
    void randomIndexPicksSmallestShard() {
        ShardingContextHolder.initShardingIndex(Arrays.asList(4L, 1L, 9L));

        assertEquals(1L, ShardingContextHolder.getRandomShardingIndex(),
                "同一实例的任务必须集中到最小分区，避免单机任务被分散打散分片均衡");
    }

    @Test
    void emptyIndexesRejectInsteadOfReturningNull() {
        // 前提由 setUp() 统一建立：空集合。这里不要自己再 init 一次——
        // 那样 setUp 的存在就失去意义，回归时会漏掉「前提由谁负责」。
        assertThrows(RetryException.class, ShardingContextHolder::getRandomShardingIndex,
                () -> "未初始化分片时必须显式失败，不能返回 null 让调用方写出 null 分区");

        assertTrue(ShardingContextHolder.shardingIndex().isEmpty(),
                () -> "空集合的读取必须返回空列表，不得抛异常破坏只读调用方");
    }

    @Test
    void containsShardReadsCurrentSnapshotWithoutAllocation() {
        AtomicBoolean firstQuery = new AtomicBoolean();
        ShardingContextHolder.initShardingIndex(List.of(0L, 1L, 2L));

        assertTrue(ShardingContextHolder.containsShard(0L, () -> firstQuery.getAndSet(true)),
                "当前实例持有的分片必须命中");
        assertTrue(firstQuery.get(), "免复制查询必须真正读到分片状态");

        assertFalse(ShardingContextHolder.containsShard(99L, () -> {
        }), "外部分片不得命中");

        ShardingContextHolder.initShardingIndex(List.of(3L));
        assertFalse(ShardingContextHolder.containsShard(0L, () -> {
        }), "重新初始化后旧分片不得命中");
        assertTrue(ShardingContextHolder.containsShard(3L, () -> {
        }));
    }
}
