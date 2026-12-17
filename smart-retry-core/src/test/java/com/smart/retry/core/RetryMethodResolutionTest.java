package com.smart.retry.core;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.annotation.RetryOnMethod;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.model.RetryAttemptContext;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.model.RetryTaskObject;
import com.smart.retry.core.cache.RetryCache;
import com.smart.retry.core.config.SmartExecutorConfigure;
import com.smart.retry.core.handler.DefaultRetryHandler;
import com.smart.retry.core.innovation.DefaultInnovation;
import com.smart.retry.core.retry.RemoteRetryer;
import com.smart.retry.core.scanner.RetryMethodScanner;
import com.smart.retry.core.serializer.JsonSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetryMethodResolutionTest {

    private SimpleContainer container;

    @BeforeEach
    void setUp() {
        RetryCache.getAll().clear();
        RetryTaskCache.clear();
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));
        SmartExecutorConfigure configure = new SmartExecutorConfigure();
        configure.setTaskFindInterval(1);
        configure.getExecutor().setCorePoolSize(1);
        configure.getExecutor().setMaxPoolSize(1);
        container = new SimpleContainer(new TestRetryConfiguration(), configure);
        container.destroy();
        container.start();
    }

    @AfterEach
    void tearDown() {
        container.destroy();
        RetryCache.getAll().clear();
        RetryTaskCache.clear();
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
    }

    /**
     * 类级屏障：确认本类 start() 起的容器线程退出后再交棒。
     *
     * <p>SimpleContainer 的 retryConfiguration / RetryTaskCache 全是静态，线程生命周期
     * 跨越测试类。tearDown 只负责 destroy，线程真正退出需要时间；顺序执行测试类时
     * 残留线程会继续写静态状态，把本类遗留混进下一个类的断言，
     * 表现为「本机绿、CI 偶发红」。
     */
    @AfterAll
    static void ensureContainerThreadsStopped() throws Exception {
        for (String name : new String[]{"smart-retry-producer", "smart-retry-scheduler"}) {
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (name.equals(thread.getName())) {
                    thread.join(10_000L);
                }
            }
        }
    }

    @Test
    void scannerRegistersOverloadsWithParameterSignatures() {
        StaticApplicationContext applicationContext = new StaticApplicationContext();
        applicationContext.registerSingleton("overloadedService", OverloadedService.class);
        applicationContext.refresh();
        try {
            new RetryMethodScanner().scan(applicationContext);

            assertEquals(2, RetryCache.getAll().size());
            String stringTaskCode = RetryMethodResolver.taskCode(
                    OverloadedService.class.getDeclaredMethod("execute", String.class));
            String longTaskCode = RetryMethodResolver.taskCode(
                    OverloadedService.class.getDeclaredMethod("execute", Long.class));
            assertNotEquals(stringTaskCode, longTaskCode);
            assertTrue(stringTaskCode.length() <= 128);
            assertTrue(longTaskCode.length() <= 128);
            assertEquals(OverloadedService.class.getName() + "#execute",
                    RetryMethodResolver.legacyTaskCode(
                            OverloadedService.class.getDeclaredMethod("execute", String.class)));
            assertEquals(String.class, RetryCache.get(stringTaskCode).getMethod().getParameterTypes()[0]);
            assertEquals(Long.class, RetryCache.get(longTaskCode).getMethod().getParameterTypes()[0]);
        } catch (NoSuchMethodException exception) {
            throw new AssertionError(exception);
        } finally {
            applicationContext.close();
        }
    }

    @Test
    void jdkProxyUsesImplementationAnnotationAndOverloadForRemoteRetry() throws Throwable {
        RecordingRetryTaskAccess access = new RecordingRetryTaskAccess();
        TestRetryConfiguration configuration = new TestRetryConfiguration(access);
        OverloadedService target = new OverloadedService();
        ProxyFactory proxyFactory = new ProxyFactory(target);
        proxyFactory.setInterfaces(OverloadContract.class);
        proxyFactory.addAdvice((org.aopalliance.intercept.MethodInterceptor) invocation ->
                new DefaultRetryHandler(configuration, invocation).retryHandler());
        OverloadContract proxy = (OverloadContract) proxyFactory.getProxy();

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> proxy.execute("payload"));

        assertEquals("payload", failure.getMessage());
        assertEquals(1, access.savedTasks.size());
        RetryTask savedTask = access.savedTasks.get(0);
        assertEquals(RetryMethodResolver.taskCode(
                OverloadedService.class.getDeclaredMethod("execute", String.class)), savedTask.getTaskCode());

        RetryCache.put(savedTask.getTaskCode(), RetryTaskObject.of()
                .withTaskCode(savedTask.getTaskCode())
                .withBeanObj(target)
                .withMethod(OverloadedService.class.getDeclaredMethod("execute", String.class))
                .withRetryType(com.smart.retry.common.constant.RetryTaskTypeEnum.METHOD));
        savedTask.setNextPlanTime(new Date(savedTask.getNextPlanTime().getTime() - 1));
        Object result = new DefaultInnovation(savedTask, configuration).invoke();

        assertEquals("recovered:payload", result);
        assertEquals("string:payload", target.lastInvocation);
        assertEquals(2, target.stringInvocations);
        assertEquals(1, access.markedSuccessIds.size());
        assertSame(savedTask.getId(), access.markedSuccessIds.get(0));
    }

    @Test
    void scannerReplaysThroughRealJdkProxyWithTransactionalAnnotation() throws Throwable {
        GenericApplicationContext applicationContext = new GenericApplicationContext();
        RecordingRetryTaskAccess access = new RecordingRetryTaskAccess();
        TestRetryConfiguration configuration = new TestRetryConfiguration(access);
        TransactionalProxyService target = new TransactionalProxyService();
        AtomicInteger proxyInvocations = new AtomicInteger();
        ProxyFactory proxyFactory = new ProxyFactory(target);
        proxyFactory.setInterfaces(TransactionalProxyContract.class);
        proxyFactory.addAdvice((org.aopalliance.intercept.MethodInterceptor) invocation -> {
            proxyInvocations.incrementAndGet();
            return invocation.proceed();
        });
        applicationContext.registerBean("transactionalProxyService",
                TransactionalProxyContract.class, () -> (TransactionalProxyContract) proxyFactory.getProxy());
        applicationContext.refresh();
        try {
            new RetryMethodScanner().scan(applicationContext);
            Method sourceMethod = TransactionalProxyService.class.getDeclaredMethod("execute", String.class);
            String taskCode = RetryMethodResolver.taskCode(sourceMethod);
            RetryTaskObject taskObject = RetryCache.get(taskCode);
            Method invocableMethod = RetryMethodResolver.invocableMethod(taskObject.getMethod(),
                    taskObject.getTargetObj());
            assertTrue(invocableMethod.getDeclaringClass().isInstance(taskObject.getTargetObj()));
            RetryTask task = new RetryTask();
            task.setId(95L);
            task.setTaskCode(taskCode);
            task.setRetryNum(1);
            task.setOriginRetryNum(1);
            task.setStatus(RetryTaskStatus.WAITING.getCode());
            task.setParameters(new JsonSerializer().serializer(sourceMethod, new Object[]{"payload"}));
            task.setNextPlanTime(new Date());
            task.setIntervalSecond(1);

            assertEquals("transactional:payload", new DefaultInnovation(task, configuration).invoke());
            assertEquals(1, target.invocations);
            assertEquals(1, proxyInvocations.get());
        } finally {
            applicationContext.close();
        }
    }

    @Test
    void retryConditionWithoutSnapshotReturnsFalseInsteadOfNullPointer() throws Exception {
        RetryAttemptContext context = new RetryAttemptContext();
        context.setRetryOccurType(com.smart.retry.common.constant.RetryOccurType.EXCEPTION);
        context.setThrowable(new IllegalStateException("failure"));
        context.setIncludes(new Class[0]);
        context.setExcludes(new Class[0]);
        context.setMethod(SingleMethodService.class.getDeclaredMethod("execute", String.class));
        context.setCurrentMethodChain(new com.smart.retry.common.model.MethodChain());

        org.junit.jupiter.api.Assertions.assertFalse(new DefaultRetryCondition(context).needRetry());
        RetrySnapshot.removeInterceptorChain(context.getMethod());
    }

    @Test
    void nonOverloadedMethodKeepsLegacyTaskCodeAndParametersRoundTrip() throws Throwable {
        Method method = SingleMethodService.class.getDeclaredMethod("execute", String.class);
        String taskCode = RetryMethodResolver.taskCode(method);
        assertEquals(SingleMethodService.class.getName() + "#execute", taskCode);
        JsonSerializer serializer = new JsonSerializer();
        String serialized = serializer.serializer(method, new Object[]{"payload"});
        assertEquals("payload", serializer.deSerializer(method, serialized)[0]);
        assertTrue(serialized.contains("arg0"));

        RetryTask legacyTask = new RetryTask();
        legacyTask.setId(92L);
        legacyTask.setTaskCode(taskCode);
        legacyTask.setRetryNum(1);
        legacyTask.setStatus(RetryTaskStatus.WAITING.getCode());
        legacyTask.setParameters(serialized);
        legacyTask.setNextPlanTime(new Date());
        legacyTask.setIntervalSecond(1);
        RecordingRetryTaskAccess access = new RecordingRetryTaskAccess();
        TestRetryConfiguration configuration = new TestRetryConfiguration(access);
        SingleMethodService target = new SingleMethodService();
        RetryCache.put(taskCode, RetryTaskObject.of().withTaskCode(taskCode).withBeanObj(target)
                .withMethod(method).withRetryType(com.smart.retry.common.constant.RetryTaskTypeEnum.METHOD));

        assertEquals("legacy:payload", new DefaultInnovation(legacyTask, configuration).invoke());
        assertEquals("legacy:payload", target.result);
    }

    @Test
    void legacyOverloadedTaskUsesSerializedParameterTypeToSelectHandler() throws Throwable {
        Method stringMethod = OverloadedService.class.getDeclaredMethod("execute", String.class);
        Method longMethod = OverloadedService.class.getDeclaredMethod("execute", Long.class);
        java.util.Set<String> overloaded = RetryMethodResolver.overloadedMethods(OverloadedService.class);
        String stringTaskCode = RetryMethodResolver.taskCode(stringMethod, overloaded);
        String longTaskCode = RetryMethodResolver.taskCode(longMethod, overloaded);
        OverloadedService target = new OverloadedService();
        RetryCache.put(stringTaskCode, RetryTaskObject.of().withTaskCode(stringTaskCode)
                .withLegacyTaskCode(OverloadedService.class.getName() + "#execute")
                .withBeanObj(target).withMethod(stringMethod)
                .withRetryType(com.smart.retry.common.constant.RetryTaskTypeEnum.METHOD));
        RetryCache.put(longTaskCode, RetryTaskObject.of().withTaskCode(longTaskCode)
                .withLegacyTaskCode(OverloadedService.class.getName() + "#execute")
                .withBeanObj(target).withMethod(longMethod)
                .withRetryType(com.smart.retry.common.constant.RetryTaskTypeEnum.METHOD));

        RetryTask legacyTask = new RetryTask();
        legacyTask.setId(93L);
        legacyTask.setTaskCode(OverloadedService.class.getName() + "#execute");
        legacyTask.setRetryNum(1);
        legacyTask.setStatus(RetryTaskStatus.WAITING.getCode());
        legacyTask.setParameters(new JsonSerializer().serializer(stringMethod, new Object[]{"payload"}));
        legacyTask.setNextPlanTime(new Date());
        legacyTask.setIntervalSecond(1);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> new DefaultInnovation(legacyTask,
                        new TestRetryConfiguration(new RecordingRetryTaskAccess())).invoke());
        assertEquals("payload", failure.getMessage());
        assertEquals("string:payload", target.lastInvocation);
    }

    public static class SingleMethodService {
        private String result;

        @RetryOnMethod
        public String execute(String value) {
            result = "legacy:" + value;
            return result;
        }
    }

    interface OverloadContract {
        String execute(String value);

        String execute(Long value);
    }

    public static class OverloadedService implements OverloadContract {
        private String lastInvocation;
        private int stringInvocations;

        @Override
        @RetryOnMethod(maxAttempt = 1, firstDelaySecond = 1, intervalSecond = 1)
        public String execute(String value) {
            lastInvocation = "string:" + value;
            stringInvocations++;
            if (stringInvocations == 1) {
                throw new IllegalStateException(value);
            }
            return "recovered:" + value;
        }

        @Override
        @RetryOnMethod(maxAttempt = 1, firstDelaySecond = 1, intervalSecond = 1)
        public String execute(Long value) {
            lastInvocation = "long:" + value;
            return lastInvocation;
        }
    }

    interface TransactionalProxyContract {
        String execute(String value);
    }

    public static class TransactionalProxyService implements TransactionalProxyContract {
        private int invocations;

        @Override
        @Transactional
        @RetryOnMethod(maxAttempt = 1, firstDelaySecond = 1, intervalSecond = 1)
        public String execute(String value) {
            invocations++;
            return "transactional:" + value;
        }
    }

    private static class TestRetryConfiguration implements RetryConfiguration {
        private final RetryTaskAccess access;
        private final JsonSerializer serializer = new JsonSerializer();

        TestRetryConfiguration() {
            this(new RecordingRetryTaskAccess());
        }

        TestRetryConfiguration(RetryTaskAccess access) {
            this.access = access;
        }

        @Override
        public RetryTaskAccess getRetryTaskAcess() {
            return access;
        }

        @Override
        public Identifier getIdentifier() {
            return (taskCode, parameters) -> "method-resolution-key";
        }

        @Override
        public JsonSerializer getSmartSerializer() {
            return serializer;
        }
    }

    private static class RecordingRetryTaskAccess implements RetryTaskAccess {
        private final List<RetryTask> savedTasks = new ArrayList<>();
        private final List<Long> markedSuccessIds = new ArrayList<>();

        @Override
        public long saveRetryTask(RetryTask retryTask) {
            retryTask.setId(91L);
            savedTasks.add(retryTask);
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
        public int claimRetryTask(Long id, String executor, Date nextPlanTime, Long shardingKey, Integer expectedRetryNum) {
            return 1;
        }

        @Override
        public int markRetryTaskTerminal(Long id, int status, String executor, int retryNum,
                                         Date nextPlanTime, String attribute) {
            if (RetryTaskStatus.SUCCESS.getCode().equals(status)) {
                markedSuccessIds.add(id);
            }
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
