package com.smart.retry.core;

import com.smart.retry.core.config.SmartExecutorConfigure;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 守卫 Executor 两个池大小 setter 的绑定顺序语义。
 *
 * <p>Spring Boot 绑定嵌套属性时按属性名字母序执行 setter，corePoolSize 先于
 * maxPoolSize。若在 setCorePoolSize 里拿尚未绑定的 maxPoolSize 做交叉校验，
 * 就会把字段初始值当成用户配置值，报错指向用户根本没配的字段。
 */
class SmartExecutorConfigureBindingTest {

    private static final int DEFAULT_MAX_POOL_SIZE =
            Runtime.getRuntime().availableProcessors() * 2;

    @Test
    void settingCorePoolSizeBeforeMaxPoolSizeDoesNotReadUnboundMaxValue() {
        SmartExecutorConfigure.Executor executor = new SmartExecutorConfigure.Executor();

        // core 必须大于字段初始值 maxPoolSize，否则旧实现不会触发——
        // 那正是这个陷阱的边界：低核数机器上默认 max 小，更容易误报。
        int corePoolSize = DEFAULT_MAX_POOL_SIZE + 8;
        executor.setCorePoolSize(corePoolSize);
        executor.setMaxPoolSize(30);

        assertEquals(corePoolSize, executor.getCorePoolSize());
        assertEquals(30, executor.getMaxPoolSize());
    }

    @Test
    void nonPositivePoolSizesAreRejectedByEachSetter() {
        SmartExecutorConfigure.Executor executor = new SmartExecutorConfigure.Executor();

        assertThrows(IllegalArgumentException.class, () -> executor.setCorePoolSize(0));
        assertThrows(IllegalArgumentException.class, () -> executor.setCorePoolSize(-1));
        assertThrows(IllegalArgumentException.class, () -> executor.setMaxPoolSize(0));
    }

    @Test
    void crossPoolValidationHappensAtConsumerNotInSetters() {
        SmartExecutorConfigure.Executor executor = new SmartExecutorConfigure.Executor();

        // 交叉校验已从 setter 移到消费点 SimpleContainer.initConsumerExecutor，
        // 因此这里只存值、不报错；真正拒绝 core > max 的是线程池创建那一刻。
        int corePoolSize = DEFAULT_MAX_POOL_SIZE + 8;
        executor.setCorePoolSize(corePoolSize);
        executor.setMaxPoolSize(10);

        assertEquals(corePoolSize, executor.getCorePoolSize());
        assertEquals(10, executor.getMaxPoolSize());
    }
}
