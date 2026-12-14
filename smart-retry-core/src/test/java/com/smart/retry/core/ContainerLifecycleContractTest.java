package com.smart.retry.core;

import com.smart.retry.common.RetryContainer;
import com.smart.retry.common.RetryTaskHeart;
import org.junit.jupiter.api.Test;
import org.springframework.context.Lifecycle;
import org.springframework.context.SmartLifecycle;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 守卫容器对 Spring 生命周期的适配。
 *
 * <p>SimpleContainer 的 producer/scheduler/deadLetter 三个线程及 consumerExecutor 的线程
 * 都未设为 daemon，只有静态 shutdown hook 能在 JVM 退出时收拾。若容器不实现 Spring 的
 * Lifecycle，context.close() 不会调用 destroy()，Spring 优雅关闭时这些线程会残留。
 */
class ContainerLifecycleContractTest {

    @Test
    void simpleContainerIsASpringLifecycleSoContextCloseStopsThreads() {
        assertTrue(Lifecycle.class.isAssignableFrom(SimpleContainer.class),
                "SimpleContainer 必须实现 Spring Lifecycle，否则 context.close() 不会调用 destroy()");
        assertTrue(SmartLifecycle.class.isAssignableFrom(SimpleContainer.class));
        assertTrue(RetryContainer.class.isAssignableFrom(SimpleContainer.class),
                "不得破坏既有的 RetryContainer 契约");
    }

    @Test
    void heartbeatContainerIsASpringLifecycleSoContextCloseStopsHeart() {
        assertTrue(Lifecycle.class.isAssignableFrom(HeartbeatContainer.class),
                "HeartbeatContainer 必须实现 Spring Lifecycle，否则心跳线程只能等 JVM 退出");
        assertTrue(SmartLifecycle.class.isAssignableFrom(HeartbeatContainer.class));
        assertTrue(RetryContainer.class.isAssignableFrom(HeartbeatContainer.class));
    }

    @Test
    void heartbeatContainerReportsNotRunningBeforeStartAndAfterDestroy() {
        HeartbeatContainer container = new HeartbeatContainer(new RetryTaskHeart() {
        });

        assertFalse(container.isRunning(), "未启动时必须报告 isRunning() == false");

        container.start();
        assertTrue(container.isRunning(), "启动后必须报告 isRunning() == true");

        container.stop();
        assertFalse(container.isRunning(), "stop() 后必须报告 isRunning() == false");
    }

    @Test
 void heartbeatContainerStopIsIdempotent() {
        HeartbeatContainer container = new HeartbeatContainer(new RetryTaskHeart() {
        });
        container.start();

        container.stop();
        container.stop();

        assertFalse(container.isRunning());
    }
}
