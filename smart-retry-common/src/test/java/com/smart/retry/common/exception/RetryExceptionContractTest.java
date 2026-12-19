package com.smart.retry.common.exception;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetryExceptionContractTest {

    @Test
    void baseExceptionCarriesMessageAndCause() {
        IllegalStateException cause = new IllegalStateException("root");

        assertEquals("failure", new RetryException("failure").getMessage());
        assertEquals("failure", new RetryException("failure", cause).getMessage());
        assertSame(cause, new RetryException("failure", cause).getCause());
        assertSame(cause, new RetryException(cause).getCause());
        assertNull(new RetryException().getMessage());
    }

    @Test
    void duplicateActiveExceptionCarriesContextAndCause() {
        IllegalStateException cause = new IllegalStateException("duplicate key");

        DuplicateActiveRetryTaskException failure =
                new DuplicateActiveRetryTaskException("order-code", "order-1", cause);

        assertTrue(failure instanceof RetryException);
        assertEquals("duplicate active retry task, taskCode: order-code, uniqueKey: order-1",
                failure.getMessage());
        assertEquals("order-code", failure.getTaskCode());
        assertEquals("order-1", failure.getUniqueKey());
        assertSame(cause, failure.getCause());
    }

    @Test
    void claimedExceptionFormatsTaskIdOrUsesCustomMessage() {
        RetryTaskClaimedException taskFailure = new RetryTaskClaimedException(7L);
        RetryTaskClaimedException customFailure = new RetryTaskClaimedException("claim failed");

        assertTrue(taskFailure instanceof RetryException);
        assertEquals("retry task has already been claimed by another executor, taskId:7",
                taskFailure.getMessage());
        assertEquals("claim failed", customFailure.getMessage());
    }

    @Test
    void ownershipLostExceptionFormatsTaskId() {
        RetryTaskOwnershipLostException failure = new RetryTaskOwnershipLostException(9L);

        assertTrue(failure instanceof RetryException);
        assertEquals("retry task terminal update skipped because its lease is no longer owned, taskId:9",
                failure.getMessage());
    }

    @Test
    void persistenceExceptionCarriesTaskIdOperationAndCause() {
        IllegalStateException cause = new IllegalStateException("database unavailable");

        RetryTaskPersistenceException failure =
                new RetryTaskPersistenceException(11L, "markRetryTaskTerminal", cause);

        assertTrue(failure instanceof RetryException);
        assertEquals("retry task persistence failed, taskId: 11, operation: markRetryTaskTerminal",
                failure.getMessage());
        assertEquals(11L, failure.getTaskId());
        assertSame(cause, failure.getCause());
    }

    @Test
    void scheduleExceptionCarriesMessageAndCause() {
        IllegalStateException cause = new IllegalStateException("bad schedule");

        assertEquals("invalid retry schedule",
                new RetryScheduleException("invalid retry schedule").getMessage());
        assertEquals("invalid retry schedule",
                new RetryScheduleException("invalid retry schedule", cause).getMessage());
        assertSame(cause, new RetryScheduleException("invalid retry schedule", cause).getCause());
    }
}
