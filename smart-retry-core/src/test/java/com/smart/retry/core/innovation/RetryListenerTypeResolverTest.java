package com.smart.retry.core.innovation;

import com.smart.retry.common.RetryLinstener;
import com.smart.retry.common.constant.ExecuteResultStatus;
import com.smart.retry.common.utils.GsonTool;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Type;
import java.util.List;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetryListenerTypeResolverTest {

    /**
     * CLASS 模式每个任务执行都会调用 resolve；同一监听器类的反射层级不变，
     * 重复解析应复用首次结果，而不是每次重建参数绑定与 ParameterizedType。
     */
    @Test
    void repeatedResolutionReusesSameType() {
        Type first = RetryListenerTypeResolver.resolve(ListPayloadListener.class);
        Type second = RetryListenerTypeResolver.resolve(ListPayloadListener.class);

        assertSame(first, second);
    }

    /**
     * 缓存不能混淆泛型数组与嵌套参数化类型，也无法真实分离不同类的缓存槽；
     * 这里至少守住同一解析器内不同监听器类型的映射正确性。
     */
    @Test
    void cachesDifferentListenerTypesIndependently() {
        Type direct = RetryListenerTypeResolver.resolve(DirectListener.class);
        Type inherited = RetryListenerTypeResolver.resolve(InheritedListener.class);

        assertEquals(Payload.class, direct);
        assertEquals(Payload.class, inherited);
        assertSame(RetryListenerTypeResolver.resolve(DirectListener.class), direct);
        assertSame(RetryListenerTypeResolver.resolve(InheritedListener.class), inherited);
    }

    /**
     * 解析失败兜底 Object 也要进入缓存；否则 BaseListener 每次执行都重复递归。
     * 负面路径同样不应重复计算。
     */
    @Test
    void cachesUnresolvedFallbackType() {
        Type first = RetryListenerTypeResolver.resolve(BaseListener.class);
        Type second = RetryListenerTypeResolver.resolve(BaseListener.class);

        assertEquals(Object.class, first);
        assertSame(first, second);
    }

    @Test
    void resolvesDirectlyImplementedInterface() {
        assertEquals(Payload.class, RetryListenerTypeResolver.resolve(DirectListener.class));
    }

    @Test
    void resolvesTypeVariableAcrossSuperclassAndInterfaceHierarchy() {
        assertEquals(Payload.class, RetryListenerTypeResolver.resolve(InheritedListener.class));
    }

    @Test
    void preservesNestedParameterizedTypeWhenDeserializing() {
        Type parameterType = RetryListenerTypeResolver.resolve(ListPayloadListener.class);

        List<Payload> payloads = GsonTool.fromJson("[{\"name\":\"first\"}]", parameterType);

        assertEquals(Payload.class, payloads.get(0).getClass());
        assertEquals("first", payloads.get(0).getName());
    }

    @Test
    void fallsBackToObjectForUnresolvedTypeVariable() {
        assertEquals(Object.class, RetryListenerTypeResolver.resolve(BaseListener.class));
    }

    /**
     * 泛型数组作为嵌套类型实参时必须原样保留：resolveHierarchy 的 substitute 走
     * GenericArrayType 分支解析出 String[]，再交给 TypeToken.getParameterized 拼回
     * List<String[]>。这条分支任何一处出错都只会静默降级成 List<Object>，
     * 不会抛异常，而下游 GsonTool.fromJson 用 Object 反序列化数组元素会全部失败。
     *
     * <p>实测：RetryLinstener<String[]> 的泛型实参是 Class（class [Ljava.lang.String;），
     * 不是 GenericArrayType；GenericArrayType 分支只在 List<String[]> 这类嵌套位置才会被走到。
     */
    @Test
    void preservesNestedGenericArrayTypeWhenDeserializing() {
        Type parameterType = RetryListenerTypeResolver.resolve(NestedArrayPayloadListener.class);

        List<Payload[]> payloads = GsonTool.fromJson(
                "[[{\"name\":\"first\"}],[{\"name\":\"second\"},{\"name\":\"third\"}]]", parameterType);

        assertEquals(2, payloads.size());
        assertEquals(1, payloads.get(0).length);
        assertEquals("first", payloads.get(0)[0].getName());
        assertEquals(2, payloads.get(1).length);
        assertEquals("second", payloads.get(1)[0].getName());
        assertEquals("third", payloads.get(1)[1].getName());
    }

    /**
     * 顶层数组类型参数：Java 反射给的是 Class 而非 GenericArrayType，
     * 由 substitute 末尾的兜底 return type 原样返回。这里用真实 Gson 反序列化验证，
     * 而不是只比对 Type 相等——只有反序列化成功才能证明数组形状没丢。
     */
    @Test
    void preservesTopLevelArrayTypeWhenDeserializing() {
        Type parameterType = RetryListenerTypeResolver.resolve(ArrayPayloadListener.class);

        Payload[] payloads = GsonTool.fromJson(
                "[{\"name\":\"first\"},{\"name\":\"second\"}]", parameterType);

        assertEquals(2, payloads.length);
        assertEquals("first", payloads[0].getName());
        assertEquals("second", payloads[1].getName());
    }

    /**
     * 嵌套位置降级成 Object 的负面守卫：若 GenericArrayType 分支返回 Object.class，
     * 上层 List 的实参就从 String[] 变成 Object，这一条会因反序列化结果不是 List 而报红。
     * 与 preservesNestedGenericArrayTypeWhenDeserializing 打的是同一个分支的不同侧面。
     */
    @Test
    void nestedGenericArrayTypeDoesNotDegradeToObject() {
        Type parameterType = RetryListenerTypeResolver.resolve(NestedArrayPayloadListener.class);

        List<?> payloads = GsonTool.fromJson("[[{\"name\":\"first\"}]]", parameterType);

        assertFalse(payloads.isEmpty(), "List<String[]> 的反序列化结果不能为空");
        assertTrue(payloads.get(0) instanceof Payload[],
                "嵌套泛型数组降级成 Object 会导致元素反序列化成 JsonObject 而非 Payload[]，实际: "
                        + payloads.get(0).getClass().getName());
    }

    private static final class DirectListener implements RetryLinstener<Payload> {
        @Override
        public ExecuteResultStatus consume(Payload param) {
            return ExecuteResultStatus.SUCCESS;
        }
    }

    private interface ListenerContract<Value> extends RetryLinstener<Value> {
    }

    private abstract static class BaseListener<Value> implements ListenerContract<Value> {
        @Override
        public ExecuteResultStatus consume(Value param) {
            return ExecuteResultStatus.SUCCESS;
        }
    }

    private abstract static class IntermediateListener<Value> extends BaseListener<Value> {
    }

    private static final class InheritedListener extends IntermediateListener<Payload> {
    }

    private static final class ListPayloadListener extends BaseListener<List<Payload>> {
    }

    private static final class ArrayPayloadListener extends BaseListener<Payload[]> {
    }

    private static final class NestedArrayPayloadListener extends BaseListener<List<Payload[]>> {
    }

    private static final class Payload {
        private String name;

        String getName() {
            return name;
        }
    }
}
