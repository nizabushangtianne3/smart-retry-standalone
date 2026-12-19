package com.smart.retry.core.serializer;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.text.SimpleDateFormat;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonSerializerTest {

    private final JsonSerializer serializer = new JsonSerializer();

    @Test
    void serializesNoArgMethodAsEmptyList() throws Throwable {
        Method method = targetMethod("noArgs");

        assertEquals("[]", serializer.serializer(method, new Object[0]));
        assertArrayEquals(new Object[0], serializer.deSerializer(method, "[]"));
    }

    @Test
    void preservesParameterNamesOrderAndValues() throws Throwable {
        Method method = targetMethod("run", String.class, Integer.class);

        String json = serializer.serializer(method, new Object[]{"payload", 3});

        assertTrue(json.contains("\"paramName\":\"arg0\""), () -> "应保留可用参数名或确定性反射名: " + json);
        assertTrue(json.contains("\"paramName\":\"arg1\""), () -> "应保留可用参数名或确定性反射名: " + json);
        assertTrue(json.contains("\"index\":0"), () -> "应保留参数时序: " + json);
        assertTrue(json.contains("\"index\":1"), () -> "应保留参数时序: " + json);
        assertTrue(json.contains("\"className\":\"java.lang.String\""), () -> "应保留参数化类型: " + json);
        assertTrue(json.contains("\"className\":\"java.lang.Integer\""), () -> "应保留参数化类型: " + json);

        Object[] restored = serializer.deSerializer(method, json);
        assertEquals(2, restored.length);
        assertEquals("payload", restored[0]);
        assertEquals(3, restored[1]);
    }

    @Test
    void fallsBackToReflectionNameWhenDiscovererMismatch() throws Throwable {
        Method method = targetMethod("fallback", String.class);
        String json = serializer.serializer(method, new Object[]{"payload"});

        assertTrue(json.contains("\"paramName\":\"arg0\""), () -> "未启用参数名元数据时应使用确定性反射名: " + json);
        assertEquals("payload", serializer.deSerializer(method, json)[0]);
    }

    @Test
    void restoresParameterizedDateValue() throws Throwable {
        Method method = targetMethod("timestamp", Date.class);
        Date date = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").parse("2026-12-19 15:30:00");
        String json = serializer.serializer(method, new Object[]{date});

        Object[] restored = serializer.deSerializer(method, json);

        assertEquals(1, restored.length);
        assertEquals(date, restored[0]);
    }

    @Test
    void restoresGenericListParameterType() throws Throwable {
        Method method = targetMethod("items", List.class);
        String json = serializer.serializer(method, new Object[]{java.util.Arrays.asList("a", "b")});

        Object[] restored = serializer.deSerializer(method, json);

        assertEquals(java.util.Arrays.asList("a", "b"), restored[0]);
        assertTrue(json.contains("\"className\":\"java.util.List<java.lang.String>\""),
                () -> "应保留参数化类型而不是裸类型: " + json);
    }

    private static Method targetMethod(String name, Class<?>... parameterTypes) throws NoSuchMethodException {
        return Target.class.getDeclaredMethod(name, parameterTypes);
    }

    @SuppressWarnings("unused")
    private static class Target {
        void noArgs() {
        }

        void run(String first, Integer second) {
        }

        void fallback(String parameter) {
        }

        void timestamp(Date parameter) {
        }

        void items(List<String> parameter) {
        }
    }
}
