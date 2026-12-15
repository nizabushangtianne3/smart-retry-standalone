package com.smart.retry.core.nextPlanTimeStrategy;

import com.smart.retry.common.exception.RetryException;
import com.smart.retry.common.model.RetryTask;

import java.util.Date;

/**
 * examples:指数回避策略
 * 第一次重试：间隔 = 100s
 * 第二次重试：间隔 = 100s * 2^1 = 200s
 * 第三次重试：间隔 = 100s * 2^2 = 400s
 * 第五次重试：间隔 = 100s * 2^4 = 1600s
 *
 * @Author xiaoqiang
 * @Version BackOffNextPlanTimeStrategy.java, v 0.1 2025年09月19日 11:19 xiaoqiang
 * @Description: 指数退避策略，按尝试次数取 base 间隔的 2^(n-1) 倍并做溢出保护
 */
class BackOffNextPlanTimeStrategy implements NextPlanTimeStrategy {

    @Override
    public Date nextExecuteTime(RetryTask retryTask) {
        long attempt = NextPlanTimeStrategyManager.attempt(retryTask);
        if (attempt > 63) {
            throw new RetryException("backoff exponent overflows supported time range, taskId: "
                    + retryTask.getId());
        }
        return NextPlanTimeStrategyManager.nextTime(retryTask, 1L << (attempt - 1));
    }

}
