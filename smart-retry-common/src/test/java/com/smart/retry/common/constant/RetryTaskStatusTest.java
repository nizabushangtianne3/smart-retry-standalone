package com.smart.retry.common.constant;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetryTaskStatusTest {

    @Test
    void statusCodesMatchPersistenceContract() {
        assertEquals(4, RetryTaskStatus.values().length);
        assertEquals(0, RetryTaskStatus.WAITING.getCode());
        assertEquals(1, RetryTaskStatus.RUNNING.getCode());
        assertEquals(2, RetryTaskStatus.SUCCESS.getCode());
        assertEquals(3, RetryTaskStatus.FAIL.getCode());
    }

    @Test
    void descriptionsMatchOperationalContract() {
        assertEquals("待执行", RetryTaskStatus.WAITING.getDesc());
        assertEquals("执行中", RetryTaskStatus.RUNNING.getDesc());
        assertEquals("成功", RetryTaskStatus.SUCCESS.getDesc());
        assertEquals("失败", RetryTaskStatus.FAIL.getDesc());
    }

    @Test
    void descriptionsAreDistinctAndNonBlank() {
        Set<String> seen = new HashSet<>();
        for (RetryTaskStatus status : RetryTaskStatus.values()) {
            assertNotNull(status.getDesc());
            assertFalse(status.getDesc().trim().isEmpty());
            assertTrue(seen.add(status.getDesc()));
        }
    }
}
