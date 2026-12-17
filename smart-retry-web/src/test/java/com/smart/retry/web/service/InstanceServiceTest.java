package com.smart.retry.web.service;

import com.smart.retry.web.dao.RetryShardingDao;
import com.smart.retry.web.dao.RetryTaskDao;
import com.smart.retry.web.dto.instance.InstanceQueryRequest;
import com.smart.retry.web.dto.instance.InstanceUpdateRequest;
import com.smart.retry.web.entity.RetryShardingDO;
import com.smart.retry.web.exception.BusinessException;
import com.smart.retry.web.dto.PageResult;
import com.smart.retry.web.dto.instance.InstanceVO;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import java.util.Collections;
import java.util.Date;

class InstanceServiceTest {

    private final RetryShardingDao shardingDao = mock(RetryShardingDao.class);
    private final InstanceService service = new InstanceService(shardingDao, mock(RetryTaskDao.class));

    @Test
    void updateRejectsNullInstanceId() {
        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateInstance(request(null)));

        assertEquals(400, failure.getCode());
        verify(shardingDao, never()).updateInstanceId(1L, null);
    }

    @Test
    void updateRejectsIpOctetAbove255() {
        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateInstance(request("999.1.1.1:8080")));

        assertEquals(400, failure.getCode());
        verify(shardingDao, never()).updateInstanceId(1L, "999.1.1.1:8080");
    }

    @Test
    void updateRejectsPortAbove65535() {
        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateInstance(request("1.2.3.4:70000")));

        assertEquals(400, failure.getCode());
        verify(shardingDao, never()).updateInstanceId(1L, "1.2.3.4:70000");
    }

    @Test
    void updateAcceptsBoundaryIpv4AndPort() {
        when(shardingDao.selectById(1L)).thenReturn(sharding(0));
        when(shardingDao.updateInstanceId(1L, "255.255.255.255:65535")).thenReturn(1);

        service.updateInstance(request("255.255.255.255:65535"));

        verify(shardingDao).updateInstanceId(1L, "255.255.255.255:65535");
    }

    @Test
    void updateAcceptsBootUniqueInstanceId() {
        String instanceId = "127.0.0.1:8080:123e4567-e89b-12d3-a456-426614174000";
        when(shardingDao.selectById(1L)).thenReturn(sharding(0));
        when(shardingDao.updateInstanceId(1L, instanceId)).thenReturn(1);

        service.updateInstance(request(instanceId));

        verify(shardingDao).updateInstanceId(1L, instanceId);
    }

    @Test
    void updateRejectsInstanceIdOwnedByAnotherSharding() {
        when(shardingDao.selectById(1L)).thenReturn(sharding(0));
        when(shardingDao.updateInstanceId(1L, "127.0.0.1:8080")).thenReturn(0);

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateInstance(request("127.0.0.1:8080")));

        assertEquals(409, failure.getCode());
    }

    @Test
    void updateRejectsActiveSharding() {
        when(shardingDao.selectById(1L)).thenReturn(sharding(1));

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateInstance(request("127.0.0.1:8080")));

        assertEquals(409, failure.getCode());
        verify(shardingDao, never()).updateInstanceId(1L, "127.0.0.1:8080");
    }

    @Test
    void updateRejectsShardingThatBecomesActiveAfterPrecheck() {
        RetryShardingDO active = sharding(1);
        when(shardingDao.selectById(1L)).thenReturn(sharding(0), active);
        when(shardingDao.updateInstanceId(1L, "127.0.0.1:8080")).thenReturn(0);

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.updateInstance(request("127.0.0.1:8080")));

        assertEquals(409, failure.getCode());
    }

    /**
     * queryInstances 的分页契约：total 为 0 时不再打第二条查询。
     *
     * <p>这条路径此前全仓零测试。它守的是"提前返回"这个短路：
     * 少了它，空列表也会白跑一次 selectAllWithPage。
     */
    @Test
    void queryInstancesSkipsPageQueryWhenTotalIsZero() {
        when(shardingDao.countAll("creator", "127.0.0.1:8080")).thenReturn(0L);
        InstanceQueryRequest query = query(2, 10, "creator", "127.0.0.1:8080");

        PageResult<InstanceVO> result = service.queryInstances(query);

        verify(shardingDao).countAll("creator", "127.0.0.1:8080");
        verify(shardingDao, never()).selectAllWithPage(10, 10, "creator", "127.0.0.1:8080");
        assertTrue(result.getList().isEmpty());
        assertEquals(0L, result.getTotal());
        assertEquals(2, result.getPageNum());
        assertEquals(10, result.getPageSize());
    }

    /**
     * queryInstances 的字段拷贝与 offset 契约。
     *
     * <p>offset 来自 PageRequest.getOffset() = (pageNum - 1) * pageSize，
     * 这是翻页偏移的唯一来源；BeanUtils.copyProperties 把 DO 的
     * creatorId / instanceId / status / gmtCreate / lastHeartbeat 拷进 VO，
     * 名字对不上就会静默丢列 —— 这里逐字段钉住。
     */
    @Test
    void queryInstancesCopiesEveryFieldAndUsesOffsetFromPageRequest() {
        RetryShardingDO sharding = new RetryShardingDO();
        sharding.setId(1L);
        sharding.setCreatorId("creator");
        sharding.setInstanceId("127.0.0.1:8080");
        sharding.setStatus(1);
        Date created = new Date(1700000000000L);
        Date heartbeat = new Date(1700000001000L);
        sharding.setGmtCreate(created);
        sharding.setLastHeartbeat(heartbeat);
        when(shardingDao.countAll("creator", "127.0.0.1:8080")).thenReturn(1L);
        when(shardingDao.selectAllWithPage(10, 10, "creator", "127.0.0.1:8080"))
                .thenReturn(Collections.singletonList(sharding));

        PageResult<InstanceVO> result = service.queryInstances(query(2, 10, "creator", "127.0.0.1:8080"));

        verify(shardingDao).selectAllWithPage(10, 10, "creator", "127.0.0.1:8080");
        assertEquals(1L, result.getTotal());
        // (pageNum - 1) * pageSize = (2 - 1) * 10
        assertEquals(1, result.getTotalPages());
        InstanceVO vo = result.getList().get(0);
        assertEquals(1L, vo.getId());
        assertEquals("creator", vo.getCreatorId());
        assertEquals("127.0.0.1:8080", vo.getInstanceId());
        assertEquals(1, vo.getStatus());
        assertEquals(created, vo.getGmtCreate());
        assertEquals(heartbeat, vo.getLastHeartbeat());
    }

    /**
     * deleteInstance 的分片不存在分支（404）。
     *
     * <p>这个分支此前零覆盖 —— 产品码里 "实例不存在" 只出现一次，
     * 没有任何测试命中它。守的是：不得删、不得打 count 查询。
     */
    @Test
    void deleteInstanceRejectsMissingSharding() {
        when(shardingDao.selectById(42L)).thenReturn(null);

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.deleteInstance(42L));

        assertEquals(404, failure.getCode());
        verify(shardingDao, never()).deleteById(42L);
    }

    private InstanceUpdateRequest request(String instanceId) {
        InstanceUpdateRequest request = new InstanceUpdateRequest();
        request.setId(1L);
        request.setInstanceId(instanceId);
        return request;
    }

    private RetryShardingDO sharding(int status) {
        RetryShardingDO sharding = new RetryShardingDO();
        sharding.setId(1L);
        sharding.setStatus(status);
        sharding.setInstanceId("127.0.0.1:8080");
        return sharding;
    }

    private InstanceQueryRequest query(int pageNum, int pageSize, String creatorId, String instanceId) {
        InstanceQueryRequest query = new InstanceQueryRequest();
        query.setPageNum(pageNum);
        query.setPageSize(pageSize);
        query.setCreatorId(creatorId);
        query.setInstanceId(instanceId);
        return query;
    }
}
