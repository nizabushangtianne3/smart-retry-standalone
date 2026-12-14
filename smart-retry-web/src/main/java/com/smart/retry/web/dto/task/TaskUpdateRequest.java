package com.smart.retry.web.dto.task;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Max;
import lombok.Data;

/**
 * 任务更新请求
 */
@Data
public class TaskUpdateRequest {
    
    @NotNull(message = "id不能为空")
    private Long id;
    
    private java.util.Date nextPlanTime;
    
    @Min(value = 0, message = "retryNum不能小于0")
    @Max(value = 100, message = "retryNum不能大于100")
    private Integer retryNum;
    
    private String param;
    
    @Min(value = 0, message = "status不能小于0")
    @Max(value = 3, message = "status不能大于3")
    private Integer status;

}
