package com.smart.retry.common.utils;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IpUtilsTest {

    private static final String SYSTEM_PREFER_IPV6 = "java.net.preferIPv6Addresses";

    private InetAddress previousLocalAddress;
    private boolean previousResolved;
    private String previousSystemProperty;

    @BeforeEach
    void snapshotMutableState() throws Exception {
        previousLocalAddress = (InetAddress) getStaticField("LOCAL_ADDRESS");
        previousResolved = (Boolean) getStaticField("LOCAL_ADDRESS_RESOLVED");
        previousSystemProperty = System.getProperty(SYSTEM_PREFER_IPV6);
    }

    @AfterEach
    void restoreMutableState() throws Exception {
        setStaticField("LOCAL_ADDRESS", previousLocalAddress);
        setStaticField("LOCAL_ADDRESS_RESOLVED", previousResolved);
        if (previousSystemProperty == null) {
            System.clearProperty(SYSTEM_PREFER_IPV6);
        } else {
            System.setProperty(SYSTEM_PREFER_IPV6, previousSystemProperty);
        }
    }

    @Test
    void invalidV4AddressesAreRejected() {
        assertNull(toValidAddress(inet4("0.0.0.0")));
        assertNull(toValidAddress(inet4("127.0.0.1")));
    }

    @Test
    void validV4AddressIsAccepted() {
        InetAddress address = inet4("192.168.1.10");

        assertSame(address, toValidAddress(address));
    }

    @Test
    void validScopedV6AddressIsNormalizedWhenIpv6IsPreferred() throws Exception {
        System.setProperty(SYSTEM_PREFER_IPV6, "true");
        Inet6Address address = inet6("fe80:0:0:0:894:aeec:f37d:23e1", 5);

        InetAddress normalized = toValidAddress(address);

        assertTrue(normalized instanceof Inet6Address);
        assertEquals("fe80:0:0:0:894:aeec:f37d:23e1%5", normalized.getHostAddress());
    }

    @Test
    void v6AddressFallsBackToV4ValidationWhenIpv6IsNotPreferred() {
        Inet6Address address = inet6("fe80:0:0:0:894:aeec:f37d:23e1", 5);

        assertNull(toValidAddress(address));
    }

    @Test
    void getIpReturnsHostAddressWithoutRecachingWhenAlreadyCached() throws Exception {
        InetAddress cached = inet4("10.20.30.40");
        setStaticField("LOCAL_ADDRESS", cached);
        setStaticField("LOCAL_ADDRESS_RESOLVED", true);

        assertEquals("10.20.30.40", callGetIp());
        assertSame(cached, getStaticField("LOCAL_ADDRESS"));
    }

    @Test
    void cachedUnresolvedResultIsReusedWithoutReprobing() throws Exception {
        setStaticField("LOCAL_ADDRESS", null);
        setStaticField("LOCAL_ADDRESS_RESOLVED", true);

        assertNull(callGetIp());
        assertNull(callGetIp());

        assertEquals(null, getStaticField("LOCAL_ADDRESS"), "已解析为未命中的地址不得被覆盖");
        assertEquals(Boolean.TRUE, getStaticField("LOCAL_ADDRESS_RESOLVED"), "未命中结果必须保持已解析状态，否则会重复扫描网卡");
    }

    private static InetAddress toValidAddress(InetAddress address) {
        return (InetAddress) invoke("toValidAddress", InetAddress.class, address);
    }

    private static String callGetIp() throws Exception {
        Method method = IpUtils.class.getDeclaredMethod("getIp");
        method.setAccessible(true);
        return (String) method.invoke(null);
    }

    private static Inet4Address inet4(String hostAddress) {
        try {
            return (Inet4Address) InetAddress.getByName(hostAddress);
        } catch (UnknownHostException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static Inet6Address inet6(String address, int scopeId) {
        try {
            return Inet6Address.getByAddress(address, InetAddress.getByName(address).getAddress(), scopeId);
        } catch (UnknownHostException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static Object invoke(String methodName, Class<?> parameterType, Object parameter) {
        try {
            Method method = IpUtils.class.getDeclaredMethod(methodName, parameterType);
            method.setAccessible(true);
            return method.invoke(null, parameter);
        } catch (IllegalAccessException | InvocationTargetException | NoSuchMethodException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static Object getStaticField(String name) throws Exception {
        Field field = IpUtils.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }

    private static void setStaticField(String name, Object value) throws Exception {
        Field field = IpUtils.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }
}
