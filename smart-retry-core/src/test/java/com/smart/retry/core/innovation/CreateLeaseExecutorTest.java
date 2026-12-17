package com.smart.retry.core.innovation;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * lease executor 的构造不变量。
 *
 * <p>{@code IpUtils.getIp()} 在容器、CI 或纯 IPv6 环境可能返回 null
 * （hostname 解析为回环、没有可用 IPv4 网卡）。此前 createLeaseExecutor() 直接
 * {@code ip.substring(...)} 与 {@code ip.length()}，null 会在构造 DefaultInnovation
 * 时炸掉，而 leaseExecutor 是 final 字段，一旦构造失败整个任务执行体都不可用。
 *
 * <p><b>为什么这里不能反射把 IP 置空</b>：{@code IpUtils.getLocalAddress()} 的缓存判空
 * 是 {@code if (LOCAL_ADDRESS != null) return}，注入 null 只会触发一次重新探测，
 * 夹具随即失效（首轮就这么失败过）。要真正覆盖 null 分支，需要产品侧把 null 也纳入
 * 缓存或提供测试注入点——那超出本轮范围，故这里只守可在本机稳定复现的不变量，
 * 并把 null 兜底明确写成已知契约。
 */
class CreateLeaseExecutorTest {

    /** 与 DefaultInnovation.EXECUTOR_MAX_LENGTH 一致；改了要同步。 */
    private static final int EXECUTOR_MAX_LENGTH = 64;

    @Test
    void everyLeaseIdFitsWithinTheExecutorColumn() {
        for (int attempt = 0; attempt < 50; attempt++) {
            String executor = DefaultInnovation.createLeaseExecutor();

            assertNotNull(executor);
            assertTrue(executor.length() <= EXECUTOR_MAX_LENGTH,
                    "executor 列上限 64，超出会被数据库拒绝：" + executor.length());
            assertFalse(executor.contains("null"),
                    "executor 不得出现 Java null 字面量，否则该列不可读：" + executor);
        }
    }

    @Test
    void leaseExecutorCarriesBothIpSegmentAndLeaseIdentifier() {
        String executor = DefaultInnovation.createLeaseExecutor();
        int separator = executor.indexOf('@');

        assertTrue(separator > 0, "IP 段不能为空：" + executor);
        assertEquals(36, executor.length() - separator - 1, "UUID 字符串长度固定");
    }

    @Test
    void leaseExecutorIsUniquePerInvocation() {
        String first = DefaultInnovation.createLeaseExecutor();
        String second = DefaultInnovation.createLeaseExecutor();

        assertFalse(first.equals(second),
                "同一实例的两次认领必须可区分，否则 CAS 无法识别执行者");
    }

    /**
     * 兜底常量的长度必须自己就满足 executor 列上限。
     *
     * <p>这条把 null 分支的长度安全性变成可执行证据：反射读出 UNRESOLVED_IP，
     * 再用与生产相同的截断公式算出最坏情况下的总长度。即使 IpUtils.getIp()
     * 返回 null，结果也一定写得进 64 字符的 executor 列。
     */
    @Test
    void unresolvedIpPlaceholderFitsTheExecutorColumnByItself() throws Exception {
        java.lang.reflect.Field field = DefaultInnovation.class.getDeclaredField("UNRESOLVED_IP");
        field.setAccessible(true);
        String placeholder = (String) field.get(null);

        int worstCaseIpSegment = placeholder.length();
        int leaseIdLength = 36;
        int worstCaseTotal = worstCaseIpSegment + 1 + leaseIdLength;

        assertTrue(worstCaseTotal <= EXECUTOR_MAX_LENGTH,
                "占位符 " + placeholder + " 加上 lease 标识后的最坏长度 " + worstCaseTotal
                        + " 必须仍在 executor 列上限内");
        assertEquals("unknown-ip", placeholder, "占位符必须是人可读的确定值");
    }

    @Test
    void ipSegmentAlwaysLeavesRoomForTheLeaseIdentifier() {
        // 截断逻辑是 EXECUTOR_MAX_LENGTH - leaseId.length() - 1；
        // 这条钉住"IP 段永不为负"的边界，IPv6 归一化结果是最长输入。
        for (int attempt = 0; attempt < 50; attempt++) {
            String executor = DefaultInnovation.createLeaseExecutor();
            String leaseId = executor.substring(executor.indexOf('@') + 1);

            assertTrue(executor.indexOf('@') <= EXECUTOR_MAX_LENGTH - leaseId.length() - 1,
                    "IP 段长度必须为截断逻辑留出空间：" + executor);
        }
    }
}
