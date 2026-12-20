package com.smart.retry.web.service;

import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.utils.ActiveDedupKeys;
import com.smart.retry.web.dao.RetryShardingDao;
import com.smart.retry.web.dao.RetryTaskDao;
import com.smart.retry.web.dto.task.TaskQueryRequest;
import com.smart.retry.web.dto.task.TaskUpdateRequest;
import com.smart.retry.web.dto.task.TaskCreateRequest;
import com.smart.retry.web.entity.RetryShardingDO;
import com.smart.retry.web.entity.RetryTaskDO;
import com.smart.retry.web.entity.query.RetryTaskQuery;
import com.smart.retry.web.exception.BusinessException;
import com.smart.retry.web.dto.PageResult;
import com.smart.retry.web.dto.task.TaskVO;
import com.smart.retry.web.dto.task.ShardingOptionVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;

import java.sql.SQLException;
import java.util.Date;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskServiceTest {

    private final RetryTaskDao taskDao = mock(RetryTaskDao.class);
    private final RetryShardingDao shardingDao = mock(RetryShardingDao.class);
    private final TaskService service = new TaskService(taskDao, shardingDao);

    @BeforeEach
    void validShardingByDefault() {
        RetryShardingDO sharding = new RetryShardingDO();
        sharding.setInstanceId("127.0.0.1:8080");
        when(shardingDao.selectById(1L)).thenReturn(sharding);
    }

    @Test
    void createRejectsMissingShardingBeforeInsert() {
        when(shardingDao.selectById(1L)).thenReturn(null);

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.createTask(createRequest()));

        assertEquals(409, failure.getCode());
        verify(taskDao, never()).insert(any());
    }

    @Test
    void updateWhenAtomicGuardRejectsThrowsConflict() {
        RetryTaskDO task = task(RetryTaskStatus.FAIL.getCode(), 2);
        when(taskDao.selectById(1L)).thenReturn(task);
        when(taskDao.updateIfUnchanged(any(), anyInt(), anyInt())).thenReturn(0);

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateTask(request(RetryTaskStatus.WAITING.getCode(), 2)));

        assertEquals(409, failure.getCode());
    }

    @Test
    void updateRejectsMissingTaskBeforeGuard() {
        when(taskDao.selectById(1L)).thenReturn(null);

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateTask(request(RetryTaskStatus.FAIL.getCode(), 2)));

        assertEquals(404, failure.getCode());
        verify(taskDao, never()).updateIfUnchanged(any(), anyInt(), anyInt());
    }

    @Test
    void updateRejectsRunningTask() {
        when(taskDao.selectById(1L)).thenReturn(task(RetryTaskStatus.RUNNING.getCode(), 2));

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateTask(request(RetryTaskStatus.FAIL.getCode(), 2)));

        assertEquals(409, failure.getCode());
        verify(taskDao, never()).updateIfUnchanged(any(), anyInt(), anyInt());
    }

    @Test
    void updatePassesProvidedNextPlanTime() {
        RetryTaskDO persisted = task(RetryTaskStatus.FAIL.getCode(), 2);
        Date nextPlanTime = new Date(123456789L);
        when(taskDao.selectById(1L)).thenReturn(persisted);
        when(taskDao.updateIfUnchanged(any(), anyInt(), anyInt())).thenReturn(1);

        TaskUpdateRequest request = request(RetryTaskStatus.FAIL.getCode(), 2);
        request.setNextPlanTime(nextPlanTime);
        service.updateTask(request);

        ArgumentCaptor<RetryTaskDO> captor = ArgumentCaptor.forClass(RetryTaskDO.class);
        verify(taskDao).updateIfUnchanged(captor.capture(), anyInt(), anyInt());
        assertEquals(nextPlanTime, captor.getValue().getNextPlanTime());
    }

    @Test
    void updateInitializesOriginRetryNumWhenMissing() {
        RetryTaskDO persisted = task(RetryTaskStatus.SUCCESS.getCode(), 2);
        persisted.setOriginRetryNum(null);
        when(taskDao.selectById(1L)).thenReturn(persisted);
        when(taskDao.updateIfUnchanged(any(), anyInt(), anyInt())).thenReturn(1);

        service.updateTask(request(RetryTaskStatus.WAITING.getCode(), 5));

        ArgumentCaptor<RetryTaskDO> captor = ArgumentCaptor.forClass(RetryTaskDO.class);
        verify(taskDao).updateIfUnchanged(captor.capture(), anyInt(), anyInt());
        assertEquals(5, captor.getValue().getRetryNum());
        assertEquals(5, captor.getValue().getOriginRetryNum());
    }

    @Test
    void updateRejectsOverflowingAdjustedOriginRetryNum() {
        RetryTaskDO persisted = task(RetryTaskStatus.FAIL.getCode(), 0);
        persisted.setOriginRetryNum(Integer.MAX_VALUE);
        when(taskDao.selectById(1L)).thenReturn(persisted);

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateTask(request(RetryTaskStatus.WAITING.getCode(), 100)));

        assertEquals(400, failure.getCode());
        verify(taskDao, never()).updateIfUnchanged(any(), anyInt(), anyInt());
    }

    @Test
    void updateValidatesJsonBeforeSavingParam() {
        when(taskDao.selectById(1L)).thenReturn(task(RetryTaskStatus.FAIL.getCode(), 2));
        TaskUpdateRequest request = request(RetryTaskStatus.FAIL.getCode(), 2);
        request.setParam("{invalid");

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateTask(request));

        assertEquals(400, failure.getCode());
        assertTrue(failure.getMessage().contains("参数不是有效的JSON格式"));
        verify(taskDao, never()).updateIfUnchanged(any(), anyInt(), anyInt());
    }

    @Test
    void updateRejectsRunningStatusInput() {
        when(taskDao.selectById(1L)).thenReturn(task(RetryTaskStatus.FAIL.getCode(), 2));

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateTask(request(RetryTaskStatus.RUNNING.getCode(), 2)));

        assertEquals(400, failure.getCode());
        verify(taskDao, never()).updateIfUnchanged(any(), anyInt(), anyInt());
    }

    @Test
    void updateRejectsUnsupportedStatusInput() {
        when(taskDao.selectById(1L)).thenReturn(task(RetryTaskStatus.FAIL.getCode(), 2));

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateTask(request(99, 2)));

        assertEquals(400, failure.getCode());
        assertTrue(failure.getMessage().contains("不支持的任务状态: 99"));
        verify(taskDao, never()).updateIfUnchanged(any(), anyInt(), anyInt());
    }

    @Test
    void updatePassesReadSnapshotAsOptimisticGuard() {
        RetryTaskDO task = task(RetryTaskStatus.FAIL.getCode(), 2);
        when(taskDao.selectById(1L)).thenReturn(task);
        when(taskDao.updateIfUnchanged(any(), anyInt(), anyInt())).thenReturn(1);

        service.updateTask(request(RetryTaskStatus.WAITING.getCode(), 4));

        ArgumentCaptor<RetryTaskDO> captor = ArgumentCaptor.forClass(RetryTaskDO.class);
        verify(taskDao).updateIfUnchanged(captor.capture(),
                org.mockito.ArgumentMatchers.eq(RetryTaskStatus.FAIL.getCode()),
                org.mockito.ArgumentMatchers.eq(2));
        assertEquals(RetryTaskStatus.WAITING.getCode(), captor.getValue().getStatus());
        assertEquals(4, captor.getValue().getRetryNum());
    }

    @Test
    void exhaustedTaskCannotBeResetToWaiting() {
        when(taskDao.selectById(1L)).thenReturn(task(RetryTaskStatus.FAIL.getCode(), 0));

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateTask(request(RetryTaskStatus.WAITING.getCode(), 0)));

        assertEquals(400, failure.getCode());
        verify(taskDao, never()).update(any());
    }

    @Test
    void waitingTaskCannotBeExhaustedWithoutStatusChange() {
        when(taskDao.selectById(1L)).thenReturn(task(RetryTaskStatus.WAITING.getCode(), 2));
        TaskUpdateRequest request = new TaskUpdateRequest();
        request.setId(1L);
        request.setRetryNum(0);

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateTask(request));

        assertEquals(400, failure.getCode());
        verify(taskDao, never()).update(any());
    }

    @Test
    void waitingTaskCanBecomeTerminalWithZeroRetries() {
        when(taskDao.selectById(1L)).thenReturn(task(RetryTaskStatus.WAITING.getCode(), 2));
        when(taskDao.updateIfUnchanged(any(), anyInt(), anyInt())).thenReturn(1);

        service.updateTask(request(RetryTaskStatus.FAIL.getCode(), 0));

        verify(taskDao).updateIfUnchanged(any(), anyInt(), anyInt());
    }

    @Test
    void retryCountAdjustmentPreservesConsumedAttempts() {
        RetryTaskDO task = task(RetryTaskStatus.WAITING.getCode(), 8);
        task.setOriginRetryNum(10);
        when(taskDao.selectById(1L)).thenReturn(task);
        when(taskDao.updateIfUnchanged(any(), anyInt(), anyInt())).thenReturn(1);

        service.updateTask(request(RetryTaskStatus.WAITING.getCode(), 12));
        ArgumentCaptor<RetryTaskDO> captor = ArgumentCaptor.forClass(RetryTaskDO.class);
        verify(taskDao, times(1)).updateIfUnchanged(captor.capture(), anyInt(), anyInt());
        assertEquals(12, captor.getValue().getRetryNum());
        assertEquals(14, captor.getValue().getOriginRetryNum());

        task.setRetryNum(12);
        task.setOriginRetryNum(14);
        service.updateTask(request(RetryTaskStatus.WAITING.getCode(), 4));
        verify(taskDao, times(2)).updateIfUnchanged(captor.capture(), anyInt(), anyInt());
        assertEquals(4, captor.getValue().getRetryNum());
        assertEquals(6, captor.getValue().getOriginRetryNum());
    }

    @Test
    void waitingTaskCanKeepWaitingStatusWhileEditingRetryCount() {
        RetryTaskDO task = task(RetryTaskStatus.WAITING.getCode(), 2);
        task.setOriginRetryNum(2);
        when(taskDao.selectById(1L)).thenReturn(task);
        when(taskDao.updateIfUnchanged(any(), anyInt(), anyInt())).thenReturn(1);

        service.updateTask(request(RetryTaskStatus.WAITING.getCode(), 3));

        ArgumentCaptor<RetryTaskDO> captor = ArgumentCaptor.forClass(RetryTaskDO.class);
        verify(taskDao).updateIfUnchanged(captor.capture(), anyInt(), anyInt());
        assertEquals(RetryTaskStatus.WAITING.getCode(), captor.getValue().getStatus());
        assertEquals(3, captor.getValue().getRetryNum());
        assertEquals(3, captor.getValue().getOriginRetryNum());
    }

    @Test
    void deleteWhenAtomicGuardRejectsThrowsConflict() {
        when(taskDao.selectById(1L)).thenReturn(task(RetryTaskStatus.FAIL.getCode(), 0));
        when(taskDao.deleteById(1L)).thenReturn(0);

        BusinessException failure = assertThrows(BusinessException.class, () -> service.deleteTask(1L));

        assertEquals(409, failure.getCode());
    }

    /**
     * 任一条处于 RUNNING 就必须整批拒绝，且错误信息带上具体 id。
     *
     * <p>本条曾被写成「假覆盖」：只 stub 了 batchDeleteByIds 返回 1，
     * selectById 未 stub（返回 null），于是逐条循环全部跳过，实际走的是
     * 「deleted != ids.size()」兜底路径 —— 与它在方法名里声称的
     * 「RUNNING 拒绝」不是同一件事。把产品里的 RUNNING 前置检查整段删掉，
     * 旧写法不会报红（2026-12-18 实测）。所以这里必须显式 stub selectById。
     */
    @Test
    void batchDeleteWhenAnyTaskIsRunningRejectsWholeBatch() {
        when(taskDao.selectById(1L)).thenReturn(task(RetryTaskStatus.WAITING.getCode(), 1));
        RetryTaskDO running = task(RetryTaskStatus.RUNNING.getCode(), 1);
        running.setId(2L);
        when(taskDao.selectByIds(Arrays.asList(1L, 2L))).thenReturn(Arrays.asList(task2(1L), running));
        when(taskDao.batchDeleteByIds(any())).thenReturn(2);

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.batchDeleteTasks(Arrays.asList(1L, 2L)));

        assertEquals(409, failure.getCode());
        assertTrue(failure.getMessage().contains("2"),
                () -> "错误信息必须指出具体哪个任务在执行中，不能只给笼统的批量失败");
        verify(taskDao, never()).batchDeleteByIds(any());
    }

    /**
     * RUNNING 检查必须按调用方给的 id 顺序走，报的是第一个撞见的那个 id。
     *
     * <p>只守「有没有抛 409」的话，实现改成按 map 迭代顺序、或干脆报最后一个 id
     * 都不会被发现；而错误信息是运维唯一能用来定位任务的线索。
     */
    @Test
    void batchDeleteRunningCheckReportsFirstRunningIdInRequestOrder() {
        RetryTaskDO firstRunning = task(RetryTaskStatus.RUNNING.getCode(), 1);
        firstRunning.setId(2L);
        RetryTaskDO secondRunning = task(RetryTaskStatus.RUNNING.getCode(), 1);
        secondRunning.setId(3L);
        when(taskDao.selectByIds(Arrays.asList(1L, 2L, 3L)))
                .thenReturn(Arrays.asList(task2(1L), firstRunning, secondRunning));

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.batchDeleteTasks(Arrays.asList(1L, 2L, 3L)));

        assertTrue(failure.getMessage().contains("2"),
                () -> "必须报请求顺序里第一个 RUNNING 的 id，而不是最后一个");
        assertFalse(failure.getMessage().contains("3"),
                () -> "不得把后续的 RUNNING id 一并报出来，掩盖真正第一个撞见的那条");
    }

    /**
     * 上限命中必须抛 400，且一次查询都不能发。
     *
     * <p>上限不只是防御：批量删除的下一步是逐条 {@code selectById} 再
     * {@code IN <foreach>}。不设上限时十万个 id 会先打出十万条查询，
     * 再展开成同等数量的占位符撞 MySQL parser/packet 限制。
     */
    @Test
    void batchDeleteOverLimitFailsBeforeAnyQuery() {
        List<Long> ids = new java.util.ArrayList<>();
        for (long i = 1L; i <= 1001L; i++) {
            ids.add(i);
        }

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.batchDeleteTasks(ids));

        assertEquals(400, failure.getCode());
        verify(taskDao, never()).selectById(anyLong());
        verify(taskDao, never()).batchDeleteByIds(any());
    }

    /**
     * 恰好等于上限必须放行 —— 上限写成 {@code >=} 会白白少删一条，
     * 而调用方无法从 400 里看出原因。
     */
    @Test
    void batchDeleteAtLimitStillProceeds() {
        List<Long> ids = new java.util.ArrayList<>();
        for (long i = 1L; i <= 1000L; i++) {
            ids.add(i);
        }
        // 1000 条全都不在库里：与"逐个 selectById 返回 null"等价，全靠
        // deleted == ids.size() 兜底通过 —— 这条路径本来就允许 id 不存在。
        when(taskDao.selectByIds(anyList())).thenReturn(Collections.emptyList());
        when(taskDao.batchDeleteByIds(any())).thenReturn(1000);

        service.batchDeleteTasks(ids);

        verify(taskDao, times(1)).selectByIds(ids);
        verify(taskDao, never()).selectById(anyLong());
        verify(taskDao).batchDeleteByIds(ids);
    }

    @Test
    void duplicateBatchIdsAreRejectedBeforeDelete() {
        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.batchDeleteTasks(Arrays.asList(1L, 1L)));

        assertEquals(400, failure.getCode());
        verify(taskDao, never()).batchDeleteByIds(any());
    }

    @Test
    void createPersistsOptionalUniqueKey() {
        when(taskDao.insert(any())).thenAnswer(invocation -> {
            RetryTaskDO task = invocation.getArgument(0);
            task.setId(8L);
            assertEquals(" business-1 ", task.getUniqueKey());
            return 1L;
        });

        assertEquals(8L, service.createTask(createRequest()));
    }

    @Test
    void createReusesExactBusinessKeyAndDoesNotRequireRequestedSharding() {
        TaskCreateRequest request = createRequest();
        RetryTaskDO persisted = task(RetryTaskStatus.RUNNING.getCode(), 1);
        persisted.setId(41L);
        persisted.setShardingKey(7L);
        when(taskDao.selectByQuery(any())).thenReturn(Collections.singletonList(persisted));

        assertEquals(41L, service.createTask(request));

        ArgumentCaptor<RetryTaskQuery> queryCaptor = ArgumentCaptor.forClass(RetryTaskQuery.class);
        verify(taskDao).selectByQuery(queryCaptor.capture());
        assertEquals("orders", queryCaptor.getValue().getTaskCode());
        assertEquals(" business-1 ", queryCaptor.getValue().getUniqueKey());
        assertArrayEquals(ActiveDedupKeys.encode(ActiveDedupKeys.of("orders", " business-1 ")), queryCaptor.getValue().getActiveDedupKey());
        verify(shardingDao, never()).selectById(anyLong());
        verify(taskDao, never()).insert(any());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "\t"})
    void createTreatsBlankUniqueKeyAsOptional(String uniqueKey) {
        TaskCreateRequest request = createRequest();
        request.setUniqueKey(uniqueKey);
        when(taskDao.insert(any())).thenAnswer(invocation -> {
            RetryTaskDO task = invocation.getArgument(0);
            task.setId(9L);
            assertNull(task.getUniqueKey());
            return 1L;
        });

        assertEquals(9L, service.createTask(request));
        verify(taskDao, never()).selectByQuery(any());
    }

    @Test
    void createMapsActiveDedupConstraintConflictTo409() {
        DuplicateKeyException duplicate = activeDedupConflict();
        when(taskDao.insert(any())).thenThrow(duplicate);

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.createTask(createRequest()));

        assertEquals(409, failure.getCode());
        assertSame(duplicate, failure.getCause());
    }

    @Test
    void createDoesNotMisclassifyOtherUniqueConstraint() {
        DuplicateKeyException duplicate = new DuplicateKeyException("duplicate primary",
                new SQLException("Duplicate entry '1' for key 'PRIMARY'", "23000", 1062));
        when(taskDao.insert(any())).thenThrow(duplicate);

        DuplicateKeyException failure = assertThrows(DuplicateKeyException.class,
                () -> service.createTask(createRequest()));

        assertSame(duplicate, failure);
    }

    @Test
    void updateMapsActiveDedupConstraintConflictTo409() {
        DuplicateKeyException duplicate = activeDedupConflict();
        when(taskDao.selectById(1L)).thenReturn(task(RetryTaskStatus.FAIL.getCode(), 2));
        when(taskDao.updateIfUnchanged(any(), anyInt(), anyInt())).thenThrow(duplicate);

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateTask(request(RetryTaskStatus.WAITING.getCode(), 2)));

        assertEquals(409, failure.getCode());
        assertSame(duplicate, failure.getCause());
    }

    /**
     * 三库的唯一约束冲突码不同：MySQL errno 1062、PostgreSQL SQLSTATE 23505、Oracle ORA-00001(errno 1)。
     * 只要漏掉一个库，该库上的活动键冲突就会退化成 500 而不是 409 业务冲突。
     */
    @ParameterizedTest
    @MethodSource("activeDedupConflictSqlStates")
    void updateMapsEveryDialectActiveDedupConflictTo409(String sqlState, int errorCode) {
        DuplicateKeyException duplicate = new DuplicateKeyException("duplicate active task",
                new SQLException("active_dedup_key violates uk_retry_task_active_dedup", sqlState, errorCode));
        when(taskDao.selectById(1L)).thenReturn(task(RetryTaskStatus.FAIL.getCode(), 2));
        when(taskDao.updateIfUnchanged(any(), anyInt(), anyInt())).thenThrow(duplicate);

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateTask(request(RetryTaskStatus.WAITING.getCode(), 2)));

        assertEquals(409, failure.getCode());
        assertSame(duplicate, failure.getCause());
    }

    private static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> activeDedupConflictSqlStates() {
        return java.util.stream.Stream.of(
                org.junit.jupiter.params.provider.Arguments.of("23000", 1062),
                org.junit.jupiter.params.provider.Arguments.of("23505", 0),
                org.junit.jupiter.params.provider.Arguments.of("23000", 1));
    }

    @Test
    void updateDoesNotMisclassifyOtherUniqueConstraint() {
        DuplicateKeyException duplicate = new DuplicateKeyException("duplicate primary",
                new SQLException("Duplicate entry '1' for key 'PRIMARY'", "23000", 1062));
        when(taskDao.selectById(1L)).thenReturn(task(RetryTaskStatus.FAIL.getCode(), 2));
        when(taskDao.updateIfUnchanged(any(), anyInt(), anyInt())).thenThrow(duplicate);

        DuplicateKeyException failure = assertThrows(DuplicateKeyException.class,
                () -> service.updateTask(request(RetryTaskStatus.WAITING.getCode(), 2)));

        assertSame(duplicate, failure);
    }

    @Test
    void createRejectsNonPositiveDelay() {
        TaskCreateRequest request = createRequest();
        request.setDelaySecond(0);

        BusinessException failure = assertThrows(BusinessException.class, () -> service.createTask(request));

        assertEquals(400, failure.getCode());
        verify(taskDao, never()).insert(any());
    }

    @Test
    void createRejectsExplicitNullTimingParameters() {
        TaskCreateRequest request = createRequest();
        request.setDelaySecond(null);

        BusinessException failure = assertThrows(BusinessException.class, () -> service.createTask(request));

        assertEquals(400, failure.getCode());
        verify(taskDao, never()).insert(any());
    }

    @Test
    void createRejectsInvalidJson() {
        TaskCreateRequest request = createRequest();
        request.setParam("{invalid");

        BusinessException failure = assertThrows(BusinessException.class, () -> service.createTask(request));

        assertEquals(400, failure.getCode());
        assertTrue(failure.getMessage().contains("参数不是有效的JSON格式"));
        verify(taskDao, never()).insert(any());
    }

    @Test
    void createRejectsMissingTaskCode() {
        TaskCreateRequest request = createRequest();
        request.setTaskCode(" ");

        BusinessException failure = assertThrows(BusinessException.class, () -> service.createTask(request));

        assertEquals(400, failure.getCode());
        assertTrue(failure.getMessage().contains("taskCode长度必须为1到128个字符"));
        verify(taskDao, never()).insert(any());
    }

    @Test
    void createRejectsInvalidRetryNum() {
        TaskCreateRequest request = createRequest();
        request.setRetryNum(0);

        BusinessException failure = assertThrows(BusinessException.class, () -> service.createTask(request));

        assertEquals(400, failure.getCode());
        assertTrue(failure.getMessage().contains("重试次数必须在1到100之间"));
        verify(taskDao, never()).insert(any());
    }

    @Test
    void createRejectsNonPositiveInterval() {
        TaskCreateRequest request = createRequest();
        request.setIntervalSecond(0);

        BusinessException failure = assertThrows(BusinessException.class, () -> service.createTask(request));

        assertEquals(400, failure.getCode());
        assertTrue(failure.getMessage().contains("执行间隔必须大于0"));
        verify(taskDao, never()).insert(any());
    }

    @Test
    void createRejectsUnsupportedStrategy() {
        TaskCreateRequest request = createRequest();
        request.setNextPlanTimeStrategy(0);

        BusinessException failure = assertThrows(BusinessException.class, () -> service.createTask(request));

        assertEquals(400, failure.getCode());
        assertTrue(failure.getMessage().contains("不支持的执行策略"));
        verify(taskDao, never()).insert(any());
    }

    @Test
    void createRejectsBlankShardingInstance() {
        RetryShardingDO sharding = new RetryShardingDO();
        sharding.setInstanceId(" ");
        when(shardingDao.selectById(1L)).thenReturn(sharding);

        BusinessException failure = assertThrows(BusinessException.class, () -> service.createTask(createRequest()));

        assertEquals(409, failure.getCode());
        assertTrue(failure.getMessage().contains("执行实例不存在或已失效"));
        verify(taskDao, never()).insert(any());
    }

    @Test
    void queryPassesCreatorAndLoadsShardingsInOneBatch() {
        RetryTaskDO first = task(RetryTaskStatus.WAITING.getCode(), 2);
        first.setShardingKey(1L);
        RetryTaskDO second = task(RetryTaskStatus.WAITING.getCode(), 2);
        second.setShardingKey(2L);
        when(taskDao.countByQuery(any())).thenReturn(2);
        when(taskDao.selectByQuery(any())).thenReturn(Arrays.asList(first, second));

        RetryShardingDO firstSharding = new RetryShardingDO();
        firstSharding.setId(1L);
        firstSharding.setInstanceId("127.0.0.1:8080");
        RetryShardingDO secondSharding = new RetryShardingDO();
        secondSharding.setId(2L);
        secondSharding.setInstanceId("127.0.0.1:8081");
        when(shardingDao.selectByIds(anyList())).thenReturn(Arrays.asList(firstSharding, secondSharding));

        TaskQueryRequest request = new TaskQueryRequest();
        request.setCreator("custom");
        service.queryTasks(request);

        ArgumentCaptor<RetryTaskQuery> queryCaptor = ArgumentCaptor.forClass(RetryTaskQuery.class);
        verify(taskDao).countByQuery(queryCaptor.capture());
        assertEquals("custom", queryCaptor.getValue().getCreator());
        verify(shardingDao).selectByIds(eq(Arrays.asList(1L, 2L)));
        verify(shardingDao, never()).selectById(anyLong());
    }

    @Test
    void shardingOptionsUseDedicatedUnlimitedQuery() {
        RetryShardingDO first = new RetryShardingDO();
        first.setId(1L);
        first.setInstanceId("127.0.0.1:8080");
        RetryShardingDO second = new RetryShardingDO();
        second.setId(2L);
        second.setInstanceId("127.0.0.1:8081");
        when(shardingDao.selectShardingOptions()).thenReturn(Arrays.asList(first, second));

        List<?> options = service.getShardingOptions();

        assertEquals(2, options.size());
        verify(shardingDao).selectShardingOptions();
        verify(shardingDao, never()).selectAllWithPage(anyInt(), anyInt(), any(), any());
    }

    /**
     * deleteTask 的 404 分支与 RUNNING 分支此前零覆盖。
     *
     * <p>类里唯一一条 deleteTask 用例（deleteWhenAtomicGuardRejectsThrowsConflict）
     * 走的是 deleteById 返回 0 的兜底路径 —— selectById 返回的是 FAIL 任务，
     * 404 与 RUNNING 两条前置检查从未被命中。它们各自单独守一条。
     */
    @Test
    void deleteRejectsMissingTask() {
        when(taskDao.selectById(1L)).thenReturn(null);

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.deleteTask(1L));

        assertEquals(404, failure.getCode());
        verify(taskDao, never()).deleteById(anyLong());
    }

    @Test
    void deleteRejectsRunningTask() {
        when(taskDao.selectById(1L)).thenReturn(task(RetryTaskStatus.RUNNING.getCode(), 1));

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.deleteTask(1L));

        assertEquals(409, failure.getCode());
        verify(taskDao, never()).deleteById(anyLong());
    }

    @Test
    void deleteInvokesAtomicDeleteWhenTaskCanBeRemoved() {
        when(taskDao.selectById(1L)).thenReturn(task(RetryTaskStatus.FAIL.getCode(), 1));
        when(taskDao.deleteById(1L)).thenReturn(1);

        service.deleteTask(1L);

        verify(taskDao).deleteById(1L);
    }

    @Test
    void batchDeleteAcceptsNullOrEmptyListWithoutDaoCall() {
        service.batchDeleteTasks(null);
        service.batchDeleteTasks(Collections.emptyList());

        verify(taskDao, never()).selectByIds(anyList());
        verify(taskDao, never()).batchDeleteByIds(any());
    }

    @Test
    void batchDeleteRejectsNullIdBeforeDaoCall() {
        List<Long> ids = Arrays.asList(1L, null);

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.batchDeleteTasks(ids));

        assertEquals(400, failure.getCode());
        verify(taskDao, never()).selectByIds(anyList());
        verify(taskDao, never()).batchDeleteByIds(any());
    }

    /**
     * queryTasks 的 total==0 短路：空结果不得再打 selectByQuery。
     *
     * <p>与 {@link #queryPassesCreatorAndLoadsShardingsInOneBatch()} 互补 ——
     * 那条只覆盖了 total>0 的路径，短路本身此前没有守卫。
     */
    @Test
    void querySkipsSelectWhenCountIsZero() {
        when(taskDao.countByQuery(any())).thenReturn(0);

        PageResult<TaskVO> result = service.queryTasks(new TaskQueryRequest());

        verify(taskDao).countByQuery(any());
        verify(taskDao, never()).selectByQuery(any());
        assertTrue(result.getList().isEmpty());
        assertEquals(0L, result.getTotal());
    }

    /**
     * shardingInfo 的降级契约：分片查不到或 instanceId 为空时退回 shardingKey。
     *
     * <p>分片被删、或历史行 instanceId 为空时前端仍要能显示来源，
     * 这一支此前零覆盖。格式是 {@code instanceId(shardingId)}。
     */
    @Test
    void queryFallsBackToShardingKeyWhenShardingIsMissing() {
        RetryTaskDO task = task(RetryTaskStatus.WAITING.getCode(), 2);
        task.setShardingKey(3L);
        when(taskDao.countByQuery(any())).thenReturn(1);
        when(taskDao.selectByQuery(any())).thenReturn(Collections.singletonList(task));
        when(shardingDao.selectByIds(anyList())).thenReturn(Collections.emptyList());

        PageResult<TaskVO> result = service.queryTasks(new TaskQueryRequest());

        assertEquals("3", result.getList().get(0).getShardingInfo(),
                () -> "分片缺失时必须退回 shardingKey，前端要能显示来源");
    }

    /**
     * shardingInfo 的正常格式：instanceId(shardingId)。
     *
     * <p>与 {@link #queryFallsBackToShardingKeyWhenShardingIsMissing()} 一对，
     * 分别守两个分支 —— 只有一条的话，另一支改坏了不会被发现。
     */
    @Test
    void queryFormatsShardingInfoFromInstanceId() {
        RetryTaskDO task = task(RetryTaskStatus.WAITING.getCode(), 2);
        task.setShardingKey(1L);
        when(taskDao.countByQuery(any())).thenReturn(1);
        when(taskDao.selectByQuery(any())).thenReturn(Collections.singletonList(task));
        RetryShardingDO sharding = new RetryShardingDO();
        sharding.setId(1L);
        sharding.setInstanceId("127.0.0.1:8080");
        when(shardingDao.selectByIds(anyList())).thenReturn(Collections.singletonList(sharding));

        PageResult<TaskVO> result = service.queryTasks(new TaskQueryRequest());

        assertEquals("127.0.0.1:8080(1)", result.getList().get(0).getShardingInfo());
    }

    /**
     * 分片存在但 instanceId 为空时同样退回 shardingKey。
     *
     * <p>这一支是反向变异逼出来的：只写「分片缺失」与「格式正确」两条时，
     * 把产品里的 {@code sharding.getInstanceId() != null} 判断删掉，
     * 两条用例都不报红 —— 因为谁都没有构造 instanceId 为 null 的分片行。
     * 「有分片但 instanceId 为空」在真实数据里存在（DDL DEFAULT NULL），
     * 删掉那个判断会让前端显示 {@code null(1)}。
     */
    @Test
    void queryFallsBackToShardingKeyWhenInstanceIdIsNull() {
        RetryTaskDO task = task(RetryTaskStatus.WAITING.getCode(), 2);
        task.setShardingKey(1L);
        when(taskDao.countByQuery(any())).thenReturn(1);
        when(taskDao.selectByQuery(any())).thenReturn(Collections.singletonList(task));
        RetryShardingDO sharding = new RetryShardingDO();
        sharding.setId(1L);
        sharding.setInstanceId(null);
        when(shardingDao.selectByIds(anyList())).thenReturn(Collections.singletonList(sharding));

        PageResult<TaskVO> result = service.queryTasks(new TaskQueryRequest());

        assertEquals("1", result.getList().get(0).getShardingInfo(),
                () -> "instanceId 为空时不得渲染成 null(x)，必须退回 shardingKey");
    }

    @Test
    void queryMapsRequestFieldsAndDeduplicatesShardingKeys() {
        RetryTaskDO persisted = task(RetryTaskStatus.WAITING.getCode(), 2);
        persisted.setShardingKey(7L);
        when(taskDao.countByQuery(any())).thenReturn(1);
        when(taskDao.selectByQuery(any())).thenReturn(Collections.singletonList(persisted));
        when(shardingDao.selectByIds(anyList())).thenReturn(Collections.emptyList());

        TaskQueryRequest request = new TaskQueryRequest();
        request.setId(11L);
        request.setTaskCode("orders");
        request.setTaskDesc("order retry");
        request.setStatus(RetryTaskStatus.WAITING.getCode());
        request.setShardingKey(7L);
        request.setCreator("custom");
        Date createdStart = new Date(1L);
        Date createdEnd = new Date(2L);
        request.setGmtCreateStart(createdStart);
        request.setGmtCreateEnd(createdEnd);
        request.setPageNum(2);
        request.setPageSize(10);

        PageResult<TaskVO> result = service.queryTasks(request);

        ArgumentCaptor<RetryTaskQuery> captor = ArgumentCaptor.forClass(RetryTaskQuery.class);
        verify(taskDao).countByQuery(captor.capture());
        RetryTaskQuery query = captor.getValue();
        assertEquals(10, query.getOffset());
        assertEquals(10, query.getLimit());
        assertEquals(11L, query.getId());
        assertEquals("orders", query.getTaskCode());
        assertEquals("order retry", query.getTaskDesc());
        assertEquals(RetryTaskStatus.WAITING.getCode(), query.getStatus());
        assertEquals("custom", query.getCreator());
        assertEquals(Collections.singletonList(7L), query.getShardingKeyList());
        assertEquals(createdStart, query.getMinGmtCreate());
        assertEquals(createdEnd, query.getMaxGmtCreate());
        assertEquals(2, result.getPageNum());
        assertEquals(10, result.getPageSize());
        assertEquals("7", result.getList().get(0).getShardingInfo());
    }

    /**
     * 与 {@link #task(int, int)} 相同，但 id 可取任意值 —— 批量查询的
     * fixture 需要多个不同 id 的行。
     */
    private RetryTaskDO task2(long id) {
        RetryTaskDO t = task(RetryTaskStatus.WAITING.getCode(), 1);
        t.setId(id);
        return t;
    }

    private DuplicateKeyException activeDedupConflict() {
        return new DuplicateKeyException("duplicate active task",
                new SQLException("Duplicate entry 'orders:business-1' for key 'uk_retry_task_active_dedup'",
                        "23000", 1062));
    }

    private RetryTaskDO task(int status, int retryNum) {
        RetryTaskDO task = new RetryTaskDO();
        task.setId(1L);
        task.setTaskCode("orders");
        task.setUniqueKey("business-1");
        task.setStatus(status);
        task.setRetryNum(retryNum);
        task.setOriginRetryNum(retryNum);
        return task;
    }

    private TaskUpdateRequest request(int status, int retryNum) {
        TaskUpdateRequest request = new TaskUpdateRequest();
        request.setId(1L);
        request.setStatus(status);
        request.setRetryNum(retryNum);
        return request;
    }

    private TaskCreateRequest createRequest() {
        TaskCreateRequest request = new TaskCreateRequest();
        request.setTaskCode("orders");
        request.setTaskDesc("order retry");
        request.setUniqueKey(" business-1 ");
        request.setRetryNum(2);
        request.setDelaySecond(1);
        request.setIntervalSecond(10);
        request.setNextPlanTimeStrategy(1);
        request.setShardingKey(1L);
        request.setParam("{}");
        return request;
    }
}
