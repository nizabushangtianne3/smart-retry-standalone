package com.smart.retry.common.utils;

import com.smart.retry.common.constant.RetryTaskStatus;

import java.nio.charset.StandardCharsets;

/**
 * 活动任务去重键的跨数据库编码。
 * 使用 Unicode 码点数量标识任务编码边界，SQL 的 CHAR_LENGTH/LENGTH 与之对应。
 */
public final class ActiveDedupKeys {

    public static final int MAX_TASK_CODE_LENGTH = 128;
    public static final int MAX_UNIQUE_KEY_LENGTH = 64;
    public static final int MAX_KEY_LENGTH = 196;
    public static final int MAX_BYTE_LENGTH = 784;

    private ActiveDedupKeys() {
    }

    public static boolean hasActiveBusinessKey(String value) {
        if (value == null) {
            return false;
        }
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (current != ' ' && current != '\t' && current != '\n' && current != '\r'
                    && current != '\f' && current != '\u000B') {
                return true;
            }
        }
        return false;
    }

    public static String of(String taskCode, String uniqueKey) {
        if (taskCode == null || !hasActiveBusinessKey(uniqueKey)) {
            return null;
        }
        return codePointLength(taskCode) + ":" + taskCode + uniqueKey;
    }

    public static String legacyOf(String taskCode, String uniqueKey) {
        return taskCode == null || !hasActiveBusinessKey(uniqueKey) ? null : taskCode + ":" + uniqueKey;
    }

    public static String normalizeUniqueKey(String uniqueKey) {
        return hasActiveBusinessKey(uniqueKey) ? uniqueKey : null;
    }

    /**
     * 活动键按 UTF-8 字节写入二进制列，与数据库的字节精确比较保持一致。
     */
    public static byte[] encode(String activeDedupKey) {
        return activeDedupKey == null ? null : activeDedupKey.getBytes(StandardCharsets.UTF_8);
    }

    public static boolean isActive(Integer status, Integer retryNum) {
        if (status == null) {
            return false;
        }
        if (status.intValue() == RetryTaskStatus.WAITING.getCode()
                || status.intValue() == RetryTaskStatus.RUNNING.getCode()) {
            return true;
        }
        return status.intValue() == RetryTaskStatus.FAIL.getCode()
                && retryNum != null && retryNum > 0;
    }

    public static int codePointLength(String value) {
        return value == null ? 0 : value.codePointCount(0, value.length());
    }

    /**
     * 按持久化状态计算活动键。活动键仅在任务处于"活动"状态时存在，
     * 与数据库 SQL 侧的历史公式保持同一语义：
     * 待执行/执行中，或"失败但仍剩余重试次数"。
     *
     * @param taskCode  任务编码，不可为空
     * @param uniqueKey 业务唯一键，空白（ASCII 空白）视为未启用去重
     * @param status    持久化状态码
     * @param retryNum  持久化剩余次数
     * @return 活动键；非活动状态或未启用去重时返回 null
     */
    public static String ofPersisted(String taskCode, String uniqueKey, Integer status, Integer retryNum) {
        if (taskCode == null || !isActive(status, retryNum)) {
            return null;
        }
        return of(taskCode, uniqueKey);
    }

    /**
     * 截断到数据库列可容纳的最大字符数，与 SQL 侧 LEFT(task_code, 128)/LEFT(unique_key, 64) 对齐。
     */
    public static String truncateTaskCode(String taskCode) {
        return taskCode == null ? null : limit(taskCode, MAX_TASK_CODE_LENGTH);
    }

    public static String truncateUniqueKey(String uniqueKey) {
        return uniqueKey == null ? null : limit(uniqueKey, MAX_UNIQUE_KEY_LENGTH);
    }

    private static String limit(String value, int maxCodePoints) {
        if (codePointLength(value) <= maxCodePoints) {
            return value;
        }
        int end = value.offsetByCodePoints(0, maxCodePoints);
        return value.substring(0, end);
    }
}