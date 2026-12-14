package com.smart.retry.mybatis;

import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.exception.RetryException;
import com.smart.retry.mybatis.access.MybatisAccess;
import com.smart.retry.mybatis.entity.RetryTaskDO;
import com.smart.retry.mybatis.repo.RetryTaskRepo;
import org.junit.jupiter.api.Test;

import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MybatisAccessIdempotencyTest {

    @Test
    void saveRetryTask_whenDuplicateReused_copiesPersistedScheduleToCaller() {
        Date persistedPlanTime = new Date(123456L);
        RetryTaskDO persisted = new RetryTaskDO();
        persisted.setId(41L);
        persisted.setNextPlanTime(persistedPlanTime);
        persisted.setRetryNum(2);
        persisted.setShardingKey(7L);
        persisted.setStatus(RetryTaskStatus.RUNNING.getCode());
        persisted.setTaskCode("persisted-task");
        persisted.setParameters("persisted-parameters");
        persisted.setUniqueKey("persisted-key");
        persisted.setNextPlanTimeStrategy(2);
        RetryTaskRepo repo = new StubRetryTaskRepo(persisted);
        RetryTask task = new RetryTask();
        task.setTaskCode("incoming-task");
        task.setParameters("incoming-parameters");
        task.setUniqueKey("incoming-key");
        task.setDelaySecond(5);
        task.setIntervalSecond(1);
        task.setRetryNum(10);
        task.setOriginRetryNum(10);
        task.setShardingKey(0L);
        task.setStatus(RetryTaskStatus.WAITING.getCode());

        long taskId = new MybatisAccess(repo).saveRetryTask(task);

        assertEquals(41L, taskId);
        assertEquals(persistedPlanTime, task.getNextPlanTime());
        assertEquals(2, task.getRetryNum());
        assertEquals(7L, task.getShardingKey());
        assertEquals(RetryTaskStatus.RUNNING.getCode(), task.getStatus());
        assertEquals("persisted-task", task.getTaskCode());
        assertEquals("persisted-parameters", task.getParameters());
        assertEquals("persisted-key", task.getUniqueKey());
        assertEquals(2, task.getNextPlanTimeStrategy());
    }

    @Test
    void saveRetryTask_whenDuplicateHasSequenceAssignedId_usesReturnedTaskInsteadOfSelectingAgain() {
        RetryTaskDO persisted = new RetryTaskDO();
        persisted.setId(41L);
        persisted.setStatus(RetryTaskStatus.RUNNING.getCode());
        persisted.setRetryNum(2);
        persisted.setShardingKey(7L);
        persisted.setNextPlanTime(new Date(123456L));
        RetryTask task = new RetryTask();
        task.setDelaySecond(5);
        task.setIntervalSecond(1);
        task.setRetryNum(10);
        task.setOriginRetryNum(10);
        task.setShardingKey(0L);
        task.setStatus(RetryTaskStatus.WAITING.getCode());
        RetryTaskRepo repo = new StubRetryTaskRepo(persisted) {
            @Override
            public long saveRetryTask(RetryTaskDO requestedTask) {
                requestedTask.setId(999L);
                return super.saveRetryTask(requestedTask);
            }
        };

        long taskId = new MybatisAccess(repo).saveRetryTask(task);

        assertEquals(41L, taskId);
        assertEquals(41L, task.getId());
        assertEquals(RetryTaskStatus.RUNNING.getCode(), task.getStatus());
        assertEquals(2, task.getRetryNum());
        assertEquals(7L, task.getShardingKey());
        assertEquals(persisted.getNextPlanTime(), task.getNextPlanTime());
    }

    @Test
    void saveRetryTask_whenInsertDoesNotExposeId_doesNotLeakSequenceId() {
        RetryTaskRepo repo = new StubRetryTaskRepo(null);
        RetryTask task = new RetryTask();
        task.setDelaySecond(5);
        task.setIntervalSecond(1);
        task.setRetryNum(10);
        task.setOriginRetryNum(10);
        task.setShardingKey(0L);
        task.setStatus(RetryTaskStatus.WAITING.getCode());

        long taskId = new MybatisAccess(repo).saveRetryTask(task);

        assertEquals(0L, taskId);
        assertNull(task.getId());
    }

    @Test
    void saveRetryTask_whenDelayIsLarge_doesNotWrapIntoThePast() {
        RetryTask task = new RetryTask();
        task.setDelaySecond(Integer.MAX_VALUE);
        task.setIntervalSecond(1);
        task.setRetryNum(1);
        task.setOriginRetryNum(1);
        task.setShardingKey(0L);
        task.setStatus(RetryTaskStatus.WAITING.getCode());

        new MybatisAccess(new StubRetryTaskRepo(null)).saveRetryTask(task);

        assertTrue(task.getNextPlanTime().getTime() > System.currentTimeMillis());
    }

    @Test
    void listDeadTask_whenTimeoutIsNonPositive_rejectsBeforeQuery() {
        MybatisAccess access = new MybatisAccess(new StubRetryTaskRepo(null));

        assertThrows(RetryException.class, () -> access.listDeadTask(0));
        assertThrows(RetryException.class, () -> access.listDeadTask(-1));
    }

    private static class StubRetryTaskRepo implements RetryTaskRepo {
        private final RetryTaskDO persisted;

        private StubRetryTaskRepo(RetryTaskDO persisted) {
            this.persisted = persisted;
        }

        @Override
        public long saveRetryTask(RetryTaskDO retryTask) {
            if (persisted == null) {
                return 0L;
            }
            org.springframework.beans.BeanUtils.copyProperties(persisted, retryTask);
            return persisted.getId();
        }

        @Override
        public RetryTaskDO getRetryTask(long id) {
            if (id == 0L || persisted == null) {
                return null;
            }
            return persisted;
        }

        @Override
        public int updateRetryTask(RetryTaskDO retryTask) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int claimRetryTask(RetryTaskDO retryTask) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int markRetryTaskTerminal(RetryTaskDO retryTask) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int markNullTaskObjectFail(RetryTaskDO retryTask) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int disableInvalidRetryTask(RetryTaskDO retryTask) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int reviveDeadRetryTask(Long id, Date deadTaskTime) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<RetryTaskDO> listAllWaitingRetryTask() {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<RetryTaskDO> listAllWaitingRetryTask(Date maxNextPlanTime, int limit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<RetryTaskDO> listAllDeadTask(Date deadTaskTime) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int deleteRetryTask(long taskId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int deleteByGmtCreate(Date gmtCreate, int limitRows, int status) {
            throw new UnsupportedOperationException();
        }
    }
}
