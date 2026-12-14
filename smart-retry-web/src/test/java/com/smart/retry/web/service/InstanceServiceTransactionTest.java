package com.smart.retry.web.service;

import com.smart.retry.web.dao.RetryShardingDao;
import com.smart.retry.web.dao.RetryTaskDao;
import com.smart.retry.web.dto.instance.InstanceUpdateRequest;
import com.smart.retry.web.exception.BusinessException;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InstanceServiceTransactionTest {

    private static final long SHARDING_ID = 7L;

    private DataSource dataSource;
    private SqlSessionFactory sessionFactory;
    private RetryShardingDao shardingDao;
    private RetryTaskDao taskDao;

    @BeforeEach
    void setUp() throws IOException, SQLException {
        JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:instance-transaction-" + System.nanoTime()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        h2.setUser("sa");
        h2.setPassword("");
        dataSource = h2;
        Environment environment = new Environment("test", new SpringManagedTransactionFactory(), dataSource);
        Configuration configuration = new Configuration(environment);
        configuration.setMapUnderscoreToCamelCase(true);
        parseMapper(configuration, "mapper/mysql/RetryShardingMapper.xml");
        parseMapper(configuration, "mapper/mysql/RetryTaskMapper.xml");
        sessionFactory = new SqlSessionFactoryBuilder().build(configuration);
        SqlSessionTemplate sqlSessionTemplate = new SqlSessionTemplate(sessionFactory);
        shardingDao = sqlSessionTemplate.getMapper(RetryShardingDao.class);
        taskDao = sqlSessionTemplate.getMapper(RetryTaskDao.class);
        createSchema();
        insertSharding();
    }

    @AfterEach
    void tearDown() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE retry_task");
            statement.execute("DROP TABLE retry_sharding");
        }
    }

    @Test
    void deleteInstanceRejectsTaskCreatedAfterPrecheck() throws SQLException {
        InstanceService service = transactionalService(insertActiveTaskAfterPrecheck());

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.deleteInstance(SHARDING_ID));

        assertEquals(409, failure.getCode());
        assertEquals(1, countSharding(), "竞态活动任务存在时不得删除实例");
        assertEquals(1, countTasks(), "竞态活动任务必须保留");
    }

    @Test
    void deleteInstanceAllowsTerminalTaskHistory() throws SQLException {
        insertTask(2, 0);
        InstanceService service = transactionalService(taskDao);

        service.deleteInstance(SHARDING_ID);

        assertEquals(0, countSharding());
        assertEquals(1, countTasks(), "删除实例不得清理终态任务历史");
    }

    @Test
    void updateInstanceCannotMergeAnotherShardingOwnership() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE retry_sharding SET status = 0 WHERE id = " + SHARDING_ID);
            statement.execute("INSERT INTO retry_sharding "
                    + "(id, gmt_create, creator_id, instance_id, status, last_heartbeat) "
                    + "VALUES (8, CURRENT_TIMESTAMP, 'creator', '127.0.0.1:8081', 1, CURRENT_TIMESTAMP)");
        }
        InstanceService service = transactionalService(taskDao);
        InstanceUpdateRequest request = new InstanceUpdateRequest();
        request.setId(SHARDING_ID);
        request.setInstanceId("127.0.0.1:8081");

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateInstance(request));

        assertEquals(409, failure.getCode());
        assertEquals(2, countSharding());
    }

    @Test
    void updateInstanceRejectsActiveSharding() throws SQLException {
        InstanceService service = transactionalService(taskDao);
        InstanceUpdateRequest request = new InstanceUpdateRequest();
        request.setId(SHARDING_ID);
        request.setInstanceId("127.0.0.1:9090");

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateInstance(request));

        assertEquals(409, failure.getCode());
        assertEquals("127.0.0.1:8080", instanceId(SHARDING_ID));
        assertEquals(0, shardingDao.updateInstanceId(SHARDING_ID, "127.0.0.1:9090"));
        assertEquals("127.0.0.1:8080", instanceId(SHARDING_ID));
    }

    private void parseMapper(Configuration configuration, String resource) throws IOException {
        try (InputStream input = Resources.getResourceAsStream(resource)) {
            new XMLMapperBuilder(input, configuration, resource,
                    configuration.getSqlFragments()).parse();
        }
    }

    private void createSchema() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE retry_sharding ("
                    + "id BIGINT PRIMARY KEY, gmt_create TIMESTAMP NOT NULL,"
                    + "creator_id VARCHAR(64), instance_id VARCHAR(128),"
                    + "status INT NOT NULL, last_heartbeat TIMESTAMP)");
            statement.execute("CREATE TABLE retry_task ("
                    + "id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,"
                    + "sharding_key BIGINT NOT NULL, status INT NOT NULL, retry_num INT NOT NULL)");
        }
    }

    private void insertSharding() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            assertEquals(1, statement.executeUpdate(
                    "INSERT INTO retry_sharding "
                            + "(id, gmt_create, creator_id, instance_id, status, last_heartbeat) "
                            + "VALUES (" + SHARDING_ID + ", CURRENT_TIMESTAMP, 'creator', "
                            + "'127.0.0.1:8080', 1, CURRENT_TIMESTAMP)"));
        }
    }

    private void insertTask(int status, int retryNum) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            assertEquals(1, statement.executeUpdate(
                    "INSERT INTO retry_task (sharding_key, status, retry_num) VALUES ("
                            + SHARDING_ID + ", " + status + ", " + retryNum + ")"));
        }
    }

    private RetryTaskDao insertActiveTaskAfterPrecheck() {
        RetryTaskDao delegate = taskDao;
        return (RetryTaskDao) Proxy.newProxyInstance(RetryTaskDao.class.getClassLoader(),
                new Class<?>[]{RetryTaskDao.class}, (proxy, method, args) -> {
                    Object result = method.invoke(delegate, args);
                    if ("countUndeletableTasksByShardingKey".equals(method.getName())) {
                        insertTask(0, 1);
                    }
                    return result;
                });
    }

    private InstanceService transactionalService(RetryTaskDao racingTaskDao) {
        InstanceService target = new InstanceService(shardingDao, racingTaskDao);
        ProxyFactory proxyFactory = new ProxyFactory(target);
        proxyFactory.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(dataSource),
                new AnnotationTransactionAttributeSource()));
        return (InstanceService) proxyFactory.getProxy();
    }

    private int countSharding() throws SQLException {
        return count("SELECT COUNT(*) FROM retry_sharding");
    }

    private int countTasks() throws SQLException {
        return count("SELECT COUNT(*) FROM retry_task");
    }

    private int count(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            assertTrue(resultSet.next());
            return resultSet.getInt(1);
        }
    }

    private String instanceId(long id) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(
                     "SELECT instance_id FROM retry_sharding WHERE id = " + id)) {
            assertTrue(resultSet.next());
            return resultSet.getString(1);
        }
    }
}
