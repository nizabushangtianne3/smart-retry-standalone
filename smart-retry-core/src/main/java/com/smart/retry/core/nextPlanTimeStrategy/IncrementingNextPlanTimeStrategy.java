package com.smart.retry.core.nextPlanTimeStrategy;

import com.smart.retry.common.model.RetryTask;

import java.util.Date;

/**
 *
 */
class IncrementingNextPlanTimeStrategy implements NextPlanTimeStrategy {
    @Override
    public Date nextExecuteTime(RetryTask retryTask) {
        return NextPlanTimeStrategyManager.nextTime(retryTask,
                NextPlanTimeStrategyManager.attempt(retryTask));
    }
}
