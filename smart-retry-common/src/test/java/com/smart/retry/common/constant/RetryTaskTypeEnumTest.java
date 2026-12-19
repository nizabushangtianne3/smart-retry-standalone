package com.smart.retry.common.constant;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetryTaskTypeEnumTest {

    @Test
    void codesAndDescriptionsMatchGranularityContract() {
        assertEquals(2, RetryTaskTypeEnum.values().length);
        assertEquals("CLASS", RetryTaskTypeEnum.CLASS.getCode());
        assertEquals("类级别", RetryTaskTypeEnum.CLASS.getDesc());
        assertEquals("METHOD", RetryTaskTypeEnum.METHOD.getCode());
        assertEquals("方法级别", RetryTaskTypeEnum.METHOD.getDesc());
    }

    @Test
    void codesMatchEnumNamesAndDescriptionsStayDistinct() {
        Set<String> descriptions = new HashSet<>();
        for (RetryTaskTypeEnum taskType : RetryTaskTypeEnum.values()) {
            assertEquals(taskType.name(), taskType.getCode());
            assertNotNull(taskType.getDesc());
            assertFalse(taskType.getDesc().trim().isEmpty());
            assertTrue(descriptions.add(taskType.getDesc()));
        }
    }
}
