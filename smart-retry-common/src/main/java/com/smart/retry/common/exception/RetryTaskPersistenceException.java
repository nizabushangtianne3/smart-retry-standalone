package com.smart.retry.common.exception;

/**
 * 业务已执行后，任务状态持久化失败；此时不能根据内存状态推断数据库状态。
 */
public class RetryTaskPersistenceException extends RetryException {

    private final Long taskId;

    public RetryTaskPersistenceException(Long taskId, String operation, Throwable cause) {
        super("retry task persistence failed, taskId: " + taskId + ", operation: " + operation, cause);
        this.taskId = taskId;
    }

    public Long getTaskId() {
        return taskId;
    }
}
