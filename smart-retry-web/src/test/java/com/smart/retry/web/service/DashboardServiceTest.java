package com.smart.retry.web.service;

import com.smart.retry.web.dao.RetryShardingDao;
import com.smart.retry.web.dao.RetryTaskDao;
import com.smart.retry.web.dto.dashboard.DashboardVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DashboardServiceTest {

    private final RetryShardingDao shardingDao = mock(RetryShardingDao.class);
    private final RetryTaskDao taskDao = mock(RetryTaskDao.class);
    private final DashboardService service = new DashboardService(shardingDao, taskDao);

    @BeforeEach
    void emptyDashboardByDefault() {
        when(shardingDao.getShardingDistribution()).thenReturn(Collections.emptyList());
        when(shardingDao.getInstanceHeartbeats()).thenReturn(Collections.emptyList());
        when(taskDao.countTaskStatusDistribution()).thenReturn(Collections.emptyList());
        when(taskDao.countTaskBacklogByType()).thenReturn(Collections.emptyList());
    }

    @Test
    void deadLetterTrendRequests24HoursAndMapsLastModifiedBuckets() {
        Map<String, Object> bucket = new HashMap<>();
        bucket.put("timePoint", "2026-12-14 06:00:00");
        bucket.put("count", 2L);
        when(taskDao.getDeadLetterTrend(24)).thenReturn(Collections.singletonList(bucket));

        DashboardVO dashboard = service.getDashboardData();

        verify(taskDao).getDeadLetterTrend(24);
        assertEquals(1, dashboard.getDeadLetterTrend().size());
        assertEquals(2L, dashboard.getDeadLetterTrend().get(0).getCount());
        assertEquals("2026-12-14 06:00:00",
                new SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
                        .format(dashboard.getDeadLetterTrend().get(0).getTimePoint()));
    }
}
