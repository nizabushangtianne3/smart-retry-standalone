package com.smart.retry.core;

import com.smart.retry.common.RetryContainer;
import com.smart.retry.common.RetryTaskHeart;

import org.springframework.context.SmartLifecycle;

/**
 * @Author xiaoqiang
 * @Version HeartbeatContainer.java, v 0.1 2025年02月16日 10:50 xiaoqiang
 * @Description: 包装 RetryTaskHeart，按 SmartLifecycle 协议启动/停止重试心跳检测
 */
public class HeartbeatContainer implements RetryContainer, SmartLifecycle {


    private final RetryTaskHeart heart;
    private boolean started;
    private boolean destroyed;


    public HeartbeatContainer(RetryTaskHeart heart) {
        this.heart = heart;
    }

    @Override
    public synchronized void start() {
        if (started || destroyed) {
            return;
        }
        started = true;
        try {
            heart.initHeart();
            heart.heartBeat();
            heart.scrambleDeadSharding();
        } catch (RuntimeException | Error failure) {
            started = false;
            heart.destroy();
            throw failure;
        }
    }

    @Override
    public synchronized void destroy() {
        if (destroyed) {
            return;
        }
        destroyed = true;
        if (started) {
            heart.destroy();
        }
    }

    /**
     * Spring 容器关闭时调用（SmartLifecycle）。
     *
     * <p>HeartbeatContainer 只实现自定义的 RetryLifecycle，Spring 的 context.close()
     * 不会调用 destroy()，心跳与死分片清理线程只能等 JVM 退出的 shutdown hook 收拾。
     * 实现 SmartLifecycle 后优雅关闭也能立即释放它们。
     */
    @Override
    public void stop() {
        destroy();
    }

    @Override
    public boolean isRunning() {
        return started && !destroyed;
    }
}
