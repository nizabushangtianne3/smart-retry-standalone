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
        assertTrue(update.contains("status = #{status}"));
        assertTrue(update.contains("instance_id = #{instanceId}"));
        assertTrue(update.contains("last_heartbeat = SYSDATE"));
        assertFalse(update.contains("rs.status ="));
        assertFalse(update.contains("rs.instance_id ="));
        assertFalse(update.contains("rs.last_heartbeat ="));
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
    void oracleActiveDedupKeyRequiresTaskCodeAndUniqueKey() throws IOException {
        String mapper = mapperText("oracle", "retry-task-mapper.xml");
        String insert = mapper.substring(mapper.indexOf("<insert id=\"insert\""),
                mapper.indexOf("</insert>", mapper.indexOf("<insert id=\"insert\"")));
        String update = mapper.substring(mapper.indexOf("<update id=\"update\""),
                mapper.indexOf("</update>", mapper.indexOf("<update id=\"update\"")));

        assertTrue(insert.contains("#{taskCode,jdbcType=VARCHAR} IS NOT NULL"),
                "Oracle 插入活动去重键缺少 taskCode 非空守卫");
        assertTrue(update.contains("#{taskCode,jdbcType=VARCHAR} IS NOT NULL"),
                "Oracle 泛更新活动去重键缺少 taskCode 非空守卫");
        assertTrue(insert.contains("#{uniqueKey,jdbcType=VARCHAR} IS NOT NULL"),
                "Oracle 插入活动去重键缺少 uniqueKey 非空守卫");
        assertTrue(update.contains("#{uniqueKey,jdbcType=VARCHAR} IS NOT NULL"),
                "Oracle 泛更新活动去重键缺少 uniqueKey 非空守卫");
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
