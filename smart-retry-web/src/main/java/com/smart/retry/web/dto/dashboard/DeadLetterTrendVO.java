package com.smart.retry.web.dto.dashboard;

import lombok.Data;
import java.util.Date;

/**
 * 当前终态死信按最后状态更新时间近似分桶的数据。
 */
@Data
public class DeadLetterTrendVO {
    
    /**
     * 最后状态更新时间所在小时，不是真实失败事件时间。
     */
    private Date timePoint;
    
    /**
     * 当前仍为 FAIL 且 retry_num=0 的任务数量。
     */
    private Long count;
}
