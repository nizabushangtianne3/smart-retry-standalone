package com.smart.retry.mybatis.access;

import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.exception.RetryException;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.mybatis.entity.RetryTaskDO;
import com.smart.retry.mybatis.repo.RetryTaskRepo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.util.CollectionUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * @Author xiaoqiang
 * @Version MybatisAccess.java, v 0.1 2025年02月15日 22:13 xiaoqiang
 * @Description: RetryTaskAccess 的 MyBatis 实现：任务增删改查与 CAS 认领
 */
public class MybatisAccess implements RetryTaskAccess {


    private static final Logger LOGGER = LoggerFactory.getLogger(MybatisAccess.class);


    private RetryTaskRepo retryTaskRepo;

    private String ownerInstanceId;

    public MybatisAccess(RetryTaskRepo retryTaskRepo) {
        this(retryTaskRepo, null);
    }

    public MybatisAccess(RetryTaskRepo retryTaskRepo, String ownerInstanceId) {
        this.retryTaskRepo = retryTaskRepo;
        this.ownerInstanceId = ownerInstanceId;
    }


    @Override
    public List<RetryTask> listDeadTask(int maxExecuteTime) {
        if (maxExecuteTime <= 0) {
            throw new RetryException("maxExecuteTime must be greater than 0");
        }
        long currentTime = System.currentTimeMillis();

        Date deadTaskTime = new Date(currentTime - maxExecuteTime * 1000L);

        List<RetryTaskDO> retryTaskDOS = retryTaskRepo.listAllDeadTask(deadTaskTime);
        if (CollectionUtils.isEmpty(retryTaskDOS)) {
            return Collections.emptyList();
        }
        List<RetryTask> retryTasks = new ArrayList<>(retryTaskDOS.size());
        for (RetryTaskDO retryTask : retryTaskDOS) {
            RetryTask retryTaskDo = new RetryTask();
            copyPersistenceFields(retryTask, retryTaskDo);
            retryTasks.add(retryTaskDo);
        }
        return retryTasks;
    }


    public RetryTask getRetryTask(long taskId) {
        RetryTaskDO retryTask = retryTaskRepo.getRetryTask(taskId);
        if (retryTask == null) {
            return null;
        }
        RetryTask retryTaskDo = new RetryTask();
        copyPersistenceFields(retryTask, retryTaskDo);
        return retryTaskDo;
    }
    @Override
    public List<RetryTask> listRetryTask() {
        List<RetryTaskDO> retryTaskDOS = retryTaskRepo.listAllWaitingRetryTask();
        if (CollectionUtils.isEmpty(retryTaskDOS)) {
            return Collections.emptyList();
        }
        List<RetryTask> retryTasks = new ArrayList<>(retryTaskDOS.size());
        for (RetryTaskDO retryTask : retryTaskDOS) {
            RetryTask retryTaskDo = new RetryTask();
            copyPersistenceFields(retryTask, retryTaskDo);
            retryTasks.add(retryTaskDo);
        }
        return retryTasks;
    }

    @Override
    public List<RetryTask> listRetryTask(Date maxNextPlanTime, int limit) {
        return listRetryTaskAfter(maxNextPlanTime, null, null, limit);
    }

    @Override
    public List<RetryTask> listRetryTaskAfter(Date maxNextPlanTime, Date cursorNextPlanTime,
                                              Long cursorId, int limit) {
        List<RetryTaskDO> retryTaskDOS = retryTaskRepo.listAllWaitingRetryTaskAfter(
                maxNextPlanTime, cursorNextPlanTime, cursorId, limit);
        if (CollectionUtils.isEmpty(retryTaskDOS)) {
            return Collections.emptyList();
        }
        List<RetryTask> retryTasks = new ArrayList<>(retryTaskDOS.size());
        for (RetryTaskDO retryTask : retryTaskDOS) {
            RetryTask retryTaskDo = new RetryTask();
            copyPersistenceFields(retryTask, retryTaskDo);
            retryTasks.add(retryTaskDo);
        }
        return retryTasks;
    }

    @Override
    public long saveRetryTask(RetryTask retryTask) {
        if (retryTask.getDelaySecond() == null || retryTask.getDelaySecond() <= 0) {
            throw new RetryException("task delaySecond must be greater than 0");
        }
        try {
            long delayMillis = Math.multiplyExact(retryTask.getDelaySecond(), 1000L);
            retryTask.setNextPlanTime(new Date(System.currentTimeMillis() + delayMillis));
        } catch (ArithmeticException exception) {
            throw new RetryException("task delay exceeds supported time range", exception);
        }

        RetryTaskDO retryTaskDO = new RetryTaskDO();
        BeanUtils.copyProperties(retryTask, retryTaskDO);
        long taskId = retryTaskRepo.saveRetryTask(retryTaskDO);
        if (taskId > 0 && retryTaskDO.getId() != null) {
            copyPersistenceFields(retryTaskDO, retryTask);
        }
        return taskId;
    }

    // 数据库中的可空数值必须转换为运行时的 primitive 缺省值，避免拆箱 NPE；
    // 同时保证复用命中时回写完整快照（含业务键与执行载荷）。
    private static void copyPersistenceFields(RetryTaskDO source, RetryTask target) {
        BeanUtils.copyProperties(source, target, "nextPlanTimeStrategy");
        target.setNextPlanTimeStrategy(source.getNextPlanTimeStrategy() == null
                ? 0 : source.getNextPlanTimeStrategy());
    }

    @Override
    public void updateRetryTask(RetryTask retryTask) {
        RetryTaskDO retryTaskDO = new RetryTaskDO();
        BeanUtils.copyProperties(retryTask, retryTaskDO);
        retryTaskRepo.updateRetryTask(retryTaskDO);

    }

    @Override
    public int claimRetryTask(Long id, String executor, Date nextPlanTime, Long shardingKey) {
        RetryTaskDO currentTask = retryTaskRepo.getRetryTask(id);
        if (currentTask == null || currentTask.getRetryNum() < 1) {
            return 0;
        }
        return claimRetryTask(id, executor, nextPlanTime, shardingKey, currentTask.getRetryNum());
    }

    @Override
    public int claimRetryTask(Long id, String executor, Date nextPlanTime, Long shardingKey,
                              Integer expectedRetryNum) {
        // 仅设置认领所需字段，委托 Repo 执行单条原子 UPDATE（乐观锁 CAS）
        RetryTaskDO retryTaskDO = new RetryTaskDO();
        retryTaskDO.setId(id);
        retryTaskDO.setExecutor(executor);
        retryTaskDO.setNextPlanTime(nextPlanTime);
        retryTaskDO.setShardingKey(shardingKey);
        retryTaskDO.setExpectedRetryNum(expectedRetryNum);
        retryTaskDO.setOwnerInstanceId(ownerInstanceId);
        return retryTaskRepo.claimRetryTask(retryTaskDO);
    }

    @Override
    public int markRetryTaskTerminal(Long id, int status, String executor, int retryNum, Date nextPlanTime, String attribute) {
        // 仅设置终态写入所需字段，委托 Repo 执行单条原子 UPDATE（乐观锁 CAS 守卫）
        RetryTaskDO retryTaskDO = new RetryTaskDO();
        retryTaskDO.setId(id);
        retryTaskDO.setStatus(status);
        retryTaskDO.setExecutor(executor);
        retryTaskDO.setRetryNum(retryNum);
        retryTaskDO.setNextPlanTime(nextPlanTime);
        retryTaskDO.setAttribute(attribute);
        return retryTaskRepo.markRetryTaskTerminal(retryTaskDO);
    }

    @Override
    public int markNullTaskObjectFail(Long id, String executor, int retryNum, String attribute) {
        // 仅设置"未注册 taskCode"失败标记所需字段，委托 Repo 执行单条原子 UPDATE（乐观锁 CAS 守卫）
        RetryTaskDO retryTaskDO = new RetryTaskDO();
        retryTaskDO.setId(id);
        retryTaskDO.setExecutor(executor);
        retryTaskDO.setRetryNum(retryNum);
        retryTaskDO.setAttribute(attribute);
        return retryTaskRepo.markNullTaskObjectFail(retryTaskDO);
    }

    @Override
    public int disableInvalidRetryTask(Long id, int retryNum, String attribute) {
        RetryTaskDO retryTaskDO = new RetryTaskDO();
        retryTaskDO.setId(id);
        retryTaskDO.setRetryNum(retryNum);
        retryTaskDO.setAttribute(attribute);
        return retryTaskRepo.disableInvalidRetryTask(retryTaskDO);
    }

    @Override
    public int reviveDeadRetryTask(Long id, Date deadTaskTime) {
        // 单条原子 UPDATE（乐观锁 CAS 守卫）：仅复活 RUNNING 且确认超时的任务
        return retryTaskRepo.reviveDeadRetryTask(id, deadTaskTime);
    }

    @Override
    public void deleteRetryTask(long taskId) {
        retryTaskRepo.deleteRetryTask(taskId);
    }

    @Override
    public void stopRetryTask(long taskId) {

    }

    @Override
    public int deleteHistoryRetryTask(int clearBeforeDays, int limitRows) {
        Date clearBeforeDate = new Date(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(clearBeforeDays));

        return retryTaskRepo.deleteByGmtCreate(clearBeforeDate, limitRows, RetryTaskStatus.SUCCESS.getCode());

    }
}
