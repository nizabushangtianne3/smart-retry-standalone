package com.smart.retry.web.dto;

import lombok.Data;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * 分页请求参数
 */
@Data
public class PageRequest {
    
    @Min(value = 1, message = "pageNum不能小于1")
    @Max(value = 1000000, message = "pageNum不能大于1000000")
    @NotNull(message = "pageNum不能为空")
    private Integer pageNum = 1;
    
    @Min(value = 1, message = "pageSize不能小于1")
    @Max(value = 100, message = "pageSize不能大于100")
    @NotNull(message = "pageSize不能为空")
    private Integer pageSize = 10;
    
    public Integer getOffset() {
        return (pageNum - 1) * pageSize;
    }
}
