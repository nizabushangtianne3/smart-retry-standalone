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
import static org.junit.jupiter.api.Assertions.assertNull;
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

    /**
     * countTaskStatusDistribution 的映射契约：status 作 key、count 作 value。
     *
     * <p>SQL 是 GROUP BY status，DDL 三方言都是 status NOT NULL
     * （doc/smart_retry_mysql.sql:45 TINYINT NOT NULL、pg/oracle 同），
     * 所以这里刻意不去补「status 为 null 就跳过」的防御——那在本仓是无效代码。
     * 这条用例守的是既有映射本身不为空、且把 count 收敛成 Long。
     */
    @Test
    void statusDistributionMapsStatusCodeToCount() {
        Map<String, Object> waiting = new HashMap<>();
        waiting.put("status", 0);
        waiting.put("count", 3L);
        Map<String, Object> running = new HashMap<>();
        running.put("status", 1);
        running.put("count", 1L);
        when(taskDao.countTaskStatusDistribution()).thenReturn(Arrays.asList(waiting, running));

        DashboardVO dashboard = service.getDashboardData();

        verify(taskDao).countTaskStatusDistribution();
        Map<Integer, Long> distribution = dashboard.getTaskStatusDistribution();
        assertEquals(2, distribution.size());
        assertEquals(3L, distribution.get(0));
        assertEquals(1L, distribution.get(1));
    }

    /**
     * getShardingDistribution 的映射契约：instanceId 作 key、分片数作 value。
     *
     * <p>SQL 自带 {@code WHERE instance_id IS NOT NULL AND != ''}，与
     * countActiveInstances / getInstanceHeartbeats 同一条件，所以这里也不补 null 防御。
     * 前端 Dashboard 资产确实读 shardingDistribution，这条路径此前零覆盖。
     */
    @Test
    void shardingDistributionMapsInstanceIdToShardCount() {
        Map<String, Object> first = new HashMap<>();
        first.put("instanceId", "127.0.0.1:8080");
        first.put("count", 2L);
        Map<String, Object> second = new HashMap<>();
        second.put("instanceId", "127.0.0.1:8081");
        second.put("count", 1L);
        when(shardingDao.getShardingDistribution()).thenReturn(Arrays.asList(first, second));

        DashboardVO dashboard = service.getDashboardData();

        verify(shardingDao).getShardingDistribution();
        assertEquals(2, dashboard.getShardingDistribution().size());
        assertEquals(2, dashboard.getShardingDistribution().get("127.0.0.1:8080"));
        assertEquals(1, dashboard.getShardingDistribution().get("127.0.0.1:8081"));
    }

    /**
     * getInstanceHeartbeats 的映射契约：instanceId、lastHeartbeat、heartbeatDelay 三列。
     *
     * <p>SQL 同样过滤了 instance_id 空值，heartbeatDelay 来自 TIMESTAMPDIFF
     * 不可能为 null；刻意不补防御。这里守的是 lastHeartbeat 的两种驱动类型
     * （LocalDateTime 与旧版 Date）都被正确转换，以及 delay 收敛成 long。
     */
    @Test
    void instanceHeartbeatsMapLocalDateTimeAndLegacyDate() {
        Map<String, Object> localDateTimeRow = new HashMap<>();
        localDateTimeRow.put("instanceId", "127.0.0.1:8080");
        localDateTimeRow.put("lastHeartbeat", java.time.LocalDateTime.of(2026, 12, 18, 6, 0, 0));
        localDateTimeRow.put("heartbeatDelay", 7L);
        Map<String, Object> legacyDateRow = new HashMap<>();
        legacyDateRow.put("instanceId", "127.0.0.1:8081");
        legacyDateRow.put("lastHeartbeat", new java.util.Date(0L));
        legacyDateRow.put("heartbeatDelay", 12L);
        when(shardingDao.getInstanceHeartbeats())
                .thenReturn(Arrays.asList(localDateTimeRow, legacyDateRow));

        DashboardVO dashboard = service.getDashboardData();

        verify(shardingDao).getInstanceHeartbeats();
        assertEquals(2, dashboard.getInstanceHeartbeats().size());

        com.smart.retry.web.dto.dashboard.InstanceHeartbeatVO first =
                dashboard.getInstanceHeartbeats().get(0);
        assertEquals("127.0.0.1:8080", first.getInstanceId());
        assertEquals(java.time.LocalDateTime.of(2026, 12, 18, 6, 0, 0), first.getLastHeartbeat());
        assertEquals(7L, first.getHeartbeatDelay());

        com.smart.retry.web.dto.dashboard.InstanceHeartbeatVO second =
                dashboard.getInstanceHeartbeats().get(1);
        assertEquals(java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(0L),
                java.time.ZoneId.systemDefault()), second.getLastHeartbeat());

        // lastHeartbeat 既不是 LocalDateTime 也不是 Date 时不得抛异常，只是留空
        Map<String, Object> unknownRow = new HashMap<>();
        unknownRow.put("instanceId", "127.0.0.1:8082");
        unknownRow.put("lastHeartbeat", "not-a-time");
        when(shardingDao.getInstanceHeartbeats())
                .thenReturn(Collections.singletonList(unknownRow));

        DashboardVO unknownDashboard = service.getDashboardData();
        assertEquals(1, unknownDashboard.getInstanceHeartbeats().size());
        assertNull(unknownDashboard.getInstanceHeartbeats().get(0).getLastHeartbeat(),
                () -> "既非 LocalDateTime 也非 Date 时不得抛异常，lastHeartbeat 留空即可");
    }
}
