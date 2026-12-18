package com.smart.retry.test;

import org.junit.Test;
import org.springframework.mock.env.MockEnvironment;

import javax.sql.DataSource;

import java.sql.SQLException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;

/**
 * {@link DataSourceConfiguration} 的 fallback 契约。
 *
 * <p>四个值全部走 {@code env.getProperty(key, default)}：properties 里有就用配置，
 * 没有就用代码里的默认值。此前这条路径零测试 —— 一旦某个 key 被拼错，
 * 返回值会静默变回默认值而不报错。这里把「按 key 精确读取」钉住。
 */
public class DataSourceConfigurationTest {

    private static final String URL = "jdbc:mysql://127.0.0.1:3306/retry_task"
            + "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false";
    private static final String DRIVER = "com.mysql.jdbc.Driver";

    @Test
    public void fallsBackToDefaultsWhenPropertiesAreAbsent() {
        com.alibaba.druid.pool.DruidDataSource druid =
                (com.alibaba.druid.pool.DruidDataSource) new DataSourceConfiguration(new MockEnvironment()).dataSource();

        assertEquals(DRIVER, druid.getDriverClassName());
        assertEquals("root", druid.getUsername());
        assertEquals("123456789", druid.getPassword());
        assertEquals(URL, druid.getUrl());
    }

    @Test
    public void readsEveryKeyFromEnvironment() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("spring.datasource.driverClassName", "com.mysql.cj.jdbc.Driver")
                .withProperty("spring.datasource.username", "operator")
                .withProperty("spring.datasource.password", "secret")
                .withProperty("spring.datasource.url", "jdbc:mysql://db.internal:3306/retry_task");

        com.alibaba.druid.pool.DruidDataSource druid =
                (com.alibaba.druid.pool.DruidDataSource) new DataSourceConfiguration(environment).dataSource();

        assertEquals("com.mysql.cj.jdbc.Driver", druid.getDriverClassName());
        assertEquals("operator", druid.getUsername());
        assertEquals("secret", druid.getPassword());
        assertEquals("jdbc:mysql://db.internal:3306/retry_task", druid.getUrl());
    }

    /**
     * key 拼错时必须退回默认值，而不是把 null 传给 Druid。
     *
     * <p>拼错 key 的后果由启动失败暴露，这里只保证「行为可预期」。
     */
    @Test
    public void misspelledKeyFallsBackInsteadOfPassingNull() {
        // 只把 driverClassName 的 key 拼错；username/password 用正确 key，
        // 证明「拼错的那个」退回默认值，而同批正确 key 仍然生效。
        MockEnvironment environment = new MockEnvironment()
                .withProperty("spring.datasource.driver-class-name", "com.mysql.cj.jdbc.Driver")
                .withProperty("spring.datasource.username", "operator")
                .withProperty("spring.datasource.password", "secret");

        com.alibaba.druid.pool.DruidDataSource druid =
                (com.alibaba.druid.pool.DruidDataSource) new DataSourceConfiguration(environment).dataSource();

        assertEquals(DRIVER, druid.getDriverClassName());
        assertEquals("operator", druid.getUsername());
        assertEquals("secret", druid.getPassword());
        // 拼错的 key 不得把 null 值透传进 Druid
        assertNotNull(druid.getUsername());
    }

    /**
     * application.properties 第 9 行的 driverClassName 带前导与尾随空格。
     * Druid 内部对 driverClassName 做 trim（本地用 8.0.28 jar 实测确认），
     * 所以这种情况能正常加载 —— 本用例固定这个既有行为，避免有人
     * 误以为必须 trim、或反过来把 trim 去掉。
     */
    @Test
    public void driverClassNameWithSurroundingSpacesIsAcceptedByDruid() throws SQLException {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("spring.datasource.driverClassName", " " + DRIVER + "    ");

        com.alibaba.druid.pool.DruidDataSource druid =
                (com.alibaba.druid.pool.DruidDataSource) new DataSourceConfiguration(environment).dataSource();

        druid.init();
        assertEquals(DRIVER, druid.getDriverClassName());
        // init() 成功才会去解析驱动并读出真实版本号（未 init 时抛 SQLException）
        assertNotEquals(-1, druid.getRawDriverMajorVersion());
    }

    /**
     * dataSource() 不得借用连接。
     *
     * <p>原先这里借出连接既不使用也不关闭，仅变量声明后就丢弃，连接直到
     * GC/驱逐才归还池。本用例用一个指向不存在库的 URL（不 init、不 getConnection），
     * 证明构造阶段不触发任何连接动作；需要探测请用 druid 的
     * testOnBorrow/validationQuery。
     */
    @Test
    public void buildingDataSourceDoesNotBorrowAConnection() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("spring.datasource.url", "jdbc:mysql://127.0.0.1:3306/definitely_not_there")
                .withProperty("spring.datasource.driverClassName", "com.mysql.cj.jdbc.Driver");

        DataSource dataSource = new DataSourceConfiguration(environment).dataSource();

        assertFalse(dataSource instanceof java.sql.Connection);
        assertNotNull(dataSource);
    }

    /**
     * Environment 是只读协作者：dataSource() 不得往里写任何东西。
     */
    @Test
    public void environmentIsReadOnlyCollaborator() {
        MockEnvironment environment = new MockEnvironment();
        int before = environment.getPropertySources().size();

        new DataSourceConfiguration(environment).dataSource();

        assertEquals(before, environment.getPropertySources().size());
    }
}
