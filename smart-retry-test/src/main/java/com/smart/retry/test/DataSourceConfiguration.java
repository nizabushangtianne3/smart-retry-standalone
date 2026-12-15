package com.smart.retry.test;

import com.alibaba.druid.pool.DruidDataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import javax.sql.DataSource;

/**
 * @Author xiaoqiang
 * @Version DataSource.java, v 0.1 2025年02月19日 19:02 xiaoqiang
 * @Description: 从 spring.datasource.* 读取配置并构建 Druid 数据源
 */
@Configuration
public class DataSourceConfiguration {

    private final Environment env;

    public DataSourceConfiguration(Environment env) {
        this.env = env;
    }

    @Bean
    public DataSource dataSource() {
        DruidDataSource dataSource = new DruidDataSource();
        // 原先四个值全部硬编码，application.properties 里的 spring.datasource.* 因此
        // 是死配置——值与这里恰好相同，看起来"生效了"，实则改 properties 毫无效果。
        // 改为读取 spring.datasource.*，保留默认值与原先硬编码一致以不改变既有行为。
        dataSource.setDriverClassName(env.getProperty("spring.datasource.driverClassName",
                "com.mysql.jdbc.Driver"));
        dataSource.setUsername(env.getProperty("spring.datasource.username", "root"));
        dataSource.setPassword(env.getProperty("spring.datasource.password", "123456789"));
        dataSource.setUrl(env.getProperty("spring.datasource.url",
                "jdbc:mysql://127.0.0.1:3306/retry_task?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false"));
        // 原先在这里取了一次连接但既不使用也不关闭，仅变量声明后就丢弃，
        // 连接直到 GC/驱逐才归还 Druid 池；探测结果同样被丢掉了，起不到校验作用。
        // 需要探测请用 druid 的 testOnBorrow/validationQuery，不要在这里借出连接。
        return dataSource;
    }

}
