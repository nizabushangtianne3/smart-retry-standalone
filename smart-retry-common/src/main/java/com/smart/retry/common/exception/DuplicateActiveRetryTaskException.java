package com.smart.retry.common.exception;

/**
 * 相同任务标识的活动重试任务发生并发创建冲突。
 */
public class DuplicateActiveRetryTaskException extends RetryException {
    private final String taskCode;
    private final String uniqueKey;

    public DuplicateActiveRetryTaskException(String taskCode, String uniqueKey, Throwable cause) {
        super("duplicate active retry task, taskCode: " + taskCode + ", uniqueKey: " + uniqueKey, cause);
        this.taskCode = taskCode;
        this.uniqueKey = uniqueKey;
    }

    public String getTaskCode() {
        return taskCode;
    }

    public String getUniqueKey() {
        return uniqueKey;
    }
}
