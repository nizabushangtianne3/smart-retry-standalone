package com.smart.retry.mybatis.repo.impl;

import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.exception.DuplicateActiveRetryTaskException;
import com.smart.retry.common.exception.RetryException;
import com.smart.retry.common.utils.IpUtils;
import com.smart.retry.common.utils.ActiveDedupKeys;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * @Author xiaoqiang
 * @Version RetryTaskRepoImpl.java, v 0.1 2025年02月16日 21:09 xiaoqiang
 * @Description: 重试任务的读写实现：保存、更新、认领、超时复活与待执行查询
 */
public class RetryTaskRepoImpl implements RetryTaskRepo {

    private static final List<Integer> RUNNING_STATUS =
            Collections.unmodifiableList(Arrays.asList(RetryTaskStatus.RUNNING.getCode()));
    private static final List<Integer> WAITING_FAIL_STATUS =
            Collections.unmodifiableList(Arrays.asList(RetryTaskStatus.WAITING.getCode(),
                    RetryTaskStatus.FAIL.getCode()));

    private final Logger logger = LoggerFactory.getLogger(RetryTaskRepoImpl.class);

    private RetryTaskDao retryTaskDao;

    public RetryTaskRepoImpl(RetryTaskDao retryTaskDao) {
        this.retryTaskDao = retryTaskDao;
    }

    @Override
    public long saveRetryTask(RetryTaskDO retryTask) {
        String uniqueKey = ActiveDedupKeys.normalizeUniqueKey(retryTask.getUniqueKey());
        // 先校验再写字段：超限必须原样拒绝，不能先把截断后的键与归一化后的 uniqueKey
        // 写进入参 DO，否则调用方拿回的对象已被静默改写。
        validateBusinessKeys(retryTask.getTaskCode(), uniqueKey);
        retryTask.setActiveDedupKey(ActiveDedupKeys.encode(ActiveDedupKeys.ofPersisted(
                retryTask.getTaskCode(), uniqueKey,
                retryTask.getStatus(), retryTask.getRetryNum())));
        retryTask.setUniqueKey(uniqueKey);
        String taskCode = retryTask.getTaskCode();
        RetryTaskDO existingTask = findExistingActiveTask(taskCode, uniqueKey);
        if (existingTask != null) {
            BeanUtils.copyProperties(existingTask, retryTask);
            return existingTask.getId();
        }
        retryTask.setShardingKey(ShardingContextHolder.getRandomShardingIndex());
        retryTask.setOriginRetryNum(retryTask.getRetryNum());
        retryTask.setCreator(IpUtils.getIp());
        insertTask(retryTask, uniqueKey);
        return retryTask.getId();
    }

    private void validateBusinessKeys(String taskCode, String uniqueKey) {
        if (taskCode == null || !ActiveDedupKeys.hasActiveBusinessKey(taskCode)
                || ActiveDedupKeys.codePointLength(taskCode) > ActiveDedupKeys.MAX_TASK_CODE_LENGTH) {
            throw new RetryException("taskCode must contain 1 to 128 characters");
        }
        if (uniqueKey != null
                && ActiveDedupKeys.codePointLength(uniqueKey) > ActiveDedupKeys.MAX_UNIQUE_KEY_LENGTH) {
            throw new RetryException("uniqueKey must contain at most 64 characters");
        }
    }

    /**
     * 只校验本次显式提交的业务键，未提供的字段沿用数据库快照，不做判定。
     *
     * <p>与 {@link #validateBusinessKeys} 的区别：这里不能要求 taskCode 非空，
     * 因为通用更新允许只改 status / retryNum 等字段而完全不提供业务键。
     */
    private void validateProvidedBusinessKeys(RetryTaskDO retryTask) {
        if (retryTask.getTaskCode() != null
                && ActiveDedupKeys.codePointLength(retryTask.getTaskCode())
                > ActiveDedupKeys.MAX_TASK_CODE_LENGTH) {
            throw new RetryException("taskCode must contain at most 128 characters");
        }
        if (retryTask.getUniqueKey() != null) {
            String uniqueKey = ActiveDedupKeys.normalizeUniqueKey(retryTask.getUniqueKey());
            if (uniqueKey != null
                    && ActiveDedupKeys.codePointLength(uniqueKey) > ActiveDedupKeys.MAX_UNIQUE_KEY_LENGTH) {
                throw new RetryException("uniqueKey must contain at most 64 characters");
            }
        }
    }

    private RetryTaskDO findExistingActiveTask(String taskCode, String uniqueKey) {
        if (uniqueKey == null) {
            return null;
        }
        RetryTaskQuery retryTaskQuery = new RetryTaskQuery();
        retryTaskQuery.setActiveDedupKey(ActiveDedupKeys.encode(ActiveDedupKeys.of(taskCode, uniqueKey)));
        retryTaskQuery.setLegacyActiveDedupKey(
                ActiveDedupKeys.encode(ActiveDedupKeys.legacyOf(taskCode, uniqueKey)));
        retryTaskQuery.setTaskCode(taskCode);
        retryTaskQuery.setUniqueKey(uniqueKey);
        retryTaskQuery.setLimit(1);
        List<RetryTaskDO> retryTaskList = retryTaskDao.selectByQuery(retryTaskQuery);
        if (retryTaskList.size() > 0) {
            RetryTaskDO existingTask = retryTaskList.get(0);
            Long existingTaskId = existingTask.getId();
            logger.info("[RetryTaskRepoImpl-saveRetryTask] uniqueKey:{} already exists, reuse taskId:{}",
                    uniqueKey, existingTaskId);
            return existingTask;
        }
        return null;
    }

    private void insertTask(RetryTaskDO retryTask, String uniqueKey) {
        try {
            retryTaskDao.insert(retryTask);
        } catch (RuntimeException exception) {
            if (isUniqueConstraintViolation(exception)) {
                throw new DuplicateActiveRetryTaskException(
                        retryTask.getTaskCode(), uniqueKey, exception);
            }
            throw exception;
        }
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
        // 先校验本次显式提供的业务键：超限必须原样拒绝，不能用截断值参与活动键计算。
        // 未提供的字段沿用 selectById 读出的数据库快照，三份 DDL 的 task_code VARCHAR(128)/
        // VARCHAR2(128 CHAR)/VARCHAR(128) 与 unique_key 同为 64，与应用上限一致，快照不可能超限。
        validateProvidedBusinessKeys(retryTask);
        RetryTaskDO oldTask = retryTaskDao.selectById(taskId);
        if (oldTask == null) {
            logger.warn("[RetryTaskRepoImpl-updateRetryTask]retryTask not exists, id:{}", taskId);
            return 0;
        }

        // 通用更新不是 CAS 路径；先按可空包装字段合并，避免未提供的字段清空数据库快照。
        oldTask.setTaskDesc(mergeValue(retryTask.getTaskDesc(), oldTask.getTaskDesc()));
        oldTask.setTaskCode(mergeValue(retryTask.getTaskCode(), oldTask.getTaskCode()));
        oldTask.setParameters(mergeValue(retryTask.getParameters(), oldTask.getParameters()));
        oldTask.setAttribute(mergeValue(retryTask.getAttribute(), oldTask.getAttribute()));
        // uniqueKey 是可空字段：空串（或全 ASCII 空白）表达显式解除去重，null 表示未提供。
        oldTask.setUniqueKey(retryTask.getUniqueKey() == null ? oldTask.getUniqueKey()
                : ActiveDedupKeys.normalizeUniqueKey(retryTask.getUniqueKey()));
        oldTask.setShardingKey(mergeValue(retryTask.getShardingKey(), oldTask.getShardingKey()));
        oldTask.setMaxExecuteTime(mergeValue(retryTask.getMaxExecuteTime(), oldTask.getMaxExecuteTime()));
        oldTask.setNextPlanTime(mergeValue(retryTask.getNextPlanTime(), oldTask.getNextPlanTime()));
        oldTask.setCreator(mergeValue(retryTask.getCreator(), oldTask.getCreator()));
        oldTask.setExecutor(mergeValue(retryTask.getExecutor(), oldTask.getExecutor()));
        oldTask.setCurrentLogId(mergeValue(retryTask.getCurrentLogId(), oldTask.getCurrentLogId()));
        oldTask.setStatus(mergeValue(retryTask.getStatus(), oldTask.getStatus()));
        oldTask.setIntervalSecond(mergeValue(retryTask.getIntervalSecond(), oldTask.getIntervalSecond()));
        oldTask.setDelaySecond(mergeValue(retryTask.getDelaySecond(), oldTask.getDelaySecond()));
        oldTask.setRetryNum(mergeValue(retryTask.getRetryNum(), oldTask.getRetryNum()));
        oldTask.setOriginRetryNum(mergeValue(retryTask.getOriginRetryNum(), oldTask.getOriginRetryNum()));
        // 活动键由合并后的业务键与状态重新推导，避免调用方传入陈旧键覆盖数据库快照。
        // 已校验过显式提供的键，数据库快照键又不可能超过列长，因此不再做截断。
        oldTask.setActiveDedupKey(ActiveDedupKeys.encode(ActiveDedupKeys.ofPersisted(
                oldTask.getTaskCode(), oldTask.getUniqueKey(),
                oldTask.getStatus(), oldTask.getRetryNum())));
        oldTask.setNextPlanTimeStrategy(
                mergeValue(retryTask.getNextPlanTimeStrategy(), oldTask.getNextPlanTimeStrategy()));
        return retryTaskDao.update(oldTask);
    }

    private static Integer mergeValue(Integer provided, Integer persisted) {
        return provided == null ? persisted : provided;
    }

    private static String mergeValue(String provided, String persisted) {
        return provided == null ? persisted : provided;
    }

    private static Date mergeValue(Date provided, Date persisted) {
        return provided == null ? persisted : provided;
    }

    private static Long mergeValue(Long provided, Long persisted) {
        return provided == null ? persisted : provided;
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
            return new ArrayList<>();
        }
        long currentTime = System.currentTimeMillis();
        query.setDeadTaskTime(deadTaskTime);
        query.setTimeoutSeconds(deadTimeoutSeconds(deadTaskTime, currentTime));
        query.setShardingKeyList(shardingKeyList);
        query.setStatusList(RUNNING_STATUS);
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
            return new ArrayList<>();
        }
        query.setShardingKeyList(shardingKeyList);
        query.setStatusList(WAITING_FAIL_STATUS);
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
            return new ArrayList<>();
        }
        query.setShardingKeyList(shardingKeyList);
        query.setStatusList(WAITING_FAIL_STATUS);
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
        List<Long> shardingKeyList = ShardingContextHolder.shardingIndex();
        while (true) {
            int deleteRows = retryTaskDao.deleteByGmtCreate(gmtCreate,
                    limitRows,
                    shardingKeyList,
                    status);
            deleteCount += deleteRows;
            if (deleteRows < limitRows) {
                break;
            }
        }
        return deleteCount;
    }
}
