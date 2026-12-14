package com.smart.retry.web.config;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 守卫 MyBatis 日志实现的选择。
 *
 * <p>web 模块测试全部走手装 {@code AnnotationConfigApplicationContext} + mock DAO，
 * 从不启动 Spring Boot 自动配置，因此 classpath*:application.yml 里的
 * {@code mybatis.configuration.log-impl} 没有任何测试覆盖。本测试直接解析该 YAML，
 * 让"日志改回 StdOutImpl 直接打印 stdout"这类回退能被测试拦住。
 */
class MybatisLogImplConfigurationTest {

    @Test
    void sqlLoggingGoesThroughSlf4jNotStdOut() throws Exception {
        Path applicationYml = Paths.get("src", "main", "resources", "application.yml");
        assertNotNull(applicationYml, "application.yml 必须存在");
        assertTruePath(applicationYml);

        Map<String, Object> root;
        try (InputStream input = Files.newInputStream(applicationYml)) {
            root = new Yaml().load(input);
        }

        Map<String, Object> mybatis = nested(root, "mybatis", "configuration");
        Object logImpl = mybatis.get("log-impl");

        assertEquals("org.apache.ibatis.logging.slf4j.Slf4jImpl", logImpl,
                "SQL 日志必须走 slf4j/logback；StdOutImpl 直接 System.out 打印，"
                        + "绕开日志级别控制，在任何 profile 下都会把带参数（含 uniqueKey/业务参数）"
                        + "的 SQL 打到 stdout");
        assertFalse(String.valueOf(logImpl).contains("stdout"),
                "不得使用 org.apache.ibatis.logging.stdout.StdOutImpl");
    }

    private static void assertTruePath(Path path) {
        assertTrue(Files.isRegularFile(path), () -> "配置文件不存在: " + path.toAbsolutePath());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> nested(Map<String, Object> root, String... keys) {
        Map<String, Object> current = root;
        for (String key : keys) {
            Object value = current.get(key);
            assertNotNull(value, () -> "application.yml 缺少节点: " + key);
            current = (Map<String, Object>) value;
        }
        return current;
    }
}
