package com.smart.retry.common;

/**
 * @Author xiaoqiang
 * @Version SmartRetryRunFlag.java, v 0.1 2025年11月17日 17:25 xiaoqiang
 * @Description: 重试任务运行开关的静态持有者
 */
public class SmartRetryRunFlag {

    private static volatile Boolean flag = false;


    public static Boolean getFlag() {
        return flag;
    }

    public static void setFlag(Boolean flag) {
        SmartRetryRunFlag.flag = flag;
    }

}
