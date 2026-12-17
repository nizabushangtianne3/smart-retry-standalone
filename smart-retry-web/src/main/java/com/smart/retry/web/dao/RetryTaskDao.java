package com.smart.retry.web.dao;

import com.smart.retry.web.entity.RetryTaskDO;
import com.smart.retry.web.entity.query.RetryTaskQuery;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

/**
 * 重试任务DAO（管理模块专用）
 */
public interface RetryTaskDao {

    /**
     * 插入任务
     */
    long insert(RetryTaskDO retryTaskDO);

    /**
     * 更新任务
     */
    int update(RetryTaskDO retryTaskDO);

    /**
     * 仅当任务仍与读取时的状态、剩余次数一致时更新。
     */
    int updateIfUnchanged(@Param("task") RetryTaskDO retryTaskDO,
                          @Param("expectedStatus") int expectedStatus,
                          @Param("expectedRetryNum") int expectedRetryNum);

    /**
     * 根据ID查询
     */
    RetryTaskDO selectById(Long id);

    /**
     * 按 id 集合一次查出多条，避免调用方为 N 个 id 打 N 次 {@link #selectById}。
     *
     * <p>只返回库里存在的行，条数可能少于 ids：调用方需要按请求顺序再过滤一次，
     * 不要把「返回条数 != ids.size()」当成校验条件。
     */
    List<RetryTaskDO> selectByIds(@Param("ids") List<Long> ids);

    /**
     * 删除任务
     */
    int deleteById(Long id);

    /**
     * 批量删除任务
     */
    int batchDeleteByIds(@Param("ids") List<Long> ids);

    /**
     * 查询任务列表
     */
    List<RetryTaskDO> selectByQuery(RetryTaskQuery query);

    /**
     * 统计任务数量
     */
    int countByQuery(RetryTaskQuery query);

    /**
     * 统计任务状态分布
     */
    List<Map<String, Object>> countTaskStatusDistribution();

    /**
     * 统计各任务类型积压量
     */
    List<Map<String, Object>> countTaskBacklogByType();

    /**
     * 按最后状态更新时间近似统计当前终态死信。
     * gmt_modified 不是真实失败事件时间，后续更新会改变时间桶。
     */
    List<Map<String, Object>> getDeadLetterTrend(@Param("hours") int hours);

    /**
     * 统计任务处理速率
     */
    Double getTaskProcessRate(@Param("minutes") int minutes);

    /**
     * 统计指定实例下不能删除的任务数量
     * 包括：待执行、执行中、失败但重试次数大于0的任务
     */
    int countUndeletableTasksByShardingKey(@Param("shardingKey") long shardingKey);

    /**
     * 删除指定实例下的所有任务
     */
    int deleteByShardingKey(@Param("shardingKey") long shardingKey);
}
