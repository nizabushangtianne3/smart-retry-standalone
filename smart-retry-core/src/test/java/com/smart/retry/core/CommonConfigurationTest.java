package com.smart.retry.core;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.serializer.SmartSerializer;
import com.smart.retry.core.config.SmartExecutorConfigure;
import com.smart.retry.core.context.SmartContext;
import com.smart.retry.core.scanner.RetryScannerMannger;
import com.smart.retry.core.serializer.JsonSerializer;

import org.junit.jupiter.api.Test;
import org.springframework.aop.Advisor;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Primary;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommonConfigurationTest {

    private final CommonConfiguration configuration = new CommonConfiguration();

    @Test
    void smartContextBeanReturnsFreshApplicationContextHolder() {
        SmartContext context = configuration.smartContext();

        assertNotNull(context);
        assertNull(fieldOf(context, "applicationContext"),
                "新建的 SmartContext 尚未被 Spring 注入上下文");
    }

    @Test
    void retryConfigurationReusesInjectedAccessAndSuppliesDefaults() {
        RetryTaskAccess access = new StubRetryTaskAccess();
        RetryConfiguration retryConfiguration = configuration.getRetryConfiguration(access);

        assertNotNull(retryConfiguration);
        assertSame(access, retryConfiguration.getRetryTaskAcess());
        assertTrue(retryConfiguration.getIdentifier() instanceof com.smart.retry.core.identifier.MD5Identifier);
        assertTrue(retryConfiguration.getSmartSerializer() instanceof JsonSerializer);
        assertSame(retryConfiguration.getIdentifier(), retryConfiguration.getIdentifier(),
                "标识器无状态，重复获取应复用同一实例");
        assertSame(retryConfiguration.getSmartSerializer(), retryConfiguration.getSmartSerializer(),
                "序列化器无状态，重复获取应复用同一实例");
    }

    @Test
    void advisorBeanWiresTheInjectedConfiguration() {
        RetryConfiguration retryConfiguration = configuration.getRetryConfiguration(new StubRetryTaskAccess());

        Advisor advisor = configuration.getRetryTaskAcessAdvisor(retryConfiguration);

        assertNotNull(advisor);
        assertTrue(advisor instanceof RetryTaskAdvisor);
        assertSame(retryConfiguration, fieldOf(advisor, "retryConfiguration"));
    }

    @Test
    void scannerManagerBeanIsPrimaryInfrastructureRole() {
        RetryScannerMannger manager = configuration.retryScannerMannger();

        assertNotNull(manager);
        Method factory = factoryMethod("retryScannerMannger");
        assertTrue(factory.isAnnotationPresent(Primary.class),
                () -> "scanner manager 必须是 @Primary，用户自定义实现才能覆盖默认装配");
        assertNotNull(factory.getAnnotation(org.springframework.context.annotation.Role.class));
    }

    @Test
    void operatorBeanBindsBothConfigurationAndExecutorSettings() {
        RetryConfiguration retryConfiguration = configuration.getRetryConfiguration(new StubRetryTaskAccess());
        SmartExecutorConfigure executorConfigure = new SmartExecutorConfigure();

        Object operator = configuration.retryTaskCreator(retryConfiguration, executorConfigure);

        assertNotNull(operator);
        assertTrue(operator instanceof com.smart.retry.core.SimpleRetryTaskOperator);
        assertSame(retryConfiguration, fieldOf(operator, "retryConfiguration"));
        assertSame(executorConfigure, fieldOf(operator, "smartExecutorConfigure"));
    }

    @Test
    void advisorFactoryDeclaresConditionalOnConfigurationBean() throws Exception {
        Method factory = factoryMethod("getRetryTaskAcessAdvisor", RetryConfiguration.class);

        assertNotNull(factory.getAnnotation(ConditionalOnBean.class));
        assertNotNull(factory.getAnnotation(ConditionalOnMissingBean.class));
    }

    @Test
    void retryConfigurationFactoryOnlyRegistersWhenMissing() throws Exception {
        Method factory = factoryMethod("getRetryConfiguration", RetryTaskAccess.class);

        assertNotNull(factory.getAnnotation(ConditionalOnMissingBean.class));
        // 用户提供自己的 RetryConfiguration 时不应再注册默认实现
    }

    @Test
    void scannerFactoryOnlyRegistersWhenMissing() throws Exception {
        Method factory = factoryMethod("retryScannerMannger");

        assertNotNull(factory.getAnnotation(ConditionalOnMissingBean.class));
    }

    @Test
    void operatorFactoryRequiresConfigurationBean() throws Exception {
        Method factory = factoryMethod("retryTaskCreator", RetryConfiguration.class, SmartExecutorConfigure.class);

        ConditionalOnBean annotation = factory.getAnnotation(ConditionalOnBean.class);
        assertNotNull(annotation);
        assertTrue(annotation.value().length > 0);
    }

    private static Object fieldOf(Object target, String name) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException("field not readable: " + name, exception);
        }
    }

    private Method factoryMethod(String name, Class<?>... parameterTypes) {
        try {
            return CommonConfiguration.class.getDeclaredMethod(name, parameterTypes);
        } catch (NoSuchMethodException exception) {
            throw new IllegalStateException("factory method not found: " + name, exception);
        }
    }

    private static final class StubRetryTaskAccess implements RetryTaskAccess {

        @Override
        public java.util.List<com.smart.retry.common.model.RetryTask> listDeadTask(int maxExecuteTime) {
            return java.util.Collections.emptyList();
        }

        @Override
        public java.util.List<com.smart.retry.common.model.RetryTask> listRetryTask() {
            return java.util.Collections.emptyList();
        }

        @Override
        public java.util.List<com.smart.retry.common.model.RetryTask> listRetryTask(java.util.Date maxNextPlanTime, int limit) {
            return java.util.Collections.emptyList();
        }

        @Override
        public com.smart.retry.common.model.RetryTask getRetryTask(long taskId) {
            return null;
        }

        @Override
        public long saveRetryTask(com.smart.retry.common.model.RetryTask retryTask) {
            return 0L;
        }

        @Override
        public void updateRetryTask(com.smart.retry.common.model.RetryTask retryTask) {
        }

        @Override
        public int markRetryTaskTerminal(Long id, int status, String executor, int retryNum, java.util.Date nextPlanTime, String attribute) {
            return 0;
        }

        @Override
        public int markNullTaskObjectFail(Long id, String executor, int retryNum, String attribute) {
            return 0;
        }

        @Override
        public int reviveDeadRetryTask(Long id, java.util.Date deadTaskTime) {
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

