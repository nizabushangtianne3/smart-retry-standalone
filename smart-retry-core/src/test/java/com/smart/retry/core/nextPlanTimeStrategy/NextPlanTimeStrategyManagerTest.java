package com.smart.retry.core.nextPlanTimeStrategy;

import com.smart.retry.common.constant.NextPlanTimeStrategyEnum;
import com.smart.retry.common.exception.RetryException;
import com.smart.retry.common.model.RetryTask;
import org.junit.jupiter.api.Test;

import java.util.Date;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NextPlanTimeStrategyManagerTest {

    private static final long CURRENT_TIME = 4_100_000_000_000L;

    /**
     * nextTime 是任务执行热路径；四种策略都无状态，分发时应复用单例，
     * 而不是每次计算都新建策略对象。
     */
    @Test
    void reusesStatelessStrategyInstances() throws Exception {
        assertSame(strategy(NextPlanTimeStrategyEnum.FIXED),
                strategy(NextPlanTimeStrategyEnum.FIXED));
        assertSame(strategy(NextPlanTimeStrategyEnum.INCREMENTING),
                strategy(NextPlanTimeStrategyEnum.INCREMENTING));
        assertSame(strategy(NextPlanTimeStrategyEnum.BACKOFF),
                strategy(NextPlanTimeStrategyEnum.BACKOFF));
        assertSame(strategy(NextPlanTimeStrategyEnum.FIBONACCI),
                strategy(NextPlanTimeStrategyEnum.FIBONACCI));
        assertNotSame(strategy(NextPlanTimeStrategyEnum.FIXED),
                strategy(NextPlanTimeStrategyEnum.INCREMENTING));
    }

    @Test
    void fixedStrategy_keepsExistingSchedule() {
        RetryTask task = task(NextPlanTimeStrategyEnum.FIXED, 180);

        assertEquals(CURRENT_TIME + 180_000L, nextTime(task).getTime());
    }

    @Test
    void incrementingStrategy_usesAttemptNumber() {
        RetryTask task = task(NextPlanTimeStrategyEnum.INCREMENTING, 60);
        task.setOriginRetryNum(5);
        task.setRetryNum(3);

        assertEquals(CURRENT_TIME + 180_000L, nextTime(task).getTime());
    }

    @Test
    void fibonacciStrategy_usesCurrentAttempt() {
        RetryTask task = task(NextPlanTimeStrategyEnum.FIBONACCI, 30);
        task.setOriginRetryNum(5);
        task.setRetryNum(1);

        assertEquals(CURRENT_TIME + 150_000L, nextTime(task).getTime());
    }

    @Test
    void backoffStrategy_usesPowerOfTwo() {
        RetryTask task = task(NextPlanTimeStrategyEnum.BACKOFF, 60);
        task.setOriginRetryNum(5);
        task.setRetryNum(2);

        assertEquals(CURRENT_TIME + 480_000L, nextTime(task).getTime());
    }

    @Test
    void largeFixedInterval_doesNotWrapIntoThePast() {
        RetryTask task = task(NextPlanTimeStrategyEnum.FIXED, Integer.MAX_VALUE);

        Date nextTime = nextTime(task);

        assertTrue(nextTime.getTime() > CURRENT_TIME,
                "秒换算不能先以 int 溢出为负数，导致失败任务立即重试");
    }

    @Test
    void largeIncrementingInterval_doesNotWrapIntoThePast() {
        RetryTask task = task(NextPlanTimeStrategyEnum.INCREMENTING, Integer.MAX_VALUE);
        task.setOriginRetryNum(100);
        task.setRetryNum(1);

        Date nextTime = nextTime(task);

        assertTrue(nextTime.getTime() > CURRENT_TIME,
                "次数和秒数相乘不能先以 int 溢出");
    }

    @Test
    void backoffOverflow_rejectsInsteadOfSchedulingImmediately() {
        RetryTask task = task(NextPlanTimeStrategyEnum.BACKOFF, 1);
        task.setOriginRetryNum(100);
        task.setRetryNum(1);

        assertThrows(RetryException.class, () -> nextTime(task));
    }

    @Test
    void fibonacciOverflow_rejectsInsteadOfUsingNegativeDelay() {
        RetryTask task = task(NextPlanTimeStrategyEnum.FIBONACCI, 1);
        task.setOriginRetryNum(100);
        task.setRetryNum(1);

        assertThrows(RetryException.class, () -> nextTime(task));
    }

    /**
     * backoff 的 attempt > 63 是显式守卫，但**边界两侧走的是两条不同路径、抛不同消息**：
     * attempt <= 63 时 1L << (attempt - 1) 仍是合法 long，间隔由后续
     * Math.multiplyExact 在秒换算上溢出拦下（"retry schedule overflows..."）；
     * attempt >= 64 时先被守卫拦下（"backoff exponent overflows..."）。
     *
     * <p>Java 的 long 移位只看右操作数低 6 位，attempt - 1 >= 64 会静默回绕：
     * attempt = 65 时 1L << 64 实际等于 1L << 0 = 1，指数退避退化成固定间隔；
     * attempt = 128 时又跳回 2^63，负数。这正是守卫存在的理由。
     *
     * <p>现有 backoffOverflow 只用 assertThrows(RetryException.class) 断言，
     * 两条路径都是这个类型，无法区分谁在起作用。这里按消息把两侧分开钉住。
     */
    @Test
    void backoffAtShiftBoundary_rejectsOnTheExponentGuardInsteadOfWrapping() {
        RetryTask task = task(NextPlanTimeStrategyEnum.BACKOFF, 60);
        task.setOriginRetryNum(64);
        task.setRetryNum(1);

        RetryException exception = assertThrows(RetryException.class, () -> nextTime(task));
        assertTrue(exception.getMessage().contains("backoff exponent"),
                "attempt=64 必须由 attempt > 63 守卫拦下（实际消息: " + exception.getMessage() + "），"
                        + "否则 1L << 63 之后靠秒换算兜底，守卫形同虚设");
    }

    /**
     * 边界的放行侧：attempt = 63 时 1L << 62 仍是合法 long，必须走到秒换算才溢出，
     * 不能被守卫抢先拒绝。没有这一条，把守卫写成 attempt >= 63 也能全绿。
     */
    @Test
    void backoffJustBelowShiftBoundary_fallsThroughToSecondsOverflow() {
        RetryTask task = task(NextPlanTimeStrategyEnum.BACKOFF, 60);
        task.setOriginRetryNum(63);
        task.setRetryNum(1);

        RetryException exception = assertThrows(RetryException.class, () -> nextTime(task));
        assertTrue(exception.getMessage().contains("retry schedule overflows"),
                "attempt=63 必须走到 Math.multiplyExact 的秒换算溢出（实际消息: "
                        + exception.getMessage() + "），说明守卫没有把合法 attempt 一起拒掉");
    }

    /**
     * 回绕点单独一条：attempt - 1 = 64 是 long 移位开始静默回绕的第一个位置。
     * 若守卫阈值被误改成 > 64，这一条会因间隔退化成 intervalSecond 而算出
     * 一个正常的未来时刻，从而暴露"静默回绕"这个最危险的失败模式。
     */
    @Test
    void backoffAtFirstWrappingAttempt_rejectsInsteadOfDegradingToFixedInterval() {
        RetryTask task = task(NextPlanTimeStrategyEnum.BACKOFF, 60);
        task.setOriginRetryNum(65);
        task.setRetryNum(1);

        RetryException exception = assertThrows(RetryException.class, () -> nextTime(task));
        assertTrue(exception.getMessage().contains("backoff exponent"),
                "attempt=65 的 1L << 64 在 Java 里回绕成 1L << 0 = 1，指数退避会退化成固定间隔，"
                        + "必须被守卫拦下（实际消息: " + exception.getMessage() + "）");
    }

    @Test
    void exhaustedRetryCounter_rejectsInvalidAttempt() {
        RetryTask task = task(NextPlanTimeStrategyEnum.INCREMENTING, 1);
        task.setOriginRetryNum(3);
        task.setRetryNum(-1);

        assertThrows(RetryException.class, () -> nextTime(task));
    }

    @Test
    void nullOriginRetryNum_rejectsInsteadOfUnboxing() {
        // 三方言 DDL 里 origin_retry_num 全部可空（mysql DEFAULT NULL / pg 无 NOT NULL /
        // oracle NUMBER(10) 无 NOT NULL），null 是数据库允许的真实状态。
        // attempt() 的第一个子句此前从未单独为真：删掉它，剩余子句会让
        // (long) originRetryNum - retryNum 拆箱 NPE，而现有测试全绿。
        RetryTask task = task(NextPlanTimeStrategyEnum.INCREMENTING, 1);
        task.setOriginRetryNum(null);
        task.setRetryNum(3);

        assertThrows(RetryException.class, () -> nextTime(task),
                "origin_retry_num 为 null 必须先被校验拒绝，不能让它走到拆箱 NPE");
    }

    @Test
    void nullRetryNum_rejectsInsteadOfUnboxing() {
        // retry_num 同样三方言可空。第二个子句单独为真，
        // 与 origin 为 null 分属 || 的不同操作数，必须各有一条用例。
        RetryTask task = task(NextPlanTimeStrategyEnum.INCREMENTING, 1);
        task.setOriginRetryNum(3);
        task.setRetryNum(null);

        assertThrows(RetryException.class, () -> nextTime(task),
                "retry_num 为 null 必须先被校验拒绝，不能让它走到拆箱 NPE");
    }

    @Test
    void bothCountersNull_rejectsOnTheFirstSubclause() {
        // 两个 null 同时出现时由第一个子句短路，不应因求值顺序改变行为
        RetryTask task = task(NextPlanTimeStrategyEnum.INCREMENTING, 1);
        task.setOriginRetryNum(null);
        task.setRetryNum(null);

        assertThrows(RetryException.class, () -> nextTime(task));
    }

    @Test
    void pastSchedule_waitsFromNowInsteadOfCatchingUp() {
        RetryTask task = task(NextPlanTimeStrategyEnum.FIXED, 1);
        task.setNextPlanTime(new Date(System.currentTimeMillis() - 100_000L));
        long before = System.currentTimeMillis();

        Date nextTime = nextTime(task);

        long after = System.currentTimeMillis();
        assertTrue(nextTime.getTime() >= before + 1_000L);
        assertTrue(nextTime.getTime() <= after + 1_000L);
    }

    @Test
    void unknownStrategyCode_fallsBackToFixedIntervalInsteadOfFailing() {
        RetryTask task = task(NextPlanTimeStrategyEnum.FIXED, 180);
        task.setNextPlanTimeStrategy(999);

        assertNull(NextPlanTimeStrategyEnum.getByCode(999),
                "无效策略码必须解析为 null，才能由 nextTime 走 FIXED 兜底");
        assertEquals(CURRENT_TIME + 180_000L, nextTime(task).getTime(),
                "无效策略码不能抛异常，应按 FIXED 计算，避免历史任务彻底卡死");
    }

    @Test
    void missingNextPlanTime_rejectsInsteadOfSchedulingFromNull() {
        RetryTask task = task(NextPlanTimeStrategyEnum.FIXED, 60);
        task.setNextPlanTime(null);

        assertThrows(RetryException.class, () -> NextPlanTimeStrategyManager.nextTime(task, 1L));
    }

    @Test
    void missingIntervalSecond_rejectsInsteadOfUnboxingNull() {
        RetryTask task = task(NextPlanTimeStrategyEnum.FIXED, 60);
        task.setIntervalSecond(null);

        assertThrows(RetryException.class, () -> NextPlanTimeStrategyManager.nextTime(task, 1L),
                "intervalSecond 为 null 必须先被校验拒绝，不能让它走到 Math.multiplyExact 拆箱 NPE");
    }

    @Test
    void nonPositiveIntervalSecond_rejectsInsteadOfSchedulingInThePast() {
        RetryTask task = task(NextPlanTimeStrategyEnum.FIXED, 60);
        task.setIntervalSecond(0);

        assertThrows(RetryException.class, () -> NextPlanTimeStrategyManager.nextTime(task, 1L),
                "intervalSecond <= 0 会算出过去或当前时刻，造成失败任务立即重试");
    }

    private static RetryTask task(NextPlanTimeStrategyEnum strategy, int intervalSecond) {
        RetryTask task = new RetryTask();
        task.setNextPlanTimeStrategy(strategy.getCode());
        task.setIntervalSecond(intervalSecond);
        task.setNextPlanTime(new Date(CURRENT_TIME));
        task.setOriginRetryNum(3);
        task.setRetryNum(3);
        return task;
    }

    private static Date nextTime(RetryTask task) {
        return NextPlanTimeStrategyManager.nextTime(task);
    }

    private static NextPlanTimeStrategy strategy(NextPlanTimeStrategyEnum strategyEnum) throws Exception {
        Method method = NextPlanTimeStrategyManager.class.getDeclaredMethod("strategy",
                NextPlanTimeStrategyEnum.class);
        method.setAccessible(true);
        return (NextPlanTimeStrategy) method.invoke(null, strategyEnum);
    }
}
