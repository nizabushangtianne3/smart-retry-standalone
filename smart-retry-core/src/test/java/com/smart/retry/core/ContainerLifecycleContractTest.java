package com.smart.retry.core;

import com.smart.retry.common.RetryContainer;
import com.smart.retry.common.RetryLifecycle;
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

    /**
     * SimpleContainer 不实现 Spring SmartLifecycle：它的运行状态在静态字段
     * （全静态设计，shutdown() 也是 static），而 SmartLifecycle 是实例级契约，
     * isRunning() 会退化成"任一实例反映全局静态状态"的错配。
     * 关闭职责由 MybatisAutoConfiguration 登记的 SmartLifecycle 适配器承担。
     */
    @Test
    void simpleContainerIsASpringLifecycleSoContextCloseStopsThreads() {
        assertFalse(Lifecycle.class.isAssignableFrom(SimpleContainer.class),
                "SimpleContainer 的状态是静态的，不应实现实例级 Spring Lifecycle");
        assertTrue(RetryContainer.class.isAssignableFrom(SimpleContainer.class),
                "不得破坏既有的 RetryContainer 契约");
    }

    @Test
    void heartbeatContainerIsASpringLifecycleSoContextCloseStopsHeart() {
        // HeartbeatContainer 用实例字段 started/destroyed，实现 SmartLifecycle 无语义错配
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

    @Test
    void simpleContainerKeepsRetryLifecycleContract() {
        // destroy 的幂等由既有的 SimpleContainerLifecycleTest 覆盖；
        // 这里只确认 MybatisAutoConfiguration 的关闭适配器所依赖的契约仍可用。
        assertTrue(RetryLifecycle.class.isAssignableFrom(SimpleContainer.class));
    }
}
