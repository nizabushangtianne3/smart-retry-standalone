package com.smart.retry.common.annotation;

import org.junit.jupiter.api.Test;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetryOnClassContractTest {

    @Test
    void metadataRequiresRuntimeClassTargetsAndInheritance() {
        Retention retention = RetryOnClass.class.getAnnotation(Retention.class);
        Target target = RetryOnClass.class.getAnnotation(Target.class);
        assertEquals(RetentionPolicy.RUNTIME, retention.value());
        assertArrayEquals(new ElementType[]{ElementType.TYPE, ElementType.ANNOTATION_TYPE}, target.value());
        assertNotNull(RetryOnClass.class.getAnnotation(Inherited.class));
        assertNotNull(RetryOnClass.class.getAnnotation(Documented.class));
    }

    @Test
    void inheritedChildReadsParentTaskCodeAndDefaults() {
        RetryOnClass retryOnClass = Child.class.getAnnotation(RetryOnClass.class);
        assertNotNull(retryOnClass);
        assertEquals("parent-code", retryOnClass.taskCode());
        assertEquals("", retryOnClass.taskDesc());
        assertArrayEquals(new Class[0], retryOnClass.retryTaskNotifies());
    }

    @RetryOnClass(taskCode = "parent-code")
    static class Parent {
    }

    static class Child extends Parent {
    }
}
