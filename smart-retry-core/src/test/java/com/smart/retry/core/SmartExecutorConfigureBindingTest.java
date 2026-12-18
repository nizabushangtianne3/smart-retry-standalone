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
    void nonPositiveBeforeDaysAreRejected() {
        // ClearTask 把 beforeDays 原样透传给 deleteHistoryRetryTask，
        // 清理基准 = now - beforeDays 天。beforeDays <= 0 时基准落到当前或未来，
        // 等价于把整张历史表纳入清理范围（含刚成功的任务）。
        SmartExecutorConfigure.ClearTask clearTask = new SmartExecutorConfigure.ClearTask();

        assertThrows(IllegalArgumentException.class, () -> clearTask.setBeforeDays(0));
        assertThrows(IllegalArgumentException.class, () -> clearTask.setBeforeDays(-1));
    }

    @Test
    void beforeDaysLowerBoundIsOneNotZero() {
        // 下界是 < 1 而非 <= 1：1 天必须合法，否则永远删不掉任何历史任务
        SmartExecutorConfigure.ClearTask clearTask = new SmartExecutorConfigure.ClearTask();

        clearTask.setBeforeDays(1);

        assertEquals(1, clearTask.getBeforeDays());
    }

    @Test
    void nonPositiveLimitRowsAreRejected() {
        // limitRows 进入三方言的 LIMIT / ROWNUM <=。limitRows = 0 会让一次清理
        // 扫全表而不是分批；且 Oracle 的 ROWNUM <= 0 直接恒假，清理会静默失效。
        SmartExecutorConfigure.ClearTask clearTask = new SmartExecutorConfigure.ClearTask();

        assertThrows(IllegalArgumentException.class, () -> clearTask.setLimitRows(0));
        assertThrows(IllegalArgumentException.class, () -> clearTask.setLimitRows(-1));
    }

    @Test
    void limitRowsLowerBoundIsOneNotZero() {
        SmartExecutorConfigure.ClearTask clearTask = new SmartExecutorConfigure.ClearTask();

        clearTask.setLimitRows(1);

        assertEquals(1, clearTask.getLimitRows());
    }

    @Test
    void rejectedSetterDoesNotMutatePreviousValue() {
        // 校验必须先于赋值：被拒后字段还应保持上一次的合法值，
        // 否则 Spring 绑定失败时会留下一个半配置状态
        SmartExecutorConfigure.ClearTask clearTask = new SmartExecutorConfigure.ClearTask();
        clearTask.setBeforeDays(7);
        clearTask.setLimitRows(50);

        assertThrows(IllegalArgumentException.class, () -> clearTask.setBeforeDays(0));
        assertThrows(IllegalArgumentException.class, () -> clearTask.setLimitRows(0));

        assertEquals(7, clearTask.getBeforeDays());
        assertEquals(50, clearTask.getLimitRows());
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

    /**
     * 扫描间隔三个 setter 的拒绝分支此前零断言：Spring Boot 绑定外部配置时
     * 用户填错值（如 {@code max-in-memory: 50}）必须启动失败而不是静默跑。
     *
     * <p>三个下界的一致性各不相同，合并成一条会漏掉边界差异：
     * {@code < 1}、{@code < 2}、{@code < 100}。
     */
    @Test
    void scanSettingsRejectOutOfRangeValues() {
        SmartExecutorConfigure configure = new SmartExecutorConfigure();

        assertThrows(IllegalArgumentException.class, () -> configure.setTaskFindInterval(0));
        assertThrows(IllegalArgumentException.class, () -> configure.setTaskFindInterval(-1));
        assertThrows(IllegalArgumentException.class, () -> configure.setScanPreloadMultiplier(1));
        assertThrows(IllegalArgumentException.class, () -> configure.setScanPreloadMultiplier(0));
        assertThrows(IllegalArgumentException.class, () -> configure.setMaxInMemory(99));
        assertThrows(IllegalArgumentException.class, () -> configure.setMaxInMemory(-1));
    }

    /**
     * 下界精确到等号：{@code < 1} / {@code < 2} / {@code < 100} 都意味着下界值本身合法。
     *
     * <p>没有这一组放行侧，把任一守卫写成 {@code <= 下界} 也能让拒绝侧全绿。
     * scanPreloadMultiplier 的下界是 2 而非 1 尤其容易写错。
     */
    @Test
    void scanSettingsAcceptLowerBoundValues() {
        SmartExecutorConfigure configure = new SmartExecutorConfigure();

        configure.setTaskFindInterval(1);
        configure.setScanPreloadMultiplier(2);
        configure.setMaxInMemory(100);

        assertEquals(1, configure.getTaskFindInterval());
        assertEquals(2, configure.getScanPreloadMultiplier());
        assertEquals(100, configure.getMaxInMemory());
    }

    /**
     * 默认值是外部配置未覆盖时的真实行为：{@code 20 / 2 / 3000}。
     *
     * <p>20 与预加载倍数 2 共同决定 preloadWindow = 40s；maxInMemory 3000 是
     * tryMarkIfBelowLimit 的上限。这两个数此前从未被任何断言固定过。
     */
    @Test
    void scanSettingsDefaultsArePublicContract() {
        SmartExecutorConfigure configure = new SmartExecutorConfigure();

        assertEquals(20, configure.getTaskFindInterval());
        assertEquals(2, configure.getScanPreloadMultiplier());
        assertEquals(3000, configure.getMaxInMemory());
    }

    /**
     * 校验必须先于赋值：被拒后字段仍应保持上一次的合法值。
     *
     * <p>与 ClearTask 那条同理——若先赋值再校验，绑定失败时会留下半配置状态，
     * 而默认值恰好落在合法区间内，这个漏洞不会被任何现有用例发现。
     */
    @Test
    void rejectedScanSettingDoesNotMutatePreviousValue() {
        SmartExecutorConfigure configure = new SmartExecutorConfigure();
        configure.setTaskFindInterval(7);
        configure.setScanPreloadMultiplier(3);
        configure.setMaxInMemory(500);

        assertThrows(IllegalArgumentException.class, () -> configure.setTaskFindInterval(0));
        assertThrows(IllegalArgumentException.class, () -> configure.setScanPreloadMultiplier(1));
        assertThrows(IllegalArgumentException.class, () -> configure.setMaxInMemory(99));

        assertEquals(7, configure.getTaskFindInterval());
        assertEquals(3, configure.getScanPreloadMultiplier());
        assertEquals(500, configure.getMaxInMemory());
    }

}
