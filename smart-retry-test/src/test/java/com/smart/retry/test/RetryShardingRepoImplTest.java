package com.smart.retry.test;

import com.smart.retry.mybatis.dao.RetryShardingDao;
import com.smart.retry.mybatis.entity.RetryShardingDO;
import com.smart.retry.mybatis.repo.impl.RetryShardingRepoImpl;
import org.junit.jupiter.api.Test;

import java.util.List;

import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RetryShardingRepoImplTest {

    private final RetryShardingDao dao = mock(RetryShardingDao.class);
    private final RetryShardingRepoImpl repo = new RetryShardingRepoImpl(dao);

    @Test
    void saveRetryShardingDelegatesToDaoInsert() {
        RetryShardingDO sharding = new RetryShardingDO();
        when(dao.insert(sharding)).thenReturn(41L);

        assertEquals(41L, repo.saveRetrySharding(sharding));
        verify(dao).insert(sharding);
    }

    @Test
    void updateLastHeartbeatDelegatesInstanceAndStatus() {
        when(dao.updateLastHeartbeat("instance-a", 1)).thenReturn(1);

        assertEquals(1, repo.updateLastHeartbeat("instance-a", 1));
        verify(dao).updateLastHeartbeat("instance-a", 1);
    }

    @Test
    void scrambleDeadShardingDelegatesInstanceStatusAndTimeout() {
        when(dao.scrambleDeadSharding("instance-a", 1, 30)).thenReturn(1);

        assertEquals(1, repo.scrambleDeadSharding("instance-a", 1, 30));
        verify(dao).scrambleDeadSharding("instance-a", 1, 30);
    }

    @Test
    void selectByInstanceIdReturnsDaoListWithoutCopying() {
        RetryShardingDO sharding = new RetryShardingDO();
        List<RetryShardingDO> expected = singletonList(sharding);
        when(dao.selectByInstanceId("instance-a")).thenReturn(expected);

        List<RetryShardingDO> actual = repo.selectByInstanceId("instance-a");

        assertSame(expected, actual);
        verify(dao).selectByInstanceId("instance-a");
    }
}
