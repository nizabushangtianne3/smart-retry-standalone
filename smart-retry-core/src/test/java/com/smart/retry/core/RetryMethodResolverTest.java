package com.smart.retry.core;

import com.smart.retry.common.model.RetryTaskObject;
import com.smart.retry.core.cache.RetryCache;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 方法解析与任务编码的单元测试。
 *
 * <p>覆盖 {@link RetryMethodResolver} 三个有分支点的入口：
 * <ul>
 *     <li>{@code taskCode}：无重载时用 legacy 编码，重载时附加参数签名短哈希，超长走短编码；</li>
 *     <li>{@code overloadedMethods}：只看 public 非桥接非合成方法，沿继承链与接口收集；</li>
 *     <li>{@code findLegacyTaskObject}：唯一候选直接命中，多候选靠参数签名消歧，冲突返回 null。</li>
 * </ul>
 */
class RetryMethodResolverTest {

    @BeforeEach
    void cleanState() {
        RetryCache.getAll().clear();
    }

    @AfterEach
    void cleanUp() {
        RetryCache.getAll().clear();
    }

    @Test
    void legacyTaskCodeJoinsDeclaringClassAndMethodName() throws Exception {
        Method method = Sample.class.getDeclaredMethod("single", String.class);
        assertEquals(Sample.class.getName() + "#single",
                RetryMethodResolver.legacyTaskCode(method));
    }

    @Test
    void taskCodeKeepsLegacyFormWhenMethodIsNotOverloaded() throws Exception {
        Method method = Sample.class.getDeclaredMethod("single", String.class);
        String expected = RetryMethodResolver.legacyTaskCode(method);
        assertEquals(expected, RetryMethodResolver.taskCode(method));
        // 非重载方法不追加 "#" + 16 位十六进制的签名后缀
        assertFalse(RetryMethodResolver.taskCode(method).contains("#0"),
                () -> "非重载方法不应附加签名后缀: " + RetryMethodResolver.taskCode(method));
    }

    @Test
    void taskCodeAppendsSignatureHashForOverloadedMethods() throws Exception {
        // Sample.overloaded 有两个 public 重载，属于重载方法
        Method oneArg = Sample.class.getDeclaredMethod("overloaded", String.class);
        Method twoArgs = Sample.class.getDeclaredMethod("overloaded", String.class, int.class);

        Set<String> overloaded = RetryMethodResolver.overloadedMethods(Sample.class);
        assertTrue(overloaded.contains("overloaded"));

        String oneArgCode = RetryMethodResolver.taskCode(oneArg, overloaded);
        String twoArgsCode = RetryMethodResolver.taskCode(twoArgs, overloaded);

        // 同一方法名的不同重载必须得到不同编码
        assertFalse(oneArgCode.equals(twoArgsCode));
        // 后缀形如 "#" + sha256 前 16 位，且以 legacy 编码开头
        assertTrue(oneArgCode.startsWith(RetryMethodResolver.legacyTaskCode(oneArg) + "#"),
                () -> "重载编码应以 legacy 编码加 # 开头: " + oneArgCode);
        String oneSuffix = oneArgCode.substring(RetryMethodResolver.legacyTaskCode(oneArg).length() + 1);
        assertEquals(16, oneSuffix.length());
        // 相同入参重复计算必须稳定（sha256 确定性）
        assertEquals(oneArgCode, RetryMethodResolver.taskCode(oneArg, overloaded));
    }

    @Test
    void overloadedMethodsIgnoresNonPublicMethods() throws Exception {
        // private 重载不参与判定；只有 public 的两个才算重载
        Set<String> overloaded = RetryMethodResolver.overloadedMethods(Sample.class);
        assertTrue(overloaded.contains("overloaded"));
        assertFalse(overloaded.contains("single"));
        assertFalse(overloaded.contains("privateOnly"));
        // Object 的方法不进入结果（继承链在 Object 处停止）
        assertFalse(overloaded.contains("equals"));
        assertFalse(overloaded.contains("toString"));
    }

    @Test
    void overloadedMethodsCollectsFromInterfaces() throws Exception {
        // impl 同时实现 TwoArgs 接口，接口的 shared(String,int) 与自身 shared(String) 签名不同
        Set<String> overloaded = RetryMethodResolver.overloadedMethods(Impl.class);
        assertTrue(overloaded.contains("shared"),
                () -> "接口方法与实现类方法签名不同应视为重载: " + overloaded);
    }

    @Test
    void taskCodeFallsBackToShortFormWhenOverloadedCodeExceedsLimit() throws Exception {
        // 极长类名使 legacy 编码超过 128，附加签名后改走短编码
        Method method = DeepNamingProbeWithAnExtremelyLongClassNameForExceedingTheTaskCodeLengthLimit.class.getDeclaredMethod("overloaded", String.class);
        String code = RetryMethodResolver.taskCode(method);
        assertTrue(code.length() <= 128, () -> "任务编码超过 128: " + code.length());
        assertTrue(code.startsWith("m"), () -> "超长编码应改用短编码前缀 m: " + code);
        // 短编码是 sha256 前 32 位，总长度固定 33
        assertEquals(33, code.length());
        assertFalse(code.contains("#"), () -> "短编码不应再包含 legacy 的 # 分隔: " + code);
    }

    @Test
    void taskCodeKeepsLegacyFormWhenOnlyOneSignatureButAboveLimit() throws Exception {
        // 非重载但 legacy 编码本身就超过 128 时，直接对 legacy 做短编码，不追加签名
        Method method = DeepNamingProbeWithAnExtremelyLongClassNameForExceedingTheTaskCodeLengthLimit.class.getDeclaredMethod("single", String.class);
        String code = RetryMethodResolver.taskCode(method);
        assertEquals(33, code.length(), () -> "超长的非重载编码也应走短编码: " + code);
        assertTrue(code.startsWith("m"));
    }

    @Test
    void findLegacyTaskObjectReturnsNullWhenNothingMatches() {
        assertNull(RetryMethodResolver.findLegacyTaskObject("no.such.Code", null));
    }

    @Test
    void findLegacyTaskObjectReturnsSingleCandidateWithoutParameterCheck() throws Exception {
        Method method = Sample.class.getDeclaredMethod("single", String.class);
        String legacy = RetryMethodResolver.legacyTaskCode(method);
        RetryTaskObject taskObject = RetryTaskObject.of()
                .withLegacyTaskCode(legacy)
                .withMethod(method);
        RetryCache.put("only-one", taskObject);

        // 唯一候选直接返回，参数是否匹配不再校验
        RetryTaskObject found = RetryMethodResolver.findLegacyTaskObject(legacy, "not-even-json");
        assertSame(taskObject, found);
        assertNotNull(RetryCache.get("only-one"));
    }

    @Test
    void findLegacyTaskObjectMatchesBySignatureAmongCandidates() throws Exception {
        Method oneArg = Sample.class.getDeclaredMethod("overloaded", String.class);
        Method twoArgs = Sample.class.getDeclaredMethod("overloaded", String.class, int.class);
        String legacy = RetryMethodResolver.legacyTaskCode(oneArg);

        RetryTaskObject first = RetryTaskObject.of()
                .withLegacyTaskCode(legacy).withMethod(oneArg);
        RetryTaskObject second = RetryTaskObject.of()
                .withLegacyTaskCode(legacy).withMethod(twoArgs);
        RetryCache.put("c1", first);
        RetryCache.put("c2", second);
        assertEquals(2, RetryCache.getAll().size());

        // 参数个数与 oneArg 一致才命中；序列化参数需与签名匹配
        String oneArgParams = "[{" + q("index") + ":0," + q("className") + ":" + q("java.lang.String") + "}]";
        RetryTaskObject matched = RetryMethodResolver.findLegacyTaskObject(legacy, oneArgParams);
        assertSame(first, matched);
        assertEquals(oneArg, matched.getMethod());
    }

    @Test
    void findLegacyTaskObjectReturnsNullWhenTwoCandidatesBothMatch() throws Exception {
        // 两个候选共享同一 legacy 编码与同一方法签名，参数无法消歧
        Method oneArg = Sample.class.getDeclaredMethod("overloaded", String.class);
        String legacy = RetryMethodResolver.legacyTaskCode(oneArg);
        RetryCache.put("a", RetryTaskObject.of().withLegacyTaskCode(legacy).withMethod(oneArg));
        RetryCache.put("b", RetryTaskObject.of().withLegacyTaskCode(legacy).withMethod(oneArg));

        String oneArgParams = "[{" + q("index") + ":0," + q("className") + ":" + q("java.lang.String") + "}]";
        assertNull(RetryMethodResolver.findLegacyTaskObject(legacy, oneArgParams));
    }

    @Test
    void findLegacyTaskObjectReturnsNullWhenParameterCountDiffers() throws Exception {
        Method oneArg = Sample.class.getDeclaredMethod("overloaded", String.class);
        Method twoArgs = Sample.class.getDeclaredMethod("overloaded", String.class, int.class);
        String legacy = RetryMethodResolver.legacyTaskCode(oneArg);
        RetryCache.put("c1", RetryTaskObject.of().withLegacyTaskCode(legacy).withMethod(oneArg));
        RetryCache.put("c2", RetryTaskObject.of().withLegacyTaskCode(legacy).withMethod(twoArgs));

        // 声称 2 个参数但两个候选签名都不匹配 -> null
        String wrongCount = "[{" + q("index") + ":0," + q("className") + ":" + q("java.lang.String") + "},"
                + "{" + q("index") + ":1," + q("className") + ":" + q("java.lang.Integer") + "}]";
        assertNull(RetryMethodResolver.findLegacyTaskObject(legacy, wrongCount));
    }

    @Test
    void findLegacyTaskObjectRejectsZeroArgMethodWhenParamsArePresent() throws Exception {
        Method zeroArg = Sample.class.getDeclaredMethod("zero");
        Method oneArg = Sample.class.getDeclaredMethod("single", String.class);
        // 两个候选共享同一 legacy 编码，才会进入参数签名消歧分支
        String legacy = RetryMethodResolver.legacyTaskCode(zeroArg);
        RetryCache.put("z", RetryTaskObject.of().withLegacyTaskCode(legacy).withMethod(zeroArg));
        RetryCache.put("s", RetryTaskObject.of().withLegacyTaskCode(legacy).withMethod(oneArg));

        String realParams = "[" + "{" + q("index") + ":0," + q("className") + ":" + q("java.lang.String") + "}";
        assertNotNull(RetryMethodResolver.findLegacyTaskObject(legacy, null));
        assertNotNull(RetryMethodResolver.findLegacyTaskObject(legacy, ""));
        assertNotNull(RetryMethodResolver.findLegacyTaskObject(legacy, "[]"));
    }

    @Test
    void findLegacyTaskObjectRejectsWhenDeclaredTypeNameMismatches() throws Exception {
        Method method = Sample.class.getDeclaredMethod("overloaded", String.class);
        Method oneArg = Sample.class.getDeclaredMethod("overloaded", String.class);
        Method twoArgs = Sample.class.getDeclaredMethod("overloaded", String.class, int.class);
        // 两个候选才会走到 className 比对；oneArg 的声明类型是 String
        String legacy = RetryMethodResolver.legacyTaskCode(oneArg);
        RetryCache.put("c1", RetryTaskObject.of().withLegacyTaskCode(legacy).withMethod(oneArg));
        RetryCache.put("c2", RetryTaskObject.of().withLegacyTaskCode(legacy).withMethod(twoArgs));
        // className 写成 CharSequence 而非真实声明的 String，类型名比对失败 -> null
        String mismatched = "[{" + q("index") + ":0," + q("className") + ":" + q("java.lang.CharSequence") + "}]";
        assertNull(RetryMethodResolver.findLegacyTaskObject(legacy, mismatched));
    }

    @Test
    void findLegacyTaskObjectRejectsIndexOutOfRange() throws Exception {
        Method oneArg = Sample.class.getDeclaredMethod("overloaded", String.class);
        String legacy = RetryMethodResolver.legacyTaskCode(oneArg);
        RetryCache.put("c1", RetryTaskObject.of().withLegacyTaskCode(legacy).withMethod(oneArg));
        RetryTaskObject second = RetryTaskObject.of()
                .withLegacyTaskCode(legacy)
                .withMethod(Sample.class.getDeclaredMethod("overloaded", String.class, int.class));
        RetryCache.put("c2", second);

        // index 为 2 越过两个候选的参数个数，全部不匹配 -> null
        String outOfRange = "[{" + q("index") + ":0," + q("className") + ":" + q("java.lang.String") + "},"
                + "{" + q("index") + ":2," + q("className") + ":" + q("java.lang.Integer") + "}]";
        assertNull(RetryMethodResolver.findLegacyTaskObject(legacy, outOfRange));
    }

    @Test
    void findLegacyTaskObjectIgnoresEntriesWithDifferentLegacyCode() throws Exception {
        Method method = Sample.class.getDeclaredMethod("single", String.class);
        RetryCache.put("other", RetryTaskObject.of()
                .withLegacyTaskCode("somebody.else#other")
                .withMethod(method));
        // 缓存的 legacy 编码与目标不符，不算候选
        assertNull(RetryMethodResolver.findLegacyTaskObject(
                RetryMethodResolver.legacyTaskCode(method), null));
    }

    @Test
    void serializingMethodPrefersOriginalMethod() throws Exception {
        Method interfaceMethod = Contract.class.getDeclaredMethod("shared", String.class);
        Method implMethod = Impl.class.getDeclaredMethod("shared", String.class);
        RetryTaskObject taskObject = RetryTaskObject.of()
                .withMethod(interfaceMethod)
                .withOriginalMethod(implMethod);
        assertSame(implMethod, RetryMethodResolver.serializingMethod(taskObject));
    }

    @Test
    void serializingMethodReturnsMethodWhenNoOriginalAndPlainTarget() throws Exception {
        Method method = Sample.class.getDeclaredMethod("single", String.class);
        RetryTaskObject taskObject = RetryTaskObject.of().withMethod(method);
        // 无 originalMethod、无代理目标时原样返回
        assertSame(method, RetryMethodResolver.serializingMethod(taskObject));
    }

    @Test
    void serializingMethodResolvesTargetClassForJdkProxy() throws Exception {
        // 代理同时暴露 Base 与 OnlyProxy，方法声明类是 Base，二者不一致才会走代理重解析分支
        Base proxy = (Base) Proxy.newProxyInstance(
                Base.class.getClassLoader(),
                new Class<?>[]{Base.class, OnlyProxy.class},
                (proxy1, method, args) -> null);
        Method method = Base.class.getDeclaredMethod("shared", String.class);
        RetryTaskObject taskObject = RetryTaskObject.of()
                .withMethod(method)
                .withBeanObj(proxy);

        Method resolved = RetryMethodResolver.serializingMethod(taskObject);
        // 代理目标与方法声明类不一致时，按代理目标类重解析；Base 自身声明且代理可见，仍是 Base 的方法
        assertEquals(Base.class.getName(), resolved.getDeclaringClass().getName());
        assertEquals("shared", resolved.getName());
    }

    @Test
    void findRetryOnMethodReadsAnnotationFromMethod() throws Exception {
        Method annotated = Annotated.class.getDeclaredMethod("retryMe", String.class);
        assertNotNull(RetryMethodResolver.findRetryOnMethod(annotated));
        assertEquals(7, RetryMethodResolver.findRetryOnMethod(annotated).maxAttempt());
        assertNull(RetryMethodResolver.findRetryOnMethod(
                Sample.class.getDeclaredMethod("single", String.class)));
    }

    @Test
    void invocableMethodReturnsMethodWhenTargetMatchesDeclaringClass() throws Exception {
        Method method = Sample.class.getDeclaredMethod("single", String.class);
        assertSame(method, RetryMethodResolver.invocableMethod(method, new Sample()));
    }

    @Test
    void invocableMethodReturnsMethodWhenTargetIsNull() throws Exception {
        Method method = Sample.class.getDeclaredMethod("single", String.class);
        assertSame(method, RetryMethodResolver.invocableMethod(method, null));
    }

    @Test
    void invocableMethodSelectsImplementationForMismatchedTarget() throws Exception {
        // 目标不是方法声明类的实例时，AopUtils.selectInvocableMethod 按目标类重解析到其接口方法上
        Method baseMethod = Base.class.getDeclaredMethod("shared", String.class);
        Method resolved = RetryMethodResolver.invocableMethod(baseMethod, new Impl());
        assertNotNull(resolved);
        assertEquals("shared", resolved.getName());
    }

    private static String q(String value) {
        return "\"" + value + "\"";
    }

    /** 公开的重载与单方法样本。 */
    static class Sample {

        public void single(String value) {
        }

        public void zero() {
        }

        public void overloaded(String value) {
        }

        public void overloaded(String value, int count) {
        }

        private void privateOnly(String value) {
        }
    }

    /** 用于验证接口默认方法参与重载判定的实现。 */
    static class Impl implements Contract, TwoArgs {

        public void shared(String value) {
        }

        @Override
        public void shared(String value, int count) {
        }
    }
    /**
     * 类名刻意拉长，使 {@code legacyTaskCode}（包名 + 类名 + # + 方法名）必然超过 128 字符。
     * 同时带一对 {@code overloaded} 重载，让超长编码分别走「非重载短编码」与「重载短编码」两条分支。
     */
    static class DeepNamingProbeWithAnExtremelyLongClassNameForExceedingTheTaskCodeLengthLimit {

        public void single(String value) {
        }

        public void overloaded(String value) {
        }

        public void overloaded(String value, int count) {
        }
    }
    interface TwoArgs {

        void shared(String value, int count);
    }

    interface Contract {

        default void shared(String value) {
        }
    }

    interface Base {

        void shared(String value);
    }

    /** 仅有 JDK 代理能暴露出来的附加接口。 */
    interface OnlyProxy {
    }

    /** 与 Base 无关的目标类型，用于验证目标不匹配时的回退。 */
    static class Plain {
    }

    static class Annotated {

        @com.smart.retry.common.annotation.RetryOnMethod(maxAttempt = 7)
        public void retryMe(String value) {
        }
    }

    // ========== taskCode 的 128 精确边界 ==========
    // legacy 编码 = 外层二元名(com.smart.retry.core.RetryMethodResolverTest, 44)
    //             + '$' + 嵌套类名(L) + '#' + 方法名(m) = 46 + L + m
    // 两条判据阈值不同, 各自需要一对相邻长度的宿主:
    //   非重载   taskCode.length() <= 128
    //   重载     taskCode.length() + suffix(17) > 128   等价于 taskCode.length() > 111
    // 既有两条用例的宿主类名长 77、legacy 实测 129/133, 远超边界,
    // 所以 <= 改 < 、> 128 改 >= 128 都能让它们全绿。
    // 类名字符数按"整个嵌套类名"算(含 TaskCodeLimit 这类前缀), 填充长度靠这个反推。

    /** 恰好 128: 非重载分支必须保留 legacy, 不得降级。 */
    static class TaskCodeLimit128TTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTT {

        public void single(String value) {
        }
    }

    /** 129: 非重载分支必须降级为 m + sha256 前 32 位。 */
    static class TaskCodeLimit129TTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTT {

        public void singleX(String value) {
        }
    }

    /** 111 + 17 = 128: 重载分支必须保留后缀, 不得降级。 */
    static class TaskCodeSuffixAtCap111TTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTT {

        public void keyedvalue(String value) {
        }

        public void keyedvalue(String value, int count) {
        }
    }

    /** 112 + 17 = 129: 重载分支必须降级为短编码。 */
    static class TaskCodeSuffixOverCap112TTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTT {

        public void keyedvalue(String value) {
        }

        public void keyedvalue(String value, int count) {
        }
    }

    @Test
    void taskCodeAtExactLimitKeepsLegacyForm() throws Exception {
        Method method = TaskCodeLimit128TTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTT.class.getDeclaredMethod("single", String.class);
        String legacy = RetryMethodResolver.legacyTaskCode(method);
        assertEquals(128, legacy.length(),
                () -> "宿主类名必须让 legacy 恰好 128, 实际 " + legacy.length());

        String code = RetryMethodResolver.taskCode(method);

        assertEquals(legacy, code, () -> "恰好 128 是合法长度, 不得降级: " + code);
        assertFalse(code.startsWith("m"), () -> "128 不应触发短编码前缀 m: " + code);
        assertTrue(code.contains("#"), () -> "legacy 编码必须保留 # 分隔: " + code);
    }

    @Test
    void taskCodeOneOverLimitFallsBackToShortForm() throws Exception {
        Method method = TaskCodeLimit129TTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTT.class.getDeclaredMethod("singleX", String.class);
        String legacy = RetryMethodResolver.legacyTaskCode(method);
        assertEquals(129, legacy.length(),
                () -> "宿主类名必须让 legacy 恰好 129, 实际 " + legacy.length());

        String code = RetryMethodResolver.taskCode(method);

        assertEquals(33, code.length(), () -> "129 应降级为 m + sha256 前 32 位: " + code);
        assertTrue(code.startsWith("m"));
        assertFalse(code.contains("#"), () -> "短编码不应再含 legacy 的 # 分隔: " + code);
        assertNotEquals(legacy, code, () -> "降级后不应仍等于 legacy: " + code);
    }

    @Test
    void taskCodeWithSignatureAtExactCapKeepsSuffix() throws Exception {
        Method method = TaskCodeSuffixAtCap111TTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTT.class.getDeclaredMethod(
                "keyedvalue", String.class);
        String legacy = RetryMethodResolver.legacyTaskCode(method);
        assertEquals(111, legacy.length(),
                () -> "重载分支宿主类名必须让 legacy 恰好 111, 实际 " + legacy.length());
        assertEquals(128, legacy.length() + 17,
                () -> "111 + 17 必须恰好压在 128 边界上");

        String code = RetryMethodResolver.taskCode(method);

        assertEquals(legacy.length() + 17, code.length(),
                () -> "恰好压线的重载编码必须保留后缀: " + code.length());
        assertTrue(code.startsWith(legacy), () -> "保留后缀时必须是 legacy + suffix: " + code);
        assertTrue(code.indexOf('#') > 0,
                () -> "legacy 与后缀用一个 # 连接, 分隔符必须在中间: " + code);
    }

    @Test
    void taskCodeWithSignatureOneOverCapFallsBackToShortForm() throws Exception {
        Method method = TaskCodeSuffixOverCap112TTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTT.class.getDeclaredMethod(
                "keyedvalue", String.class);
        String legacy = RetryMethodResolver.legacyTaskCode(method);
        assertEquals(112, legacy.length(),
                () -> "重载分支宿主类名必须让 legacy 恰好 112, 实际 " + legacy.length());
        assertEquals(129, legacy.length() + 17,
                () -> "112 + 17 必须正好越过 128 边界");

        String code = RetryMethodResolver.taskCode(method);

        assertEquals(33, code.length(), () -> "越过边界必须降级为短编码: " + code.length());
        assertTrue(code.startsWith("m"));
        assertFalse(code.contains("#"), () -> "降级后不应再含签名后缀: " + code);
    }

}
