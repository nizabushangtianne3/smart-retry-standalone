package com.smart.retry.common.innovation;

/**
 * @Author xiaoqiang
 * @Version SmartMethodInnovation.java, v 0.1 2025年02月18日 13:18 xiaoqiang
 * @Description: 任务执行入口契约，由实现类完成一次业务调用
 */
public interface SmartInnovation {

    Object invoke() throws Throwable;
}
