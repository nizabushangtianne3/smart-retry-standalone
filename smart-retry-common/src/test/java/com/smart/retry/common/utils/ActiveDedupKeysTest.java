package com.smart.retry.common.utils;

import com.smart.retry.common.constant.RetryTaskStatus;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 活动去重键编码的纯算法契约。
 *
 * <p>这些断言固定的是三方言 DDL 与 mapper 共同依赖的口径：前缀为任务编码的
 * Unicode 码点数量、冒号为分隔、NULL/空白业务键不参与去重、以及 UTF-8 字节写入二进制列。
 */
class ActiveDedupKeysTest {

    @Test
    void ofPrefixesCodePointCountOfTaskCode() {
        // 码点而非 UTF-16 字符：代理对算一个码点
        assertEquals("2:abcd", ActiveDedupKeys.of("ab", "cd"));
        assertEquals("1:ab", ActiveDedupKeys.of("a", "b"));
    }

    @Test
    void ofCountsEmojiAsSingleCodePoint() {
        String emoji = new StringBuilder().appendCodePoint(0x1F600).toString();
        String taskCode = emoji + emoji;
        assertEquals(2, ActiveDedupKeys.codePointLength(taskCode));
        // UTF-16 下是两个字符一个代理对，长度是 2，但码点是 1
        assertEquals(4, taskCode.length());
        assertEquals("2:" + taskCode + "b", ActiveDedupKeys.of(taskCode, "b"));
    }

    @Test
    void ofReturnsNullWhenTaskCodeIsNull() {
        assertNull(ActiveDedupKeys.of(null, "uniqueKey"));
    }

    @Test
    void ofReturnsNullWhenUniqueKeyIsBlank() {
        assertNull(ActiveDedupKeys.of("taskCode", null));
        assertNull(ActiveDedupKeys.of("taskCode", ""));
        assertNull(ActiveDedupKeys.of("taskCode", " "));
        assertNull(ActiveDedupKeys.of("taskCode", "   "));
        assertNull(ActiveDedupKeys.of("taskCode", "\t"));
        assertNull(ActiveDedupKeys.of("taskCode", "\n"));
        assertNull(ActiveDedupKeys.of("taskCode", "\r"));
        assertNull(ActiveDedupKeys.of("taskCode", "\f"));
        
    }

    @Test
    void ofKeepsUniqueKeyWithOnlyLeadingAndTrailingWhitespace() {
        // 只要含非空白字符就视为启用去重，不做 trim
        assertEquals("8:taskCode unique ", ActiveDedupKeys.of("taskCode", " unique "));
    }

    @Test
    void legacyOfKeepsRawTaskCodeWithoutCodePointPrefix() {
        assertEquals("taskCode:uniqueKey", ActiveDedupKeys.legacyOf("taskCode", "uniqueKey"));
        assertNull(ActiveDedupKeys.legacyOf(null, "uniqueKey"));
        assertNull(ActiveDedupKeys.legacyOf("taskCode", " "));
    }

    @Test
    void normalizeUniqueKeyMapsBlankToNullAndKeepsNonBlank() {
        assertNull(ActiveDedupKeys.normalizeUniqueKey(null));
        assertNull(ActiveDedupKeys.normalizeUniqueKey("  "));
        assertEquals("uniqueKey", ActiveDedupKeys.normalizeUniqueKey("uniqueKey"));
    }

    @Test
    void hasActiveBusinessKeyDistinguishesBlankFromNonBlank() {
        assertFalse(ActiveDedupKeys.hasActiveBusinessKey(null));
        assertFalse(ActiveDedupKeys.hasActiveBusinessKey(""));
        assertFalse(ActiveDedupKeys.hasActiveBusinessKey(" \t\n\r\f"));

    }

    @Test
    void encodeReturnsUtf8BytesAndNullForNull() {
        assertNull(ActiveDedupKeys.encode(null));
        byte[] expected = "8:taskCodeuniqueKey".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(expected, ActiveDedupKeys.encode(ActiveDedupKeys.of("taskCode", "uniqueKey")));
    }

    @Test
    void encodeOfEmojiKeyStaysOnRawUtf8Bytes() {
        String emoji = new StringBuilder().appendCodePoint(0x1F680).toString();
        String key = ActiveDedupKeys.of(emoji + emoji, emoji);
        assertArrayEquals(key.getBytes(StandardCharsets.UTF_8), ActiveDedupKeys.encode(key));
    }

    @Test
    void isActiveCoversEveryStatusAndRetryNumCombination() {
        // WAITING / RUNNING 无条件活动
        assertTrue(ActiveDedupKeys.isActive(RetryTaskStatus.WAITING.getCode(), 0));
        assertTrue(ActiveDedupKeys.isActive(RetryTaskStatus.WAITING.getCode(), 5));
        assertTrue(ActiveDedupKeys.isActive(RetryTaskStatus.RUNNING.getCode(), null));
        assertTrue(ActiveDedupKeys.isActive(RetryTaskStatus.RUNNING.getCode(), 0));
        // SUCCESS 永不活动，与剩余次数无关
        assertFalse(ActiveDedupKeys.isActive(RetryTaskStatus.SUCCESS.getCode(), 5));
        assertFalse(ActiveDedupKeys.isActive(RetryTaskStatus.SUCCESS.getCode(), null));
        // FAIL 仅在仍有剩余次数时活动
        assertTrue(ActiveDedupKeys.isActive(RetryTaskStatus.FAIL.getCode(), 1));
        assertFalse(ActiveDedupKeys.isActive(RetryTaskStatus.FAIL.getCode(), 0));
        assertFalse(ActiveDedupKeys.isActive(RetryTaskStatus.FAIL.getCode(), null));
        // 空状态视为非活动
        assertFalse(ActiveDedupKeys.isActive(null, 5));
    }

    @Test
    void ofPersistedReturnsNullUnlessStatusIsActive() {
        assertNull(ActiveDedupKeys.ofPersisted("taskCode", "uniqueKey",
                RetryTaskStatus.SUCCESS.getCode(), 3));
        assertNull(ActiveDedupKeys.ofPersisted("taskCode", "uniqueKey",
                RetryTaskStatus.FAIL.getCode(), 0));
        assertNull(ActiveDedupKeys.ofPersisted(null, "uniqueKey",
                RetryTaskStatus.WAITING.getCode(), 1));
    }

    @Test
    void ofPersistedDelegatesToOfForActiveStatus() {
        String expected = ActiveDedupKeys.of("taskCode", "uniqueKey");
        assertEquals(expected, ActiveDedupKeys.ofPersisted("taskCode", "uniqueKey",
                RetryTaskStatus.WAITING.getCode(), 1));
        assertEquals(expected, ActiveDedupKeys.ofPersisted("taskCode", "uniqueKey",
                RetryTaskStatus.FAIL.getCode(), 2));
        // 活动状态但业务键空白，仍然没有键
        assertNull(ActiveDedupKeys.ofPersisted("taskCode", " ",
                RetryTaskStatus.RUNNING.getCode(), 1));
    }

    @Test
    void maxTaskCodePlusUniqueKeyStaysInsideUtf8Budget() {
        // DDL 列是 VARBINARY(784)/BYTEA/RAW(784)；满额 4 字节码点也要放得下
        String fourByte = new StringBuilder().appendCodePoint(0x1F600).toString();
        String taskCode = repeat(fourByte, ActiveDedupKeys.MAX_TASK_CODE_LENGTH);
        String uniqueKey = repeat(fourByte, ActiveDedupKeys.MAX_UNIQUE_KEY_LENGTH);
        String key = ActiveDedupKeys.of(taskCode, uniqueKey);
        assertTrue(ActiveDedupKeys.encode(key).length <= ActiveDedupKeys.MAX_BYTE_LENGTH,
                () -> "活动键超出二进制列上限: " + ActiveDedupKeys.encode(key).length);
    }

    private static String repeat(String value, int count) {
        StringBuilder builder = new StringBuilder(value.length() * count);
        for (int index = 0; index < count; index++) {
            builder.append(value);
        }
        return builder.toString();
    }

    /**
     * 垂直制表符 {@code \u000B} 是空白集里的第六个成员，此前从未被断言。
     *
     * <p>{@code hasActiveBusinessKey} 逐个字符排除 {@code ' ' \t \n \r \f \u000B}。
     * 既有用例只固定了前五个，删掉 {@code \u000B} 子句后原有五条空白断言依然全绿——
     * 即这个字符的回归无人守护。判据直接决定 active_dedup_key 是否为 null，
     * 而 SQL 侧靠它做唯一约束，所以这不是理论边界。
     */
    @Test
    void verticalTabCountsAsBlankInBusinessKeyProbe() {
        assertFalse(ActiveDedupKeys.hasActiveBusinessKey("\u000B"));
        assertFalse(ActiveDedupKeys.hasActiveBusinessKey(" \t\n\r\f\u000B"));

        assertNull(ActiveDedupKeys.of("taskCode", "\u000B"));
        assertNull(ActiveDedupKeys.normalizeUniqueKey("\u000B"));
    }

    /**
     * 放行侧：含 {@code \u000B} 不等于一律拒绝，只要有任一非空白字符就启用去重。
     *
     * <p>没有这一条，把判据写成"含 \u000B 即空白串"也能让上面两条全绿。
     */
    @Test
    void verticalTabDoesNotDisableDedupWhenMixedWithVisibleText() {
        assertTrue(ActiveDedupKeys.hasActiveBusinessKey("a\u000Bb"));
        assertTrue(ActiveDedupKeys.hasActiveBusinessKey("\u000B x"));

        assertNotNull(ActiveDedupKeys.of("taskCode", "\u000B x"));
        assertEquals("\u000B x", ActiveDedupKeys.normalizeUniqueKey("\u000B x"));
    }

    /**
     * 空白集是显式枚举，不是 {@code Character.isWhitespace} 的宽 Unicode 集。
     *
     * <p>{@code Character.isWhitespace} 另外认 U+001C/001D/001F/0085/2028 这些
     * 文件与行分隔符，把它们并进来会让一段含 FS 的可打印业务串被误判成空白，
     * 静默关掉该任务的去重。这条把显式清单的边界钉住。
     */
    @Test
    void unicodeFileSeparatorsAreNotTreatedAsBlank() {
        assertTrue(ActiveDedupKeys.hasActiveBusinessKey("\u001C"));
        assertTrue(ActiveDedupKeys.hasActiveBusinessKey("\u001D\u001F"));
        assertTrue(ActiveDedupKeys.hasActiveBusinessKey("\u0085"));
        assertTrue(ActiveDedupKeys.hasActiveBusinessKey("\u2028"));
        assertTrue(ActiveDedupKeys.hasActiveBusinessKey("\u00A0"));

        assertNotNull(ActiveDedupKeys.of("taskCode", "\u0085x"));
    }

}
