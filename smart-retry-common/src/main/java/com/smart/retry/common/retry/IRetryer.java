package com.smart.retry.common.retry;

/**
 * @Author xiaoqiang
 * @Version IRetryer.java, v 0.1 2025年02月12日 16:27 xiaoqiang
 * @Description: 无参重试操作的执行契约，返回重试所得结果
 */
public interface IRetryer<R> {

    R retry()throws Throwable;
}
