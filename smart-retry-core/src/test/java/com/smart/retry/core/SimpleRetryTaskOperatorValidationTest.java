package com.smart.retry.core;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.exception.RetryException;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.model.RetryTaskBuilder;
import com.smart.retry.common.serializer.SmartSerializer;
import com.smart.retry.core.config.SmartExecutorConfigure;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SimpleRetryTaskOperatorValidationTest {

    private RecordingRetryTaskAccess access;
    private SimpleRetryTaskOperator<String> operator;

    @BeforeEach
    void setUp() {
        access = new RecordingRetryTaskAccess();
        RetryConfiguration configuration = new TestRetryConfiguration(access);
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));
        RetryTaskCache.clear();
        operator = new SimpleRetryTaskOperator<>(configuration, new SmartExecutorConfigure());
    }

    @AfterEach
    void tearDown() {
        RetryTaskCache.clear();
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
    }

    @ParameterizedTest
    @MethodSource("invalidBuilders")
    void createTask_rejectsInvalidFieldsBeforePersistence(String description, RetryTaskBuilder<String> builder,
                                                          String expectedMessage) {
        RetryException failure = assertThrows(RetryException.class, () -> operator.createTask(builder));

        assertEquals(expectedMessage, failure.getMessage(), description);
        assertEquals(0, access.saveCount);
        assertEquals(0, access.identifierCount);
    }

    @Test
    void createTask_normalizesTaskFieldsAndIdentifiesAfterValidation() {
        access.resultId = 73L;

        long taskId = operator.createTask(validBuilder());

        assertEquals(73L, taskId);
        assertEquals("operator-validation", access.savedTask.getTaskCode());
        assertEquals("\"payload\"", access.savedTask.getParameters());
        assertEquals(1, access.savedTask.getRetryNum());
        assertEquals(1, access.savedTask.getOriginRetryNum());
        assertEquals(1, access.savedTask.getNextPlanTimeStrategy());
        assertEquals(1, access.savedTask.getIntervalSecond());
        assertEquals(0L, access.savedTask.getShardingKey());
        assertEquals("operator-validation:\"payload\"", access.savedTask.getUniqueKey());
        assertEquals(1, access.saveCount);
        assertEquals(1, access.identifierCount);
    }

    @Test
    void createTask_whenPersistenceReturnsInvalidId_doesNotCacheTask() {
        access.resultId = 0L;

        RetryException failure = assertThrows(RetryException.class, () -> operator.createTask(validBuilder()));

        assertEquals("retry task was not persisted, invalid taskId: 0", failure.getMessage());
        assertEquals(1, access.saveCount);
        assertEquals(1, access.identifierCount);
        assertEquals(0, RetryTaskCache.size());
    }

    @ParameterizedTest
    @MethodSource("statusesExcludingWaitingAndFail")
    void getTriggerableTask_rejectsDisallowedStatuses(int status) throws Exception {
        access.task = validTask();
        access.task.setStatus(status);

        assertNull(invokeGetTriggerableTask(11L));
    }

    @Test
    void getTriggerableTask_rejectsExhaustedRetryNum() throws Exception {
        access.task = validTask();
        access.task.setRetryNum(0);

        assertNull(invokeGetTriggerableTask(11L));
    }

    @Test
    void getTriggerableTask_allowsFailStatusAndResetsItToWaiting() throws Exception {
        access.task = validTask();
        access.task.setStatus(RetryTaskStatus.FAIL.getCode());

        RetryTask triggerableTask = invokeGetTriggerableTask(11L);

        assertSame(access.task, triggerableTask);
        assertEquals(RetryTaskStatus.WAITING.getCode(), triggerableTask.getStatus());
    }

    static Stream<Arguments> invalidBuilders() {
        return Stream.of(
                Arguments.of("空任务编码", validBuilder().withTaskCode(" "), "task code is empty"),
                Arguments.of("空重试次数", validBuilder().withRetryNum(null), "task retryNum is null"),
                Arguments.of("零重试次数", validBuilder().withRetryNum(0), "task retryNum is less than 0"),
                Arguments.of("零延迟", validBuilder().withDelaySecond(0), "task delayTime is less than 0"),
                Arguments.of("空间隔", validBuilder().withIntervalSecond(null), "task intervalSecond is null"),
                Arguments.of("零间隔", validBuilder().withIntervalSecond(0), "task intervalTime is less than 0")
        );
    }

    private static RetryTaskBuilder<String> validBuilder() {
        return RetryTaskBuilder.<String>of()
                .withTaskCode("operator-validation")
                .withParam("payload")
                .withRetryNum(1)
                .withDelaySecond(1)
                .withIntervalSecond(1);
    }

    private RetryTask invokeGetTriggerableTask(long taskId) throws Exception {
        Method method = SimpleRetryTaskOperator.class.getDeclaredMethod("getTriggerableTask", long.class);
        method.setAccessible(true);
        return (RetryTask) method.invoke(operator, taskId);
    }

    private static RetryTask validTask() {
        RetryTask task = new RetryTask();
        task.setId(11L);
        task.setTaskCode("operator-trigger-validation");
        task.setStatus(RetryTaskStatus.WAITING.getCode());
        task.setRetryNum(1);
        task.setOriginRetryNum(1);
        task.setIntervalSecond(1);
        task.setShardingKey(0L);
        task.setNextPlanTime(new Date());
        return task;
    }

    static Stream<Arguments> statusesExcludingWaitingAndFail() {
        return Stream.of(
                Arguments.of(RetryTaskStatus.RUNNING.getCode()),
                Arguments.of(RetryTaskStatus.SUCCESS.getCode())
        );
    }

    private static final class TestRetryConfiguration implements RetryConfiguration {
        private final RetryTaskAccess access;

        private TestRetryConfiguration(RetryTaskAccess access) {
            this.access = access;
        }

        @Override
        public RetryTaskAccess getRetryTaskAcess() {
            return access;
        }

        @Override
        public Identifier getIdentifier() {
            return (taskCode, parameters) -> {
                ((RecordingRetryTaskAccess) access).identifierCount++;
                return taskCode + ":" + parameters;
            };
        }

        @Override
        public SmartSerializer getSmartSerializer() {
            return null;
        }
    }

    private static final class RecordingRetryTaskAccess implements RetryTaskAccess {
        private long resultId = 1L;
        private int saveCount;
        private int identifierCount;
        private RetryTask savedTask;
        private RetryTask task;

        @Override
        public long saveRetryTask(RetryTask retryTask) {
            saveCount++;
            savedTask = retryTask;
            return resultId;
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
        public List<RetryTask> listRetryTask(java.util.Date maxNextPlanTime, int limit) {
            return Collections.emptyList();
        }

        @Override
        public RetryTask getRetryTask(long taskId) {
            return task;
        }

        @Override
        public void updateRetryTask(RetryTask retryTask) {
        }

        @Override
        public int claimRetryTask(Long id, String executor, java.util.Date nextPlanTime, Long shardingKey,
                                  Integer expectedRetryNum) {
            return 0;
        }

        @Override
        public int markRetryTaskTerminal(Long id, int status, String executor, int retryNum,
                                         java.util.Date nextPlanTime, String attribute) {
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
