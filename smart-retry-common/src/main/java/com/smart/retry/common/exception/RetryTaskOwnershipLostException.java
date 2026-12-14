package com.smart.retry.common.exception;

/**
 * @Author codex
 * @Version RetryTaskOwnershipLostException.java, v 0.1 2026年12月13日 00:00 codex
 * @Description: 执行完成后发现任务租约已失效
 */
public class RetryTaskOwnershipLostException extends RetryException {

    public RetryTaskOwnershipLostException(Long taskId) {
        super("retry task terminal update skipped because its lease is no longer owned, taskId:" + taskId);
    }
}
