package com.smart.retry.core;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.annotation.RetryOnMethod;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.serializer.SmartSerializer;
import com.smart.retry.core.interceptor.RetryTaskInterceptor;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.ClassFilter;
import org.springframework.aop.MethodMatcher;
import org.springframework.aop.Pointcut;
import org.springframework.beans.factory.BeanFactoryAware;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetryTaskAdvisorTest {

    private RetryTaskAdvisor advisor;

    @BeforeEach
    void setUp() {
        advisor = new RetryTaskAdvisor(new StubConfiguration());
    }

    @Test
    void beforeInitializationPointcutAndAdviceAreAbsent() {
        assertNull(advisor.getPointcut());
        assertNull(advisor.getAdvice());
    }

    @Test
    void afterPropertiesSetBuildsInterceptor() {
        advisor.afterPropertiesSet();

        assertNotNull(advisor.getPointcut());
        assertTrue(advisor.getAdvice() instanceof RetryTaskInterceptor);
    }

    @Test
    void initializingAgainReplacesPointcutInstance() {
        advisor.afterPropertiesSet();
        Pointcut first = advisor.getPointcut();
        advisor.afterPropertiesSet();
        Pointcut second = advisor.getPointcut();

        assertNotNull(second);
        assertFalse(first == second);
    }

    @Test
    void beanFactoryIsAcceptedAndAdviceStaysNonBeanFactoryAware() {
        DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
        advisor.setBeanFactory(beanFactory);
        advisor.afterPropertiesSet();

        assertFalse(advisor.getAdvice() instanceof BeanFactoryAware);
        assertDoesNotThrow(() -> advisor.afterPropertiesSet());
    }

    @Test
    void classFilterMatchesTypeWhoseMethodCarriesAnnotation() {
        advisor.afterPropertiesSet();

        assertTrue(advisor.getClassFilter().matches(MethodLevelAnnotated.class));
    }

    @Test
    void classFilterRejectsTypeWithoutAnyAnnotation() {
        advisor.afterPropertiesSet();
        ClassFilter classFilter = advisor.getClassFilter();

        assertFalse(classFilter.matches(Plain.class));
        assertFalse(classFilter.matches(Object.class));
    }

    @Test
    void methodMatcherFallsBackToClassFilterForAnnotatedType() throws Exception {
        advisor.afterPropertiesSet();
        MethodMatcher matcher = advisor.getPointcut().getMethodMatcher();

        Method retryMe = MethodLevelAnnotated.class.getDeclaredMethod("retryMe", String.class);
        Method plainMe = MethodLevelAnnotated.class.getDeclaredMethod("plainMe", String.class);

        // matches 是 getClassFilter().matches(targetClass) || methodResolver.matches(...) 的或运算：
        // 类上存在带注解方法时类过滤器已为 true，未注解方法也会命中，重试拦截由拦截器自身再判注解
        assertTrue(matcher.matches(retryMe, MethodLevelAnnotated.class));
        assertTrue(matcher.matches(plainMe, MethodLevelAnnotated.class));

        Method plainOnPlain = Plain.class.getDeclaredMethod("plainMe", String.class);
        assertFalse(matcher.matches(plainOnPlain, Plain.class));
    }

    @Test
    void introductionAdvisorExposesNoInterfaces() {
        advisor.afterPropertiesSet();

        assertEquals(0, advisor.getInterfaces().length);
        assertDoesNotThrow(() -> advisor.validateInterfaces());
    }

    private static final class StubConfiguration implements RetryConfiguration {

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

    private static class MethodLevelAnnotated {

        @RetryOnMethod(maxAttempt = 5)
        public void retryMe(String value) {
        }

        public void plainMe(String value) {
        }
    }

    private static class Plain {

        public void plainMe(String value) {
        }
    }
}
