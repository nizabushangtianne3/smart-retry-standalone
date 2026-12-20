package com.smart.retry.core.nextPlanTimeStrategy;

import com.smart.retry.common.constant.NextPlanTimeStrategyEnum;
import com.smart.retry.common.exception.RetryException;
import com.smart.retry.common.model.RetryTask;

import java.util.Date;

/**
 * @Author xiaoqiang
 * @Version NextTimeStrategyManager.java, v 0.1 2025年07月15日 19:21 xiaoqiang
 * @Description: 按策略码分发到具体间隔策略，并承担间隔倍数的公共换算与边界校验
 */
public class NextPlanTimeStrategyManager {

    private static final FixedNextPlanTimeStrategy FIXED_STRATEGY = new FixedNextPlanTimeStrategy();
    private static final IncrementingNextPlanTimeStrategy INCREMENTING_STRATEGY =
            new IncrementingNextPlanTimeStrategy();
    private static final BackOffNextPlanTimeStrategy BACKOFF_STRATEGY = new BackOffNextPlanTimeStrategy();
    private static final FibonacciNextPlanTimeStrategy FIBONACCI_STRATEGY =
            new FibonacciNextPlanTimeStrategy();

    public static Date nextTime(RetryTask retryTask){
        NextPlanTimeStrategyEnum retryTypeEnum = NextPlanTimeStrategyEnum.getByCode(retryTask.getNextPlanTimeStrategy());
        if (retryTypeEnum == null || retryTypeEnum == NextPlanTimeStrategyEnum.FIXED) {
            return FIXED_STRATEGY.nextExecuteTime(retryTask);
        }
        return switch (retryTypeEnum) {
            case INCREMENTING -> INCREMENTING_STRATEGY.nextExecuteTime(retryTask);
            case BACKOFF -> BACKOFF_STRATEGY.nextExecuteTime(retryTask);
            case FIBONACCI -> FIBONACCI_STRATEGY.nextExecuteTime(retryTask);
            case FIXED -> throw new IllegalStateException("unreachable");
        };
    }

    static NextPlanTimeStrategy strategy(NextPlanTimeStrategyEnum strategyEnum) {
        return switch (strategyEnum) {
            case FIXED -> FIXED_STRATEGY;
            case INCREMENTING -> INCREMENTING_STRATEGY;
            case BACKOFF -> BACKOFF_STRATEGY;
            case FIBONACCI -> FIBONACCI_STRATEGY;
        };
    }

    static long attempt(RetryTask retryTask) {
        if (retryTask.getOriginRetryNum() == null || retryTask.getRetryNum() == null
                || retryTask.getOriginRetryNum() <= 0 || retryTask.getRetryNum() < 0
                || retryTask.getRetryNum() > retryTask.getOriginRetryNum()) {
            throw new RetryException("invalid retry counters, taskId: " + retryTask.getId());
        }
        return (long) retryTask.getOriginRetryNum() - retryTask.getRetryNum() + 1L;
    }

    static Date nextTime(RetryTask retryTask, long intervalMultiplier) {
        if (retryTask.getNextPlanTime() == null || retryTask.getIntervalSecond() == null
                || retryTask.getIntervalSecond() <= 0 || intervalMultiplier <= 0) {
            throw new RetryException("invalid retry schedule, taskId: " + retryTask.getId());
        }
        try {
            long delayMillis = Math.multiplyExact(
                    Math.multiplyExact(retryTask.getIntervalSecond(), 1000L), intervalMultiplier);
            long scheduleBase = Math.max(System.currentTimeMillis(), retryTask.getNextPlanTime().getTime());
            return new Date(Math.addExact(scheduleBase, delayMillis));
        } catch (ArithmeticException exception) {
            throw new RetryException("retry schedule overflows supported time range, taskId: "
                    + retryTask.getId(), exception);
        }
    }
}
