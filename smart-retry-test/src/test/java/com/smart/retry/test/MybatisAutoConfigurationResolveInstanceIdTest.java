package com.smart.retry.test;

import com.smart.retry.common.utils.IpUtils;
import com.smart.retry.mybatis.MybatisAutoConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.mock.env.MockEnvironment;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * resolveInstanceId 的三个可达分支。
 *
 * <p>instanceId 写入 retry_sharding 表并驱动分片争抢，归属漂移会让同一台机器
 * 的分区被当成两台。三个分支各有独立后果：幂等短路防止同一 Bean 多次生成新 id；
 * server.port 空白回退决定容器部署的默认端口；ip 为 null 时 fail-fast 而非 NPE。
 *
 * <p>ip==null 分支在本机不可达（getLocalAddress0() 总能解析到有效 IP），通过
 * mockStatic 模拟。这是第 47 轮扫描报告里候选 1 的落地。
 */
class MybatisAutoConfigurationResolveInstanceIdTest {

    private MybatisAutoConfiguration configuration;

    @BeforeEach
    void setUp() throws Exception {
        configuration = new MybatisAutoConfiguration();
        setEnvironment(new MockEnvironment());
        setInstanceId(null);
    }

    @AfterEach
    void tearDown() throws Exception {
        setInstanceId(null);
    }

    private void setEnvironment(org.springframework.core.env.Environment env) throws Exception {
        Field field = MybatisAutoConfiguration.class.getDeclaredField("environment");
        field.setAccessible(true);
        field.set(configuration, env);
    }

    private void setInstanceId(String value) throws Exception {
        Field field = MybatisAutoConfiguration.class.getDeclaredField("instanceId");
        field.setAccessible(true);
        field.set(configuration, value);
    }

    private String resolveInstanceId() throws Exception {
        Method method = MybatisAutoConfiguration.class.getDeclaredMethod("resolveInstanceId");
        method.setAccessible(true);
        return (String) method.invoke(configuration);
    }

    @Test
    void resolvesInstanceIdOnceAndCachesTheValue() throws Exception {
        try (MockedStatic<IpUtils> mocked = Mockito.mockStatic(IpUtils.class)) {
            mocked.when(IpUtils::getIp).thenReturn("10.0.0.1");
            String first = resolveInstanceId();
            String second = resolveInstanceId();

            assertSame(first, second, () -> "幂等短路必须返回同一实例: " + first + " vs " + second);
            assertNotNull(first);
            String[] parts = first.split(":");
            assertEquals(3, parts.length, () -> "instanceId 应是 ip:port:uuid 三段: " + first);
            assertEquals("10.0.0.1", parts[0]);
            assertEquals("45678", parts[1], () -> "server.port 未配置时回退 45678: " + first);
            assertEquals(36, parts[2].length(), () -> "uuid 段长度 36: " + parts[2]);
        }
    }

    @Test
    void blankServerPortFallsBackToDefaultPort() throws Exception {
        try (MockedStatic<IpUtils> mocked = Mockito.mockStatic(IpUtils.class)) {
            mocked.when(IpUtils::getIp).thenReturn("10.0.0.1");
            MockEnvironment env = new MockEnvironment();
            env.setProperty("server.port", "   ");
            setEnvironment(env);

            String value = resolveInstanceId();

            assertEquals("45678", value.split(":")[1],
                    () -> "server.port 空白必须回退 45678: " + value);
        }
    }

    @Test
    void configuredServerPortIsUsed() throws Exception {
        try (MockedStatic<IpUtils> mocked = Mockito.mockStatic(IpUtils.class)) {
            mocked.when(IpUtils::getIp).thenReturn("10.0.0.1");
            MockEnvironment env = new MockEnvironment();
            env.setProperty("server.port", "8080");
            setEnvironment(env);

            String value = resolveInstanceId();

            assertEquals("8080", value.split(":")[1], () -> "server.port 已配置时必须用配置值: " + value);
        }
    }

    @Test
    void nullIpFailsFastWithTheContractMessage() {
        try (MockedStatic<IpUtils> mocked = Mockito.mockStatic(IpUtils.class)) {
            mocked.when(IpUtils::getIp).thenReturn(null);
            java.lang.reflect.InvocationTargetException wrapped = assertThrows(
                    java.lang.reflect.InvocationTargetException.class, this::resolveInstanceId);
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> { throw wrapped.getCause(); });
            assertEquals("Unable to determine server IP address", failure.getMessage(),
                    () -> "ip 为 null 必须 fail-fast 且消息固定: " + failure.getMessage());
        }
    }

    @Test
    void twoInstancesGetDistinctInstanceIdsEvenWithSameIpAndPort() throws Exception {
        try (MockedStatic<IpUtils> mocked = Mockito.mockStatic(IpUtils.class)) {
            mocked.when(IpUtils::getIp).thenReturn("10.0.0.1");
            String first = resolveInstanceId();

            MybatisAutoConfiguration other = new MybatisAutoConfiguration();
            Field envField = MybatisAutoConfiguration.class.getDeclaredField("environment");
            envField.setAccessible(true);
            envField.set(other, new MockEnvironment());
            Method method = MybatisAutoConfiguration.class.getDeclaredMethod("resolveInstanceId");
            method.setAccessible(true);
            String second = (String) method.invoke(other);

            assertNotSame(first, second, () -> "两台机器同 ip 同端口也必须能区分: " + first + " vs " + second);
            assertEquals(first.split(":")[0], second.split(":")[0]);
            assertEquals(first.split(":")[1], second.split(":")[1]);
        }
    }
}
