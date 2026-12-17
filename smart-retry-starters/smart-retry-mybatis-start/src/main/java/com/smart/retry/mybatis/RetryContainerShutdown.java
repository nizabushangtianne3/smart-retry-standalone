package com.smart.retry.mybatis;

import com.smart.retry.common.RetryContainer;
import com.smart.retry.core.HeartbeatContainer;
import org.springframework.context.SmartLifecycle;

/**
 * Spring 关闭时依次销毁重试容器与心跳容器。
 *
 * <p>之所以不直接让 SimpleContainer 实现 SmartLifecycle：它的运行状态存放在静态字段
 * （全静态设计，shutdown() 也是 static），而 SmartLifecycle 是实例级契约，
 * isRunning() 会退化成"任一实例反映全局静态状态"的错配。HeartbeatContainer 用的是
 * 实例字段，故可自行实现。销毁职责因此落在这个独立适配器上。
 *
 * <p><b>isRunning() 必须如实反映运行状态</b>：Spring 的
 * {@code DefaultLifecycleProcessor.doStop} 在调用 {@code SmartLifecycle.stop(callback)}
 * 之前先查 isRunning()，为 false 时整段销毁被跳过。若这里恒返回 false，
 * {@code stop()} 永不执行，两个容器只能等 JVM 退出 hook，{@code context.close()}
 * 的优雅关闭名存实亡——那正是本类要解决的问题。已用真实上下文验证过该分支
 * （见 RetryContainerShutdownTest）。
 */
public class RetryContainerShutdown implements SmartLifecycle {

    private final RetryContainer retryContainer;

    private final HeartbeatContainer heartbeatContainer;

    /** 标注是否已 stop，保证 isRunning()/stop() 都幂等。 */
    private boolean stopped;

    public RetryContainerShutdown(RetryContainer retryContainer, HeartbeatContainer heartbeatContainer) {
        this.retryContainer = retryContainer;
        this.heartbeatContainer = heartbeatContainer;
    }

    @Override
    public void start() {
        // 两个容器已由各自的 @Bean 方法启动，此处不再重复 start
    }

    @Override
    public void stop() {
        if (stopped) {
            return;
        }
        stopped = true;
        try {
            retryContainer.destroy();
        } finally {
            heartbeatContainer.destroy();
        }
    }

    @Override
    public boolean isRunning() {
        return !stopped;
    }

    /**
     * 取最大 phase：保证是两个容器之后最后一个 stop，避免在它们
     * 仍在输出时提前销毁底层依赖。
     */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }
}
