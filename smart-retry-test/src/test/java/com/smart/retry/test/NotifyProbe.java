package com.smart.retry.test;

import com.smart.retry.common.notify.NotifyContext;
import com.smart.retry.common.notify.RetryTaskNotify;

import java.util.Collections;
import java.util.List;

/**
 * @Author xiaoqiang
 * @Version NotifyProbe.java, v 0.1 2025年02月28日 12:25 xiaoqiang
 * @Description: 重试通知的测试实现，记录通知回调是否被触发
 */
public class NotifyProbe implements RetryTaskNotify {


    @Override
    public void oneTimeNotify(NotifyContext context) {

        System.out.println("oneTimeNotify");
    }

    @Override
    public void allRetryTaskFinishNotify(NotifyContext context) {

        System.out.println("finishTaskNotify");
    }
}
