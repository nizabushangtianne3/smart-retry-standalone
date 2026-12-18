package com.smart.retry.web.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * @Author smart-retry
 * @Version WebSecurityStartupValidationTest.java, v 0.1 2026年12月18日 smart-retry
 * @Description: 校验 WebSecurityConfig 构造函数里的启动期安全校验，避免弱口令与非显式 CORS 源被静默放行
 *
 * <p>这三个校验全部在构造函数里执行（WebSecurityConfig.java:42-57），即 Spring 容器启动时必然运行。
 * 现有 WebSecurityMockMvcTest 只把它们当成"让上下文能启动的脚手架"——它注入了一个 33 字符的强口令，
 * 却从未断言过任何一条校验规则，改坏校验逻辑不会有任何用例报红。
 */
class WebSecurityStartupValidationTest {

    /** 满足全部非 loopback 约束：长度 >= 16、三类字符、非弱口令库、不等于用户名。 */
    private static final String STRONG_PASSWORD = "Synthetic-Local-Test-Password-42";

    private static final String LOOPBACK_ADDRESS = "127.0.0.1";

    private static WebSecurityProperties properties(String username, String password, List<String> allowedOrigins) {
        WebSecurityProperties properties = new WebSecurityProperties();
        properties.getSecurity().setUsername(username);
        properties.getSecurity().setPassword(password);
        properties.getCors().setAllowedOrigins(allowedOrigins);
        return properties;
    }

    private static MockEnvironment environment(String serverAddress) {
        return new MockEnvironment().withProperty("server.address", serverAddress);
    }

    /**
     * loopback 下弱口令被放行，因为 server.address=127.0.0.1 不可被外部访问（WebSecurityConfig.java:137-139 的早退）。
     * 这是现有 MockMvc 测试隐式依赖的行为——它们只声明了 server.address=127.0.0.1，从未钉住这个分支。
     */
    @Test
    void loopbackDeploymentAcceptsShortPassword() {
        WebSecurityProperties properties = properties("admin", "short", null);

        assertDoesNotThrow(() -> new WebSecurityConfig(properties, environment(LOOPBACK_ADDRESS)),
                "loopback 部署不应套用非 loopback 的口令复杂度要求");
    }

    /**
     * 非 loopback 下弱口令必须被拒。删掉 WebSecurityConfig.java:137-139 的 loopback 早退后，
     * 这一条会因为 loopback 分支和本分支行为趋同而报红。
     */
    @Test
    void nonLoopbackDeploymentRejectsWeakPassword() {
        WebSecurityProperties properties = properties("admin", "short", null);

        assertThrows(IllegalStateException.class,
                () -> new WebSecurityConfig(properties, environment("10.0.0.5")),
                "对外暴露的部署不得接受弱口令");
    }

    /**
     * 默认弱口令库必须真的生效：WebSecurityProperties.java:22 的默认 password 是空串，
     * 所以"空口令被拒"这条守卫是最先被触达的一条。
     */
    @Test
    void blankPasswordIsRejectedEvenOnLoopback() {
        WebSecurityProperties properties = properties("admin", "", null);

        assertThrows(IllegalStateException.class,
                () -> new WebSecurityConfig(properties, environment(LOOPBACK_ADDRESS)),
                "空口令在任何部署形态下都不得放行");
    }

    /**
     * 空用户名同样必须在 loopback 早退之前被拒（WebSecurityConfig.java:129 是第一个判断）。
     */
    @Test
    void blankUsernameIsRejectedBeforeLoopbackShortcut() {
        WebSecurityProperties properties = properties("   ", STRONG_PASSWORD, null);

        assertThrows(IllegalStateException.class,
                () -> new WebSecurityConfig(properties, environment(LOOPBACK_ADDRESS)),
                "空用户名不得因 loopback 早退而被跳过");
    }

    /**
     * 弱口令库逐条生效：库里每一个值都必须在非 loopback 下被拒。
     * 漏掉库中任一项都不会有其他用例报红。
     */
    @Test
    void everyBuiltInWeakPasswordIsRejectedOnNonLoopback() {
        for (String weak : List.of("admin", "admin123", "changeme", "password", "password123",
                "root", "smart-retry", "smartretry", "123456", "12345678", "123456789")) {
            WebSecurityProperties properties = properties("some-user", weak, null);
            assertThrows(IllegalStateException.class,
                    () -> new WebSecurityConfig(properties, environment("203.0.113.7")),
                    "内置弱口令库必须逐条拒绝：" + weak);
        }
    }

    /**
     * 弱口令库是按 trim + 小写归一化后比较的（WebSecurityConfig.java:140-141），
     * 所以大小写与首尾空格不得成为绕过手段。
     */
    @Test
    void weakPasswordMatchingIgnoresCaseAndSurroundingSpaces() {
        WebSecurityProperties properties = properties("some-user", "  ADMIN123  ", null);

        assertThrows(IllegalStateException.class,
                () -> new WebSecurityConfig(properties, environment("203.0.113.7")),
                "弱口令比较必须先归一化大小写与空格，否则 ADMIN123 会绕过");
    }

    /**
     * 口令与用户名相同也必须被拒，且它独立于弱口令库——即使口令不在库里也逃不过。
     */
    @Test
    void passwordIdenticalToUsernameIsRejected() {
        WebSecurityProperties properties = properties("operator", "operator", null);

        assertThrows(IllegalStateException.class,
                () -> new WebSecurityConfig(properties, environment("203.0.113.7")),
                "口令不得与用户名相同");
    }

    /**
     * 16 字符长度下界：15 个字符必须被拒，16 个字符（且满足三类字符）必须放行。
     * 少了放行侧，把下界写坏成更严也不会报红。
     */
    @Test
    void passwordLengthBoundaryIsSixteenCharacters() {
        WebSecurityProperties fifteen = properties("operator", "Abcdefghijk123!", null);
        assertEquals(15, fifteen.getSecurity().getPassword().length());
        assertThrows(IllegalStateException.class,
                () -> new WebSecurityConfig(fifteen, environment("203.0.113.7")),
                "15 字符口令不得满足 16 字符下界");

        WebSecurityProperties sixteen = properties("operator", "Abcdefghijk1234!", null);
        assertEquals(16, sixteen.getSecurity().getPassword().length());
        assertDoesNotThrow(() -> new WebSecurityConfig(sixteen, environment("203.0.113.7")),
                "16 字符且含三类字符的口令必须放行");
    }

    /**
     * 三类字符下界：长度够但只有两类字符仍须被拒。
     * characterCategoryCount 把"数字/大写/符号"都算作独立类别，仅小写不足以过线。
     */
    @Test
    void longPasswordWithTooFewCharacterCategoriesIsRejected() {
        WebSecurityProperties properties = properties("operator", "abcdefghijklmnopqrs", null);

        assertThrows(IllegalStateException.class,
                () -> new WebSecurityConfig(properties, environment("203.0.113.7")),
                "19 个纯小写字母仍是单一字符类别，不得满足三类要求");
    }

    /**
     * 三类字符边界：长度 >= 16 且恰有三类字符必须放行。
     * 这一条同时证明"字符类别"与"长度"是两个独立维度，不能用一个代替另一个。
     */
    @Test
    void longPasswordWithExactlyThreeCharacterCategoriesIsAccepted() {
        WebSecurityProperties properties = properties("operator", "abcdefghijklmnopABC123", null);

        assertDoesNotThrow(() -> new WebSecurityConfig(properties, environment("203.0.113.7")),
                "小写+大写+数字共三类、长度 22，必须满足全部约束");
    }

    /**
     * CORS 白名单必须显式且不含通配符：wildcard 会让 credentials 模式下的任意源都被放行。
     * 默认白名单（localhost:3000 两行）必须继续通过，否则改动会立刻暴露。
     */
    @Test
    void wildcardCorsOriginIsRejectedWhileDefaultOriginsPass() {
        WebSecurityProperties properties = properties("admin", STRONG_PASSWORD, List.of("*"));

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> new WebSecurityConfig(properties, environment(LOOPBACK_ADDRESS)),
                "CORS 白名单不得包含通配符");

        assertEquals("CORS allowed origins must be explicit HTTP(S) origins",
                exception.getMessage(),
                "通配符必须命中显式来源守卫那条分支：若只靠 URI 解析拒绝 'http://**' 会静默漏掉");

        WebSecurityProperties defaults = new WebSecurityProperties();
        defaults.getSecurity().setPassword(STRONG_PASSWORD);
        assertDoesNotThrow(() -> new WebSecurityConfig(defaults, environment(LOOPBACK_ADDRESS)),
                "默认白名单必须继续通过校验");
    }

    /**
     * "null" 字符串在 Origin 头里等价于"无来源"，放入白名单会让反射型来源拿到 credentials，
     * 所以它必须被与空白、通配符同等拒绝。
     */
    @Test
    void literalNullCorsOriginIsRejected() {
        WebSecurityProperties properties = properties("admin", STRONG_PASSWORD, List.of("null"));

        assertThrows(IllegalStateException.class,
                () -> new WebSecurityConfig(properties, environment(LOOPBACK_ADDRESS)),
                "字面量 null 不得作为 CORS 白名单项");
    }

    /**
     * 空白项与 null 项都必须被拒：白名单里混入一个空串会让后续 for 循环越过 URI 解析直接失败，
     * 而不抛出可读的安全错误。
     */
    @Test
    void blankCorsOriginEntryIsRejected() {
        WebSecurityProperties properties = properties("admin", STRONG_PASSWORD, List.of("   "));

        assertThrows(IllegalStateException.class,
                () -> new WebSecurityConfig(properties, environment(LOOPBACK_ADDRESS)),
                "CORS 白名单不得包含空白项");
    }

    /**
     * 带 userinfo 的源（https://user@host）必须被拒：它把凭据写进了 URL，
     * 既泄露口令又绕过 Origin 头的语义。
     */
    @Test
    void corsOriginWithUserInfoIsRejected() {
        WebSecurityProperties properties =
                properties("admin", STRONG_PASSWORD, List.of("https://user@example.com"));

        assertThrows(IllegalStateException.class,
                () -> new WebSecurityConfig(properties, environment(LOOPBACK_ADDRESS)),
                "CORS 源不得包含 userinfo");
    }

    /**
     * 非 HTTP(S) scheme 必须被拒：ftp、file 等 scheme 在浏览器 Origin 里不可能出现。
     */
    @Test
    void nonHttpCorsOriginIsRejected() {
        WebSecurityProperties properties =
                properties("admin", STRONG_PASSWORD, List.of("ftp://example.com"));

        assertThrows(IllegalStateException.class,
                () -> new WebSecurityConfig(properties, environment(LOOPBACK_ADDRESS)),
                "CORS 源必须是 HTTP(S) scheme");
    }

    /**
     * 带 path / query / fragment 的"源"必须被拒：Origin 头语义上只含 scheme+host+port。
     * 三种附加成分都要各有一条，否则只挡 path 不挡 query 也会静默漏过。
     */
    @Test
    void corsOriginWithPathIsRejected() {
        assertThrows(IllegalStateException.class,
                () -> new WebSecurityConfig(
                        properties("admin", STRONG_PASSWORD, List.of("https://example.com/app")),
                        environment(LOOPBACK_ADDRESS)),
                "CORS 源不得携带 path");

        assertThrows(IllegalStateException.class,
                () -> new WebSecurityConfig(
                        properties("admin", STRONG_PASSWORD, List.of("https://example.com?token=1")),
                        environment(LOOPBACK_ADDRESS)),
                "CORS 源不得携带 query");

        assertThrows(IllegalStateException.class,
                () -> new WebSecurityConfig(
                        properties("admin", STRONG_PASSWORD, List.of("https://example.com#frag")),
                        environment(LOOPBACK_ADDRESS)),
                "CORS 源不得携带 fragment");
    }

    /**
     * 无法解析的源（URI.create 抛 IllegalArgumentException）必须转成 IllegalStateException，
     * 而不是让原始异常带着"URI 语法错误"冒到启动流程里、掩盖真实配置问题。
     */
    @Test
    void malformedCorsOriginIsReportedAsStartupFailure() {
        WebSecurityProperties properties = properties("admin", STRONG_PASSWORD, List.of("http://exa mple.com"));

        assertThrows(IllegalStateException.class,
                () -> new WebSecurityConfig(properties, environment(LOOPBACK_ADDRESS)),
                "无法解析的 CORS 源必须以 IllegalStateException 形式让启动失败");
    }

    /**
     * 空白名单与 null 白名单都直接放行（WebSecurityConfig.java:179-181 的早退）：
     * 不配 CORS 是合法形态，不能因为"没配"就让容器起不来。
     */
    @Test
    void emptyCorsOriginListIsAccepted() {
        WebSecurityProperties properties = properties("admin", STRONG_PASSWORD, List.of());

        assertDoesNotThrow(() -> new WebSecurityConfig(properties, environment(LOOPBACK_ADDRESS)),
                "未配置 CORS 白名单是合法形态，不得阻断启动");
    }

    /**
     * server.address 无法解析时必须快速失败：静默回退成 loopback 会让对外监听失去口令保护。
     */
    @Test
    void unresolvableServerAddressFailsStartupInsteadOfAssumingLoopback() {
        WebSecurityProperties properties = properties("admin", STRONG_PASSWORD, null);

        assertThrows(IllegalStateException.class,
                () -> new WebSecurityConfig(properties, environment("not-a-host.invalid")),
                "server.address 无法解析时必须让启动失败，不得默认按 loopback 放行");
    }

    /**
     * 未配置 server.address 时按 loopback 处理（WebSecurityConfig.java:43 的默认值 127.0.0.1，
     * 且 isLoopback 对空白地址返回 false）——这里钉住"默认值来自 environment.getProperty 的 fallback"。
     */
    @Test
    void unsetServerAddressFallsBackToLoopback() {
        WebSecurityProperties properties = properties("admin", "short", null);

        assertDoesNotThrow(() -> new WebSecurityConfig(properties, new MockEnvironment()),
                "未配置 server.address 时应回退到 loopback 语义");
    }
}
