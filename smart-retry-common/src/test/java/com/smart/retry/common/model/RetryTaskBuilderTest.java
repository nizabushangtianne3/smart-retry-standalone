package com.smart.retry.common.model;

import com.smart.retry.common.constant.NextPlanTimeStrategyEnum;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * RetryTaskBuilder 的默认值与 setter/getter 契约。
 *
 * <p>这个链式构建对象此前零直测覆盖，代价是改错一个默认值不会有任何用例报红，
 * 而默认值会静默流入 SimpleRetryTaskOperator 的建库路径，影响每一个不显式设置该字段的调用方。
 */
class RetryTaskBuilderTest {

    @Test
    void noArgFactorySeedsDelayAndStrategyDefaults() {
        RetryTaskBuilder<String> builder = RetryTaskBuilder.of();
        // 两个默认值由字段初始化器决定：首次执行前等 5 秒、固定间隔
        assertEquals(5, builder.getDelaySecond());
        assertSame(NextPlanTimeStrategyEnum.FIXED, builder.getNextPlanTimeStrategy());
    }

    @Test
    void noArgFactoryLeavesOptionalFieldsNull() {
        RetryTaskBuilder<String> builder = RetryTaskBuilder.of();
        // 这些字段只有显式 withXxx 才有值；默认必须是 null 而非 0 或空串，
        // 否则无法区分用户没填与用户填了 0
        assertNull(builder.getTaskCode());
        assertNull(builder.getTaskDesc());
        assertNull(builder.getIntervalSecond());
        assertNull(builder.getRetryNum());
        assertNull(builder.getParam());
    }

    @Test
    void everySetterStoresItsOwnValue() {
        RetryTaskBuilder<Integer> builder = RetryTaskBuilder.of();
        builder.withTaskCode("task-code")
                .withTaskDesc("task-desc")
                .withDelaySecond(30)
                .withIntervalSecond(7)
                .withRetryNum(4)
                .withNextPlanTimeStrategy(NextPlanTimeStrategyEnum.BACKOFF)
                .withParam(42);

        assertEquals("task-code", builder.getTaskCode());
        assertEquals("task-desc", builder.getTaskDesc());
        assertEquals(30, builder.getDelaySecond());
        assertEquals(7, builder.getIntervalSecond());
        assertEquals(4, builder.getRetryNum());
        assertSame(NextPlanTimeStrategyEnum.BACKOFF, builder.getNextPlanTimeStrategy());
        assertEquals(42, builder.getParam());
    }

    @Test
    void fiveArgFactoryCopiesEveryArgumentAndKeepsStrategyDefault() {
        RetryTaskBuilder<String> builder = RetryTaskBuilder.of("code", "desc", 9, 3, "payload");

        assertEquals("code", builder.getTaskCode());
        assertEquals("desc", builder.getTaskDesc());
        assertEquals(9, builder.getIntervalSecond());
        assertEquals(3, builder.getRetryNum());
        assertEquals("payload", builder.getParam());
        // 五参工厂不透传 delaySecond 与策略，仍落到字段默认值
        assertEquals(5, builder.getDelaySecond());
        assertSame(NextPlanTimeStrategyEnum.FIXED, builder.getNextPlanTimeStrategy());
    }

    @Test
    void settersReturnThisForChaining() {
        RetryTaskBuilder<String> builder = RetryTaskBuilder.of();
        // 链式用法依赖每个 withXxx 返回自身；返回 void 或新对象都会让调用方静默丢配置
        assertSame(builder, builder.withTaskCode("c"));
        assertSame(builder, builder.withTaskDesc("d"));
        assertSame(builder, builder.withDelaySecond(1));
        assertSame(builder, builder.withIntervalSecond(2));
        assertSame(builder, builder.withRetryNum(3));
        assertSame(builder, builder.withNextPlanTimeStrategy(NextPlanTimeStrategyEnum.INCREMENTING));
        assertSame(builder, builder.withParam("p"));
    }
}
