package com.smart.retry.test;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryLinstener;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.constant.ExecuteResultStatus;
import com.smart.retry.common.constant.NextPlanTimeStrategyEnum;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.constant.RetryTaskTypeEnum;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.model.RetryTaskObject;
import com.smart.retry.common.notify.NotifyContext;
import com.smart.retry.common.notify.RetryTaskNotify;
import com.smart.retry.core.cache.RetryCache;
import com.smart.retry.core.innovation.DefaultInnovation;
import org.junit.After;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class DefaultInnovationNotifyLifecycleTest {

    public static class FailingOneTimeNotify implements RetryTaskNotify {
        static final AtomicInteger ONCE = new AtomicInteger();
        static final AtomicInteger FINISH = new AtomicInteger();

        @Override
        public void oneTimeNotify(NotifyContext context) {
            ONCE.incrementAndGet();
            throw new IllegalStateException("one-time notification failed");
        }

        @Override
        public void allRetryTaskFinishNotify(NotifyContext context) {
            FINISH.incrementAndGet();
        }

        static void reset() {
            ONCE.set(0);
            FINISH.set(0);
        }
    }

    public static class FailingFinishNotify implements RetryTaskNotify {
        static final AtomicInteger ONCE = new AtomicInteger();
        static final AtomicInteger FINISH_FAILURES = new AtomicInteger();

        @Override
        public void oneTimeNotify(NotifyContext context) {
            ONCE.incrementAndGet();
        }

        @Override
        public void allRetryTaskFinishNotify(NotifyContext context) {
            FINISH_FAILURES.incrementAndGet();
            throw new IllegalStateException("finish notification failed");
        }

        static void reset() {
            ONCE.set(0);
            FINISH_FAILURES.set(0);
        }
    }

    public static class NoInstanceNotify implements RetryTaskNotify {
        private NoInstanceNotify() {
        }

        @Override
        public void oneTimeNotify(NotifyContext context) {
            throw new AssertionError("notify must not be created");
        }

        @Override
        public void allRetryTaskFinishNotify(NotifyContext context) {
            throw new AssertionError("notify must not be created");
        }
    }

    private static final String TASK_CODE = "it-notify-lifecycle-" + System.nanoTime();

    private RetryLinstener<TestParam> listener;

    @After
    public void cleanup() throws Exception {
        RetryCache.remove(TASK_CODE);
        FailingOneTimeNotify.reset();
        FailingFinishNotify.reset();
        removeNotify(FailingOneTimeNotify.class);
        removeNotify(FailingFinishNotify.class);
        removeNotify(NoInstanceNotify.class);
    }

    @Test
    public void invoke_whenOneTimeNotifyFails_shouldStillCallFinishNotify() throws Throwable {
        registerListener(FailingOneTimeNotify.class);
        RetryTask task = task(700L, 1);

        Object result = new DefaultInnovation(task, configuration()).invoke();

        assertSame(ExecuteResultStatus.SUCCESS, result);
        assertEquals(1, FailingOneTimeNotify.ONCE.get());
        assertEquals(1, FailingOneTimeNotify.FINISH.get());
        verify(listener).consume(any());
    }

    @Test
    public void invoke_whenFinishNotifyFails_shouldKeepInvokeResult() throws Throwable {
        registerListener(FailingFinishNotify.class);
        RetryTask task = task(701L, 1);

        Object result = new DefaultInnovation(task, configuration()).invoke();

        assertSame(ExecuteResultStatus.SUCCESS, result);
        assertEquals(1, FailingFinishNotify.ONCE.get());
        assertEquals(1, FailingFinishNotify.FINISH_FAILURES.get());
        verify(listener).consume(any());
    }

    @Test
    public void invoke_whenNotifyCannotInstantiate_shouldSkipWithoutCaching() throws Throwable {
        registerListener(NoInstanceNotify.class);
        RetryTask task = task(702L, 1);

        Object result = new DefaultInnovation(task, configuration()).invoke();

        assertSame(ExecuteResultStatus.SUCCESS, result);
        assertFalse("实例化失败的通知器不应进入缓存", notifyMap().containsKey(NoInstanceNotify.class));
    }

    @Test
    public void invoke_whenRemainingRetriesExist_shouldCallOneTimeOnly() throws Throwable {
        registerListener(FailingOneTimeNotify.class);
        RetryTask task = task(703L, 2);

        Object result = new DefaultInnovation(task, configuration()).invoke();

        assertSame(ExecuteResultStatus.SUCCESS, result);
        assertEquals(1, FailingOneTimeNotify.ONCE.get());
        assertEquals(0, FailingOneTimeNotify.FINISH.get());
    }

    private RetryConfiguration configuration() {
        RetryTaskAccess access = mock(RetryTaskAccess.class);
        when(access.claimRetryTask(anyLong(), anyString(), any(Date.class), anyLong(), anyInt())).thenReturn(1);
        when(access.markRetryTaskTerminal(anyLong(), anyInt(), anyString(), anyInt(), any(Date.class), anyString()))
                .thenReturn(1);

        RetryConfiguration config = mock(RetryConfiguration.class);
        when(config.getRetryTaskAcess()).thenReturn(access);
        return config;
    }

    private void registerListener(Class<? extends RetryTaskNotify> notifyClass) {
        listener = mock(RetryLinstener.class);
        when(listener.consume(any())).thenReturn(ExecuteResultStatus.SUCCESS);

        RetryTaskObject taskObject = RetryTaskObject.of()
                .withTaskCode(TASK_CODE)
                .withBeanObj(listener)
                .withRetryType(RetryTaskTypeEnum.CLASS)
                .withRetryTaskNotify(new Class[]{notifyClass});
        RetryCache.put(TASK_CODE, taskObject);
    }

    private RetryTask task(long id, int retryNum) {
        RetryTask task = new RetryTask();
        task.setId(id);
        task.setTaskCode(TASK_CODE);
        task.setStatus(RetryTaskStatus.WAITING.getCode());
        task.setRetryNum(retryNum);
        task.setIntervalSecond(10);
        task.setNextPlanTimeStrategy(NextPlanTimeStrategyEnum.FIXED.getCode());
        task.setNextPlanTime(new Date());
        task.setShardingKey(1L);
        return task;
    }

    @SuppressWarnings("unchecked")
    private static Map<Class<? extends RetryTaskNotify>, RetryTaskNotify> notifyMap() throws Exception {
        Field field = DefaultInnovation.class.getDeclaredField("retryTaskNotifyMap");
        field.setAccessible(true);
        return (Map<Class<? extends RetryTaskNotify>, RetryTaskNotify>) field.get(null);
    }

    private static void removeNotify(Class<? extends RetryTaskNotify> notifyClass) throws Exception {
        notifyMap().remove(notifyClass);
    }
}
