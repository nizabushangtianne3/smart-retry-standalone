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

import java.util.Date;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class DefaultInnovationNotifyContextTest {

    public static class CapturingNotify implements RetryTaskNotify {
        static final AtomicReference<NotifyContext> LAST_CONTEXT = new AtomicReference<>();

        @Override
        public void oneTimeNotify(NotifyContext context) {
            LAST_CONTEXT.set(context);
        }

        @Override
        public void allRetryTaskFinishNotify(NotifyContext context) {
            LAST_CONTEXT.set(context);
        }

        static void reset() {
            LAST_CONTEXT.set(null);
        }
    }

    private static final String TASK_CODE = "it-notify-context-" + System.nanoTime();

    @After
    public void cleanup() {
        RetryCache.remove(TASK_CODE);
        CapturingNotify.reset();
    }

    @Test
    public void invoke_whenBusinessReturnsFail_shouldDeliverStatusResultAndTask() throws Throwable {
        RetryLinstener<TestParam> listener = mock(RetryLinstener.class);
        when(listener.consume(any())).thenReturn(ExecuteResultStatus.FAIL);

        RetryTaskObject taskObject = RetryTaskObject.of()
                .withTaskCode(TASK_CODE)
                .withBeanObj(listener)
                .withRetryType(RetryTaskTypeEnum.CLASS)
                .withRetryTaskNotify(new Class[]{CapturingNotify.class});
        RetryCache.put(TASK_CODE, taskObject);

        RetryTaskAccess access = mock(RetryTaskAccess.class);
        when(access.claimRetryTask(anyLong(), anyString(), any(Date.class), anyLong(), anyInt())).thenReturn(1);
        when(access.markRetryTaskTerminal(anyLong(), anyInt(), anyString(), anyInt(), any(Date.class), anyString()))
                .thenReturn(1);

        RetryConfiguration config = mock(RetryConfiguration.class);
        when(config.getRetryTaskAcess()).thenReturn(access);

        RetryTask task = task(500L);

        Object result = new DefaultInnovation(task, config).invoke();

        NotifyContext context = CapturingNotify.LAST_CONTEXT.get();
        assertEquals(ExecuteResultStatus.FAIL, result);
        assertEquals(ExecuteResultStatus.FAIL, context.getExecutionStatus());
        assertNull(context.getThrowable());
        assertEquals(ExecuteResultStatus.FAIL, context.getResult());
        assertSame(task, context.getRetryTask());
        assertNull(context.getArgs());
        assertEquals(RetryTaskStatus.FAIL.getCode(), task.getStatus());
    }

    @Test
    public void invoke_whenBusinessThrows_shouldDeliverThrowableToNotify() throws Throwable {
        IllegalStateException expected = new IllegalStateException("notify business failure");
        RetryLinstener<TestParam> listener = mock(RetryLinstener.class);
        when(listener.consume(any())).thenThrow(expected);

        RetryTaskObject taskObject = RetryTaskObject.of()
                .withTaskCode(TASK_CODE)
                .withBeanObj(listener)
                .withRetryType(RetryTaskTypeEnum.CLASS)
                .withRetryTaskNotify(new Class[]{CapturingNotify.class});
        RetryCache.put(TASK_CODE, taskObject);

        RetryTaskAccess access = mock(RetryTaskAccess.class);
        when(access.claimRetryTask(anyLong(), anyString(), any(Date.class), anyLong(), anyInt())).thenReturn(1);
        when(access.markRetryTaskTerminal(anyLong(), anyInt(), anyString(), anyInt(), any(Date.class), anyString()))
                .thenReturn(1);

        RetryConfiguration config = mock(RetryConfiguration.class);
        when(config.getRetryTaskAcess()).thenReturn(access);

        RetryTask task = task(501L);

        IllegalStateException actual = assertThrows(IllegalStateException.class,
                () -> new DefaultInnovation(task, config).invoke());

        NotifyContext context = CapturingNotify.LAST_CONTEXT.get();
        assertSame(expected, actual);
        assertEquals(ExecuteResultStatus.FAIL, context.getExecutionStatus());
        assertSame(expected, context.getThrowable());
        assertNull(context.getResult());
        assertSame(task, context.getRetryTask());
        assertNull(context.getArgs());
        assertEquals(RetryTaskStatus.FAIL.getCode(), task.getStatus());
    }

    private RetryTask task(long id) {
        RetryTask task = new RetryTask();
        task.setId(id);
        task.setTaskCode(TASK_CODE);
        task.setStatus(RetryTaskStatus.WAITING.getCode());
        task.setRetryNum(1);
        task.setIntervalSecond(10);
        task.setNextPlanTimeStrategy(NextPlanTimeStrategyEnum.FIXED.getCode());
        task.setNextPlanTime(new Date());
        task.setShardingKey(1L);
        return task;
    }
}
