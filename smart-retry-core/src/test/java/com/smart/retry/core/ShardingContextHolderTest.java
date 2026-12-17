package com.smart.retry.core;

import com.smart.retry.common.exception.RetryException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ShardingContextHolder 的静态分片集合契约。
 *
 * <p>{@code shardingIndexSet} 是 static 可变状态，跨测试类残留会让后续类的
 * {@code checkShardingInMemory}/{@code validateTaskInDB} 放行本应被拒的分片，
 * 表现为「本机绿、CI 偶发红」的顺序依赖故障。本测试既固定集合自身语义，
 * 也作为「任何测试类都必须自行复位」的参照写法。
 */
class ShardingContextHolderTest {

    @AfterEach
    void tearDown() {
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
        assertThrows(RetryException.class, ShardingContextHolder::getRandomShardingIndex,
                () -> "未初始化分片时必须显式失败，不能返回 null 让调用方写出 null 分区");

        assertTrue(ShardingContextHolder.shardingIndex().isEmpty(),
                () -> "空集合的读取必须返回空列表，不得抛异常破坏只读调用方");
    }
}