package com.smart.retry.core;

import com.smart.retry.common.RetryTaskHeart;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HeartbeatContainerLifecycleTest {

    @Test
    void destroy_stopsHeartbeatImplementation() {
        RecordingHeart heart = new RecordingHeart();
        HeartbeatContainer container = new HeartbeatContainer(heart);

        container.start();
        container.destroy();

        assertTrue(heart.destroyed, "容器销毁必须停止心跳实现");
    }

    @Test
    void start_isIdempotent() {
        RecordingHeart heart = new RecordingHeart();
        HeartbeatContainer container = new HeartbeatContainer(heart);

        container.start();
        container.start();

        assertEquals(1, heart.startCount);
        assertEquals(1, heart.scrambleCount);
    }

    private static final class RecordingHeart implements RetryTaskHeart {
        private boolean destroyed;
        private int startCount;
        private int scrambleCount;

        @Override
        public void initHeart() {
            startCount++;
        }

        @Override
        public void scrambleDeadSharding() {
            scrambleCount++;
        }

        @Override
        public void destroy() {
            destroyed = true;
        }
    }
}
