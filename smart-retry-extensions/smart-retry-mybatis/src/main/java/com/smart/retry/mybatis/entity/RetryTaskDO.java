package com.smart.retry.mybatis.entity;

import com.smart.retry.common.model.BaseEntity;

import java.util.Date;

/**
 * @Author xiaoqiang
 * @Version RetryTaskDO.java, v 0.1 2025年02月15日 21:19 xiaoqiang
 * @Description: 重试任务表实体，承载状态、间隔、次数、分片与去重键等字段
 */
public class RetryTaskDO extends BaseEntity {

    /**
     * 重试任务的描述
     */
    private String taskDesc;

    /**
     * 重试任务的bean 名称
     */
    private String taskCode;


    /**
     * 参数
     */
    private String parameters;


    private Long shardingKey;

    private String attribute;

    /**
     *
     * 任务状态 '最终执行状态 0:待执行,1:执行中,-1:执行失败,2:执行成功'
     */
    private Integer status;

    private Integer intervalSecond;

    private Integer delaySecond;

    private Integer maxExecuteTime;

    private Date nextPlanTime;

    private Integer retryNum;

    private Integer expectedRetryNum;

    private String ownerInstanceId;



    private Integer originRetryNum;

    private String creator;

    private String executor;

    private Long currentLogId;

    private String uniqueKey;

    private byte[] activeDedupKey;

    private Integer nextPlanTimeStrategy;

    public Integer getNextPlanTimeStrategy() {
        return nextPlanTimeStrategy;
    }

    public void setNextPlanTimeStrategy(Integer nextPlanTimeStrategy) {
        this.nextPlanTimeStrategy = nextPlanTimeStrategy;
    }

    public String getExecutor() {
        return executor;
    }

    public void setExecutor(String executor) {
        this.executor = executor;
    }

    public String getUniqueKey() {
        return uniqueKey;
    }

    public void setUniqueKey(String uniqueKey) {
        this.uniqueKey = uniqueKey;
    }

    public byte[] getActiveDedupKey() {
        return activeDedupKey;
    }

    public void setActiveDedupKey(byte[] activeDedupKey) {
        this.activeDedupKey = activeDedupKey;
    }

    public String getTaskDesc() {
        return taskDesc;
    }

    public void setTaskDesc(String taskDesc) {
        this.taskDesc = taskDesc;
    }

    public String getTaskCode() {
        return taskCode;
    }

    public void setTaskCode(String taskCode) {
        this.taskCode = taskCode;
    }

    public String getParameters() {
        return parameters;
    }

    public void setParameters(String parameters) {
        this.parameters = parameters;
    }

    public Long getShardingKey() {
        return shardingKey;
    }

    public void setShardingKey(Long shardingKey) {
        this.shardingKey = shardingKey;
    }


    public String getAttribute() {
        return attribute;
    }

    public void setAttribute(String attribute) {
        this.attribute = attribute;
    }

    public Integer getStatus() {
        return status;
    }

    public void setStatus(Integer status) {
        this.status = status;
    }

    public Integer getIntervalSecond() {
        return intervalSecond;
    }

    public void setIntervalSecond(Integer intervalSecond) {
        this.intervalSecond = intervalSecond;
    }

    public Integer getDelaySecond() {
        return delaySecond;
    }

    public void setDelaySecond(Integer delaySecond) {
        this.delaySecond = delaySecond;
    }

    public Integer getMaxExecuteTime() {
        return maxExecuteTime;
    }

    public void setMaxExecuteTime(Integer maxExecuteTime) {
        this.maxExecuteTime = maxExecuteTime;
    }

    public Date getNextPlanTime() {
        return nextPlanTime;
    }

    public void setNextPlanTime(Date nextPlanTime) {
        this.nextPlanTime = nextPlanTime;
    }

    public Integer getRetryNum() {
        return retryNum;
    }

    public void setRetryNum(Integer retryNum) {
        this.retryNum = retryNum;
    }

    public Integer getExpectedRetryNum() {
        return expectedRetryNum;
    }

    public void setExpectedRetryNum(Integer expectedRetryNum) {
        this.expectedRetryNum = expectedRetryNum;
    }

    public String getOwnerInstanceId() {
        return ownerInstanceId;
    }

    public void setOwnerInstanceId(String ownerInstanceId) {
        this.ownerInstanceId = ownerInstanceId;
    }


    public Integer getOriginRetryNum() {
        return originRetryNum;
    }

    public void setOriginRetryNum(Integer originRetryNum) {
        this.originRetryNum = originRetryNum;
    }


    public String getCreator() {
        return creator;
    }

    public void setCreator(String creator) {
        this.creator = creator;
    }


    public Long getCurrentLogId() {
        return currentLogId;
    }

    public void setCurrentLogId(Long currentLogId) {
        this.currentLogId = currentLogId;
    }
}
