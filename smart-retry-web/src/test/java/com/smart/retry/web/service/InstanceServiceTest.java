package com.smart.retry.web.service;

import com.smart.retry.web.dao.RetryShardingDao;
import com.smart.retry.web.dao.RetryTaskDao;
import com.smart.retry.web.dto.instance.InstanceUpdateRequest;
import com.smart.retry.web.entity.RetryShardingDO;
import com.smart.retry.web.exception.BusinessException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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
}
