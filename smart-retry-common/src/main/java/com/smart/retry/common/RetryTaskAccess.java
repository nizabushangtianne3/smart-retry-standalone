package com.smart.retry.common;

import com.smart.retry.common.model.RetryTask;

import java.util.Date;
import java.util.List;

/**
 * @Author xiaoqiang
 * @Version RetryTaskAcess.java, v 0.1 2025年02月12日 15:34 xiaoqiang
 * @Description: 重试任务存储访问契约：查询、保存、原子认领与终态写入
 */
public interface RetryTaskAccess {


    /**
     * 获取所有死任务 执行时间超过设置的最大的执行时间
     * @return
     */
    List<RetryTask> listDeadTask(int maxExecuteTime);
    /**
     * 获取所有待重试任务
     * @return
     */
    List<RetryTask> listRetryTask();

    /**
     * 获取待重试任务（支持预加载窗口和数量限制）
     * @param maxNextPlanTime 最大下次执行时间，null 则默认 now()
     * @param limit 每次拉取的最大数量
     * @return 待重试任务列表
     */
    List<RetryTask> listRetryTask(java.util.Date maxNextPlanTime, int limit);

    /**
     * 按 next_plan_time、id 升序游标扫描，避免已占位的首页任务阻塞后续任务加载。
     * 默认实现保留旧扩展行为；内置存储实现必须覆盖以提供真正的游标语义。
     */
    default List<RetryTask> listRetryTaskAfter(Date maxNextPlanTime, Date cursorNextPlanTime,
                                               Long cursorId, int limit) {
        return listRetryTask(maxNextPlanTime, limit);
    }


    RetryTask getRetryTask(long taskId);

    /**
     * 保存重试任务
     *
     * <p>已提交的相同 taskCode、uniqueKey 活动任务可以幂等复用；并发插入发生唯一约束冲突时，
     * 必须抛出 {@link com.smart.retry.common.exception.DuplicateActiveRetryTaskException} 并保留数据库异常，
     * 由当前事务回滚，不得在冲突后的同一事务中继续查询补偿。
     *
     * @param retryTask 待保存任务
     * @return 新任务或符合幂等条件的已有任务 ID
     * @throws com.smart.retry.common.exception.DuplicateActiveRetryTaskException 并发创建相同活动任务
     */
    long saveRetryTask(RetryTask retryTask);

    /**
     * 更新重试任务
     * @param retryTask
     */
    void updateRetryTask(RetryTask retryTask);

    /**
     * 原子认领重试任务（兼容扩展接口）。
     *
     * <p>保留旧扩展实现可继续编译；内置 MyBatis 实现会读取当前剩余次数后再执行强 CAS。
     * 第三方扩展若未覆盖带次数的新方法，只能依靠原状态/分片条件防重，不能保证识别过期次数副本。
     *
     * @param id          任务 ID
     * @param executor    本次认领的唯一租约标识（IP 前缀加随机令牌）
     * @param nextPlanTime 认领时计算好的下次执行时间
     * @param shardingKey 任务分片键
     * @return 受影响行数：1=认领成功，0=已被他人认领/状态不满足
     */
    default int claimRetryTask(Long id, String executor, Date nextPlanTime, Long shardingKey) {
        return 0;
    }

    /**
     * 原子认领重试任务（带剩余次数 CAS）。
     *
     * <p>仅当任务仍为 WAITING(0)/FAIL(3)、{@code retry_num >= 1}
     * 且剩余次数与调用方读取的 {@code expectedRetryNum} 一致
     * （且调用方传入的 {@code shardingKey} 与任务本身一致）时，
     * 原子地将任务置为 RUNNING(1)、{@code retry_num - 1}，并写入 executor 与 next_plan_time。
     * 并发下只有一个调用方受影响行数为 1，其余返回 0。
     *
     * @param id          任务 ID
     * @param executor    本次认领的唯一租约标识（IP 前缀加随机令牌）
     * @param nextPlanTime 认领时计算好的下次执行时间
     * @param shardingKey 任务分片键
     * @param expectedRetryNum 认领前读取的剩余重试次数，防止过期副本重复执行
     * @return 受影响行数：1=认领成功，0=已被他人认领/状态不满足
     */
    default int claimRetryTask(Long id, String executor, Date nextPlanTime, Long shardingKey,
                               Integer expectedRetryNum) {
        return claimRetryTask(id, executor, nextPlanTime, shardingKey);
    }

    /**
     * 条件化写入终态（乐观锁 CAS 守卫）。
     *
     * <p>仅当任务仍由 {@code executor} 持有租约（DB {@code executor} == 传入 {@code executor}）
     * 且 {@code retry_num} 与内存副本一致（== 传入 {@code retryNum}，认领后扣减值）时，
     * 原子地将任务写入终态 {@code status}（SUCCESS/FAIL）与 {@code next_plan_time}。
     *
     * <p>用于替代 finally 中的无条件 {@link #updateRetryTask}：防止 stale 副本覆盖
     * DeadLetterTask 复活后的状态（retry_num 已 +1）或新租约持有者写入的 RUNNING
     * （executor 已变更），从而彻底关闭跨实例"认领后覆盖复活状态"的竞态窗口。
     *
     * @param id          任务 ID
     * @param status      终态：SUCCESS(2) 或 FAIL(3)
     * @param executor    认领时写入的唯一租约标识
     * @param retryNum    认领后内存中的剩余重试次数（扣减后值）
     * @param nextPlanTime 下次执行时间（FAIL 时用于重试调度）
     * @param attribute   错误信息/执行上下文，null 时不更新（保留历史）
     * @return 受影响行数：1=写入成功，0=租约已失效/状态漂移（任务已被复活或转交他人）
     */
    int markRetryTaskTerminal(Long id, int status, String executor, int retryNum, Date nextPlanTime, String attribute);

    /**
     * 条件化标记"未注册 taskCode"任务为失败（乐观锁 CAS 守卫）。
     *
     * <p>当本实例未注册任务对应的 taskCode（无法执行）时，将任务原子地置为 FAIL(3)
     * 并扣减一次 {@code retry_num}。仅当任务仍为 WAITING(0)/FAIL(3)（未被他人认领成 RUNNING、
     * 未被写为终态）且 {@code retry_num} 与内存副本一致（== 传入 {@code retryNum}，扣减前值）
     * 时生效，防止分片重叠窗口下覆盖他方已认领的 RUNNING。
     *
     * @param id        任务 ID
     * @param executor  本次执行的唯一租约标识
     * @param retryNum  扣减前的剩余重试次数（用于 CAS 守卫）
     * @param attribute 失败原因
     * @return 受影响行数：1=写入成功，0=任务已被认领/状态已变化
     */
    int markNullTaskObjectFail(Long id, String executor, int retryNum, String attribute);

    /**
     * 原子停用计划时间配置无效的任务。
     *
     * <p>仅当任务仍为 WAITING(0)/FAIL(3) 且 {@code retry_num} 与传入值一致时，
     * 将任务置为 FAIL(3)、{@code retry_num = 0} 并清理活动去重键。
     *
     * @param id        任务 ID
     * @param retryNum  当前剩余重试次数（CAS 守卫）
     * @param attribute 失败原因
     * @return 受影响行数：1=停用成功，0=任务状态或次数已变化
     */
    default int disableInvalidRetryTask(Long id, int retryNum, String attribute) {
        return 0;
    }

    /**
     * 条件化复活死信任务（乐观锁 CAS 守卫）。
     *
     * <p>仅当任务仍为 RUNNING(1) 且 {@code gmt_modified} 距数据库当前时间已超过由
     * {@code deadTaskTime} 换算出的超时秒数（确认超时）时，
     * 原子地将任务置为 WAITING(0)、{@code retry_num + 1}、清空 executor，
     * 并将 {@code next_plan_time} 重置为当前时间，避免沿用已过期计划反复补执行。
     * {@code origin_retry_num} 同步 +1，保持已消耗次数和动态退避进度不变。
     * 这是恢复确认失败执行的预算，不等同于普通失败重试的固定上限。
     * 防止复活已终态任务，或覆盖认领方在超时窗口内刚写入的终态（先查后改的 TOCTOU）。
     *
     * @param id           任务 ID
     * @param deadTaskTime 超时判定时间点（通常为 now - maxExecuteTime）；
     *                      实现侧会换算成超时秒数再交给数据库时钟比较，本方法不会把该时间点直接写入 SQL
     * @return 受影响行数：1=复活成功，0=任务已终态/已被其他实例复活
     */
    int reviveDeadRetryTask(Long id, Date deadTaskTime);


    /**
     * 删除重试任务
     * @param taskId
     */
    void deleteRetryTask(long taskId);


    /**
     * 停止重试任务
     * @param taskId
     */
    void stopRetryTask(long taskId);

    /**
     * 删除历史的重试任务
     * @param clearBeforeDays 多少天之前的任务
     * @param limitRows 每次限制删除的条数
     * @return
     */

    int  deleteHistoryRetryTask(int clearBeforeDays, int limitRows);

}
