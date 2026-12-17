package com.smart.retry.mybatis;

import com.smart.retry.mybatis.dao.RetryShardingDao;
import com.smart.retry.mybatis.dao.RetryTaskDao;
import org.apache.ibatis.builder.xml.XMLConfigBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.Reader;
import java.lang.reflect.Method;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @Author smart-retry
 * @Version DatabaseMapperConfigurationTest.java, v 0.1 2026年12月12日 22:00 smart-retry
 * @Description: 校验三种数据库配置均可解析且完整绑定持久化 DAO
 */
class DatabaseMapperConfigurationTest {

    private static final String RETRY_TASK = "retry-task-mapper.xml";

    private static final String RETRY_SHARDING = "retry-sharding-mapper.xml";

    private static final Pattern CONDITION_PATTERN = Pattern.compile("<if\\s+test=\"([^\"]+)\"");

    @Test
    void mysqlConfigurationBindsAllDaoMethods() throws Exception {
        assertDatabaseConfiguration("mysql");
    }

    @Test
    void postgresqlConfigurationBindsAllDaoMethods() throws Exception {
        assertDatabaseConfiguration("postgresql");
    }

    @Test
    void oracleConfigurationBindsAllDaoMethods() throws Exception {
        assertDatabaseConfiguration("oracle");
    }

    @Test
    void oracleMappersUseOracle11gPagination() throws IOException {
        for (String mapper : new String[]{RETRY_TASK, RETRY_SHARDING}) {
            String sql = mapperText("oracle", mapper).toUpperCase();
            assertFalse(sql.contains("FETCH FIRST"), () -> mapper + " 使用了 Oracle 12c FETCH FIRST");
            assertFalse(sql.contains("FETCH NEXT"), () -> mapper + " 使用了 Oracle 12c FETCH NEXT");
            assertFalse(sql.contains("OFFSET #{OFFSET}"), () -> mapper + " 使用了 Oracle 12c OFFSET");
            assertTrue(sql.contains("ROWNUM"), () -> mapper + " 缺少 Oracle 11g ROWNUM 分页");
        }
    }

    @Test
    void oracleScrambleDeadShardingDoesNotQualifyUpdateTargets() throws IOException {
        // 仅校验 SQL 结构，不代表已在真实 Oracle 实例执行。
        String mapper = mapperText("oracle", "retry-sharding-mapper.xml");
        String update = mapper.substring(mapper.indexOf("<update id=\"scrambleDeadSharding\""),
                mapper.indexOf("</update>", mapper.indexOf("<update id=\"scrambleDeadSharding\"")));

        assertTrue(update.contains("UPDATE retry_sharding rs"));
        assertTrue(update.contains("status = #{status,jdbcType=TINYINT}"));
        assertTrue(update.contains("instance_id = #{instanceId,jdbcType=VARCHAR}"));
        assertTrue(update.contains("last_heartbeat = SYSDATE"));
        assertFalse(update.contains("rs.status ="));
        assertFalse(update.contains("rs.instance_id ="));
        assertFalse(update.contains("rs.last_heartbeat ="));
    }

    @Test
    void oracleWriteStatementsDeclareJdbcTypesForNullableParameters() throws IOException {
        assertWriteStatementsDeclareJdbcTypes(
                mapperText("oracle", "retry-task-mapper.xml"),
                "retry-task-mapper.xml");
        assertWriteStatementsDeclareJdbcTypes(
                mapperText("oracle", "retry-sharding-mapper.xml"),
                "retry-sharding-mapper.xml");
    }

    private void assertWriteStatementsDeclareJdbcTypes(String mapper, String mapperName) {
        java.util.regex.Matcher statements = java.util.regex.Pattern
                .compile("<(insert|update|delete)\\s+id=\"([^\"]+)\"(.*?)</\\1>", java.util.regex.Pattern.DOTALL)
                .matcher(mapper);
        assertTrue(statements.find(), () -> mapperName + " 缺少写入语句");
        do {
            String statementBody = statements.group(3);
            String statementId = statements.group(2);
            java.util.regex.Matcher bindings = java.util.regex.Pattern
                    .compile("#\\{([^}]+)}")
                    .matcher(statementBody);
            while (bindings.find()) {
                String binding = bindings.group(1);
                // <if test="x != null"> 内的绑定只在非空时渲染，MyBatis 不会走 setNull，可豁免
                boolean guardedByNullTest = statementBody.substring(0, bindings.start())
                        .matches("(?s).*<if\\s+test=\"[^\"]*!=\\s*null[^\"]*\"\\s*>[^<]*$");
                assertTrue(binding.contains("jdbcType=") || guardedByNullTest,
                        () -> mapperName + " 的 " + statementId + " 节点绑定 " + binding
                                + " 未声明 jdbcType 且不受 null 判断保护，Oracle 绑定 NULL 会报 ORA-17004");
            }
        } while (statements.find());
    }

    @Test
    void genericUpdatePersistsBusinessKeyInEveryDatabase() throws IOException {
        for (String database : new String[]{"mysql", "postgresql", "oracle"}) {
            String mapper = mapperText(database, "retry-task-mapper.xml");
            String update = mapper.substring(mapper.indexOf("<update id=\"update\""),
                    mapper.indexOf("</update>", mapper.indexOf("<update id=\"update\"")));
            assertTrue(update.contains("unique_key = #{uniqueKey"),
                    () -> database + " 泛更新没有持久化 unique_key");
        }
    }

    @Test
    void everyDatabaseBindsActivityKeyAsParameter() throws IOException {
        for (String database : new String[]{"mysql", "postgresql", "oracle"}) {
            String mapper = mapperText(database, "retry-task-mapper.xml");
            String insert = mapper.substring(mapper.indexOf("<insert id=\"insert\""),
                    mapper.indexOf("</insert>", mapper.indexOf("<insert id=\"insert\"")));
            String update = mapper.substring(mapper.indexOf("<update id=\"update\""),
                    mapper.indexOf("</update>", mapper.indexOf("<update id=\"update\"")));

            assertTrue(insert.contains("#{activeDedupKey,jdbcType=VARBINARY}"),
                    () -> database + " 插入必须绑定 Java 侧计算的活动去重键");
            assertTrue(update.contains("#{activeDedupKey,jdbcType=VARBINARY}"),
                    () -> database + " 泛更新必须绑定 Java 侧计算的活动去重键");
            assertFalse(insert.contains("USING utf8mb4"), () -> database + " 不得在 SQL 内做字符集转换");
            assertFalse(update.contains("USING utf8mb4"), () -> database + " 不得在 SQL 内做字符集转换");
        }
    }

    @Test
    void terminalTransitionsConditionallyRetainActivityKey() throws IOException {
        for (String database : new String[]{"mysql", "postgresql", "oracle"}) {
            String mapper = mapperText(database, "retry-task-mapper.xml");
            String markTerminal = mapper.substring(mapper.indexOf("<update id=\"markTerminal\""),
                    mapper.indexOf("</update>", mapper.indexOf("<update id=\"markTerminal\"")));
            assertTrue(markTerminal.contains("active_dedup_key = CASE WHEN"),
                    () -> database + " 终态写入必须按剩余次数决定是否保留活动去重键");
            assertFalse(markTerminal.contains("#{activeDedupKey,"),
                    () -> database + " 终态写入不得绑定调用方活动去重键");
        }
    }

    @Test
    void disableInvalidTaskClearsActivityKey() throws IOException {
        for (String database : new String[]{"mysql", "postgresql", "oracle"}) {
            String mapper = mapperText(database, "retry-task-mapper.xml");
            String disable = mapper.substring(mapper.indexOf("<update id=\"disableInvalidTask\""),
                    mapper.indexOf("</update>", mapper.indexOf("<update id=\"disableInvalidTask\"")));
            assertTrue(disable.contains("active_dedup_key = NULL"),
                    () -> database + " 停用任务必须清空活动去重键");
        }
    }

    @Test
    void claimAndRevivePreserveActivityKey() throws IOException {
        for (String database : new String[]{"mysql", "postgresql", "oracle"}) {
            String mapper = mapperText(database, "retry-task-mapper.xml");
            assertTrue(mapper.contains("active_dedup_key = active_dedup_key"),
                    () -> database + " 认领与复活必须保留已有活动去重键");
        }
    }

    /**
     * 三方言的 {@code <if test>} 条件序列必须逐条一致。
     *
     * <p>方言必需差异（LIMIT/ROWNUM 分页、CONCAT/|| 拼接、rs. 限定、SYSDATE/NOW()、
     * selectKey 取序列、jdbcType 注解）都落在 SQL 表达式层，而查询与更新的**条件集合**
     * 必须完全相同：给 MySQL 加一个过滤条件却漏改 Oracle，会让 Oracle 返回超集行，
     * 这类回归现有断言式守卫只在"该条件已被某个 H2 用例走到"时才暴露，而简版 H2 表
     * 的列很少，多数分支走不到。条件序列比对把"只改一方言"变成立即失败。
     */
    @Test
    void conditionalPredicatesAreIdenticalAcrossDatabases() throws IOException {
        for (String mapper : new String[]{"retry-task-mapper.xml", "retry-sharding-mapper.xml"}) {
            String mysql = conditionSignature("mysql", mapper);
            String oracle = conditionSignature("oracle", mapper);
            String postgresql = conditionSignature("postgresql", mapper);

            assertEquals(mysql, oracle, () -> "oracle 的 " + mapper + " 查询条件与 mysql 不一致");
            assertEquals(mysql, postgresql, () -> "postgresql 的 " + mapper + " 查询条件与 mysql 不一致");
        }
    }

    /**
     * 归一化后三方言的 {@code update} 语句必须等价。
     *
     * <p>归一化吸收的都是方言必需的表达差异：XML 注释、{@code --} 行注释、
     * {@code jdbcType=} 注解、{@code SYSDATE}/{@code NOW()}/{@code now()} 时间函数。
     * 吸收之后若仍不等，说明某一方言真的多写/漏写了列或条件。
     */
    @Test
    void genericUpdateIsEquivalentAcrossDatabases() throws IOException {
        String mysql = normalisedStatement("mysql", RETRY_TASK, "update");
        String oracle = normalisedStatement("oracle", RETRY_TASK, "update");
        String postgresql = normalisedStatement("postgresql", RETRY_TASK, "update");

        assertEquals(mysql, oracle, () -> "oracle 的泛更新与 mysql 不等价");
        assertEquals(mysql, postgresql, () -> "postgresql 的泛更新与 mysql 不等价");
    }

    private String mapperText(String database, String mapper) throws IOException {
        Path source = Path.of("src", "main", "resources", database, mapper);
        if (Files.exists(source)) {
            return Files.readString(source, StandardCharsets.UTF_8);
        }
        return Files.readString(Path.of("target", "classes", database, mapper), StandardCharsets.UTF_8);
    }

    /**
     * 提取 mapper 内全部 {@code <if test>} 条件，按出现顺序压成签名。
     *
     * <p>条件文本自身也做空白归一，避免格式化差异造成假红。
     */
    private String conditionSignature(String database, String mapper) throws IOException {
        StringBuilder signature = new StringBuilder();
        Matcher matcher = CONDITION_PATTERN.matcher(mapperText(database, mapper));
        while (matcher.find()) {
            if (signature.length() > 0) {
                signature.append('\n');
            }
            signature.append(matcher.group(1).replaceAll("\\s+", " ").trim());
        }
        return signature.toString();
    }

    /**
     * 取指定语句片段并归一化掉方言必需差异，用于跨方言等价比对。
     *
     * <p>归一化规则（每条都只吸收真实存在的方言必需差异，不做模糊匹配）：
     * <ol>
     *   <li>去 XML 注释 {@code <!-- -->}：Oracle 分支带大量说明性注释；</li>
     *   <li>去 {@code --} 行注释：Oracle 在赋值后写「-- 替换 CURRENT_TIMESTAMP」；</li>
     *   <li>去 {@code jdbcType=} 注解：Oracle 必须为可空参数显式声明，另两方言不需要；</li>
     *   <li>时间函数统一为 {@code CURRENT_TIMESTAMP}：SYSDATE / NOW() / now() 三种写法等价；</li>
     *   <li>压缩连续空白：排版差异不构成语义差异。</li>
     * </ol>
     */
    private String normalisedStatement(String database, String mapper, String statementId) throws IOException {
        String text = mapperText(database, mapper);
        int start = text.indexOf("<" + statementId + " id=\"" + statementId + "\"");
        if (start < 0) {
            throw new AssertionError(database + " 的 " + mapper + " 缺少语句 " + statementId);
        }
        int end = text.indexOf("</" + statementId + ">", start);
        if (end < 0) {
            throw new AssertionError(database + " 的 " + mapper + " 语句 " + statementId + " 未闭合");
        }
        return normaliseDialectDifferences(text.substring(start, end + statementId.length() + 3));
    }

    private String normaliseDialectDifferences(String segment) {
        String normalised = segment.replaceAll("(?s)<!--.*?-->", " ");
        normalised = normalised.replaceAll("--[^\n]*", " ");
        normalised = normalised.replaceAll("\\s*,\\s*jdbcType=\\w+", " ");
        normalised = normalised.replaceAll("SYSDATE", "CURRENT_TIMESTAMP");
        normalised = normalised.replaceAll("(?i)\\bnow\\(\\)", "CURRENT_TIMESTAMP");
        normalised = CONDITION_PATTERN.matcher(normalised)
                .replaceAll(match -> "<if test=\"" + match.group(1).replaceAll("\\s+", " ").trim() + "\">");
        return normalised.replaceAll("\\s+", " ").trim();
    }

    private void assertDatabaseConfiguration(String database) throws Exception {
        String resource = "smart-mybatis-config-" + database + ".xml";
        try (Reader reader = Resources.getResourceAsReader(resource)) {
            Configuration configuration = new XMLConfigBuilder(reader).parse();
            assertDaoMethodsBound(configuration, database, RetryTaskDao.class);
            assertDaoMethodsBound(configuration, database, RetryShardingDao.class);
        }
    }

    private void assertDaoMethodsBound(Configuration configuration, String database, Class<?> daoClass) {
        for (Method method : daoClass.getDeclaredMethods()) {
            String statementId = daoClass.getName() + "." + method.getName();
            assertTrue(configuration.hasStatement(statementId),
                    () -> database + " 缺少 DAO 映射: " + statementId);
        }
    }
}
