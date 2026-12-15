package com.smart.retry.core.nextPlanTimeStrategy;

import com.smart.retry.common.model.RetryTask;

import java.util.Date;

/**
 * @Author xiaoqiang
 * @Version NextTimeStrategy.java, v 0.1 2025年07月15日 19:20 xiaoqiang
 * @Description: 下次执行时间计算策略接口，由各退避算法实现
 */
interface NextPlanTimeStrategy {

    Date nextExecuteTime(RetryTask retryTask);
}
