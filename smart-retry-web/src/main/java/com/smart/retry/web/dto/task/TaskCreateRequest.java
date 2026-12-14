package com.smart.retry.web.dto.task;

import com.smart.retry.web.dto.PageRequest;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 任务创建请求
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class TaskCreateRequest extends PageRequest {
    
    @NotBlank(message = "taskCode不能为空")
    @Size(max = 128, message = "taskCode长度不能超过128")
    private String taskCode;
    
    @NotBlank(message = "taskDesc不能为空")
    @Size(max = 128, message = "taskDesc长度不能超过128")
    private String taskDesc;
    
    @NotNull(message = "retryNum不能为空")
    @Min(value = 1, message = "retryNum不能小于1")
    @Max(value = 100, message = "retryNum不能大于100")
    private Integer retryNum;
    
    @NotNull(message = "delaySecond不能为空")
    @Min(value = 1, message = "delaySecond不能小于1")
    private Integer delaySecond = 100;
    
    @NotNull(message = "intervalSecond不能为空")
    @Min(value = 1, message = "intervalSecond不能小于1")
    private Integer intervalSecond = 600;
    
    @NotBlank(message = "param不能为空")
    private String param;

    /** 可选；填写后同一 taskCode 下只允许一个活动任务。 */
    @Size(max = 64, message = "uniqueKey长度不能超过64")
    private String uniqueKey;
    
    @NotNull(message = "shardingKey不能为空")
    private Long shardingKey;
    
    /**
     * 下次执行时间策略：1-固定间隔 2-递增 3-斐波那契 4-退避
     */
    @NotNull(message = "nextPlanTimeStrategy不能为空")
    @Min(value = 1, message = "nextPlanTimeStrategy不能小于1")
    @Max(value = 4, message = "nextPlanTimeStrategy不能大于4")
    private Integer nextPlanTimeStrategy = 1;
}
