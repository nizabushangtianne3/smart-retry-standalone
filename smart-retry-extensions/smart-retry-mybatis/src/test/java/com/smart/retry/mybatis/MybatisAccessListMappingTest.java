package com.smart.retry.mybatis;

import com.smart.retry.mybatis.access.MybatisAccess;
import com.smart.retry.mybatis.entity.RetryTaskDO;
import com.smart.retry.mybatis.repo.RetryTaskRepo;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class MybatisAccessListMappingTest {

    private final FixedRetryTaskRepo repo = new FixedRetryTaskRepo();
    private final MybatisAccess access = new MybatisAccess(repo);

    @Test
    void listRetryTaskReturnsEmptyForMissingRows() {
        repo.waitingRetryTasks = Collections.emptyList();

        List<com.smart.retry.common.model.RetryTask> tasks = access.listRetryTask();

        assertSame(Collections.emptyList(), tasks);
    }

    @Test
    void listRetryTaskMapsRowsInOrderAndDefaultsNullStrategy() {
        RetryTaskDO first = buildTask("first-task");
        first.setNextPlanTimeStrategy(null);
        RetryTaskDO second = buildTask("second-task");
        second.setNextPlanTimeStrategy(3);
        repo.waitingRetryTasks = Arrays.asList(first, second);

        List<com.smart.retry.common.model.RetryTask> tasks = access.listRetryTask();

        assertEquals(2, tasks.size());
        assertEquals("first-task", tasks.get(0).getTaskCode());
        assertEquals("first-task-parameters", tasks.get(0).getParameters());
        assertEquals(11, tasks.get(0).getRetryNum());
        assertEquals(7L, tasks.get(0).getShardingKey());
        assertEquals(0, tasks.get(0).getNextPlanTimeStrategy());
        assertEquals("second-task", tasks.get(1).getTaskCode());
        assertEquals(3, tasks.get(1).getNextPlanTimeStrategy());
    }

    private RetryTaskDO buildTask(String taskCode) {
        RetryTaskDO task = new RetryTaskDO();
        task.setTaskCode(taskCode);
        task.setParameters(taskCode + "-parameters");
        task.setShardingKey(7L);
        task.setRetryNum(11);
        return task;
    }

    private static class FixedRetryTaskRepo implements RetryTaskRepo {

        private List<RetryTaskDO> waitingRetryTasks = Collections.emptyList();

        @Override
        public long saveRetryTask(RetryTaskDO retryTask) {
            throw new UnsupportedOperationException();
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
        public RetryTaskDO getRetryTask(long id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<RetryTaskDO> listAllWaitingRetryTask() {
            return waitingRetryTasks;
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
