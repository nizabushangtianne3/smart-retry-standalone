package com.smart.retry.common.annotation;

import com.smart.retry.common.constant.NextPlanTimeStrategyEnum;
import com.smart.retry.common.constant.RetryOccurType;

import org.junit.jupiter.api.Test;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetryOnMethodContractTest {

    @Test
    void metadataRequiresRuntimeMethodsAndLocksDefaults() throws Exception {
        Retention retention = RetryOnMethod.class.getAnnotation(Retention.class);
        Target target = RetryOnMethod.class.getAnnotation(Target.class);
        assertEquals(RetentionPolicy.RUNTIME, retention.value());
        assertArrayEquals(new ElementType[]{ElementType.METHOD}, target.value());

        Method method = Sample.class.getDeclaredMethod("defaultMethod");
        RetryOnMethod retryOnMethod = method.getAnnotation(RetryOnMethod.class);
        assertArrayEquals(new Class[0], retryOnMethod.include());
        assertArrayEquals(new Class[0], retryOnMethod.exclude());
        assertEquals(3, retryOnMethod.maxAttempt());
        assertEquals(10, retryOnMethod.firstDelaySecond());
        assertEquals(180, retryOnMethod.intervalSecond());
        assertEquals(NextPlanTimeStrategyEnum.FIXED, retryOnMethod.nextPlanTimeStragy());
        assertEquals(RetryOccurType.EXCEPTION, retryOnMethod.occurType());
        assertArrayEquals(new Class[0], retryOnMethod.retryCallback());
        assertArrayEquals(new Class[0], retryOnMethod.retryTaskNotifies());
    }

    @Test
    void runtimeRetentionAllowsValuesToBeReadAfterCompilation() throws Exception {
        Method method = Sample.class.getDeclaredMethod("configuredMethod");
        RetryOnMethod retryOnMethod = method.getAnnotation(RetryOnMethod.class);
        assertEquals(7, retryOnMethod.maxAttempt());
        assertEquals(2, retryOnMethod.firstDelaySecond());
        assertEquals(5, retryOnMethod.intervalSecond());
        assertEquals(NextPlanTimeStrategyEnum.BACKOFF, retryOnMethod.nextPlanTimeStragy());
        assertEquals(RetryOccurType.RESULT, retryOnMethod.occurType());
        assertArrayEquals(new Class[]{IllegalStateException.class}, retryOnMethod.include());
        assertArrayEquals(new Class[]{IllegalArgumentException.class}, retryOnMethod.exclude());
    }

    @SuppressWarnings("unused")
    private static class Sample {
        @RetryOnMethod
        void defaultMethod() {
        }

        @RetryOnMethod(
                include = IllegalStateException.class,
                exclude = IllegalArgumentException.class,
                maxAttempt = 7,
                firstDelaySecond = 2,
                intervalSecond = 5,
                nextPlanTimeStragy = NextPlanTimeStrategyEnum.BACKOFF,
                occurType = RetryOccurType.RESULT)
        void configuredMethod() {
        }
    }
}
