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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @Author smart-retry
 * @Version DatabaseMapperConfigurationTest.java, v 0.1 2026年12月12日 22:00 smart-retry
 * @Description: 校验三种数据库配置均可解析且完整绑定持久化 DAO
 */
class DatabaseMapperConfigurationTest {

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
        for (String mapper : new String[]{"retry-task-mapper.xml", "retry-sharding-mapper.xml"}) {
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
    private String mapperText(String database, String mapper) throws IOException {
        Path source = Path.of("src", "main", "resources", database, mapper);
        if (Files.exists(source)) {
            return Files.readString(source, StandardCharsets.UTF_8);
        }
        return Files.readString(Path.of("target", "classes", database, mapper), StandardCharsets.UTF_8);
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
