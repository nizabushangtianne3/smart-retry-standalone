package com.smart.retry.common.exception;

/**
 * @Author Codex
 * @Version RetryScheduleException.java, v 0.1 2026年12月14日 Codex
 * @Description: 重试任务计划时间计算失败
 */
public class RetryScheduleException extends RetryException {
    public RetryScheduleException(String message) {
        super(message);
    }

    public RetryScheduleException(String message, Throwable cause) {
        super(message, cause);
    }
}
