package com.smart.retry.common.constant;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 策略枚举的反查口径。
 *
 * <p>NextPlanTimeStrategyManager 依赖 getByCode 把库里持久化的整数映射回策略，
 * 未命中返回 null 这条分支此前零覆盖，一旦改成默认回落或抛异常，调用方的 null 处理会被静默改变。
 */
class NextPlanTimeStrategyEnumTest {

    @Test
    void everyDeclaredCodeResolvesToItsOwnConstant() {
        assertEquals(1, NextPlanTimeStrategyEnum.FIXED.getCode());
        assertEquals(2, NextPlanTimeStrategyEnum.INCREMENTING.getCode());
        assertEquals(3, NextPlanTimeStrategyEnum.FIBONACCI.getCode());
        assertEquals(4, NextPlanTimeStrategyEnum.BACKOFF.getCode());

        assertSame(NextPlanTimeStrategyEnum.FIXED, NextPlanTimeStrategyEnum.getByCode(1));
        assertSame(NextPlanTimeStrategyEnum.INCREMENTING, NextPlanTimeStrategyEnum.getByCode(2));
        assertSame(NextPlanTimeStrategyEnum.FIBONACCI, NextPlanTimeStrategyEnum.getByCode(3));
        assertSame(NextPlanTimeStrategyEnum.BACKOFF, NextPlanTimeStrategyEnum.getByCode(4));
    }

    @Test
    void undeclaredCodeReturnsNullInsteadOfFallingBack() {
        // 下界外与上界外两个方向：都不能悄悄回落到某个默认策略
        assertNull(NextPlanTimeStrategyEnum.getByCode(0));
        assertNull(NextPlanTimeStrategyEnum.getByCode(5));
        assertNull(NextPlanTimeStrategyEnum.getByCode(99));
        assertNull(NextPlanTimeStrategyEnum.getByCode(-1));
    }

    @Test
    void descriptionsAreDistinctAndNonBlank() {
        // desc 会出现在运营配置与排查日志里，空串等于没写；重名则无法靠 desc 反查
        Set<String> seen = new HashSet<>();
        for (NextPlanTimeStrategyEnum strategy : NextPlanTimeStrategyEnum.values()) {
            assertNotNull(strategy.getDesc());
            assertFalse(strategy.getDesc().trim().isEmpty());
            assertTrue(seen.add(strategy.getDesc()));
        }
    }
}
