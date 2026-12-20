package com.smart.retry.mybatis;

import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.utils.ActiveDedupKeys;
import com.smart.retry.common.exception.DuplicateActiveRetryTaskException;
import com.smart.retry.common.exception.RetryException;
import com.smart.retry.core.ShardingContextHolder;
import com.smart.retry.mybatis.dao.RetryTaskDao;
import com.smart.retry.mybatis.entity.RetryTaskDO;
import com.smart.retry.mybatis.entity.query.RetryTaskQuery;
import com.smart.retry.mybatis.repo.impl.RetryTaskRepoImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.SQLException;
import java.util.Collections;
import java.util.Date;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @Author smart-retry
 * @Version RetryTaskRepoImplTest.java, v 0.1 2026年12月13日 12:00 smart-retry
 * @Description: 校验任务创建幂等契约，不依赖真实数据库
 */
class RetryTaskRepoImplTest {


    /** Integer.MAX_VALUE 秒约合 68 年，早于当前时间这么久才会越过 (int) 上限。 */
    private static final Date BEFORE_EPOCH_BEYOND_INT_SECONDS =
            new Date(System.currentTimeMillis() - (Integer.MAX_VALUE + 1L) * 1000L);
    @BeforeEach
    void setUp() {
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));
    }

    @AfterEach
    void tearDown() {
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
    }

    @Test
    void saveRetryTask_whenActiveDuplicateExists_returnsExistingIdWithoutInsert() {
        RetryTaskDO existingTask = task(41L);
        existingTask.setStatus(RetryTaskStatus.RUNNING.getCode());
        existingTask.setNextPlanTime(new Date(123456L));
        AtomicInteger insertCount = new AtomicInteger();
        AtomicReference<RetryTaskQuery> capturedQuery = new AtomicReference<>();
        RetryTaskDao dao = new StubRetryTaskDao(Collections.singletonList(existingTask), insertCount) {
            @Override
            public List<RetryTaskDO> selectByQuery(RetryTaskQuery query) {
                capturedQuery.set(query);
                return super.selectByQuery(query);
            }
        };

        RetryTaskDO requestedTask = task(777L);
        requestedTask.setNextPlanTime(new Date(999L));
        long taskId = new RetryTaskRepoImpl(dao).saveRetryTask(requestedTask);

        assertEquals(41L, taskId);
        assertEquals(0, insertCount.get());
        assertEquals("task-code", capturedQuery.get().getTaskCode());
        assertEquals("unique-key", capturedQuery.get().getUniqueKey());
        assertNull(capturedQuery.get().getStatusList());
        assertEquals(41L, requestedTask.getId());
        assertEquals(RetryTaskStatus.RUNNING.getCode(), requestedTask.getStatus());
        assertEquals(existingTask.getNextPlanTime(), requestedTask.getNextPlanTime());
    }

    @Test
    void saveRetryTask_whenFailedDuplicateHasRemainingRetries_returnsExistingIdWithoutInsert() {
        RetryTaskDO existingTask = task(41L);
        existingTask.setStatus(RetryTaskStatus.FAIL.getCode());
        existingTask.setRetryNum(1);
        AtomicInteger insertCount = new AtomicInteger();
        AtomicReference<RetryTaskQuery> capturedQuery = new AtomicReference<>();
        RetryTaskDao dao = new StubRetryTaskDao(Collections.singletonList(existingTask), insertCount) {
            @Override
            public List<RetryTaskDO> selectByQuery(RetryTaskQuery query) {
                capturedQuery.set(query);
                return super.selectByQuery(query);
            }
        };

        long taskId = new RetryTaskRepoImpl(dao).saveRetryTask(task(null));

        assertEquals(41L, taskId);
        assertEquals(0, insertCount.get());
        assertArrayEquals(ActiveDedupKeys.encode(ActiveDedupKeys.of("task-code", "unique-key")), capturedQuery.get().getActiveDedupKey());
    }

    @Test
    void saveRetryTask_whenFailedDuplicateHasNoRemainingRetries_insertsNewTask() {
        RetryTaskDO existingTask = task(41L);
        existingTask.setStatus(RetryTaskStatus.FAIL.getCode());
        existingTask.setRetryNum(0);
        AtomicInteger insertCount = new AtomicInteger();
        RetryTaskDao dao = new StubRetryTaskDao(Collections.singletonList(existingTask), insertCount);

        long taskId = new RetryTaskRepoImpl(dao).saveRetryTask(task(null));

        assertEquals(99L, taskId);
        assertEquals(1, insertCount.get());
    }

    @Test
    void saveRetryTask_whenLastAttemptIsRunning_returnsExistingIdWithoutInsert() {
        RetryTaskDO existingTask = task(41L);
        existingTask.setStatus(RetryTaskStatus.RUNNING.getCode());
        existingTask.setRetryNum(0);
        AtomicInteger insertCount = new AtomicInteger();
        RetryTaskDao dao = new StubRetryTaskDao(Collections.singletonList(existingTask), insertCount);

        long taskId = new RetryTaskRepoImpl(dao).saveRetryTask(task(null));

        assertEquals(41L, taskId);
        assertEquals(0, insertCount.get());
    }

    @Test
    void saveRetryTask_whenBusinessKeyExceedsColumnLengths_rejectsWithoutDatabaseAccess() {
        String taskCode = repeat('t', 128) + "different-suffix";
        String uniqueKey = repeat('u', 64) + "different-suffix";
        AtomicReference<RetryTaskQuery> capturedQuery = new AtomicReference<>();
        RetryTaskDO existingTask = task(41L);
        AtomicInteger queryCount = new AtomicInteger();
        AtomicInteger insertCount = new AtomicInteger();
        RetryTaskDao dao = new StubRetryTaskDao(Collections.singletonList(existingTask), insertCount) {
            @Override
            public List<RetryTaskDO> selectByQuery(RetryTaskQuery query) {
                capturedQuery.set(query);
                queryCount.incrementAndGet();
                return Collections.emptyList();
            }
        };

        RetryTaskDO requestedTask = task(null);
        requestedTask.setTaskCode(taskCode);
        requestedTask.setUniqueKey(uniqueKey);
        assertThrows(RetryException.class, () -> new RetryTaskRepoImpl(dao).saveRetryTask(requestedTask));
        // 校验必须在任何字段写入之前完成：超限后入参 DO 仍是调用方的原始值。
        assertEquals(taskCode, requestedTask.getTaskCode());
        assertEquals(uniqueKey, requestedTask.getUniqueKey());
        // 活动键仍是工厂预置的合法键，不是截断后的超限键。
        assertArrayEquals(ActiveDedupKeys.encode(ActiveDedupKeys.of("task-code", "unique-key")),
                requestedTask.getActiveDedupKey());
        requestedTask.setTaskCode("valid-task-code");
        assertThrows(RetryException.class, () -> new RetryTaskRepoImpl(dao).saveRetryTask(requestedTask));

        assertEquals(0, queryCount.get());
        assertEquals(0, insertCount.get());
        assertNull(capturedQuery.get());
    }

    @Test
    void saveRetryTask_whenUnicodeExceedsDatabaseCharacterLimit_rejects() {
        RetryTaskDO requestedTask = task(null);
        requestedTask.setTaskCode(repeat('任', 129));
        assertThrows(RetryException.class, () -> new RetryTaskRepoImpl(
                new StubRetryTaskDao(Collections.emptyList(), new AtomicInteger())).saveRetryTask(requestedTask));
        // uniqueKey 仍是工厂预置值，说明超限时 DO 未被归一化路径改写。
        assertEquals("unique-key", requestedTask.getUniqueKey());
        assertArrayEquals(ActiveDedupKeys.encode(ActiveDedupKeys.of("task-code", "unique-key")),
                requestedTask.getActiveDedupKey());
        requestedTask.setTaskCode("valid-task-code");
        requestedTask.setUniqueKey(repeat('键', 65));
        assertThrows(RetryException.class, () -> new RetryTaskRepoImpl(
                new StubRetryTaskDao(Collections.emptyList(), new AtomicInteger())).saveRetryTask(requestedTask));
        // 第二次超限（uniqueKey 65 字符）发生在 validate 阶段，DO 不应被改写。
        assertEquals("valid-task-code", requestedTask.getTaskCode());
        assertEquals(repeat('键', 65), requestedTask.getUniqueKey());
        assertArrayEquals(ActiveDedupKeys.encode(ActiveDedupKeys.of("task-code", "unique-key")),
                requestedTask.getActiveDedupKey());
    }

    @Test
    void saveRetryTask_whenNoActiveDuplicate_insertsAndReturnsGeneratedId() {
        AtomicInteger insertCount = new AtomicInteger();
        RetryTaskDao dao = new StubRetryTaskDao(Collections.emptyList(), insertCount);

        long taskId = new RetryTaskRepoImpl(dao).saveRetryTask(task(null));

        assertEquals(99L, taskId);
        assertEquals(1, insertCount.get());
    }

    @Test
    void saveRetryTask_whenUniqueKeyIsNull_insertsWithoutReusingUnrelatedTask() {
        AtomicInteger queryCount = new AtomicInteger();
        AtomicInteger insertCount = new AtomicInteger();
        RetryTaskDao dao = new StubRetryTaskDao(Collections.singletonList(task(41L)), insertCount) {
            @Override
            public List<RetryTaskDO> selectByQuery(RetryTaskQuery query) {
                queryCount.incrementAndGet();
                return super.selectByQuery(query);
            }
        };

        RetryTaskDO requestedTask = task(null);
        requestedTask.setUniqueKey(null);
        long taskId = new RetryTaskRepoImpl(dao).saveRetryTask(requestedTask);

        assertEquals(99L, taskId);
        assertEquals(1, insertCount.get());
        assertEquals(0, queryCount.get(), "NULL 键不得退化为不带 unique_key 条件的全表复用查询");
    }

    @Test
    void saveRetryTask_whenActiveKeyUniqueConstraintFails_throwsDomainExceptionWithoutQuery() {
        RuntimeException databaseException = new RuntimeException("insert failed",
                new SQLException("duplicate active_dedup_key", "23505", 0));
        AtomicInteger queryCount = new AtomicInteger();
        RetryTaskDao dao = new StubRetryTaskDao(Collections.emptyList(), new AtomicInteger()) {
            @Override
            public List<RetryTaskDO> selectByQuery(RetryTaskQuery query) {
                queryCount.incrementAndGet();
                return super.selectByQuery(query);
            }

            @Override
            public long insert(RetryTaskDO retryTaskDO) {
                throw databaseException;
            }
        };

        DuplicateActiveRetryTaskException failure = assertThrows(DuplicateActiveRetryTaskException.class,
                () -> new RetryTaskRepoImpl(dao).saveRetryTask(task(null)));

        assertSame(databaseException, failure.getCause());
        assertEquals("task-code", failure.getTaskCode());
        assertEquals("unique-key", failure.getUniqueKey());
        assertEquals(1, queryCount.get(), "仅允许插入前的幂等查询，冲突后不得补查");
    }

    @Test
    void saveRetryTask_whenOtherDatabaseErrorOccurs_preservesOriginalException() {
        RuntimeException databaseException = new RuntimeException("insert failed",
                new SQLException("connection reset", "08006", 0));
        RetryTaskDao dao = new StubRetryTaskDao(Collections.emptyList(), new AtomicInteger()) {
            @Override
            public long insert(RetryTaskDO retryTaskDO) {
                throw databaseException;
            }
        };

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> new RetryTaskRepoImpl(dao).saveRetryTask(task(null)));

        assertSame(databaseException, failure);
    }

    @Test
    void saveRetryTask_whenPrimaryKeyUniqueConstraintFails_preservesOriginalException() {
        RuntimeException databaseException = new RuntimeException("insert failed",
                new SQLException("duplicate entry '1' for key 'PRIMARY'", "23000", 1062));
        AtomicInteger queryCount = new AtomicInteger();
        RetryTaskDao dao = new StubRetryTaskDao(Collections.emptyList(), new AtomicInteger()) {
            @Override
            public List<RetryTaskDO> selectByQuery(RetryTaskQuery query) {
                queryCount.incrementAndGet();
                return super.selectByQuery(query);
            }

            @Override
            public long insert(RetryTaskDO retryTaskDO) {
                throw databaseException;
            }
        };

        assertSame(databaseException, assertThrows(RuntimeException.class,
                () -> new RetryTaskRepoImpl(dao).saveRetryTask(task(null))));
        assertEquals(1, queryCount.get(), "主键等其他唯一约束不得误报为活动任务重复");
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void saveRetryTask_mapsEveryDialectActiveDedupConflictToDomainException(String database) {
        // isUniqueConstraintViolation 同时看 SQLState 与 errorCode：PG 走 SQLSTATE 23505，
        // MySQL 走 errorCode 1062，Oracle ORA-00001 走 errorCode 1。三者都必须识别成
        // DuplicateActiveRetryTaskException，否则活动键冲突会退化为裸 RuntimeException。
        String sqlState = "mysql".equals(database) ? "23000" : "postgresql".equals(database) ? "23505" : "23000";
        int errorCode = "mysql".equals(database) ? 1062 : "postgresql".equals(database) ? 0 : 1;
        RuntimeException databaseException = new RuntimeException("insert failed",
                new SQLException("duplicate active_dedup_key violates uk_retry_task_active_dedup",
                        sqlState, errorCode));
        RetryTaskDao dao = new StubRetryTaskDao(Collections.emptyList(), new AtomicInteger()) {
            @Override
            public long insert(RetryTaskDO retryTaskDO) {
                throw databaseException;
            }
        };

        DuplicateActiveRetryTaskException failure = assertThrows(DuplicateActiveRetryTaskException.class,
                () -> new RetryTaskRepoImpl(dao).saveRetryTask(task(null)));
        assertSame(databaseException, failure.getCause());
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void saveRetryTask_doesNotMisclassifyPrimaryKeyConflictAsActiveDedup(String database) {
        // 反向用例：同样的三库唯一约束码，但消息里没有活动键字样，必须原样抛出。
        String sqlState = "mysql".equals(database) ? "23000" : "postgresql".equals(database) ? "23505" : "23000";
        int errorCode = "mysql".equals(database) ? 1062 : "postgresql".equals(database) ? 0 : 1;
        RuntimeException databaseException = new RuntimeException("insert failed",
                new SQLException("duplicate entry '1' for key 'PRIMARY'", sqlState, errorCode));
        RetryTaskDao dao = new StubRetryTaskDao(Collections.emptyList(), new AtomicInteger()) {
            @Override
            public long insert(RetryTaskDO retryTaskDO) {
                throw databaseException;
            }
        };

        assertSame(databaseException, assertThrows(RuntimeException.class,
                () -> new RetryTaskRepoImpl(dao).saveRetryTask(task(null))));
    }

    private static RetryTaskDO task(Long id) {
        RetryTaskDO task = new RetryTaskDO();
        task.setId(id);
        task.setTaskCode("task-code");
        task.setUniqueKey("unique-key");
        task.setRetryNum(3);
        task.setStatus(RetryTaskStatus.WAITING.getCode());
        task.setActiveDedupKey(ActiveDedupKeys.encode(
                ActiveDedupKeys.of(task.getTaskCode(), task.getUniqueKey())));
        return task;
    }

    private static boolean hashMatches(byte[] queryKey, byte[] taskKey) {
        return taskKey != null && Arrays.equals(queryKey, taskKey);
    }

    /**
     * scheduleOrder 是 choose 两个排序分支的开关：只有光标翻页一处必须为 true，
     * 其余查询为 false。取反任一侧都会让键集分页或普通分页的语义错位，
     * 因此四个调用点都要有一条守卫，防止日后有人在别的调用点误设。
     */
    @Test
    void cursorPaging_isTheOnlyQueryRequestingScheduleOrder() {
        AtomicReference<RetryTaskQuery> capturedQuery = new AtomicReference<>();
        RetryTaskDao dao = new StubRetryTaskDao() {
            @Override
            public List<RetryTaskDO> selectByQuery(RetryTaskQuery query) {
                capturedQuery.set(query);
                return super.selectByQuery(query);
            }
        };
        RetryTaskRepoImpl repo = new RetryTaskRepoImpl(dao);

        repo.listAllWaitingRetryTaskAfter(new Date(), new Date(1000L), 7L, 500);

        assertTrue(capturedQuery.get().isScheduleOrder(),
                "光标翻页必须按 (next_plan_time, id) 排序，否则游标之后的行会漏或重");
    }

    /**
     * 放行侧：普通待执行查询不得请求 scheduleOrder。这条钉住"唯一设 true 的点"本身，
     * 与上一条互为反面；两条同时成立才说明开关没有被随手打开。
     */
    @Test
    void plainWaitingQueryDoesNotRequestScheduleOrder() {
        AtomicReference<RetryTaskQuery> capturedQuery = new AtomicReference<>();
        RetryTaskDao dao = new StubRetryTaskDao() {
            @Override
            public List<RetryTaskDO> selectByQuery(RetryTaskQuery query) {
                capturedQuery.set(query);
                return super.selectByQuery(query);
            }
        };
        RetryTaskRepoImpl repo = new RetryTaskRepoImpl(dao);

        repo.listAllWaitingRetryTask();

        assertFalse(capturedQuery.get().isScheduleOrder(),
                "普通待执行查询没有游标条件，必须走 order by id");
    }

    /**
     * 普通待执行查询必须复用同一个分片快照。
     *
     * <p>此前先读取一次分片列表判空，再用第二次读取填充查询条件。
     * 并发接管或刷新分片时，两次读取可能落在不同快照上：判空通过后查询
     * 却拿到空列表，导致这一轮扫描在语义上退化成“按空分片查询”。
     */
    @Test
    void plainWaitingQueryReusesSingleShardingSnapshot() throws Exception {
        AtomicReference<RetryTaskQuery> capturedQuery = new AtomicReference<>();
        RetryTaskDao dao = new StubRetryTaskDao() {
            @Override
            public List<RetryTaskDO> selectByQuery(RetryTaskQuery query) {
                capturedQuery.set(query);
                return super.selectByQuery(query);
            }
        };
        RetryTaskRepoImpl repo = new RetryTaskRepoImpl(dao);

        java.lang.reflect.Field shardingSetField =
                ShardingContextHolder.class.getDeclaredField("shardingIndexSet");
        shardingSetField.setAccessible(true);
        shardingSetField.set(null, new FirstThenEmptyShardSet());
        try {
            repo.listAllWaitingRetryTask();
        } finally {
            shardingSetField.set(null, new java.util.TreeSet<Long>());
            ShardingContextHolder.initShardingIndex(Collections.emptyList());
        }

        assertEquals(List.of(0L), capturedQuery.get().getShardingKeyList(),
                "判空和查询必须使用同一次分片快照，不能在两次读取间丢失归属");
    }

    /**
     * 历史清理循环必须复用同一个分片快照。
     *
     * <p>分片刷新发生在多轮 DELETE 之间时，旧分片扫描应自然提前结束；
     * 新分片交给下一轮清理任务处理，不能让一次清理混用多个分片快照。
     */
    @Test
    void deleteHistoryBatchSharesOneShardingSnapshot() throws Exception {
        java.lang.reflect.Field shardingSetField =
                ShardingContextHolder.class.getDeclaredField("shardingIndexSet");
        shardingSetField.setAccessible(true);
        shardingSetField.set(null, new SnapshotOnceShardSet());
        try {
            List<List<Long>> capturedShardingKeys = new java.util.concurrent.CopyOnWriteArrayList<>();
            RetryTaskDao dao = new StubRetryTaskDao() {
                @Override
                public int deleteByGmtCreate(Date gmtCreate, int limitRows,
                                             List<Long> shardingKeyList, int status) {
                    capturedShardingKeys.add(shardingKeyList);
                    return 1;
                }
            };
            RetryTaskRepoImpl repo = new RetryTaskRepoImpl(dao);

            repo.deleteByGmtCreate(new Date(0L), 10, RetryTaskStatus.SUCCESS.getCode());

            assertEquals(1, capturedShardingKeys.size(), "每批删除必须复用同一个分片快照");
            assertEquals(List.of(0L), capturedShardingKeys.get(0));
        } finally {
            shardingSetField.set(null, new java.util.TreeSet<Long>());
            ShardingContextHolder.initShardingIndex(Collections.emptyList());
        }
    }

    /**
     * 死信查询同样不得请求 scheduleOrder：它按 limit 截断取超时任务，
     * 掺入 next_plan_time 排序只会让分页边界失去确定性。
     */
    @Test
    void deadTaskScanDoesNotRequestScheduleOrder() {
        AtomicReference<RetryTaskQuery> capturedQuery = new AtomicReference<>();
        RetryTaskDao dao = new StubRetryTaskDao() {
            @Override
            public List<RetryTaskDO> selectByQuery(RetryTaskQuery query) {
                capturedQuery.set(query);
                return super.selectByQuery(query);
            }
        };
        RetryTaskRepoImpl repo = new RetryTaskRepoImpl(dao);

        repo.listAllDeadTask(new Date());

        assertFalse(capturedQuery.get().isScheduleOrder(),
                "死信扫描没有游标条件，必须走 order by id");
    }

    /**
     * 死信与待执行查询的状态条件是固定值，Mapper 只读不写。
     * 每次扫描都新建 ArrayList 是纯分配开销，且两处待执行扫描应复用同一份常量。
     */
    @Test
    void statusScanQueriesReuseImmutableStatusLists() {
        List<RetryTaskQuery> capturedQueries = new java.util.concurrent.CopyOnWriteArrayList<>();
        RetryTaskDao dao = new StubRetryTaskDao() {
            @Override
            public List<RetryTaskDO> selectByQuery(RetryTaskQuery query) {
                capturedQueries.add(query);
                return super.selectByQuery(query);
            }
        };
        RetryTaskRepoImpl repo = new RetryTaskRepoImpl(dao);

        repo.listAllDeadTask(new Date(1000L));
        repo.listAllWaitingRetryTask();
        repo.listAllWaitingRetryTaskAfter(new Date(), null, null, 500);

        assertEquals(3, capturedQueries.size());
        assertEquals(List.of(RetryTaskStatus.RUNNING.getCode()), capturedQueries.get(0).getStatusList());
        assertEquals(List.of(RetryTaskStatus.WAITING.getCode(), RetryTaskStatus.FAIL.getCode()),
                capturedQueries.get(1).getStatusList());
        assertEquals(capturedQueries.get(1).getStatusList(), capturedQueries.get(2).getStatusList());
        assertSame(capturedQueries.get(1).getStatusList(), capturedQueries.get(2).getStatusList());
        assertThrows(UnsupportedOperationException.class,
                () -> capturedQueries.get(0).getStatusList().add(123));
        assertThrows(UnsupportedOperationException.class,
                () -> capturedQueries.get(1).getStatusList().add(123));
    }

    private static String repeat(char character, int count) {
        char[] characters = new char[count];
        java.util.Arrays.fill(characters, character);
        return new String(characters);
    }

    /**
     * 第一次拷贝快照非空，第二次拷贝为空；专门暴露分片状态被读取两次的竞态。
     */
    private static final class FirstThenEmptyShardSet extends java.util.TreeSet<Long> {
        private int remainingReads = 2;

        FirstThenEmptyShardSet() {
            add(0L);
        }

        @Override
        public Object[] toArray() {
            if (--remainingReads == 0) {
                clear();
            }
            return super.toArray();
        }
    }

    /**
     * 只允许读取一次快照；第二次读取返回空，模拟分片刷新发生在 DELETE 循环之间。
     */
    private static final class SnapshotOnceShardSet extends java.util.TreeSet<Long> {
        private boolean firstRead = true;

        SnapshotOnceShardSet() {
            add(0L);
        }

        @Override
        public Object[] toArray() {
            if (!firstRead) {
                clear();
            }
            firstRead = false;
            return super.toArray();
        }
    }

    @Test
    void claimRetryTask_withoutExpectedRetryNum_rejectsInsteadOfMatchingNothing() {
        // 三方言 SQL 都是 and retry_num = #{expectedRetryNum}。expectedRetryNum 为 null 时
        // 该比较结果是 unknown、WHERE 不匹配，认领会静默返回 0（失败但不报错），
        // 排查时完全看不出原因。守卫必须把它变成显式失败。
        RetryTaskRepoImpl repo = new RetryTaskRepoImpl(new StubRetryTaskDao());
        RetryTaskDO task = new RetryTaskDO();
        task.setId(7L);
        task.setExecutor("worker-1");

        assertThrows(IllegalArgumentException.class, () -> repo.claimRetryTask(task));
    }

    @Test
    void reviveDeadRetryTask_whenDeadTaskTimeIsNull_rejectsInsteadOfUnboxing() {
        // deadTimeoutSeconds 的第一个守卫。删掉它会在 deadTaskTime.getTime() 上 NPE，
        // 而复活逻辑跑在 DeadLetterTask 循环里，NPE 会被外层 catch 吞掉只剩一行 error 日志。
        RetryTaskRepoImpl repo = new RetryTaskRepoImpl(new StubRetryTaskDao());

        assertThrows(IllegalArgumentException.class, () -> repo.reviveDeadRetryTask(1L, null));
    }

    @Test
    void reviveDeadRetryTask_whenTimeoutExceedsIntRange_rejectsInsteadOfTruncating() {
        // 第二个守卫。Integer.MAX_VALUE 秒约合 68 年，deadTaskTime 必须早于
        // 当前时间 68 年（即负毫秒、1970 之前）才能越过上限；
        // 若删掉守卫，(int) 窄化会把大 timeout 截成负数，复活条件彻底失效。
        RetryTaskRepoImpl repo = new RetryTaskRepoImpl(new StubRetryTaskDao());

        assertThrows(IllegalArgumentException.class,
                () -> repo.reviveDeadRetryTask(1L, BEFORE_EPOCH_BEYOND_INT_SECONDS));
    }

    @Test
    void listAllDeadTask_whenDeadTaskTimeIsNull_rejectsInsteadOfReturningEmpty() {
        // 同一个 deadTimeoutSeconds 的第二个产品调用方。
        // 注意这里必须先有分片，否则 listAllDeadTask 会提前返回空列表，根本走不到守卫。
        RetryTaskRepoImpl repo = new RetryTaskRepoImpl(new StubRetryTaskDao());

        assertThrows(IllegalArgumentException.class, () -> repo.listAllDeadTask(null));
    }

    @Test
    void listAllDeadTask_whenTimeoutExceedsIntRange_rejectsInsteadOfTruncating() {
        RetryTaskRepoImpl repo = new RetryTaskRepoImpl(new StubRetryTaskDao());

        assertThrows(IllegalArgumentException.class, () -> repo.listAllDeadTask(BEFORE_EPOCH_BEYOND_INT_SECONDS));
    }

    @Test
    void reviveDeadRetryTask_acceptsTimeoutInsideIntRange() {
        // 上界之内必须仍然放行，否则守卫会拒掉所有正常复活（这条挡的是"把守卫写坏"）
        AtomicInteger capturedTimeout = new AtomicInteger(-1);
        RetryTaskDao dao = new StubRetryTaskDao() {
            @Override
            public int reviveTask(Long id, Date deadTaskTime, int timeoutSeconds) {
                capturedTimeout.set(timeoutSeconds);
                return 1;
            }
        };
        RetryTaskRepoImpl repo = new RetryTaskRepoImpl(dao);

        assertEquals(1, repo.reviveDeadRetryTask(1L, new Date(System.currentTimeMillis() - 5_000L)));
        assertTrue(capturedTimeout.get() >= 5 && capturedTimeout.get() <= 6,
                "5 秒前的超时应换算成 5 或 6 秒，实际: " + capturedTimeout.get());
    }



    private static class StubRetryTaskDao implements RetryTaskDao {
        private final List<RetryTaskDO> existingTasks;
        private final AtomicInteger insertCount;

        private StubRetryTaskDao() {
            this(Collections.emptyList(), new AtomicInteger());
        }

        private StubRetryTaskDao(List<RetryTaskDO> existingTasks, AtomicInteger insertCount) {
            this.existingTasks = existingTasks;
            this.insertCount = insertCount;
        }

        @Override
        public List<RetryTaskDO> selectByQuery(RetryTaskQuery retryTaskQuery) {
            if (retryTaskQuery.getActiveDedupKey() != null) {
                return existingTasks.stream()
                        .filter(task -> ActiveDedupKeys.isActive(task.getStatus(), task.getRetryNum())
                                && hashMatches(retryTaskQuery.getActiveDedupKey(), task.getActiveDedupKey()))
                        .collect(Collectors.toList());
            }
            return existingTasks.stream()
                    .filter(task -> retryTaskQuery.getTaskCode() == null
                            || retryTaskQuery.getTaskCode().equals(task.getTaskCode()))
                    .filter(task -> retryTaskQuery.getUniqueKey() == null
                            || retryTaskQuery.getUniqueKey().equals(task.getUniqueKey()))
                    .filter(task -> retryTaskQuery.getStatusList() == null
                            || retryTaskQuery.getStatusList().contains(task.getStatus()))
                    .filter(task -> retryTaskQuery.getMinRetryNum() == null
                            || task.getRetryNum() >= retryTaskQuery.getMinRetryNum())
                    .collect(Collectors.toList());
        }

        @Override
        public long insert(RetryTaskDO retryTaskDO) {
            insertCount.incrementAndGet();
            retryTaskDO.setId(99L);
            return 1L;
        }

        @Override
        public int update(RetryTaskDO retryTaskDO) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int claimTask(RetryTaskDO retryTaskDO) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int markTerminal(RetryTaskDO retryTaskDO) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int markNullTaskObjectFail(RetryTaskDO retryTaskDO) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int disableInvalidTask(RetryTaskDO retryTaskDO) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int reviveTask(Long id, Date deadTaskTime, int timeoutSeconds) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int countByQuery(RetryTaskQuery retryTaskQuery) {
            throw new UnsupportedOperationException();
        }

        @Override
        public RetryTaskDO selectById(Long id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int deleteById(Long id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int deleteByGmtCreate(Date gmtCreate, int limitRows, List<Long> shardingKeyList, int status) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int batchDeleteByIds(List<Long> ids) {
            throw new UnsupportedOperationException();
        }
    }

    /**
     * 两条业务键守卫的异常消息必须各自指向自己的字段。
     *
     * <p>原有两条超限用例（{@code saveRetryTask_whenBusinessKeyExceedsColumnLengths_rejectsWithoutDatabaseAccess}
     * 与 {@code saveRetryTask_whenUnicodeExceedsDatabaseCharacterLimit_rejects}）都只用
     * {@code assertThrows(RetryException.class, ...)}，不断言消息。实测把
     * {@code validateBusinessKeys} 里两条 throw 的消息对调后，全仓 9 模块全量测试仍然全绿——
     * 即两条消息此前无人守护。
     *
     * <p>消息对调在真机上很难被发现：调用方看到的是"超限被拒"，只是排错时被指向错的字段。
     */
    @Test
    void businessKeyGuardsReportTheirOwnField() {
        RetryTaskRepoImpl repo = new RetryTaskRepoImpl(
                new StubRetryTaskDao(Collections.emptyList(), new AtomicInteger()));

        // taskCode 超限：消息必须讲 taskCode，不能拿 uniqueKey 的文案
        RetryTaskDO longTaskCode = task(null);
        longTaskCode.setTaskCode(repeat('t', 129));
        RetryException taskCodeFailure = assertThrows(RetryException.class,
                () -> repo.saveRetryTask(longTaskCode));
        assertEquals("taskCode must contain 1 to 128 characters", taskCodeFailure.getMessage(),
                () -> "taskCode 超限必须报 taskCode 的文案, 实际: " + taskCodeFailure.getMessage());

        // uniqueKey 超限：消息必须讲 uniqueKey
        RetryTaskDO longUniqueKey = task(null);
        longUniqueKey.setUniqueKey(repeat('u', 65));
        RetryException uniqueKeyFailure = assertThrows(RetryException.class,
                () -> repo.saveRetryTask(longUniqueKey));
        assertEquals("uniqueKey must contain at most 64 characters", uniqueKeyFailure.getMessage(),
                () -> "uniqueKey 超限必须报 uniqueKey 的文案, 实际: " + uniqueKeyFailure.getMessage());
    }

    /**
     * 放行侧：taskCode 恰好 128、uniqueKey 恰好 64 都必须合法。
     *
     * <p>没有这一条，把两个上界写成 {@code >=} 也能让拒绝侧全绿——而那会让最大合法长度被无谓拒绝。
     */
    @Test
    void businessKeysAtExactColumnLimitsAreAccepted() {
        RetryTaskDO boundary = task(null);
        boundary.setTaskCode(repeat('t', 128));
        boundary.setUniqueKey(repeat('u', 64));

        assertDoesNotThrow(() -> new RetryTaskRepoImpl(
                new StubRetryTaskDao(Collections.emptyList(), new AtomicInteger()))
                .saveRetryTask(boundary));
    }

}
