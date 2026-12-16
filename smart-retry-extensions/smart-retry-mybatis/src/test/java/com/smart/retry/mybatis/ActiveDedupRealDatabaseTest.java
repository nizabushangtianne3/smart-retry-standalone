package com.smart.retry.mybatis;

import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.exception.DuplicateActiveRetryTaskException;
import com.smart.retry.mybatis.dao.RetryTaskDao;
import com.smart.retry.mybatis.entity.RetryTaskDO;
import com.smart.retry.mybatis.repo.impl.RetryTaskRepoImpl;
import org.apache.ibatis.builder.xml.XMLConfigBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.Reader;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.smart.retry.common.utils.ActiveDedupKeys.encode;
import static com.smart.retry.common.utils.ActiveDedupKeys.of;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 活动去重键在真实数据库上的验收。
 *
 * <p>{@link ActiveDedupTransactionTest} 用 H2 的 MySQL/PostgreSQL/Oracle 兼容模式
 * 加 SQL 改写插件来覆盖三套方言，但 H2 的锁语义、唯一冲突错误消息、字节列比较
 * 都与真实数据库不同。H2 兼容模式「三库参数化全绿」不能证明真库行为一致，
 * 尤其无法证明：
 *
 * <ul>
 *   <li>唯一索引冲突时，数据库返回的错误消息/SQLState 能被
 *       {@code RetryTaskRepoImpl.isUniqueConstraintViolation} 识别；</li>
 *   <li>第二个创建方确实阻塞到第一个事务提交，而不是立刻报错；</li>
 *   <li>活动键在 VARBINARY/BYTEA/BLOB 列上的字节精确比较与去重语义；</li>
 *   <li>事务回滚后唯一键能被下一个创建方重新获取。</li>
 * </ul>
 *
 * <p>本类通过环境变量指向真实实例执行同一套断言：
 * <ul>
 *   <li>{@code SMART_RETRY_IT_POSTGRES_URL} / {@code _USERNAME} / {@code _PASSWORD}</li>
 *   <li>{@code SMART_RETRY_IT_MYSQL_URL} / {@code _USERNAME} / {@code _PASSWORD}</li>
 *   <li>{@code SMART_RETRY_IT_ORACLE_URL} / {@code _USERNAME} / {@code _PASSWORD}</li>
 * </ul>
 * 未设置对应环境变量时整类跳过，不影响常规 CI。
 */
class ActiveDedupRealDatabaseTest {

    private static final String POSTGRES_URL = "SMART_RETRY_IT_POSTGRES_URL";
    private static final String POSTGRES_USER = "SMART_RETRY_IT_POSTGRES_USERNAME";
    private static final String POSTGRES_PASSWORD = "SMART_RETRY_IT_POSTGRES_PASSWORD";
    private static final String MYSQL_URL = "SMART_RETRY_IT_MYSQL_URL";
    private static final String MYSQL_USER = "SMART_RETRY_IT_MYSQL_USERNAME";
    private static final String MYSQL_PASSWORD = "SMART_RETRY_IT_MYSQL_PASSWORD";
    private static final String ORACLE_URL = "SMART_RETRY_IT_ORACLE_URL";
    private static final String ORACLE_USER = "SMART_RETRY_IT_ORACLE_USERNAME";
    private static final String ORACLE_PASSWORD = "SMART_RETRY_IT_ORACLE_PASSWORD";

    private DataSource dataSource;
    private DataSourceTransactionManager transactionManager;
    private RetryTaskRepoImpl repository;
    private RetryTaskDao taskDao;
    private ExecutorService workers;
    private DatabaseDialect databaseDialect;

    @BeforeEach
    void setUp() {
        workers = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void tearDown() throws Exception {
        workers.shutdownNow();
        assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        com.smart.retry.core.ShardingContextHolder.initShardingIndex(java.util.Collections.emptyList());
        com.smart.retry.core.RetryTaskCache.clear();
        if (dataSource != null) {
            try (java.sql.Connection connection = dataSource.getConnection();
                 java.sql.Statement statement = connection.createStatement()) {
                statement.executeUpdate("DELETE FROM retry_task");
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = POSTGRES_URL, matches = ".+")
    void postgresql_uniqueConflict_blocksUntilCommit_thenOnlyOneActiveTaskExists() throws Exception {
        initializePostgres();
        assertDuplicateInsertBlocksUntilCommit();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = MYSQL_URL, matches = ".+")
    void mysql_uniqueConflict_blocksUntilCommit_thenOnlyOneActiveTaskExists() throws Exception {
        initializeMysql();
        assertDuplicateInsertBlocksUntilCommit();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = POSTGRES_URL, matches = ".+")
    void postgresql_rollbackOfFirstCreator_releasesUniqueKeyForSecondCreator() throws Exception {
        initializePostgres();
        assertRollbackReleasesUniqueKey();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = MYSQL_URL, matches = ".+")
    void mysql_rollbackOfFirstCreator_releasesUniqueKeyForSecondCreator() throws Exception {
        initializeMysql();
        assertRollbackReleasesUniqueKey();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = ORACLE_URL, matches = ".+")
    void oracle_uniqueConflict_blocksUntilCommit_thenOnlyOneActiveTaskExists() throws Exception {
        initializeOracle();
        assertDuplicateInsertBlocksUntilCommit();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = ORACLE_URL, matches = ".+")
    void oracle_rollbackOfFirstCreator_releasesUniqueKeyForSecondCreator() throws Exception {
        initializeOracle();
        assertRollbackReleasesUniqueKey();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = POSTGRES_URL, matches = ".+")
    void postgresql_activeDedupKey_usesByteExactComparison() throws Exception {
        initializePostgres();
        assertActiveDedupKeyByteExact();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = MYSQL_URL, matches = ".+")
    void mysql_activeDedupKey_usesByteExactComparison() throws Exception {
        initializeMysql();
        assertActiveDedupKeyByteExact();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = ORACLE_URL, matches = ".+")
    void oracle_activeDedupKey_usesByteExactComparison() throws Exception {
        initializeOracle();
        assertActiveDedupKeyByteExact();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = POSTGRES_URL, matches = ".+")
    void postgresql_terminalTransition_releasesActiveDedupKey() throws Exception {
        initializePostgres();
        assertTerminalTransitionReleasesKey();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = MYSQL_URL, matches = ".+")
    void mysql_terminalTransition_releasesActiveDedupKey() throws Exception {
        initializeMysql();
        assertTerminalTransitionReleasesKey();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = ORACLE_URL, matches = ".+")
    void oracle_terminalTransition_releasesActiveDedupKey() throws Exception {
        initializeOracle();
        assertTerminalTransitionReleasesKey();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = POSTGRES_URL, matches = ".+")
    void postgresql_unicodeBusinessKey_deduplicatesByCodePointLength() throws Exception {
        initializePostgres();
        assertUnicodeBusinessKey();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = MYSQL_URL, matches = ".+")
    void mysql_unicodeBusinessKey_deduplicatesByCodePointLength() throws Exception {
        initializeMysql();
        assertUnicodeBusinessKey();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = ORACLE_URL, matches = ".+")
    void oracle_unicodeBusinessKey_deduplicatesByCodePointLength() throws Exception {
        initializeOracle();
        assertUnicodeBusinessKey();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = POSTGRES_URL, matches = ".+")
    void postgresql_legacyActivityKey_isReusedOnlyWithExactBusinessFields() throws Exception {
        initializePostgres();
        assertLegacyActivityKey();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = MYSQL_URL, matches = ".+")
    void mysql_legacyActivityKey_isReusedOnlyWithExactBusinessFields() throws Exception {
        initializeMysql();
        assertLegacyActivityKey();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = ORACLE_URL, matches = ".+")
    void oracle_legacyActivityKey_isReusedOnlyWithExactBusinessFields() throws Exception {
        initializeOracle();
        assertLegacyActivityKey();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = POSTGRES_URL, matches = ".+")
    void postgresql_ambiguousLegacyBusinessPairs_stayIndependent() throws Exception {
        initializePostgres();
        assertAmbiguousLegacyBusinessPairs();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = MYSQL_URL, matches = ".+")
    void mysql_ambiguousLegacyBusinessPairs_stayIndependent() throws Exception {
        initializeMysql();
        assertAmbiguousLegacyBusinessPairs();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = ORACLE_URL, matches = ".+")
    void oracle_ambiguousLegacyBusinessPairs_stayIndependent() throws Exception {
        initializeOracle();
        assertAmbiguousLegacyBusinessPairs();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = POSTGRES_URL, matches = ".+")
    void postgresql_supplementaryUnicode_usesSameCharacterLengthAsSql() throws Exception {
        initializePostgres();
        assertSupplementaryUnicode();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = MYSQL_URL, matches = ".+")
    void mysql_supplementaryUnicode_usesSameCharacterLengthAsSql() throws Exception {
        initializeMysql();
        assertSupplementaryUnicode();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = ORACLE_URL, matches = ".+")
    void oracle_supplementaryUnicode_usesSameCharacterLengthAsSql() throws Exception {
        initializeOracle();
        assertSupplementaryUnicode();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = POSTGRES_URL, matches = ".+")
    void postgresql_boundaryBusinessKey_isReusedUsingExactActivityKey() throws Exception {
        initializePostgres();
        assertBoundaryBusinessKey();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = MYSQL_URL, matches = ".+")
    void mysql_boundaryBusinessKey_isReusedUsingExactActivityKey() throws Exception {
        initializeMysql();
        assertBoundaryBusinessKey();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = ORACLE_URL, matches = ".+")
    void oracle_boundaryBusinessKey_isReusedUsingExactActivityKey() throws Exception {
        initializeOracle();
        assertBoundaryBusinessKey();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = POSTGRES_URL, matches = ".+")
    void postgresql_blankUniqueKey_doesNotParticipateInDeduplication() throws Exception {
        initializePostgres();
        assertBlankUniqueKey();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = MYSQL_URL, matches = ".+")
    void mysql_blankUniqueKey_doesNotParticipateInDeduplication() throws Exception {
        initializeMysql();
        assertBlankUniqueKey();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = ORACLE_URL, matches = ".+")
    void oracle_blankUniqueKey_doesNotParticipateInDeduplication() throws Exception {
        initializeOracle();
        assertBlankUniqueKey();
    }

    private void assertDuplicateInsertBlocksUntilCommit() throws Exception {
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
                "真实库的唯一冲突必须被识别为领域冲突异常，实际类型="
                        + (secondFailure.get() == null ? "null" : secondFailure.get().getClass().getName())
                        + "，原始异常=" + rootMessage(secondFailure.get()));
        assertEquals(1, countActiveTasks("same-key"));
        assertTrue(firstId.get() > 0);
    }

    private void assertRollbackReleasesUniqueKey() throws Exception {
        CountDownLatch inserted = new CountDownLatch(1);
        CountDownLatch rollback = new CountDownLatch(1);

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
            return new TransactionTemplate(transactionManager).execute(status ->
                    repository.saveRetryTask(task("rollback-key", 3)));
        });

        assertTrue(inserted.await(5, TimeUnit.SECONDS));
        rollback.countDown();
        first.get(10, TimeUnit.SECONDS);

        long secondTaskId = second.get(10, TimeUnit.SECONDS);
        assertTrue(secondTaskId > 0, "回滚后第二个创建方必须拿到有效任务 ID");
        assertEquals(secondTaskId, repository.saveRetryTask(task("rollback-key", 3)),
                "回滚后活动键必须已被第二个创建方占用，后续创建只能幂等复用");
        assertEquals(1, countActiveTasks("rollback-key"));
    }

    private void assertActiveDedupKeyByteExact() throws Exception {
        long first = repository.saveRetryTask(task("byte-key", 2));
        RetryTaskDO persisted = repository.getRetryTask(first);
        assertArrayEquals(encode(of("dedup-test", "byte-key")), persisted.getActiveDedupKey(),
                "活动键必须按 UTF-8 字节精确落库");

        // 同码点数但不同码位组合的业务键不得互相去重：
        // "é" 的组合形式（U+0065 U+0301）与预组合形式（U+00E9）码点数不同，
        // 长度前缀必须区分两者，否则会出现误去重。
        RetryTaskDO combining = task("byte-key-"
                + new String(Character.toChars(0x00E9)), 2);
        combining.setTaskCode("dedup-test");
        long combiningId = repository.saveRetryTask(combining);
        assertNotEquals(first, combiningId);

        // 完全相同的业务键必须命中原任务（幂等复用），不能新建。
        assertEquals(first, repository.saveRetryTask(task("byte-key", 2)));
        assertEquals(1, countActiveTasks("byte-key"));
    }

    private void assertTerminalTransitionReleasesKey() throws Exception {
        com.smart.retry.common.RetryTaskAccess access =
                new com.smart.retry.mybatis.access.MybatisAccess(repository);
        long first = repository.saveRetryTask(task("lifecycle-key", 2));
        assertEquals(1, access.claimRetryTask(first, "worker-a", new Date(), 0L, 2));
        assertEquals(1, access.markRetryTaskTerminal(first, RetryTaskStatus.FAIL.getCode(),
                "worker-a", 1, new Date(), null));
        assertEquals(first, repository.saveRetryTask(task("lifecycle-key", 2)),
                "失败但仍有重试次数时活动键必须保留");

        assertEquals(1, access.claimRetryTask(first, "worker-b", new Date(), 0L, 1));
        assertEquals(1, access.markRetryTaskTerminal(first, RetryTaskStatus.SUCCESS.getCode(),
                "worker-b", 0, new Date(), null));
        assertNull(repository.getRetryTask(first).getActiveDedupKey(),
                "终态必须释放活动键");

        long second = repository.saveRetryTask(task("lifecycle-key", 1));
        assertNotEquals(first, second, "终态释放后必须允许开启新一轮活动任务");
        assertEquals(1, countActiveTasks("lifecycle-key"));
    }

    private void assertUnicodeBusinessKey() throws Exception {
        // 码点数前缀必须与数据库侧 CHAR_LENGTH 口径一致：
        // 中文 taskCode 的码点数小于 UTF-8 字节数，若按字节数算前缀就会与
        // SQL 侧 CHAR_LENGTH 口径错位，导致去重键与唯一索引口径不一致。
        RetryTaskDO chinese = task("键值", 2);
        chinese.setTaskCode("任务编码");
        long chineseId = repository.saveRetryTask(chinese);
        assertArrayEquals(encode(of("任务编码", "键值")),
                repository.getRetryTask(chineseId).getActiveDedupKey());
        assertEquals(chineseId, repository.saveRetryTask(chinese));

        // 任务编码与唯一键的拼接边界必须无歧义：
        // ("ab", "c") 与 ("a", "bc") 若不加长度前缀会拼成同一个字符串。
        RetryTaskDO ambiguous = task("bc", 2);
        ambiguous.setTaskCode("a");
        long ambiguousId = repository.saveRetryTask(ambiguous);
        assertNotEquals(chineseId, ambiguousId);
        assertEquals(ambiguousId, repository.saveRetryTask(ambiguous));
    }

    /**
     * 旧格式活动键（无长度前缀）必须在真库上仍能被识别并幂等复用，
     * 且只能被完全相同的业务字段复用：旧键 "task_code:unique_key" 本身有歧义，
     * ("a", "b:c") 与 ("a:b", "c") 拼出同一个字符串，但它们是两个不同的业务键。
     */
    private void assertLegacyActivityKey() throws Exception {
        long legacyId = repository.saveRetryTask(task("legacy-key", 2));
        overwriteActiveDedupKey(legacyId, "dedup-test:legacy-key");

        assertEquals(legacyId, repository.saveRetryTask(task("legacy-key", 2)),
                "完全相同的业务字段必须复用旧格式活动键对应任务");

        long otherId = repository.saveRetryTask(task("b:c", 2));
        overwriteActiveDedupKey(otherId, "a:b:c");

        RetryTaskDO differentBusinessKey = task("c", 2);
        differentBusinessKey.setTaskCode("a:b");
        long secondId = repository.saveRetryTask(differentBusinessKey);
        assertNotEquals(otherId, secondId,
                "旧格式键发生歧义时，不同业务字段不得互相复用对方任务");
    }

    private void assertAmbiguousLegacyBusinessPairs() throws Exception {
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
    }

    /**
     * 补充平面字符（代理对）必须与数据库侧 CHAR_LENGTH 口径一致：
     * Java 侧按码点计数得 128，SQL 侧 CHAR_LENGTH 也必须得 128；
     * 若任一侧按 UTF-16 code unit 计数就会错位成 256，活动键与唯一索引口径不一致。
     */
    private void assertSupplementaryUnicode() throws Exception {
        // 用码点构造而不是直接写 emoji 字面量：源码文件经过不同平台编码链路时
        // 代理对可能被替换成 '?'，用码点拼装可以保证测试在任何环境下都拿到
        // 真正的补充平面字符。
        String taskCode = repeatCodePoint(0x1F600, 128);
        RetryTaskDO task = task("key", 1);
        task.setTaskCode(taskCode);
        long taskId = repository.saveRetryTask(task);

        assertArrayEquals(encode("128:" + taskCode + "key"),
                repository.getRetryTask(taskId).getActiveDedupKey(),
                "补充平面字符的活动键长度前缀必须按码点计数");
        assertEquals(taskId, repository.saveRetryTask(task));

        // 真正的跨侧口径校验：让数据库自己算 CHAR_LENGTH，与 Java 侧写入的
        // 长度前缀逐字节比对。H2 兼容模式无法证明这一点，必须在真库上跑。
        assertEquals(128, databaseCharLength(taskCode),
                "数据库侧 CHAR_LENGTH 必须与 Java 侧码点计数一致");
        // 迁移脚本会按 CHAR_LENGTH(LEFT(task_code,128)) 口径重建活动键；
        // 该口径算出的字节串必须与运行时 Java 侧写入的字节串完全相同，
        // 否则老库回填后的活动键与新写入的活动键不是同一个值，
        // 同一业务键会绕过唯一索引，产生重复活动任务。
        assertArrayEquals(databaseComputedActiveKey(taskCode, "key"),
                storedActiveDedupKey(taskId),
                "迁移脚本口径重建的活动键必须与库中实际存储的活动键逐字节相同");
    }

    /**
     * 用数据库自己的 CHAR_LENGTH 语义计算任务编码长度。
     *
     * <p>PostgreSQL 的 CHAR_LENGTH 与 MySQL 的 CHAR_LENGTH 都按字符（码点）计数，
     * 不是 UTF-16 code unit；这正是 Java 侧 {@code codePointCount} 要对齐的口径。
     */
    private int databaseCharLength(String value) throws Exception {
        String sql = databaseDialect == DatabaseDialect.ORACLE
                ? "SELECT LENGTH(?) FROM DUAL"
                : "SELECT CHAR_LENGTH(?)";
        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, value);
            try (java.sql.ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                return result.getInt(1);
            }
        }
    }

    /**
     * 用数据库侧的 CHAR_LENGTH 口径重建活动键，与迁移脚本回填逻辑一致。
     */
    private byte[] databaseComputedActiveKey(String taskCode, String uniqueKey) throws Exception {
        String sql;
        if (databaseDialect == DatabaseDialect.POSTGRESQL) {
            sql = "SELECT convert_to(CAST(CHAR_LENGTH(?) AS text) || ':' || ? || ?, 'UTF8')";
        } else if (databaseDialect == DatabaseDialect.ORACLE) {
            sql = "SELECT UTL_RAW.CAST_TO_RAW(LENGTH(SUBSTR(?, 1, 128)) || ':' || SUBSTR(?, 1, 128)"
                    + " || SUBSTR(?, 1, 64)) FROM DUAL";
        } else {
            sql = "SELECT CONCAT(CHAR_LENGTH(?), ':', ?, ?)";
        }
        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, taskCode);
            statement.setString(2, taskCode);
            statement.setString(3, uniqueKey);
            try (java.sql.ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                return result.getBytes(1);
            }
        }
    }

    /**
     * 直接读回库中实际存储的活动键字节。
     */
    private byte[] storedActiveDedupKey(long taskId) throws Exception {
        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.PreparedStatement statement = connection.prepareStatement(
                     "SELECT active_dedup_key FROM retry_task WHERE id = ?")) {
            statement.setLong(1, taskId);
            try (java.sql.ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                return result.getBytes(1);
            }
        }
    }

    private void assertBoundaryBusinessKey() throws Exception {
        RetryTaskDO task = task(repeat('u', 64), 1);
        task.setTaskCode(repeat('t', 128));
        long first = repository.saveRetryTask(task);

        RetryTaskDO duplicate = task(repeat('u', 64), 1);
        duplicate.setTaskCode(repeat('t', 128));

        assertEquals(first, repository.saveRetryTask(duplicate));
        assertEquals(1, countActiveTasks(repeat('u', 64)));
    }

    private void assertBlankUniqueKey() throws Exception {
        for (String uniqueKey : new String[]{null, "", " ", "\t"}) {
            long first = repository.saveRetryTask(task(uniqueKey, 2));
            long second = repository.saveRetryTask(task(uniqueKey, 2));
            assertNotEquals(first, second, "空白 uniqueKey 不得参与活动去重");
            assertNull(repository.getRetryTask(first).getActiveDedupKey());
            assertNull(repository.getRetryTask(second).getActiveDedupKey());
        }
    }

    private void initializePostgres() {
        DriverManagerDataSource source = new DriverManagerDataSource();
        source.setDriverClassName("org.postgresql.Driver");
        source.setUrl(System.getenv(POSTGRES_URL));
        source.setUsername(System.getenv(POSTGRES_USER));
        source.setPassword(System.getenv(POSTGRES_PASSWORD));
        bind(source, DatabaseDialect.POSTGRESQL);
    }

    private void initializeMysql() {
        DriverManagerDataSource source = new DriverManagerDataSource();
        source.setDriverClassName("com.mysql.cj.jdbc.Driver");
        source.setUrl(System.getenv(MYSQL_URL));
        source.setUsername(System.getenv(MYSQL_USER));
        source.setPassword(System.getenv(MYSQL_PASSWORD));
        bind(source, DatabaseDialect.MYSQL);
    }

    private void initializeOracle() {
        DriverManagerDataSource source = new DriverManagerDataSource();
        source.setDriverClassName("oracle.jdbc.OracleDriver");
        source.setUrl(System.getenv(ORACLE_URL));
        source.setUsername(System.getenv(ORACLE_USER));
        source.setPassword(System.getenv(ORACLE_PASSWORD));
        bind(source, DatabaseDialect.ORACLE);
    }

    private void bind(DataSource source, DatabaseDialect dialect) {
        dataSource = source;
        transactionManager = new DataSourceTransactionManager(source);
        databaseDialect = dialect;
        seedShardingRow();
        com.smart.retry.core.ShardingContextHolder.initShardingIndex(
                java.util.Collections.singletonList(0L));
        Configuration configuration;
        try (Reader config = org.apache.ibatis.io.Resources.getResourceAsReader(
                "smart-mybatis-config-" + dialect.name().toLowerCase(java.util.Locale.ROOT) + ".xml")) {
            configuration = new XMLConfigBuilder(config).parse();
        } catch (java.io.IOException ex) {
            throw new IllegalStateException(ex);
        }
        configuration.setEnvironment(new Environment(
                "real-db", new SpringManagedTransactionFactory(), source));
        SqlSessionFactory sessionFactory = new SqlSessionFactoryBuilder().build(configuration);
        taskDao = new SqlSessionTemplate(sessionFactory).getMapper(RetryTaskDao.class);
        repository = new RetryTaskRepoImpl(taskDao);
    }

    /**
     * 真实库里必须存在分片持有者记录：认领与终态写入都会按 sharding_key
     * 校验当前实例是否持有该分片，没有分片记录时所有写入都会被拒绝。
     *
     * <p>列集合按三份官方 DDL 的公共交集写入（id/instance_id 必填，
     * gmt_create/status 在 PostgreSQL 与 MySQL 的 DDL 里是 NOT NULL）。
     */
    private void seedShardingRow() {
        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM retry_sharding WHERE id = 0");
            String insert;
            if (databaseDialect == DatabaseDialect.POSTGRESQL) {
                insert = "INSERT INTO retry_sharding "
                        + "(id, gmt_create, status, instance_id) OVERRIDING SYSTEM VALUE "
                        + "VALUES (0, CURRENT_TIMESTAMP, 1, 'instance-a')";
            } else if (databaseDialect == DatabaseDialect.ORACLE) {
                insert = "INSERT INTO retry_sharding "
                        + "(id, gmt_create, status, instance_id) "
                        + "VALUES (0, SYSDATE, 1, 'instance-a')";
            } else {
                insert = "INSERT INTO retry_sharding "
                        + "(id, gmt_create, status, instance_id) "
                        + "VALUES (0, CURRENT_TIMESTAMP, 1, 'instance-a')";
            }
            statement.executeUpdate(insert);
        } catch (java.sql.SQLException ex) {
            throw new IllegalStateException("cannot seed retry_sharding row: "
                    + ex.getMessage() + " (SQLState=" + ex.getSQLState()
                    + ", code=" + ex.getErrorCode() + ")", ex);
        }
    }

    private int countActiveTasks(String uniqueKey) {
        com.smart.retry.mybatis.entity.query.RetryTaskQuery query =
                new com.smart.retry.mybatis.entity.query.RetryTaskQuery();
        query.setUniqueKey(uniqueKey);
        query.setStatusList(Arrays.asList(0, 1, 3));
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

    private static String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current != null && current.getCause() != null) {
            current = current.getCause();
        }
        return current == null ? "null" : current.getClass().getName() + ": " + current.getMessage();
    }

    private static String repeat(char character, int count) {
        char[] characters = new char[count];
        java.util.Arrays.fill(characters, character);
        return new String(characters);
    }

    /**
     * 按 Unicode 码点重复构造字符串，用于生成补充平面字符（如 emoji）。
     *
     * <p>不直接写 emoji 字面量：源码经过不同平台的编码链路时，代理对可能被
     * 替换成 '?'，用码点拼装可保证任何环境下都拿到真正的补充平面字符。
     */
    private static String repeatCodePoint(int codePoint, int count) {
        StringBuilder builder = new StringBuilder(count * 2);
        for (int index = 0; index < count; index++) {
            builder.appendCodePoint(codePoint);
        }
        return builder.toString();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError(ex);
        }
    }

    private void overwriteActiveDedupKey(long taskId, String value) throws Exception {
        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.PreparedStatement statement = connection.prepareStatement(
                     "UPDATE retry_task SET active_dedup_key = ? WHERE id = ?")) {
            statement.setBytes(1, encode(value));
            statement.setLong(2, taskId);
            statement.executeUpdate();
        }
    }

    private enum DatabaseDialect {
        POSTGRESQL,
        MYSQL,
        ORACLE
    }
}
