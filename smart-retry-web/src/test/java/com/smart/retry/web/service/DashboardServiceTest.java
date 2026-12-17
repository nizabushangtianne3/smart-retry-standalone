package com.smart.retry.web.service;

import com.smart.retry.web.dao.RetryShardingDao;
import com.smart.retry.web.dao.RetryTaskDao;
import com.smart.retry.web.dto.dashboard.DashboardVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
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

    /**
     * 判定性实验：SQL 的 DATE_FORMAT 格式串与 SimpleDateFormat 一旦漂移，
     * parse 失败会被 catch 吞掉，只是 log.error，然后 vo 带 null timePoint 继续进 trendList。
     *
     * <p>这条用例先把「格式漂移」这个场景固定下来。它当前是绿的 —— 因为产品确实
     * 选择「跳过坏点」而不是抛错。这里要守的是：坏点不得连带丢掉 count，
     * 否则同一条柱状图的位置会整体平移，比抛错更难排查。
     */
    /**
     * 格式漂移（改了 DATE_FORMAT 的格式串、或换方言）时，坏桶必须整体剔除。
     *
     * <p>不能只把 timePoint 留成 null 就继续进 trendList：前端按
     * {@code trend.map(t => t.timePoint)} 喂 ECharts 的 xAxis.data，
     * 一个 null 标签会让整条曲线平移，比抛错更难排查。这里守的是
     * 「坏点一条都不出现在结果里」，count 一起丢是刻意的取舍。
     */
    @Test
    void deadLetterTrendWhenBucketFormatDriftsDropsBadPointEntirely() {
        Map<String, Object> badBucket = new HashMap<>();
        badBucket.put("timePoint", "2026-12-14T06:00:00");
        badBucket.put("count", 2L);
        Map<String, Object> goodBucket = new HashMap<>();
        goodBucket.put("timePoint", "2026-12-14 06:00:00");
        goodBucket.put("count", 5L);
        when(taskDao.getDeadLetterTrend(24))
                .thenReturn(Arrays.asList(badBucket, goodBucket));

        DashboardVO dashboard = service.getDashboardData();

        assertEquals(1, dashboard.getDeadLetterTrend().size(),
                () -> "坏桶必须整体剔除，不得带 null 时间点或默认值混进趋势图");
        assertEquals(5L, dashboard.getDeadLetterTrend().get(0).getCount());
        assertNotNull(dashboard.getDeadLetterTrend().get(0).getTimePoint());
    }

    /**
     * timePoint 为 null 同样要剔除。SQL 有 GROUP BY，正常不可能为 null，
     * 但代码本来就写了 {@code if (timeStr != null)} —— 那个分支此前零覆盖。
     */
    @Test
    void deadLetterTrendWhenTimePointNullDropsPoint() {
        Map<String, Object> bucket = new HashMap<>();
        bucket.put("timePoint", null);
        bucket.put("count", 2L);
        when(taskDao.getDeadLetterTrend(24)).thenReturn(Collections.singletonList(bucket));

        DashboardVO dashboard = service.getDashboardData();

        assertTrue(dashboard.getDeadLetterTrend().isEmpty(),
                () -> "没有时间标签的桶不能进趋势图，否则前端会画出无标签的点");
    }

    /**
     * task_code 为 NULL 的积压行必须整体剔除。
     *
     * <p>DDL 是 DEFAULT NULL，只有 web Controller 的 @NotBlank 保证非空；
     * 历史数据与其他写入路径能产出 NULL。null 作 Map key 会让前端
     * {@code Object.entries(backlog)} 得到 name=null 的类目 ——
     * 与死信趋势的 null 刻度同型：不报错，只是图错位。
     */
    @Test
    void backlogByTypeDropsNullTaskCode() {
        Map<String, Object> badBucket = new HashMap<>();
        badBucket.put("taskCode", null);
        badBucket.put("count", 2L);
        Map<String, Object> goodBucket = new HashMap<>();
        goodBucket.put("taskCode", "orders");
        goodBucket.put("count", 5L);
        when(taskDao.countTaskBacklogByType()).thenReturn(Arrays.asList(badBucket, goodBucket));

        DashboardVO dashboard = service.getDashboardData();

        assertEquals(1, dashboard.getTaskBacklogByType().size(),
                () -> "task_code 为 NULL 的桶必须剔除，不得让 null 当 Map key 流到前端");
        assertEquals(5L, dashboard.getTaskBacklogByType().get("orders"));
    }
}
