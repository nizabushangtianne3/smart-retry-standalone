package com.smart.retry.core.handler;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.annotation.RetryOnMethod;
import com.smart.retry.common.constant.ExecuteResultStatus;
import com.smart.retry.common.constant.RetryOccurType;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.core.RetrySnapshot;
import com.smart.retry.core.ShardingContextHolder;
import com.smart.retry.core.RetryTaskCache;
import com.smart.retry.core.SimpleContainer;
import com.smart.retry.core.config.SmartExecutorConfigure;
import com.smart.retry.core.serializer.JsonSerializer;
import org.aopalliance.intercept.MethodInvocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.ProxyMethodInvocation;
import org.springframework.aop.framework.ReflectiveMethodInvocation;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class DefaultRetryHandlerLifecycleTest {

    private static final String EXPECTED_KEY = "retry-handler-lifecycle-key";

    @AfterEach
    void tearDown() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
        RetryTaskCache.clear();
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
        RetrySnapshot.removeInterceptorChain(null);
    }

    @Test
    void retryHandler_withoutAnnotation_proceedsDirectly() throws Throwable {
        CountingTarget target = new CountingTarget();
        MethodInvocation invocation = invocation(PlainContract.class, target, "execute");

        Object result = handler(invocation, new RecordingRetryTaskAccess()).retryHandler();

        assertEquals("plain:payload", result);
        assertEquals(1, target.invocations.get());
    }

    @Test
    void retryHandler_withSuccessfulAnnotatedMethod_returnsResultWithoutScheduling() throws Throwable {
        SuccessfulTarget target = new SuccessfulTarget();
        MethodInvocation invocation = invocation(RetryableContract.class, target, "execute");

        Object result = handler(invocation, new RecordingRetryTaskAccess()).retryHandler();

        assertEquals("success:payload", result);
        assertEquals(1, target.invocations.get());
        assertEquals(0, RetryTaskCache.size());
    }

    @Test
    void retryHandler_withResultFailure_schedulesRemoteRetryTask() throws Throwable {
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));
        SmartExecutorConfigure containerConfigure = new SmartExecutorConfigure();
        new SimpleContainer(new FixedRetryConfiguration(new RecordingRetryTaskAccess()),
                containerConfigure);
        ResultFailureTarget target = new ResultFailureTarget();
        ProxyMethodInvocation invocation = (ProxyMethodInvocation)
                invocation(ResultContract.class, target, "execute");
        RecordingRetryTaskAccess access = new RecordingRetryTaskAccess();

        Object result = handler(invocation, access).retryHandler();

        assertSame(ExecuteResultStatus.FAIL, result);
        assertEquals(1, target.invocations.get());
        assertEquals(0, RetryTaskCache.size(), "容器未启动时不得伪造调度占位");
        assertEquals(EXPECTED_KEY, access.savedTask.getUniqueKey());
        assertEquals("[{\"paramName\":\"arg0\",\"paramVal\":\"\\\"payload\\\"\","
                + "\"index\":0,\"className\":\"java.lang.String\"}]", access.savedTask.getParameters());
    }

    @Test
    void retryHandler_insideActiveTransaction_defersUntilCommit() throws Throwable {
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));
        SmartExecutorConfigure containerConfigure = new SmartExecutorConfigure();
        new SimpleContainer(new FixedRetryConfiguration(new RecordingRetryTaskAccess()),
                containerConfigure);
        ResultFailureTarget target = new ResultFailureTarget();
        ProxyMethodInvocation invocation = (ProxyMethodInvocation)
                invocation(ResultContract.class, target, "execute");
        RecordingRetryTaskAccess access = new RecordingRetryTaskAccess();

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        Object result = handler(invocation, access).retryHandler();

        assertSame(ExecuteResultStatus.FAIL, result);
        assertEquals(0, RetryTaskCache.size(), "事务提交前不应持有调度占位");
        invocation.invocableClone().proceed();
    }

    private DefaultRetryHandler handler(MethodInvocation invocation, RetryTaskAccess access) {
        return new DefaultRetryHandler(new FixedRetryConfiguration(access), invocation);
    }

    private MethodInvocation invocation(Class<?> contract, Object target, String methodName)
            throws NoSuchMethodException {
        Method method = contract.getDeclaredMethod(methodName, String.class);
        return new TestInvocation(proxyFor(contract, target), target, method);
    }

    private Object proxyFor(Class<?> contract, Object target) {
        org.springframework.aop.framework.ProxyFactory proxyFactory =
                new org.springframework.aop.framework.ProxyFactory(target);
        proxyFactory.setInterfaces(contract);
        return proxyFactory.getProxy();
    }

    interface PlainContract {
        String execute(String value);
    }

    interface RetryableContract {
        String execute(String value);
    }

    interface ResultContract {
        ExecuteResultStatus execute(String value);
    }

    private static final class TestInvocation extends ReflectiveMethodInvocation {
        private TestInvocation(Object proxy, Object target, Method method) {
            super(proxy, target, method, new Object[]{"payload"}, method.getDeclaringClass(),
                    Collections.emptyList());
        }
    }

    public static class CountingTarget implements PlainContract {
        final java.util.concurrent.atomic.AtomicInteger invocations = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public String execute(String value) {
            invocations.incrementAndGet();
            return "plain:" + value;
        }
    }

    public static class SuccessfulTarget implements RetryableContract {
        final java.util.concurrent.atomic.AtomicInteger invocations = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        @RetryOnMethod(occurType = RetryOccurType.RESULT)
        public String execute(String value) {
            invocations.incrementAndGet();
            return "success:" + value;
        }
    }

    public static class ResultFailureTarget implements ResultContract {
        final java.util.concurrent.atomic.AtomicInteger invocations = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        @RetryOnMethod(occurType = RetryOccurType.RESULT, maxAttempt = 1,
                firstDelaySecond = 1, intervalSecond = 1)
        public ExecuteResultStatus execute(String value) {
            invocations.incrementAndGet();
            return ExecuteResultStatus.FAIL;
        }
    }

    private static class FixedRetryConfiguration implements RetryConfiguration {
        private final RetryTaskAccess access;

        private FixedRetryConfiguration(RetryTaskAccess access) {
            this.access = access;
        }

        @Override
        public RetryTaskAccess getRetryTaskAcess() {
            return access;
        }

        @Override
        public Identifier getIdentifier() {
            return (taskCode, parameters) -> EXPECTED_KEY;
        }

        @Override
        public JsonSerializer getSmartSerializer() {
            return new JsonSerializer();
        }
    }

    private static class RecordingRetryTaskAccess implements RetryTaskAccess {
        private RetryTask savedTask;

        @Override
        public long saveRetryTask(RetryTask retryTask) {
            retryTask.setId(96L);
            savedTask = retryTask;
            return retryTask.getId();
        }

        @Override
        public List<RetryTask> listDeadTask(int maxExecuteTime) {
            return Collections.emptyList();
        }

        @Override
        public List<RetryTask> listRetryTask() {
            return Collections.emptyList();
        }

        @Override
        public List<RetryTask> listRetryTask(Date maxNextPlanTime, int limit) {
            return Collections.emptyList();
        }

        @Override
        public RetryTask getRetryTask(long taskId) {
            return null;
        }

        @Override
        public void updateRetryTask(RetryTask retryTask) {
        }

        @Override
        public int claimRetryTask(Long id, String executor, Date nextPlanTime, Long shardingKey,
                                  Integer expectedRetryNum) {
            return 1;
        }

        @Override
        public int markRetryTaskTerminal(Long id, int status, String executor, int retryNum,
                                         Date nextPlanTime, String attribute) {
            return 1;
        }

        @Override
        public int markNullTaskObjectFail(Long id, String executor, int retryNum, String attribute) {
            return 1;
        }

        @Override
        public int reviveDeadRetryTask(Long id, Date deadTaskTime) {
            return 0;
        }

        @Override
        public void deleteRetryTask(long taskId) {
        }

        @Override
        public void stopRetryTask(long taskId) {
        }

        @Override
        public int deleteHistoryRetryTask(int clearBeforeDays, int limitRows) {
            return 0;
        }
    }
}
