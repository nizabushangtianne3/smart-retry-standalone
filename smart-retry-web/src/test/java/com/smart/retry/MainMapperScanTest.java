package com.smart.retry;

import org.junit.jupiter.api.Test;
import org.mybatis.spring.annotation.MapperScan;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 守卫启动类的 MapperScan 只指向本模块真实存在的 dao 包。
 *
 * <p>原先 @MapperScan 的第二项是 com.smart.retry.mybatis.dao，那个包来自
 * smart-retry-extensions，而 smart-retry-web 只依赖 smart-retry-common
 * （pom.xml 里没有任何 extensions/starter 依赖），所以本模块 classpath 上
 * 根本没有它——MyBatis 扫不到任何接口，属于静默失效的配置项。
 *
 * <p>它不是无害的：一旦将来给 web 加上 starter 依赖，
 * MybatisAutoConfiguration#smartRetryMapperScannerConfigurer 也会注册一个
 * 扫同一个包的 MapperScannerConfigurer，两组同名不同包的 DAO 被重复注册。
 */
class MainMapperScanTest {

    @Test
    void mapperScanCoversOnlyPackagesOnThisModuleClasspath() {
        MapperScan mapperScan = Main.class.getAnnotation(MapperScan.class);

        assertTrue(mapperScan != null, "启动类必须声明 @MapperScan，否则 dao 接口不会被注册");
        String[] packages = mapperScan.value() == null || mapperScan.value().length == 0
                ? mapperScan.basePackages()
                : mapperScan.value();

        assertEquals(Arrays.asList("com.smart.retry.web.dao"), Arrays.asList(packages),
                "@MapperScan 只能包含本模块 classpath 上真实存在的 dao 包");

        for (String candidate : packages) {
            assertFalse(candidate.startsWith("com.smart.retry.mybatis"),
                    "com.smart.retry.mybatis.* 不在 smart-retry-web 的依赖里，"
                            + "写在这里只会静默失效，并在将来引入 starter 时造成 DAO 重复注册：" + candidate);
        }
    }

    @Test
    void webDaoPackageActuallyExists() throws ClassNotFoundException {
        // 反向保险：扫描目标必须真的能加载，不能把 @MapperScan 收窄成一个空包。
        Class.forName("com.smart.retry.web.dao.RetryTaskDao");
        Class.forName("com.smart.retry.web.dao.RetryShardingDao");
    }
}