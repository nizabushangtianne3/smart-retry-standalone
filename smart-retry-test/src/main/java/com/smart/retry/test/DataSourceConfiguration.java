package com.smart.retry.test;

import com.alibaba.druid.pool.DruidDataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;

/**
 * @Author xiaoqiang
 * @Version DataSource.java, v 0.1 2025年02月19日 19:02 xiaoqiang
 * @Description: TODO
 */
@Configuration
public class DataSourceConfiguration {

    @Bean
    public DataSource dataSource() {
        DruidDataSource dataSource = new DruidDataSource();
        dataSource.setDriverClassName("com.mysql.jdbc.Driver");
        dataSource.setUsername("root");
        dataSource.setPassword("123456789");
        dataSource.setUrl("jdbc:mysql://127.0.0.1:3306/retry_task?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false");
        // 原先在这里取了一次连接但既不使用也不关闭，仅变量声明后就丢弃，
        // 连接直到 GC/驱逐才归还 Druid 池；探测结果同样被丢掉了，起不到校验作用。
        // 需要探测请用 druid 的 testOnBorrow/validationQuery，不要在这里借出连接。
        return dataSource;
    }

}
