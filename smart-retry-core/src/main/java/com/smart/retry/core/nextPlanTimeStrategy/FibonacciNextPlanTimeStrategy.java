package com.smart.retry.core.nextPlanTimeStrategy;

import com.smart.retry.common.exception.RetryException;
import com.smart.retry.common.model.RetryTask;

import java.util.Date;

/**
 *
 * example: 斐波那契策略
 * 斐波那契数列：1,1,2,3,5,8,13,21,34,55,89
 * 第n项 = 前两项之和
 * @Author xiaoqiang
 * @Version FibonacciNextTimeStrategy.java, v 0.1 2025年07月15日 19:20 xiaoqiang
 * @Description: 斐波那契间隔策略，按尝试次数取对应斐波那契数作为间隔倍数
 */
class FibonacciNextPlanTimeStrategy implements NextPlanTimeStrategy {

    @Override
    public Date nextExecuteTime(RetryTask retryTask) {
        long fibonacciNum = fib(NextPlanTimeStrategyManager.attempt(retryTask));
        return NextPlanTimeStrategyManager.nextTime(retryTask, fibonacciNum);
    }

    private long fib(long n) {
        if (n == 0L) {
            return 0L;
        } else if (n == 1L) {
            return 1L;
        } else {
            long prevPrev = 0L;
            long prev = 1L;
            long result = 0L;

            try {
                for (long i = 2L; i <= n; ++i) {
                    result = Math.addExact(prev, prevPrev);
                    prevPrev = prev;
                    prev = result;
                }
            } catch (ArithmeticException exception) {
                throw new RetryException("fibonacci interval overflows supported time range", exception);
            }

            return result;
        }
    }
}
