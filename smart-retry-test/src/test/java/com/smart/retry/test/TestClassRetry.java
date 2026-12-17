package com.smart.retry.test;

import com.smart.retry.common.RetryLinstener;
import com.smart.retry.common.annotation.RetryOnClass;
import com.smart.retry.common.constant.ExecuteResultStatus;

/**
 * @Author xiaoqiang
 * @Version TestClassRetry.java, v 0.1 2025年02月20日 20:40 xiaoqiang
 * @Description: 类级重试的测试实现，监听字符串结果的重试执行
 */

@RetryOnClass(taskCode = "test_class_retry_task_code",retryTaskNotifies = {NotifyProbe.class})
public class TestClassRetry implements RetryLinstener<String> {
    @Override
    public ExecuteResultStatus consume(String param) {



        System.out.println(param);
        return null;
    }
}
