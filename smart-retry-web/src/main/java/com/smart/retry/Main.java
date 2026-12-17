package com.smart.retry;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Smart Retry Web 启动类
 */
@SpringBootApplication(scanBasePackages = {"com.smart.retry"})
// 只扫本模块的 dao 包。原先的第二项 com.smart.retry.mybatis.dao 不在本模块
// classpath 上（smart-retry-web 只依赖 smart-retry-common，不依赖 extensions
// 或 starter），MyBatis 扫不到任何接口，属于静默失效的配置项。
// 它还埋着一个真正的坑：一旦将来给 web 加上 starter 依赖，
// MybatisAutoConfiguration#smartRetryMapperScannerConfigurer 也会注册一个
// 扫同一个包的 MapperScannerConfigurer，两组同名不同包的 DAO 会被重复注册。
@MapperScan("com.smart.retry.web.dao")
public class Main {
    
    public static void main(String[] args) {
        ConfigurableApplicationContext context = SpringApplication.run(Main.class, args);
        printBanner();
    }
    
    /**
     * 打印 smart-retry ASCII 艺术字
     */
    private static void printBanner() {
        System.out.println("\n" +
                "------------------------------------------------------------------\n" +
                "  Smart Retry Framework Started Successfully!\n" +
                "------------------------------------------------------------------\n");
    }
}
