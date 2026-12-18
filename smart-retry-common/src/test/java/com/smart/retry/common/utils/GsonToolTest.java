package com.smart.retry.common.utils;

import com.google.gson.reflect.TypeToken;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GsonTool 两个序列化实例的核心差异：null 字段的取舍。
 *
 * <p>类里建了两个 Gson，唯一可见差异是其中一个开了 serializeNulls。
 * 这个二选一契约此前零覆盖：若两个实例被误合并，或 serializeNulls 被误删，
 * 所有调用方序列化出的 JSON 会静默丢字段，而现有测试不会报红。
 */
class GsonToolTest {

    /**
     * 不含 Date 字段的简单载体，用来隔离 null 取舍这一变量。
     */
    static class Payload {
        private String present;
        private String absent;

        Payload(String present, String absent) {
            this.present = present;
            this.absent = absent;
        }
    }

    @Test
    void ignoreNullVariantDropsNullFields() {
        String json = GsonTool.toJsonStringIgnoreNull(new Payload("value", null));
        assertTrue(json.contains("present"));
        // 关键：null 字段整个消失，而不是变成 "absent":null
        assertFalse(json.contains("absent"));
    }

    @Test
    void nullKeepingVariantRetainsNullFields() {
        String json = GsonTool.toJsonString(new Payload("value", null));
        assertTrue(json.contains("present"));
        assertTrue(json.contains("absent"));
        assertTrue(json.contains("null"));
    }

    @Test
    void twoVariantsDifferOnlyInNullHandling() {
        Payload payload = new Payload("value", null);
        String dropping = GsonTool.toJsonStringIgnoreNull(payload);
        String keeping = GsonTool.toJsonString(payload);
        assertFalse(dropping.equals(keeping));
        // 非空字段的取值在两个变体里必须一致，差异只应来自 null 字段
        assertTrue(dropping.contains("value") && keeping.contains("value"));
    }

    @Test
    void nullValueItselfSurvivesBothVariants() {
        // 顶层对象为 null 时不应抛异常；Gson 对 null 写出字面量 null
        assertEquals("null", GsonTool.toJsonStringIgnoreNull(null));
        assertEquals("null", GsonTool.toJsonString(null));
    }

    @Test
    void roundTripsThroughFromJson() {
        List<String> source = Arrays.asList("a", "b", "c");
        String json = GsonTool.toJsonString(source);
        List<String> restored = GsonTool.fromJson(json, new TypeToken<List<String>>() {}.getType());
        assertEquals(source, restored);
    }

}
