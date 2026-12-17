package com.smart.retry.mybatis;

import com.smart.retry.common.RetryContainer;
import com.smart.retry.core.HeartbeatContainer;
import org.junit.jupiter.api.Test;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.support.GenericApplicationContext;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 关闭适配器的生命周期契约，跑在真实实现上。
 *
 * <p>这类缺陷读代码看不出来：{@code isRunning()} 恒返回 false 时，
 * DefaultLifecycleProcessor.doStop 会跳过整段 {@code SmartLifecycle.stop(callback)}，
 * 容器线程只能等 JVM 退出 hook。所以这里用真实 ApplicationContext 跑 close()，
 * 用可观测的销毁序列证明 stop() 真的被调用。
 */
class RetryContainerShutdownTest {

    private final List<String> destroyed = new ArrayList<>();

    /** 只记录销毁动作的替身：这里要验的是关闭链，不是容器内部逻辑。 */
    private RetryContainer retryContainer() {
        return new RetryContainer() {
            @Override
            public void start() {
            }

            @Override
            public void destroy() {
                destroyed.add("retry");
            }
        };
    }

    /** 真实 HeartbeatContainer + 空 heart，保证 stop() 走到真实 destroy 分支。 */
    private HeartbeatContainer heartbeatContainer() {
        return new HeartbeatContainer(new com.smart.retry.common.RetryTaskHeart() {
        });
    }

    private RetryContainerShutdown adapter() {
        return new RetryContainerShutdown(retryContainer(), heartbeatContainer());
    }

    /**
     * 缺陷本体：报告运行中时，context.close() 必须调到 stop()。
     * 旧实现 isRunning() 恒 false，这一条会直接失败。
     */
    @Test
    void contextCloseInvokesStopWhenRunning() {
        RetryContainerShutdown adapter = adapter();
        GenericApplicationContext context = new GenericApplicationContext();
        context.refresh();
        context.getBeanFactory().registerSingleton("shutdownAdapter", adapter);

        context.close();

        assertEquals(List.of("retry"), destroyed,
                "isRunning() 为 true 时 context.close() 必须调用一次 stop()，否则优雅关闭名存实亡");
        assertFalse(adapter.isRunning(), "关闭之后必须报告未运行");
    }

    /**
     * 反向对照：证明断言确实在观察 stop() 是否被调用。
     * 恒报告未运行的适配器不会被 stop()——这正是缺陷形态。
     */
    @Test
    void contextCloseSkipsStopWhenNeverRunning() {
        GenericApplicationContext context = new GenericApplicationContext();
        context.refresh();
        List<String> touched = new ArrayList<>();
        SmartLifecycle idle = new SmartLifecycle() {
            @Override
            public void start() {
            }

            @Override
            public void stop() {
                touched.add("idle");
            }

            @Override
            public boolean isRunning() {
                return false;
            }

            @Override
            public int getPhase() {
                return Integer.MAX_VALUE;
            }
        };
        context.getBeanFactory().registerSingleton("idleAdapter", idle);

        context.close();

        assertTrue(touched.isEmpty(), "恒报告未运行的适配器不会被 stop()，这正是要守住的缺陷形态");
    }

    @Test
    void stopIsIdempotent() {
        RetryContainerShutdown adapter = adapter();

        adapter.stop();
        adapter.stop();

        assertEquals(List.of("retry"), destroyed, "重复 stop() 不得重复销毁容器");
        assertFalse(adapter.isRunning());
    }

    @Test
    void reportsRunningBeforeAnyStop() {
        RetryContainerShutdown adapter = adapter();

        assertTrue(adapter.isRunning(), "未停止前必须报告运行中，否则 Spring 不会调 stop()");
        assertTrue(adapter.isAutoStartup());
        assertEquals(Integer.MAX_VALUE, adapter.getPhase(),
                "关闭必须排在最后，否则会在容器仍在输出时销毁其底层依赖");
    }
}
