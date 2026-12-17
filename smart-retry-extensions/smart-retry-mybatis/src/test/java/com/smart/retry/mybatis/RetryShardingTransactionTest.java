package com.smart.retry.mybatis;

import com.smart.retry.mybatis.dao.RetryShardingDao;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import javax.sql.DataSource;
import java.io.Reader;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetryShardingTransactionTest {

    private DataSource dataSource;
    private DataSourceTransactionManager transactionManager;

    @BeforeEach
    void setUp() {
        JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:retry_sharding_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        dataSource = h2;
        transactionManager = new DataSourceTransactionManager(dataSource);
    }

    @AfterEach
    void tearDown() throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void takeover_rechecksExpirationAndRejectsStaleOwner(String database) throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            if ("oracle".equals(database)) {
                statement.execute("SET MODE Oracle");
            }
            statement.execute("CREATE TABLE retry_sharding ("
                    + "id BIGINT PRIMARY KEY, gmt_create TIMESTAMP, creator_id VARCHAR(128),"
                    + "instance_id VARCHAR(128), status INT, last_heartbeat TIMESTAMP)");
            statement.execute("INSERT INTO retry_sharding VALUES (0, CURRENT_TIMESTAMP,"
                    + " 'old-owner', 'old-owner', 1, DATEADD('SECOND', -60, CURRENT_TIMESTAMP))");
        }
        Configuration configuration;
        try (Reader config = org.apache.ibatis.io.Resources.getResourceAsReader(
                "smart-mybatis-config-" + database + ".xml")) {
            configuration = new org.apache.ibatis.builder.xml.XMLConfigBuilder(config).parse();
        }
        configuration.addInterceptor(new H2DialectSqlPlugin());
        configuration.setEnvironment(new Environment(
                "test", new SpringManagedTransactionFactory(), dataSource));
        SqlSessionFactory factory = new SqlSessionFactoryBuilder().build(configuration);
        RetryShardingDao dao = new SqlSessionTemplate(factory).getMapper(RetryShardingDao.class);

        assertEquals(1, dao.scrambleDeadSharding("old-owner", 1, 30));
        assertEquals(0, dao.scrambleDeadSharding("new-owner", 1, 30),
                "心跳仍在有效期内时不得被其他实例接管");
        markTimedOut();
        assertEquals(1, dao.scrambleDeadSharding("new-owner", 1, 30));
        assertEquals(0, dao.scrambleDeadSharding("old-owner", 1, 30),
                "接管后旧实例不得重新写回分片");
        assertEquals(0, dao.updateLastHeartbeat("old-owner", 1));

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT instance_id, status FROM retry_sharding WHERE id = 0")) {
            result.next();
            assertEquals("new-owner", result.getString(1));
            assertEquals(1, result.getInt(2));
        }
    }

    /**
     * 超时窗口本身必须生效，而不只是「60 秒前的心跳会被接管」。
     *
     * 背景：Oracle 的 {@code SYSDATE - (? / 86400)} 曾因 H2 的整型除法被整除成 0，
     * 使窗口恒等于 SYSDATE——任何更新的行都算已超时。上面的用例把行推成 60 秒前，
     * 恰好掩盖了这个缺口。本用例把行留在 1 秒前（窗口为 30 秒，必须保留），
     * 并推成 60 秒前（窗口为 30 秒，必须接管），两个方向互相印证。
     */
    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void scrambleHonoursConfiguredTimeoutWindow(String database) throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            if ("oracle".equals(database)) {
                statement.execute("SET MODE Oracle");
            }
            statement.execute("CREATE TABLE retry_sharding ("
                    + "id BIGINT PRIMARY KEY, gmt_create TIMESTAMP, creator_id VARCHAR(128),"
                    + "instance_id VARCHAR(128), status INT, last_heartbeat TIMESTAMP)");
            statement.execute("INSERT INTO retry_sharding VALUES (0, CURRENT_TIMESTAMP,"
                    + " 'old-owner', 'old-owner', 1, DATEADD('SECOND', -60, CURRENT_TIMESTAMP))");
            statement.execute("INSERT INTO retry_sharding VALUES (1, CURRENT_TIMESTAMP,"
                    + " 'old-owner', 'old-owner', 1, DATEADD('SECOND', -1, CURRENT_TIMESTAMP))");
        }
        Configuration configuration;
        try (Reader config = org.apache.ibatis.io.Resources.getResourceAsReader(
                "smart-mybatis-config-" + database + ".xml")) {
            configuration = new org.apache.ibatis.builder.xml.XMLConfigBuilder(config).parse();
        }
        configuration.addInterceptor(new H2DialectSqlPlugin());
        configuration.setEnvironment(new Environment(
                "test", new SpringManagedTransactionFactory(), dataSource));
        SqlSessionFactory factory = new SqlSessionFactoryBuilder().build(configuration);
        RetryShardingDao dao = new SqlSessionTemplate(factory).getMapper(RetryShardingDao.class);

        assertEquals(1, dao.scrambleDeadSharding("new-owner", 1, 30),
                "心跳 60 秒前、超时窗口 30 秒时必须被接管");
        assertEquals(0, dao.scrambleDeadSharding("other-owner", 1, 30),
                "心跳 1 秒前、超时窗口 30 秒时必须保留：窗口若被抹平成 0 会误判为已超时");

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT instance_id FROM retry_sharding WHERE id = 1")) {
            assertTrue(result.next());
            assertEquals("old-owner", result.getString(1), "未超时的分片不得被接管");
        }

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT instance_id FROM retry_sharding WHERE id = 0")) {
            assertTrue(result.next());
            assertEquals("new-owner", result.getString(1), "已超时的分片必须被接管");
        }
    }

    private void markTimedOut() throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("UPDATE retry_sharding SET "
                    + "last_heartbeat = DATEADD('SECOND', -60, CURRENT_TIMESTAMP) WHERE id = 0");
        }
    }
}
