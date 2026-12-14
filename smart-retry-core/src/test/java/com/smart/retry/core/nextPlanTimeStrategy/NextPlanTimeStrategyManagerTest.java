package com.smart.retry.core.nextPlanTimeStrategy;

import com.smart.retry.common.constant.NextPlanTimeStrategyEnum;
import com.smart.retry.common.exception.RetryException;
import com.smart.retry.common.model.RetryTask;
import org.junit.jupiter.api.Test;

import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
    void pastSchedule_waitsFromNowInsteadOfCatchingUp() {
        RetryTask task = task(NextPlanTimeStrategyEnum.FIXED, 1);
        task.setNextPlanTime(new Date(System.currentTimeMillis() - 100_000L));
        long before = System.currentTimeMillis();

        Date nextTime = nextTime(task);

        long after = System.currentTimeMillis();
        assertTrue(nextTime.getTime() >= before + 1_000L);
        assertTrue(nextTime.getTime() <= after + 1_000L);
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
