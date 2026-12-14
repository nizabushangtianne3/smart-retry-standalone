package com.smart.retry.common;

import com.smart.retry.common.model.RetryTaskBuilder;
import com.smart.retry.common.model.TaskExecutionResult;

/**
 * 重试任务操作接口，提供任务的创建、异步触发和同步触发能力。
 *
 * <p>使用方式：
 * <pre>{@code
 * // 1. 创建任务（参与调用方事务，与业务同事务持久化）
 * long taskId = operator.createTask(builder);
 *
 * // 2. 异步触发（线程池可用时提交执行；饱和或停用时可能由调用线程执行）
 * operator.invokeTaskAsync(taskId);
 *
 * // 3. 同步触发一次（当前线程阻塞执行，仅执行一次）
 * TaskExecutionResult result = operator.invokeTaskOnceSync(taskId);
 * //    result != null 表示真实执行了一次；失败后由调度器异步推进后续重试
 * }</pre>
 *
 * <p><b>事务说明：</b>手动触发使用独立事务，避免调用方事务回滚时把任务状态一并回滚。
 * 同步触发会等待本次执行结束；异步触发在调用方事务提交后才提交线程池，调用方回滚时不执行。
 *
 * @Author xiaoqiang
 * @Version RetryTaskCreator.java, v 0.1 2025年02月20日 17:37 xiaoqiang
 * @Description: 重试任务操作接口
 */
public interface RetryTaskOperator<T> {

    /**
     * 创建重试任务并持久化到数据库。
     * 任务在调用方事务内创建（REQUIRED 传播），与业务操作保持同事务一致性。
     * 相同 taskCode、uniqueKey 的待执行或执行中任务已存在时，幂等返回已有任务 ID。
     * 若并发创建发生数据库唯一约束冲突，则抛出异常并回滚当前事务；调用方可处理后重试，
     * 不会在冲突后的同一事务中查询已有任务或注册提交后入队。
     *
     * @param retryTaskBuilder 任务构建器，包含 taskCode、参数、重试次数、策略等
     * @return 新任务或已有任务的 ID
     * @throws com.smart.retry.common.exception.RetryException 持久化未返回有效任务 ID
     * @throws com.smart.retry.common.exception.DuplicateActiveRetryTaskException 并发创建相同活动任务
     */
    long createTask(RetryTaskBuilder<T> retryTaskBuilder);

    /**
     * 触发任务，异步执行。
     * 调用方存在事务时，任务在该事务提交后才进入线程池；回滚时不执行。
     * 无事务时立即尝试提交线程池。线程池队列饱和或容器已停用时，
     * 为保留手动补偿触发的既有语义，会退化为调用线程同步执行，调用方可能阻塞。
     * 该手动触发兜底与容器调度器的停机丢弃语义不同。
     *
     * @param taskId 任务 ID
     */
    void invokeTaskAsync(long taskId);

    /**
     * 触发任务，同步执行一次。
     * 在当前线程中直接执行，阻塞直到本次执行完成。
     * 仅执行一次，执行失败后的后续重试由调度器（DelayQueue/Producer）异步推进。
     *
     * @param taskId 任务 ID
     * @return 本次执行结果（含业务返回值）；null 表示没有可确认的执行结果
     *         （任务不存在/状态不允许/重试次数耗尽/被去重拦截/执行租约失效）
     */
    TaskExecutionResult invokeTaskOnceSync(long taskId);
}
