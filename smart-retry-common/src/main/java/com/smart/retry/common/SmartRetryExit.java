package com.smart.retry.common;

/**
 * @Author xiaoqiang
 * @Version SmartRtryFlag.java, v 0.1 2025年11月14日 21:19 xiaoqiang
 * @Description: 重试组件的进程退出状态，由关闭钩子置位并提供查询
 */
public class SmartRetryExit {

    private static volatile boolean exited = false;

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            exited = true;
        }));
    }

    /**
     * 是否仍在运行，即尚未进入退出流程。
     *
     * <p>原名 isExit() 返回 !taskFlag，语义恰好与方法名相反，读
     * {@code while (isExit())} 会被理解成"退出时继续跑"。
     * 调用点全部按"未退出时继续"使用，故改名为 isRunning()。
     */
    public static boolean isRunning() {
        return !exited;
    }

    /**
     * 是否已进入退出流程（shutdown hook 已触发）。
     */
    public static boolean isExited() {
        return exited;
    }
}
