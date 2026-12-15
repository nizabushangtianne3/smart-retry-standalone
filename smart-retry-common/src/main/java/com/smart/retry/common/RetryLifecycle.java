package com.smart.retry.common;

/**
 * @Author xiaoqiang
 * @Version RetryLifecycle.java, v 0.1 2025年02月13日 18:35 xiaoqiang
 * @Description: 定义组件的启动与销毁生命周期方法
 */
public interface RetryLifecycle {

    void start();


    void destroy();
}
