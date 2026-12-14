package com.smart.retry.mybatis.repo.impl;

import com.google.common.collect.Lists;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.exception.DuplicateActiveRetryTaskException;
import com.smart.retry.common.exception.RetryException;
import com.smart.retry.common.utils.IpUtils;
import com.smart.retry.core.ShardingContextHolder;
import com.smart.retry.mybatis.dao.RetryTaskDao;
import com.smart.retry.mybatis.entity.RetryTaskDO;
import com.smart.retry.mybatis.entity.query.RetryTaskQuery;
import com.smart.retry.mybatis.repo.RetryTaskRepo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.util.CollectionUtils;

import java.sql.SQLException;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * @Author xiaoqiang
 * @Version RetryTaskRepoImpl.java, v 0.1 2025年02月16日 21:09 xiaoqiang
 * @Description: TODO
 */
public class RetryTaskRepoImpl implements RetryTaskRepo {

    private final Logger logger = LoggerFactory.getLogger(RetryTaskRepoImpl.class);

    private RetryTaskDao retryTaskDao;

    public RetryTaskRepoImpl(RetryTaskDao retryTaskDao) {
        this.retryTaskDao = retryTaskDao;
    }

    @Override
    public long saveRetryTask(RetryTaskDO retryTask) {
        String uniqueKey = retryTask.getUniqueKey();
        String taskCode = retryTask.getTaskCode();
        if (taskCode == null || taskCode.isEmpty() || taskCode.length() > 128) {
            throw new RetryException("taskCode must contain 1 to 128 characters");
        }
        if (uniqueKey != null && uniqueKey.length() > 64) {
            throw new RetryException("uniqueKey must contain at most 64 characters");
        }
        RetryTaskQuery retryTaskQuery = new RetryTaskQuery();
        retryTaskQuery.setActiveDedupKey(uniqueKey == null
                ? null : taskCode + ":" + uniqueKey);
        retryTask.setShardingKey(ShardingContextHolder.getRandomShardingIndex());
        retryTaskQuery.setLimit(1);
        // SQL 的 NULL 不等于自身，NULL unique_key 没有可识别的业务幂等语义。
        // 必须跳过复用查询，否则 MyBatis 不生成 unique_key 条件，可能复用任意活动任务。
        List<RetryTaskDO> retryTaskList = uniqueKey == null
                ? Lists.newArrayList()
                : retryTaskDao.selectByQuery(retryTaskQuery);
        if (retryTaskList.size() > 0) {
            RetryTaskDO existingTask = retryTaskList.get(0);
            Long existingTaskId = existingTask.getId();
            BeanUtils.copyProperties(existingTask, retryTask);
            logger.info("[RetryTaskRepoImpl-saveRetryTask] uniqueKey:{} already exists, reuse taskId:{}",
                    uniqueKey, existingTaskId);
            return existingTaskId;
        }
        //long nextTime = System.currentTimeMillis() + retryTask.getDelaySecond() * 1000;
        //retryTask.setNextPlanTime(new Date(nextTime));
        retryTask.setOriginRetryNum(retryTask.getRetryNum());
        retryTask.setCreator(IpUtils.getIp());
        try {
            retryTaskDao.insert(retryTask);
        } catch (RuntimeException exception) {
            if (isUniqueConstraintViolation(exception)) {
                throw new DuplicateActiveRetryTaskException(
                        retryTask.getTaskCode(), uniqueKey, exception);
            }
            throw exception;
        }
        return retryTask.getId();
    }

    private boolean isUniqueConstraintViolation(Throwable exception) {
        Throwable current = exception;
        while (current != null) {
            if (current instanceof SQLException) {
                SQLException sqlException = (SQLException) current;
                String message = sqlException.getMessage();
                boolean activeDedupViolation = message != null
                        && (message.toLowerCase(Locale.ROOT).contains("uk_retry_task_active_dedup")
                        || message.toLowerCase(Locale.ROOT).contains("active_dedup_key"));
                if (activeDedupViolation && ("23505".equals(sqlException.getSQLState())
                        || sqlException.getErrorCode() == 1062
                        || sqlException.getErrorCode() == 1)) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    @Override
    public int updateRetryTask(RetryTaskDO retryTask) {

        long taskId = retryTask.getId();
        RetryTaskDO oldTask = retryTaskDao.selectById(taskId);
        if (oldTask == null) {
            logger.warn("[RetryTaskRepoImpl-updateRetryTask]retryTask not exists, id:{}", taskId);
            return 0;
        }

        // 通用更新不是 CAS 路径；先补齐完整快照，避免缺省 primitive 字段把活动键误算为终态。
        BeanUtils.copyProperties(retryTask, oldTask);
        return retryTaskDao.update(oldTask);
    }

    @Override
    public int claimRetryTask(RetryTaskDO retryTask) {
        // 关键：单条原子 UPDATE 直接透传，禁止先 selectById 再 update，
        // 否则在"读取状态 -> 更新"之间会引入 TOCTOU 竞态窗口。
        if (retryTask.getExpectedRetryNum() == null) {
            throw new IllegalArgumentException("认领重试任务必须提供期望剩余次数");
        }
        return retryTaskDao.claimTask(retryTask);
    }

    @Override
    public int markRetryTaskTerminal(RetryTaskDO retryTask) {
        // 关键：单条原子 UPDATE 直接透传，禁止先查后改，
        // 守卫 executor + retry_num，防止 stale 副本覆盖复活状态/新租约。
        return retryTaskDao.markTerminal(retryTask);
    }

    @Override
    public int markNullTaskObjectFail(RetryTaskDO retryTask) {
        // 关键：单条原子 UPDATE 直接透传，禁止先查后改，
        // 守卫 status IN (0,3) + retry_num，防止覆盖他方已认领的 RUNNING。
        return retryTaskDao.markNullTaskObjectFail(retryTask);
    }

    @Override
    public int disableInvalidRetryTask(RetryTaskDO retryTask) {
        return retryTaskDao.disableInvalidTask(retryTask);
    }

    @Override
    public int reviveDeadRetryTask(Long id, Date deadTaskTime) {
        // 关键：单条原子 UPDATE 直接透传，禁止先查后改，
        // 守卫 status = 1 + 数据库时钟超时阈值，防止 JVM/DB 时钟偏差造成误复活。
        return retryTaskDao.reviveTask(id, deadTaskTime,
                deadTimeoutSeconds(deadTaskTime, System.currentTimeMillis()));
    }

    private static int deadTimeoutSeconds(Date deadTaskTime, long currentTimeMillis) {
        if (deadTaskTime == null) {
            throw new IllegalArgumentException("deadTaskTime must not be null");
        }
        long timeoutMillis = Math.max(0L, currentTimeMillis - deadTaskTime.getTime());
        long timeoutSeconds = (timeoutMillis + 999L) / 1000L;
        if (timeoutSeconds > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("deadTaskTime is outside supported range");
        }
        return (int) timeoutSeconds;
    }

    @Override
    public RetryTaskDO getRetryTask(long id) {
        return retryTaskDao.selectById(id);
    }

    //获取所有执行中的任务，并且超过最大的执行时间
    @Override
    public List<RetryTaskDO> listAllDeadTask(Date deadTaskTime) {
        RetryTaskQuery query = new RetryTaskQuery();
        //如果获取不到分区，则返回空列表，不执行任何重试任务
        List<Long> shardingKeyList = ShardingContextHolder.shardingIndex();
        if (CollectionUtils.isEmpty(shardingKeyList)) {
            return Lists.newArrayList();
        }
        long currentTime = System.currentTimeMillis();
        //Date deadTaskTime = new Date(currentTime - maxExecuteTime * 1000);
        query.setDeadTaskTime(deadTaskTime);
        query.setTimeoutSeconds(deadTimeoutSeconds(deadTaskTime, currentTime));
        query.setShardingKeyList(shardingKeyList);
        query.setStatusList(Lists.newArrayList(RetryTaskStatus.RUNNING.getCode()));
        query.setOffset(0);
        query.setLimit(1000);

        return retryTaskDao.selectByQuery(query);


    }

    @Override
    public int deleteRetryTask(long taskId) {
        return retryTaskDao.deleteById(taskId);
    }

    @Override
    public List<RetryTaskDO> listAllWaitingRetryTask() {
        RetryTaskQuery query = new RetryTaskQuery();
        //如果获取不到分区，则返回空列表，不执行任何重试任务
        List<Long> shardingKeyList = ShardingContextHolder.shardingIndex();
        if (CollectionUtils.isEmpty(shardingKeyList)) {
            return Lists.newArrayList();
        }
        query.setShardingKeyList(ShardingContextHolder.shardingIndex());
        query.setStatusList(Lists.newArrayList(RetryTaskStatus.WAITING.getCode(), RetryTaskStatus.FAIL.getCode()));
        query.setMinRetryNum(1);
        query.setMaxNextPlanTime(new Date());
        //默认查询1000条数据
        query.setOffset(0);
        query.setLimit(500);
        return retryTaskDao.selectByQuery(query);
    }

    @Override
    public List<RetryTaskDO> listAllWaitingRetryTask(Date maxNextPlanTime, int limit) {
        return listAllWaitingRetryTaskAfter(maxNextPlanTime, null, null, limit);
    }

    @Override
    public List<RetryTaskDO> listAllWaitingRetryTaskAfter(Date maxNextPlanTime, Date cursorNextPlanTime,
                                                           Long cursorId, int limit) {
        RetryTaskQuery query = new RetryTaskQuery();
        //如果获取不到分区，则返回空列表，不执行任何重试任务
        List<Long> shardingKeyList = ShardingContextHolder.shardingIndex();
        if (CollectionUtils.isEmpty(shardingKeyList)) {
            return Lists.newArrayList();
        }
        query.setShardingKeyList(shardingKeyList);
        query.setStatusList(Lists.newArrayList(RetryTaskStatus.WAITING.getCode(), RetryTaskStatus.FAIL.getCode()));
        query.setMinRetryNum(1);
        query.setMaxNextPlanTime(maxNextPlanTime != null ? maxNextPlanTime : new Date());
        query.setCursorNextPlanTime(cursorNextPlanTime);
        query.setCursorId(cursorId);
        query.setScheduleOrder(true);
        query.setOffset(0);
        query.setLimit(limit);
        return retryTaskDao.selectByQuery(query);
    }

    @Override
    public int deleteByGmtCreate(Date gmtCreate, int limitRows, int status) {
        int deleteCount = 0;
        while (true) {
            int deleteRows = retryTaskDao.deleteByGmtCreate(gmtCreate,
                    limitRows,
                    ShardingContextHolder.shardingIndex(),
                    status);
            deleteCount += deleteRows;
            if (deleteRows < limitRows) {
                break;
            }
        }
        return deleteCount;
    }
}
