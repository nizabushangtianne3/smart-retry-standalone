package com.smart.retry.core.nextPlanTimeStrategy;

import com.smart.retry.common.constant.NextPlanTimeStrategyEnum;
import com.smart.retry.common.exception.RetryException;
import com.smart.retry.common.model.RetryTask;
import org.junit.jupiter.api.Test;

import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NextPlanTimeStrategyManagerTest {

    private static final long CURRENT_TIME = 4_100_000_000_000L;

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
}
