package com.smart.retry.core.innovation;

import com.smart.retry.common.notify.NotifyContext;
import com.smart.retry.common.notify.RetryTaskNotify;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DefaultInnovationNotifyCacheTest {

    @Test
    void concurrentFirstNotifyCreationReusesOneInstance() throws Exception {
        int workerCount = 4;
        CyclicBarrier startBarrier = new CyclicBarrier(workerCount);
        ExecutorService executor = Executors.newFixedThreadPool(workerCount);
        List<RetryTaskNotify> createdInstances = new CopyOnWriteArrayList<>();
        try {
            List<Future<RetryTaskNotify>> results = new CopyOnWriteArrayList<>();
            for (int index = 0; index < workerCount; index++) {
                results.add(executor.submit((Callable<RetryTaskNotify>) () -> {
                    startBarrier.await(5, TimeUnit.SECONDS);
                    return generateNotify("notify-cache-test", DelayedNotify.class);
                }));
            }

            for (Future<RetryTaskNotify> result : results) {
                createdInstances.add(result.get(5, TimeUnit.SECONDS));
            }

            for (RetryTaskNotify instance : createdInstances) {
                assertSame(createdInstances.get(0), instance);
            }
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static RetryTaskNotify generateNotify(String taskCode,
                                                  Class<? extends RetryTaskNotify> type) throws Exception {
        Method method = DefaultInnovation.class.getDeclaredMethod("generateNotify", String.class, Class.class);
        method.setAccessible(true);
        return (RetryTaskNotify) method.invoke(null, taskCode, type);
    }

    public static final class DelayedNotify implements RetryTaskNotify {
        public DelayedNotify() throws InterruptedException {
            Thread.sleep(50L);
        }

        @Override
        public void oneTimeNotify(NotifyContext context) {
        }

        @Override
        public void allRetryTaskFinishNotify(NotifyContext context) {
        }
    }
}
