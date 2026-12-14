package com.smart.retry.core;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.serializer.SmartSerializer;
import com.smart.retry.core.config.SmartExecutorConfigure;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SimpleContainerShutdownDrainTest {

    private SimpleContainer container;
    private ThreadPoolExecutor executor;

    @BeforeEach
    void setUp() {
        SmartExecutorConfigure configure = new SmartExecutorConfigure();
        configure.getExecutor().setCorePoolSize(1);
        configure.getExecutor().setMaxPoolSize(1);
        container = new SimpleContainer(new EmptyRetryConfiguration(), configure);
        container.destroy();
        RetryTaskCache.clear();
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        if (executor != null) {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
        }
        container.destroy();
        RetryTaskCache.clear();
    }

    @Test
    void destroy_shutdownNowReleasesExecutionClaimOfAcceptedButNeverRunConsumer() throws Exception {
        TrackingThreadPoolExecutor trackingExecutor = new TrackingThreadPoolExecutor(1, 1);
        executor = trackingExecutor;
        setConsumerExecutor(trackingExecutor);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        executor.execute(() -> {
            workerStarted.countDown();
            try {
                releaseWorker.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(workerStarted.await(2, TimeUnit.SECONDS));

        RetryTask queuedTask = newTask();
        String taskKey = SimpleContainer.getUniqueKey(queuedTask);
        Object owner = RetryTaskCache.claimExecution(taskKey);
        assertNotNull(owner);
        AtomicInteger validationAttempts = new AtomicInteger();
        RetryConfiguration configuration = new EmptyRetryConfiguration() {
            @Override
            public RetryTaskAccess getRetryTaskAcess() {
                validationAttempts.incrementAndGet();
                return null;
            }
        };
        executor.execute(new SimpleContainer.ConsumerTask(queuedTask, configuration, owner));
        assertEquals(1, executor.getQueue().size());

        List<Runnable> drained;
        try {
            container.destroy();
            drained = trackingExecutor.drainedTasks;
            assertNotNull(drained, "容器停机应调用线程池 shutdownNow 清退排队任务");
            assertEquals(1, drained.size());
            assertTrue(drained.get(0) instanceof SimpleContainer.ConsumerTask);
            assertEquals(0, validationAttempts.get(), "被清退的消费者不应执行数据库校验或业务逻辑");
            Object reclaimedOwner = RetryTaskCache.claimExecution(taskKey);
            assertNotNull(reclaimedOwner,
                    "从未运行的 ConsumerTask 被清退后不得遗留 executing=true 占位");
            RetryTaskCache.unmark(taskKey, reclaimedOwner);
        } finally {
            releaseWorker.countDown();
        }
    }

    private static void setConsumerExecutor(ThreadPoolExecutor executor)
            throws ReflectiveOperationException {
        Field field = SimpleContainer.class.getDeclaredField("consumerExecutor");
        field.setAccessible(true);
        field.set(null, executor);
    }

    private static RetryTask newTask() {
        RetryTask task = new RetryTask();
        task.setId(42L);
        task.setTaskCode("shutdown-drain-test");
        task.setStatus(RetryTaskStatus.WAITING.getCode());
        task.setRetryNum(1);
        task.setShardingKey(0L);
        task.setNextPlanTime(new Date());
        return task;
    }

    private static class EmptyRetryConfiguration implements RetryConfiguration {
        @Override
        public RetryTaskAccess getRetryTaskAcess() {
            return null;
        }

        @Override
        public Identifier getIdentifier() {
            return null;
        }

        @Override
        public SmartSerializer getSmartSerializer() {
            return null;
        }
    }

    private static final class TrackingThreadPoolExecutor extends ThreadPoolExecutor {
        private volatile List<Runnable> drainedTasks;

        private TrackingThreadPoolExecutor(int corePoolSize, int maximumPoolSize) {
            super(corePoolSize, maximumPoolSize, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(10), Executors.defaultThreadFactory());
        }

        @Override
        public List<Runnable> shutdownNow() {
            List<Runnable> drained = super.shutdownNow();
            if (drainedTasks == null) {
                drainedTasks = new ArrayList<>(drained);
            }
            return drained;
        }
    }
}
