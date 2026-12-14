package com.smart.retry.mybatis;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.exception.DuplicateActiveRetryTaskException;
import com.smart.retry.common.exception.RetryException;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.model.RetryTaskBuilder;
import com.smart.retry.common.serializer.SmartSerializer;
import com.smart.retry.core.RetryTaskCache;
import com.smart.retry.core.ShardingContextHolder;
import com.smart.retry.core.SimpleContainer;
import com.smart.retry.core.SimpleRetryTaskOperator;
import com.smart.retry.core.config.SmartExecutorConfigure;
import com.smart.retry.core.innovation.DefaultInnovation;
import com.smart.retry.mybatis.access.MybatisAccess;
import com.smart.retry.mybatis.dao.RetryTaskDao;
import com.smart.retry.mybatis.entity.RetryTaskDO;
import com.smart.retry.mybatis.repo.RetryTaskRepo;
import com.smart.retry.mybatis.repo.impl.RetryTaskRepoImpl;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.Collections;
import java.util.Date;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.io.Reader;

import static com.smart.retry.common.utils.ActiveDedupKeys.of;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static com.smart.retry.common.utils.ActiveDedupKeys.encode;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ActiveDedupTransactionTest {

    private DataSource dataSource;
    private DataSourceTransactionManager transactionManager;
    private RetryTaskRepo repository;
    private RetryTaskDao taskDao;
    private ExecutorService workers;
    private SimpleContainer container;

    @BeforeEach
    void setUp() {
        JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:smart_retry_" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=3000");
        dataSource = h2;
        transactionManager = new DataSourceTransactionManager(dataSource);
        workers = Executors.newFixedThreadPool(2);
        container = new SimpleContainer(null, new SmartExecutorConfigure());
        ShardingContextHolder.initShardingIndex(Collections.singletonList(0L));
        RetryTaskCache.clear();
    }

    @AfterEach
    void tearDown() throws Exception {
        workers.shutdownNow();
        assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        container.destroy();
        ShardingContextHolder.initShardingIndex(Collections.emptyList());
        RetryTaskCache.clear();
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void duplicateInsert_blocksUntilCommit_thenOnlyOneActiveTaskExists(String database) throws Exception {
        initializeDatabase(database);
        CountDownLatch inserted = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        AtomicReference<Long> firstId = new AtomicReference<>();
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        AtomicReference<Throwable> secondFailure = new AtomicReference<>();
        CountDownLatch secondDone = new CountDownLatch(1);

        Future<?> first = workers.submit(() -> {
            try {
                TransactionTemplate transaction = new TransactionTemplate(transactionManager);
                transaction.executeWithoutResult(status -> {
                    firstId.set(repository.saveRetryTask(task("same-key", 3)));
                    inserted.countDown();
                    await(commit);
                });
            } catch (Throwable ex) {
                firstFailure.set(ex);
                inserted.countDown();
                throw ex;
            }
        });
        Future<?> second = workers.submit(() -> {
            try {
                await(inserted);
                new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                        repository.saveRetryTask(task("same-key", 3)));
            } catch (Throwable ex) {
                secondFailure.set(ex);
            } finally {
                secondDone.countDown();
            }
        });

        assertTrue(inserted.await(5, TimeUnit.SECONDS));
        if (firstFailure.get() != null) {
            throw new AssertionError("首个事务插入失败", firstFailure.get());
        }
        assertFalse(secondDone.await(250, TimeUnit.MILLISECONDS),
                "第二个创建方应等待第一个未提交事务的唯一键锁");
        commit.countDown();
        first.get(10, TimeUnit.SECONDS);
        second.get(10, TimeUnit.SECONDS);

        assertTrue(secondFailure.get() instanceof DuplicateActiveRetryTaskException,
                "竞争失败方必须收到领域冲突异常，不能继续插入重复活动任务");
        assertEquals(1, countActiveTasks("same-key"));
        assertTrue(firstId.get() > 0);
    }

    @Test
    void rollbackOfFirstCreator_releasesUniqueKeyForSecondCreator() throws Exception {
        initializeDatabase("mysql");
        CountDownLatch inserted = new CountDownLatch(1);
        CountDownLatch rollback = new CountDownLatch(1);
        AtomicReference<Long> secondId = new AtomicReference<>();

        Future<?> first = workers.submit(() -> {
            TransactionTemplate transaction = new TransactionTemplate(transactionManager);
            transaction.executeWithoutResult(status -> {
                repository.saveRetryTask(task("rollback-key", 3));
                inserted.countDown();
                await(rollback);
                status.setRollbackOnly();
            });
        });
        Future<Long> second = workers.submit(() -> {
            await(inserted);
            return new TransactionTemplate(transactionManager).execute(status -> {
                long taskId = repository.saveRetryTask(task("rollback-key", 3));
                secondId.set(taskId);
                return taskId;
            });
        });

        assertTrue(inserted.await(5, TimeUnit.SECONDS));
        rollback.countDown();
        first.get(10, TimeUnit.SECONDS);

        assertTrue(second.get(10, TimeUnit.SECONDS) > 0);
        assertEquals(secondId.get(), repository.saveRetryTask(task("rollback-key", 3)));
        assertEquals(1, countActiveTasks("rollback-key"));
    }

    @Test
    void terminalTransitions_releaseAndRetainActivityKey() {
        initializeDatabase("mysql");
        RetryTaskAccess access = new MybatisAccess(repository);
        long first = repository.saveRetryTask(task("lifecycle-key", 2));
        assertEquals(1, access.claimRetryTask(first, "worker-a", new Date(), 0L, 2));
        assertEquals(1, access.markRetryTaskTerminal(first, RetryTaskStatus.FAIL.getCode(),
                "worker-a", 1, new Date(), null));
        assertEquals(first, repository.saveRetryTask(task("lifecycle-key", 2)));

        assertEquals(1, access.claimRetryTask(first, "worker-b", new Date(), 0L, 1));
        assertEquals(1, access.markRetryTaskTerminal(first, RetryTaskStatus.SUCCESS.getCode(),
                "worker-b", 0, new Date(), null));
        long second = repository.saveRetryTask(task("lifecycle-key", 1));
        assertNotEquals(first, second);

        assertEquals(1, access.claimRetryTask(second, "worker-c", new Date(), 0L, 1));
        assertEquals(1, access.markRetryTaskTerminal(second, RetryTaskStatus.FAIL.getCode(),
                "worker-c", 0, new Date(), null));
        long third = repository.saveRetryTask(task("lifecycle-key", 1));
        assertNotEquals(second, third);
        assertEquals(1, access.markNullTaskObjectFail(third, "worker-d", 1, "not registered"));
        assertNotEquals(third, repository.saveRetryTask(task("lifecycle-key", 1)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void staleRetryCount_cannotClaimOrConsumeAnotherAttempt(String database) {
        initializeDatabase(database);
        RetryTaskAccess access = new MybatisAccess(repository);
        RetryTaskDO saved = task("stale-claim-key", 3);
        long taskId = repository.saveRetryTask(saved);
        assertEquals(1, access.claimRetryTask(taskId, "worker-a", new Date(), 0L, 3));
        assertEquals(1, access.markRetryTaskTerminal(taskId, RetryTaskStatus.FAIL.getCode(),
                "worker-a", 2, new Date(), null));

        assertEquals(0, access.claimRetryTask(taskId, "stale-worker", new Date(), 0L, 3),
                "过期副本必须拒绝认领，不能提前消耗下一次重试");
        RetryTaskDO afterRejectedClaim = repository.getRetryTask(taskId);
        assertEquals(RetryTaskStatus.FAIL.getCode(), afterRejectedClaim.getStatus());
        assertEquals(2, afterRejectedClaim.getRetryNum());
        assertEquals("worker-a", afterRejectedClaim.getExecutor());

        assertEquals(1, access.claimRetryTask(taskId, "fresh-worker", new Date(), 0L, 2));
        assertEquals(1, repository.getRetryTask(taskId).getRetryNum());
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void staleShardingOwner_cannotClaimTaskAfterOwnershipTransfer(String database) throws Exception {
        initializeDatabase(database);
        long taskId = repository.saveRetryTask(task("stale-sharding-owner-key", 3));
        RetryTaskAccess oldOwner = new MybatisAccess(repository, "instance-a");
        RetryTaskAccess currentOwner = new MybatisAccess(repository, "instance-b");

        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.Statement statement = connection.createStatement()) {
            assertEquals(1, statement.executeUpdate(
                    "UPDATE retry_sharding SET instance_id = 'instance-b' WHERE id = 0"));
        }

        assertEquals(0, oldOwner.claimRetryTask(taskId, "stale-worker", new Date(), 0L, 3),
                "失去分片所有权的实例不得认领任务");
        assertEquals(RetryTaskStatus.WAITING.getCode(),
                repository.getRetryTask(taskId).getStatus());
        assertEquals(3, repository.getRetryTask(taskId).getRetryNum());

        assertEquals(1, currentOwner.claimRetryTask(taskId, "current-worker", new Date(), 0L, 3),
                "当前分片持有者应能认领任务");
        assertEquals(RetryTaskStatus.RUNNING.getCode(),
                repository.getRetryTask(taskId).getStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void repeatedDeadRevival_preservesBackoffProgress(String database) throws Exception {
        initializeDatabase(database);
        RetryTaskDO saved = task("dead-budget-" + database, 1);
        long taskId = repository.saveRetryTask(saved);
        RetryTaskDO claim = new RetryTaskDO();
        claim.setId(taskId);
        claim.setExecutor("worker-a");
        claim.setNextPlanTime(new Date());
        claim.setShardingKey(0L);
        claim.setExpectedRetryNum(1);
        assertEquals(1, repository.claimRetryTask(claim));

        for (int index = 0; index < 65; index++) {
            RetryTaskDO running = repository.getRetryTask(taskId);
            claim.setExecutor("worker-" + index);
            claim.setExpectedRetryNum(running.getRetryNum());
            if (running.getStatus() != RetryTaskStatus.RUNNING.getCode()) {
                assertEquals(1, repository.claimRetryTask(claim));
            }
            markTimedOut(taskId);
            assertEquals(1, repository.reviveDeadRetryTask(taskId, new Date()));
        }

        RetryTaskDO revived = repository.getRetryTask(taskId);
        assertEquals(65, revived.getOriginRetryNum() - revived.getRetryNum(),
                "每次超时执行都应累计已消耗尝试，不能抹平动态退避进度");
        assertTrue(revived.getOriginRetryNum() > 63,
                "回归必须覆盖指数退避的既有 63 次边界");
        assertArrayEquals(encode(of("dedup-test", "dead-budget-" + database)), revived.getActiveDedupKey());
        assertNull(revived.getExecutor());
        assertEquals(taskId, repository.saveRetryTask(task("dead-budget-" + database, 3)));
        assertEquals(1, countActiveTasks("dead-budget-" + database));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void unregisteredHandler_persistsBackoffPlanWithFailure(String database) throws Throwable {
        initializeDatabase(database);
        RetryTaskAccess access = new MybatisAccess(repository);
        RetryTaskDO saved = task("unregistered-plan-key", 2);
        saved.setTaskCode("unregistered-handler-code");
        long taskId = repository.saveRetryTask(saved);
        long originalNextPlanTime = saved.getNextPlanTime().getTime();
        RetryTask retryTask = access.getRetryTask(taskId);

        new DefaultInnovation(retryTask, configuration(access)).invoke();

        RetryTaskDO persisted = repository.getRetryTask(taskId);
        assertEquals(RetryTaskStatus.FAIL.getCode(), persisted.getStatus());
        assertEquals(1, persisted.getRetryNum());
        assertTrue(persisted.getNextPlanTime().getTime() >= originalNextPlanTime + 1000L,
                "未注册处理器必须持久化退避后的计划时间");
        assertArrayEquals(encode(of("unregistered-handler-code", "unregistered-plan-key")), persisted.getActiveDedupKey());
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void generalUpdate_rejectsBusinessKeysExceedingColumnLimits(String database) {
        initializeDatabase(database);
        long taskId = repository.saveRetryTask(task("general-update-limit-key", 2));

        // taskCode 超过 128 码点：必须原样拒绝，不能用截断值算活动键。
        RetryTaskDO tooLongCode = new RetryTaskDO();
        tooLongCode.setId(taskId);
        tooLongCode.setTaskCode("x".repeat(129));
        tooLongCode.setStatus(RetryTaskStatus.SUCCESS.getCode());
        tooLongCode.setRetryNum(0);
        assertThrows(RetryException.class, () -> repository.updateRetryTask(tooLongCode));

        // uniqueKey 超过 64 码点：同样拒绝。空白 uniqueKey 会被归一化为 null，不属超限。
        RetryTaskDO tooLongKey = new RetryTaskDO();
        tooLongKey.setId(taskId);
        tooLongKey.setUniqueKey("k".repeat(65));
        tooLongKey.setStatus(RetryTaskStatus.SUCCESS.getCode());
        tooLongKey.setRetryNum(0);
        assertThrows(RetryException.class, () -> repository.updateRetryTask(tooLongKey));

        // 未提供业务键的普通更新必须仍然可用：字段沿用数据库快照。
        RetryTaskDO statusOnly = new RetryTaskDO();
        statusOnly.setId(taskId);
        statusOnly.setStatus(RetryTaskStatus.SUCCESS.getCode());
        statusOnly.setRetryNum(0);
        assertEquals(1, repository.updateRetryTask(statusOnly));
        assertNull(repository.getRetryTask(taskId).getActiveDedupKey());
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void generalUpdate_usesRequestedStateForActivityKey(String database) {
        initializeDatabase(database);
        long first = repository.saveRetryTask(task("general-update-key", 2));
        RetryTaskDO terminal = new RetryTaskDO();
        terminal.setId(first);
        terminal.setTaskCode("dedup-test");
        terminal.setUniqueKey("general-update-key");
        terminal.setStatus(RetryTaskStatus.SUCCESS.getCode());
        terminal.setRetryNum(0);
        assertEquals(1, repository.updateRetryTask(terminal));
        assertNull(repository.getRetryTask(first).getActiveDedupKey());

        long second = repository.saveRetryTask(task("general-update-key", 2));
        RetryTaskDO retryableFailure = new RetryTaskDO();
        retryableFailure.setId(second);
        retryableFailure.setTaskCode("dedup-test");
        retryableFailure.setUniqueKey("general-update-key");
        retryableFailure.setStatus(RetryTaskStatus.FAIL.getCode());
        retryableFailure.setRetryNum(1);
        assertEquals(1, repository.updateRetryTask(retryableFailure));
        assertArrayEquals(encode(of("dedup-test", "general-update-key")),
                repository.getRetryTask(second).getActiveDedupKey());
        assertEquals(second, repository.saveRetryTask(task("general-update-key", 2)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void generalUpdate_recomputesActivityKeyFromMergedFullSnapshot(String database) {
        initializeDatabase(database);
        long taskId = repository.saveRetryTask(task("snapshot-before", 2));

        RetryTaskDO renamed = repository.getRetryTask(taskId);
        renamed.setTaskCode("renamed-task");
        renamed.setUniqueKey("snapshot-after");
        assertEquals(1, repository.updateRetryTask(renamed));

        RetryTaskDO active = repository.getRetryTask(taskId);
        assertEquals(RetryTaskStatus.WAITING.getCode(), active.getStatus());
        assertEquals(2, active.getRetryNum());
        assertArrayEquals(encode(of("renamed-task", "snapshot-after")), active.getActiveDedupKey());

        RetryTaskDO terminal = repository.getRetryTask(taskId);
        terminal.setStatus(RetryTaskStatus.SUCCESS.getCode());
        terminal.setRetryNum(0);
        assertEquals(1, repository.updateRetryTask(terminal));
        RetryTaskDO completed = repository.getRetryTask(taskId);
        assertEquals("renamed-task", completed.getTaskCode());
        assertEquals("snapshot-after", completed.getUniqueKey());
        assertNull(completed.getActiveDedupKey());

        RetryTaskDO exhausted = repository.getRetryTask(taskId);
        exhausted.setStatus(RetryTaskStatus.FAIL.getCode());
        exhausted.setRetryNum(0);
        assertEquals(1, repository.updateRetryTask(exhausted));
        assertEquals(0, repository.getRetryTask(taskId).getRetryNum());
        assertNull(repository.getRetryTask(taskId).getActiveDedupKey());

        RetryTaskDO withoutBusinessKey = repository.getRetryTask(taskId);
        withoutBusinessKey.setUniqueKey("");
        withoutBusinessKey.setStatus(RetryTaskStatus.WAITING.getCode());
        withoutBusinessKey.setRetryNum(1);
        assertEquals(1, repository.updateRetryTask(withoutBusinessKey));
        assertNull(repository.getRetryTask(taskId).getUniqueKey());
        assertNull(repository.getRetryTask(taskId).getActiveDedupKey());
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void generalUpdate_persistsMaxExecuteTime(String database) {
        initializeDatabase(database);
        long taskId = repository.saveRetryTask(task("max-execute-time-" + database, 2));

        RetryTaskDO update = new RetryTaskDO();
        update.setId(taskId);
        update.setMaxExecuteTime(3600);

        assertEquals(1, repository.updateRetryTask(update));
        assertEquals(3600, repository.getRetryTask(taskId).getMaxExecuteTime());
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void lastRunningAttempt_isReusedByBusinessKey(String database) {
        initializeDatabase(database);
        long first = repository.saveRetryTask(task("last-running-key", 1));
        RetryTaskDO claim = new RetryTaskDO();
        claim.setId(first);
        claim.setExecutor("worker-a");
        claim.setNextPlanTime(new Date());
        claim.setExpectedRetryNum(1);
        claim.setShardingKey(0L);
        assertEquals(1, repository.claimRetryTask(claim));
        assertEquals(0, repository.getRetryTask(first).getRetryNum());

        RetryTaskDO duplicate = task("last-running-key", 3);
        long reused = repository.saveRetryTask(duplicate);

        assertEquals(first, reused);
        assertEquals(0, duplicate.getRetryNum());
        assertEquals(RetryTaskStatus.RUNNING.getCode(), duplicate.getStatus());
        assertEquals(first, duplicate.getId());
        assertEquals(0L, duplicate.getShardingKey());
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void reviveLastRunningAttempt_restoresActivityKeyAndIdempotentReuse(String database) throws Exception {
        initializeDatabase(database);
        long taskId = repository.saveRetryTask(task("revive-running-key", 1));
        RetryTaskDO claim = new RetryTaskDO();
        claim.setId(taskId);
        claim.setExecutor("worker-a");
        claim.setNextPlanTime(new Date());
        claim.setExpectedRetryNum(1);
        claim.setShardingKey(0L);
        assertEquals(1, repository.claimRetryTask(claim));
        markTimedOut(taskId);
        assertEquals(1, repository.reviveDeadRetryTask(taskId, new Date()));

        RetryTaskDO revived = repository.getRetryTask(taskId);
        assertEquals(RetryTaskStatus.WAITING.getCode(), revived.getStatus());
        assertEquals(1, revived.getRetryNum());
        assertArrayEquals(encode(of("dedup-test", "revive-running-key")), revived.getActiveDedupKey());
        assertNull(revived.getExecutor());
        assertEquals(taskId, repository.saveRetryTask(task("revive-running-key", 3)));
        assertEquals(1, countActiveTasks("revive-running-key"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void boundaryBusinessKey_isReusedUsingExactActivityKey(String database) {
        initializeDatabase(database);
        RetryTaskDO task = task(repeat('u', 64), 1);
        task.setTaskCode(repeat('t', 128));
        long first = repository.saveRetryTask(task);

        RetryTaskDO duplicate = task(repeat('u', 64), 1);
        duplicate.setTaskCode(repeat('t', 128));

        assertEquals(first, repository.saveRetryTask(duplicate));
        assertEquals(1, countActiveTasks(repeat('u', 64)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void ambiguousLegacyBusinessPairs_createIndependentActiveTasks(String database) {
        initializeDatabase(database);
        RetryTaskDO first = task("b:c", 2);
        first.setTaskCode("a");
        first.setParameters("{\"task\":\"first\"}");
        RetryTaskDO second = task("c", 2);
        second.setTaskCode("a:b");
        second.setParameters("{\"task\":\"second\"}");

        long firstId = repository.saveRetryTask(first);
        long secondId = repository.saveRetryTask(second);

        assertNotEquals(firstId, secondId);
        assertEquals("{\"task\":\"first\"}", repository.getRetryTask(firstId).getParameters());
        assertEquals("{\"task\":\"second\"}", repository.getRetryTask(secondId).getParameters());
        assertNotEquals(repository.getRetryTask(firstId).getActiveDedupKey(),
                repository.getRetryTask(secondId).getActiveDedupKey());
        assertEquals(secondId, repository.saveRetryTask(second));
        com.smart.retry.mybatis.entity.query.RetryTaskQuery query =
                new com.smart.retry.mybatis.entity.query.RetryTaskQuery();
        query.setMinRetryNum(1);
        assertEquals(2, taskDao.countByQuery(query));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void legacyActivityKey_isReusedOnlyWithExactOriginalBusinessFields(String database) throws Exception {
        initializeDatabase(database);
        long legacyId = repository.saveRetryTask(task("legacy-key", 2));
        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE retry_task SET active_dedup_key = 'dedup-test:legacy-key' WHERE id = "
                    + legacyId);
        }

        assertEquals(legacyId, repository.saveRetryTask(task("legacy-key", 2)));
        com.smart.retry.mybatis.entity.query.RetryTaskQuery query =
                new com.smart.retry.mybatis.entity.query.RetryTaskQuery();
        query.setMinRetryNum(1);
        assertEquals(1, taskDao.countByQuery(query));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void legacyActivityKeyCollision_doesNotReuseDifferentBusinessFields(String database) throws Exception {
        initializeDatabase(database);
        long legacyId = repository.saveRetryTask(task("b:c", 2));
        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE retry_task SET active_dedup_key = 'a:b:c' WHERE id = " + legacyId);
        }

        RetryTaskDO differentBusinessKey = task("c", 2);
        differentBusinessKey.setTaskCode("a:b");
        long secondId = repository.saveRetryTask(differentBusinessKey);

        assertNotEquals(legacyId, secondId);
        com.smart.retry.mybatis.entity.query.RetryTaskQuery query =
                new com.smart.retry.mybatis.entity.query.RetryTaskQuery();
        query.setMinRetryNum(1);
        assertEquals(2, taskDao.countByQuery(query));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void supplementaryUnicode_usesSameCharacterLengthInJavaAndSql(String database) {
        initializeDatabase(database);
        String taskCode = repeat('😀', 128);
        RetryTaskDO task = task("key", 1);
        task.setTaskCode(taskCode);
        long taskId = repository.saveRetryTask(task);

        assertArrayEquals(encode("128:" + taskCode + "key"), repository.getRetryTask(taskId).getActiveDedupKey());
        assertEquals(taskId, repository.saveRetryTask(task));
    }

    @Test
    void oraclePagination_appliesOffsetAfterOrdering() {
        initializeDatabase("oracle");
        long first = repository.saveRetryTask(task("page-a", 1));
        long second = repository.saveRetryTask(task("page-b", 1));
        com.smart.retry.mybatis.entity.query.RetryTaskQuery query =
                new com.smart.retry.mybatis.entity.query.RetryTaskQuery();
        query.setTaskCode("dedup-test");
        query.setStatusList(Collections.singletonList(RetryTaskStatus.WAITING.getCode()));
        query.setOffset(1);
        query.setLimit(1);
        java.util.List<RetryTaskDO> result = taskDao.selectByQuery(query);
        assertEquals(1, result.size());
        assertEquals(second, result.get(0).getId());
        assertNotEquals(first, result.get(0).getId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void nullOrBlankUniqueKey_doesNotParticipateInActiveDeduplication(String database) {
        initializeDatabase(database);
        for (String uniqueKey : new String[]{null, "", " ", "\t"}) {
            long first = repository.saveRetryTask(task(uniqueKey, 2));
            long second = repository.saveRetryTask(task(uniqueKey, 2));
            assertNotEquals(first, second);
            assertNull(repository.getRetryTask(first).getUniqueKey());
            assertNull(repository.getRetryTask(first).getActiveDedupKey());
            assertNull(repository.getRetryTask(second).getActiveDedupKey());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void mapperBlankUniqueKey_neverCreatesActiveDedupKey(String database) {
        initializeDatabase(database);
        for (String uniqueKey : new String[]{"", " ", "\t"}) {
            RetryTaskDO task = task(uniqueKey, 2);
            taskDao.insert(task);
            assertNull(repository.getRetryTask(task.getId()).getActiveDedupKey());
        }
    }

    @Test
    void createTask_usesCallerTransactionAndRollsBackWithBusinessFailure() {
        initializeDatabase("mysql");
        RetryTaskAccess access = new MybatisAccess(repository);
        RetryConfiguration configuration = new RetryConfiguration() {
            @Override
            public RetryTaskAccess getRetryTaskAcess() {
                return access;
            }

            @Override
            public Identifier getIdentifier() {
                return (taskCode, parameters) -> "operator-key";
            }

            @Override
            public SmartSerializer getSmartSerializer() {
                return null;
            }
        };
        container = new SimpleContainer(configuration, new SmartExecutorConfigure());
        SimpleRetryTaskOperator<Object> operator = new SimpleRetryTaskOperator<>(
                configuration, new SmartExecutorConfigure());
        RetryTaskBuilder<Object> builder = RetryTaskBuilder.of()
                .withTaskCode("operator-test")
                .withParam("payload")
                .withRetryNum(2)
                .withDelaySecond(60)
                .withIntervalSecond(1);

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            operator.createTask(builder);
            status.setRollbackOnly();
        });
        assertEquals(0, countActiveTasks("operator-key"));
        assertEquals(0, RetryTaskCache.size());

        Long committed = new TransactionTemplate(transactionManager).execute(status ->
                operator.createTask(builder));
        assertTrue(committed > 0);
        Long duplicateId = new TransactionTemplate(transactionManager).execute(status ->
                operator.createTask(builder));
        assertEquals(committed, duplicateId);
        assertEquals(1, countActiveTasks("operator-key"));
    }

    private void initializeDatabase(String database) {
        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.Statement statement = connection.createStatement()) {
            if ("oracle".equals(database)) {
                statement.execute("SET MODE Oracle");
                statement.execute("CREATE ALIAS \"SEQ_RETRY_TASK_ID.NEXTVAL\" FOR \"java.lang.System.nanoTime\"");
            }
            statement.execute("CREATE TABLE retry_task ("
                    + "id BIGINT"
                    + ("oracle".equals(database) ? "" : " GENERATED BY DEFAULT AS IDENTITY")
                    + " PRIMARY KEY,"
                    + "gmt_create TIMESTAMP NOT NULL, gmt_modified TIMESTAMP NOT NULL,"
                    + "sharding_key BIGINT NOT NULL, task_desc VARCHAR(128),"
                    + "task_code VARCHAR(128), parameters CLOB, attribute CLOB,"
                    + "status TINYINT NOT NULL, interval_second INT, delay_second INT,"
                    + "max_execute_time INT, next_plan_time TIMESTAMP, retry_num INT,"
                    + "creator VARCHAR(64), executor VARCHAR(64), origin_retry_num INT,"
                    + "current_log_id BIGINT, unique_key VARCHAR(64),"
                    + "next_plan_time_strategy INT, active_dedup_key VARBINARY(784),"
                    + "CONSTRAINT uk_retry_task_active_dedup UNIQUE (active_dedup_key))");
            statement.execute("CREATE SEQUENCE SEQ_RETRY_TASK_ID START WITH 100");
            statement.execute("CREATE TABLE retry_sharding ("
                    + "id BIGINT PRIMARY KEY, instance_id VARCHAR(128))");
            statement.execute("INSERT INTO retry_sharding (id, instance_id) VALUES (0, 'instance-a')");
        } catch (java.sql.SQLException ex) {
            throw new IllegalStateException(ex);
        }
        Configuration configuration;
        try (Reader config = org.apache.ibatis.io.Resources.getResourceAsReader(
                "smart-mybatis-config-" + database + ".xml")) {
            configuration = new org.apache.ibatis.builder.xml.XMLConfigBuilder(config).parse();
        } catch (java.io.IOException ex) {
            throw new IllegalStateException(ex);
        }
        configuration.addInterceptor(new H2DialectSqlPlugin());
        configuration.setEnvironment(new Environment(
                "test", new SpringManagedTransactionFactory(), dataSource));
        SqlSessionFactory sessionFactory = new SqlSessionFactoryBuilder().build(configuration);
        taskDao = new SqlSessionTemplate(sessionFactory).getMapper(RetryTaskDao.class);
        repository = new RetryTaskRepoImpl(taskDao);
    }

    private RetryConfiguration configuration(RetryTaskAccess access) {
        return new RetryConfiguration() {
            @Override
            public RetryTaskAccess getRetryTaskAcess() {
                return access;
            }

            @Override
            public Identifier getIdentifier() {
                return null;
            }

            @Override
            public SmartSerializer getSmartSerializer() {
                return null;
            }
        };
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void reviveDeadTask_resetsNextPlanTimeToCurrentTime(String database) throws Exception {
        initializeDatabase(database);
        RetryTaskDO task = task("revive-time-" + database, 1);
        task.setNextPlanTime(new Date(1000L));
        repository.saveRetryTask(task);
        RetryTaskDO claim = new RetryTaskDO();
        claim.setId(task.getId());
        claim.setExecutor("worker-a");
        claim.setNextPlanTime(new Date(2000L));
        claim.setExpectedRetryNum(1);
        claim.setShardingKey(0L);
        assertEquals(1, repository.claimRetryTask(claim));
        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.Statement statement = connection.createStatement()) {
            assertEquals(1, statement.executeUpdate(
                    "UPDATE retry_task SET gmt_modified = DATEADD('SECOND', -60, CURRENT_TIMESTAMP) WHERE id = "
                            + task.getId()));
        }
        long beforeRevive = System.currentTimeMillis();

        assertEquals(1, repository.reviveDeadRetryTask(task.getId(), new Date()));

        RetryTaskDO revived = repository.getRetryTask(task.getId());
        assertEquals(RetryTaskStatus.WAITING.getCode(), revived.getStatus());
        assertEquals(1, revived.getRetryNum());
        assertNull(revived.getExecutor());
        assertTrue(revived.getNextPlanTime().getTime() >= beforeRevive - 2000L,
                "复活必须更新旧计划时间，不能沿用历史到期时间");
        assertTrue(revived.getNextPlanTime().getTime() <= System.currentTimeMillis() + 2000L,
                "复活计划时间应接近当前数据库时间");
    }

    private void markTimedOut(long taskId) throws Exception {
        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.Statement statement = connection.createStatement()) {
            assertEquals(1, statement.executeUpdate(
                    "UPDATE retry_task SET gmt_modified = DATEADD('SECOND', -60, CURRENT_TIMESTAMP) WHERE id = "
                            + taskId));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void disableInvalidTask_atomicallyFailsAndClearsActiveDedupKey(String database) {
        initializeDatabase(database);
        RetryTaskDO task = task("invalid-schedule-" + database, 2);
        repository.saveRetryTask(task);
        RetryTaskDO disable = new RetryTaskDO();
        disable.setId(task.getId());
        disable.setRetryNum(2);
        disable.setAttribute("invalid retry schedule: overflow");

        assertEquals(1, repository.disableInvalidRetryTask(disable));

        RetryTaskDO persisted = repository.getRetryTask(task.getId());
        assertEquals(RetryTaskStatus.FAIL.getCode(), persisted.getStatus());
        assertEquals(0, persisted.getRetryNum());
        assertNull(persisted.getActiveDedupKey());
        assertNull(persisted.getExecutor());
        assertEquals("invalid retry schedule: overflow", persisted.getAttribute());
        assertEquals(0, repository.disableInvalidRetryTask(disable),
                "相同 retry_num 的重复停用必须被 CAS 守卫拒绝");
    }

    private int countActiveTasks(String uniqueKey) {
        com.smart.retry.mybatis.entity.query.RetryTaskQuery query =
                new com.smart.retry.mybatis.entity.query.RetryTaskQuery();
        query.setUniqueKey(uniqueKey);
        query.setStatusList(java.util.Arrays.asList(0, 1, 3));
        query.setMinRetryNum(1);
        return taskDao.countByQuery(query);
    }

    private RetryTaskDO task(String uniqueKey, int retryNum) {
        RetryTaskDO task = new RetryTaskDO();
        task.setTaskCode("dedup-test");
        task.setUniqueKey(uniqueKey);
        task.setStatus(RetryTaskStatus.WAITING.getCode());
        task.setRetryNum(retryNum);
        task.setOriginRetryNum(retryNum);
        task.setShardingKey(0L);
        task.setIntervalSecond(1);
        task.setDelaySecond(60);
        task.setNextPlanTime(new Date(System.currentTimeMillis() + 60000));
        task.setCreator("test");
        return task;
    }

    private static String repeat(char character, int count) {
        char[] characters = new char[count];
        java.util.Arrays.fill(characters, character);
        return new String(characters);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError(ex);
        }
    }
}
