package com.smart.retry.common.constant;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetryOccurTypeTest {

    @Test
    void codesAndDescriptionsMatchRetryTriggerContract() {
        assertEquals(2, RetryOccurType.values().length);
        assertEquals("EXCEPTION", RetryOccurType.EXCEPTION.getCode());
        assertEquals("异常", RetryOccurType.EXCEPTION.getDesc());
        assertEquals("RESULT", RetryOccurType.RESULT.getCode());
        assertEquals("结果", RetryOccurType.RESULT.getDesc());
    }

    @Test
    void codesMatchEnumNamesAndDescriptionsStayDistinct() {
        Set<String> descriptions = new HashSet<>();
        for (RetryOccurType occurType : RetryOccurType.values()) {
            assertEquals(occurType.name(), occurType.getCode());
            assertNotNull(occurType.getDesc());
            assertFalse(occurType.getDesc().trim().isEmpty());
            assertTrue(descriptions.add(occurType.getDesc()));
        }
    }
}
