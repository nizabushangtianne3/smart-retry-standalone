package com.smart.retry.core.infrastructure;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryLinstener;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.annotation.RetryOnClass;
import com.smart.retry.common.constant.ExecuteResultStatus;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.serializer.SmartSerializer;
import com.smart.retry.core.cache.RetryCache;
import com.smart.retry.core.config.SmartExecutorConfigure;
import com.smart.retry.core.context.SmartContext;
import com.smart.retry.core.interceptor.RetryTaskInterceptor;
import com.smart.retry.core.scanner.RetryScannerMannger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.framework.ReflectiveMethodInvocation;
import org.springframework.context.support.StaticApplicationContext;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

class CoreInfrastructureBridgeTest {

    private SmartContext contextHolder;

    @BeforeEach
    void setUp() {
        RetryCache.getAll().clear();
    }

    @AfterEach
    void tearDown() {
        if (contextHolder != null) {
            contextHolder.setApplicationContext(null);
        }
        RetryCache.getAll().clear();
    }

    @Test
    void interceptorDelegatesToDefaultRetryHandler() throws Throwable {
        PlainTarget target = new PlainTarget();
        ProxyFactory proxyFactory = new ProxyFactory(target);
        proxyFactory.addInterface(PlainContract.class);
        Object proxy = proxyFactory.getProxy();
        Method method = PlainContract.class.getDeclaredMethod("execute", String.class);
        MethodInvocationContract invocation = new MethodInvocationContract(
                proxy, target, method, new Object[]{"payload"});

        Object result = new RetryTaskInterceptor(new EmptyRetryConfiguration())
                .invoke(invocation);

        assertEquals("plain:payload", result);
        assertEquals(1, target.invocations.get());
    }

    @Test
    void interceptorDoesNotIntroduceInterfaces() {
        assertFalse(new RetryTaskInterceptor(new EmptyRetryConfiguration())
                .implementsInterface(Runnable.class));
    }

    @Test
    void scannerManagerRunsClassScannerTogetherWithMethodScanner() {
        StaticApplicationContext context = new StaticApplicationContext();
        ClassListener listener = new ClassListener();
        context.getDefaultListableBeanFactory().registerSingleton("listener", listener);

        new RetryScannerMannger().scan(context);

        assertEquals("class-code", RetryCache.get("class-code").getTaskCode(),
                () -> "registered keys=" + RetryCache.getAll().keySet());
        assertEquals(ExecuteResultStatus.SUCCESS,
                ((ClassListener) RetryCache.get("class-code").getTargetObj()).consume("value"));
    }

    @Test
    void smartContextAcceptsAndReturnsApplicationContext() {
        contextHolder = new SmartContext();
        StaticApplicationContext applicationContext = new StaticApplicationContext();

        contextHolder.setApplicationContext(applicationContext);

        assertSame(applicationContext, contextHolder.getApplicationContext());
    }

    @Test
    void healthSettersStoreConfiguredValues() {
        SmartExecutorConfigure.Health health = new SmartExecutorConfigure.Health();

        health.setInterval(7);
        health.setScanInterval(9);
        health.setTimeout(240);

        assertEquals(7, health.getInterval());
        assertEquals(9, health.getScanInterval());
        assertEquals(240, health.getTimeout());
    }

    @Test
    void executorNameSetterStoresConfiguredValue() {
        SmartExecutorConfigure configure = new SmartExecutorConfigure();
        SmartExecutorConfigure.Executor executor = new SmartExecutorConfigure.Executor();

        configure.setExecutor(executor);
        executor.setName("custom-executor");

        assertSame(executor, configure.getExecutor());
        assertEquals("custom-executor", configure.getExecutor().getName());
    }

    private static final class EmptyRetryConfiguration implements RetryConfiguration {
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

    public interface PlainContract {
        String execute(String value);
    }

    public static final class PlainTarget implements PlainContract {
        private final AtomicInteger invocations = new AtomicInteger();

        @Override
        public String execute(String value) {
            invocations.incrementAndGet();
            return "plain:" + value;
        }
    }

    @RetryOnClass(taskCode = "class-code")
    public static final class ClassListener implements RetryLinstener<String> {
        @Override
        public ExecuteResultStatus consume(String param) {
            return ExecuteResultStatus.SUCCESS;
        }
    }

    private static final class MethodInvocationContract extends ReflectiveMethodInvocation {
        private MethodInvocationContract(Object proxy, Object target, Method method,
                                        Object[] arguments) {
            super(proxy, target, method, arguments, method.getDeclaringClass(),
                    Collections.emptyList());
        }
    }
}
