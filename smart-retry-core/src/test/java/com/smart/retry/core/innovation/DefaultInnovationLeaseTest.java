package com.smart.retry.core.innovation;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryLinstener;
import com.smart.retry.common.RetryTaskAccess;
import com.smart.retry.common.constant.ExecuteResultStatus;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.constant.RetryTaskTypeEnum;
import com.smart.retry.common.exception.RetryTaskOwnershipLostException;
import com.smart.retry.common.exception.RetryTaskClaimedException;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.model.RetryTaskObject;
import com.smart.retry.common.serializer.SmartSerializer;
import com.smart.retry.common.utils.IpUtils;
import com.smart.retry.core.cache.RetryCache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DefaultInnovationLeaseTest {

    private static final String TASK_CODE = "lease-test";

    @AfterEach
    void tearDown() {
        RetryCache.remove(TASK_CODE);
        RetryCache.remove("missing-task");
    }

    @Test
    void leaseTokensAreUniqueAndFitExecutorColumn() {
        String first = DefaultInnovation.createLeaseExecutor();
        String second = DefaultInnovation.createLeaseExecutor();

        assertNotEquals(first, second);
        assertTrue(first.startsWith(IpUtils.getIp().substring(0,
                Math.min(IpUtils.getIp().length(), 27)) + "@"));
        assertTrue(first.length() <= 64);
        assertTrue(second.length() <= 64);
    }

    @Test
    void sameIpTakeover_rejectsTerminalWriteFromPreviousLease() throws Throwable {
        LeaseStore store = new LeaseStore();
        RetryConfiguration configuration = configuration(store);
        BlockingListener listener = new BlockingListener();
        RetryCache.put(TASK_CODE, RetryTaskObject.of()
                .withTaskCode(TASK_CODE)
                .withBeanObj(listener)
                .withRetryType(RetryTaskTypeEnum.CLASS));

        RetryTask firstTask = task();
        Thread firstExecution = new Thread(() -> {
            try {
                new DefaultInnovation(firstTask, configuration).invoke();
            } catch (Throwable throwable) {
                listener.firstFailure = throwable;
            }
        });
        firstExecution.start();
        String takeoverLease;
        try {
            listener.awaitFirstConsume();

            assertEquals(1, store.reviveDeadRetryTask(1L, new Date()));
            RetryTask takeoverTask = task();
            new DefaultInnovation(takeoverTask, configuration).invoke();
            String firstLease = store.leases.get(0);
            takeoverLease = store.leases.get(1);

            assertNotEquals(firstLease, takeoverLease);
            assertEquals(RetryTaskStatus.SUCCESS.getCode(), store.status);
            assertEquals(takeoverLease, store.executor);
        } finally {
            listener.releaseFirst();
            firstExecution.join(5000);
        }

        assertFalse(firstExecution.isAlive());
        assertTrue(listener.firstFailure instanceof RetryTaskOwnershipLostException);
        assertEquals(RetryTaskStatus.SUCCESS.getCode(), store.status);
        assertEquals(takeoverLease, store.executor);
        assertEquals(2, store.leases.size());
    }

    @Test
    void missingTaskObject_usesSameUniqueLeaseToken() throws Throwable {
        LeaseStore store = new LeaseStore();
        RetryTask task = task();

        RetryTask missingTask = task();
        missingTask.setTaskCode("missing-task");
        new DefaultInnovation(missingTask, configuration(store)).invoke();

        assertEquals(1, store.leases.size());
        assertEquals(missingTask.getExecutor(), store.leases.get(0));
        assertNotEquals(IpUtils.getIp(), missingTask.getExecutor());
        assertEquals(missingTask.getNextPlanTime(), store.nextPlanTime,
                "未注册处理器也必须把退避后的计划时间持久化");
        assertEquals(RetryTaskStatus.FAIL.getCode(), store.status);
        assertEquals(0, store.retryNum);
    }

    @Test
    void businessFailureAndTerminalWriteRejected_preservesBusinessFailure() {
        LeaseStore store = new LeaseStore();
        store.rejectTerminalWrites = true;
        IllegalStateException businessFailure = new IllegalStateException("business failure");
        RetryCache.put(TASK_CODE, RetryTaskObject.of()
                .withTaskCode(TASK_CODE)
                .withBeanObj((RetryLinstener<Object>) param -> {
                    throw businessFailure;
                })
                .withRetryType(RetryTaskTypeEnum.CLASS));

        Throwable actual = assertThrows(Throwable.class,
                () -> new DefaultInnovation(task(), configuration(store)).invoke());

        assertSame(businessFailure, actual);
        assertEquals(1, actual.getSuppressed().length);
        assertTrue(actual.getSuppressed()[0] instanceof RetryTaskOwnershipLostException);
    }

    @Test
    void staleRetryCount_rejectsClaimBeforeBusinessInvocation() {
        LeaseStore store = new LeaseStore();
        store.retryNum = 2;
        List<Object> invocations = new ArrayList<>();
        RetryCache.put(TASK_CODE, RetryTaskObject.of()
                .withTaskCode(TASK_CODE)
                .withBeanObj((RetryLinstener<Object>) parameter -> {
                    invocations.add(parameter);
                    return ExecuteResultStatus.SUCCESS;
                })
                .withRetryType(RetryTaskTypeEnum.CLASS));
        RetryTask staleTask = task();
        staleTask.setRetryNum(3);

        assertThrows(RetryTaskClaimedException.class,
                () -> new DefaultInnovation(staleTask, configuration(store)).invoke());

        assertTrue(invocations.isEmpty(), "次数漂移的过期副本不得再次执行业务");
        assertEquals(2, store.retryNum);
        assertEquals(RetryTaskStatus.WAITING.getCode(), store.status);
        assertEquals(0, store.leases.size());
    }

    @Test
    void sharedTaskIdentityChange_doesNotLetPreviousLeaseWriteTerminalState() throws Throwable {
        RetryTask sharedTask = task();
        sharedTask.setRetryNum(3);
        BlockingListener listener = new BlockingListener();
        RetryCache.put(TASK_CODE, RetryTaskObject.of()
                .withTaskCode(TASK_CODE)
                .withBeanObj(listener)
                .withRetryType(RetryTaskTypeEnum.CLASS));
        LeaseStore store = new LeaseStore();
        store.retryNum = sharedTask.getRetryNum();
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        Thread firstExecution = new Thread(() -> {
            try {
                new DefaultInnovation(sharedTask, configuration(store)).invoke();
            } catch (Throwable throwable) {
                firstFailure.set(throwable);
            }
        });

        firstExecution.start();
        try {
            listener.awaitFirstConsume();
            String firstLease = sharedTask.getExecutor();
            store.retryNum = sharedTask.getRetryNum() + 1;
            sharedTask.setRetryNum(store.retryNum);
            store.executor = "replacement-lease";
            store.status = RetryTaskStatus.WAITING.getCode();

            new DefaultInnovation(sharedTask, configuration(store)).invoke();

            assertEquals(RetryTaskStatus.SUCCESS.getCode(), store.status);
            String replacementLease = sharedTask.getExecutor();
            assertNotEquals(firstLease, replacementLease);
            assertEquals(replacementLease, store.executor);

            store.status = RetryTaskStatus.RUNNING.getCode();
            listener.releaseFirst();
            firstExecution.join(5000);

            assertFalse(firstExecution.isAlive());
            assertTrue(firstFailure.get() instanceof RetryTaskOwnershipLostException);
            assertEquals(RetryTaskStatus.RUNNING.getCode(), store.status,
                    "旧租约终态不得借用共享对象上的新租约身份");
            assertEquals(replacementLease, store.executor);
        } finally {
            listener.releaseFirst();
            firstExecution.join(5000);
        }
    }

    private static RetryConfiguration configuration(RetryTaskAccess access) {
        return new RetryConfiguration() {
            @Override
            public RetryTaskAccess getRetryTaskAcess() {
                return access;
            }

            @Override
            public Identifier getIdentifier() {
                return null;
            }

            @Override
            public SmartSerializer getSmartSerializer() {
                return null;
            }
        };
    }

    private static RetryTask task() {
        RetryTask task = new RetryTask();
        task.setId(1L);
        task.setTaskCode(TASK_CODE);
        task.setUniqueKey("lease-key");
        task.setParameters("{}");
        task.setStatus(RetryTaskStatus.WAITING.getCode());
        task.setRetryNum(1);
        task.setShardingKey(0L);
        task.setNextPlanTime(new Date());
        task.setIntervalSecond(1);
        return task;
    }

    private static final class BlockingListener implements RetryLinstener<Object> {
        private final Object monitor = new Object();
        private boolean firstCall = true;
        private boolean releaseFirst;
        private boolean firstConsumeStarted;
        private volatile Throwable firstFailure;

        @Override
        public ExecuteResultStatus consume(Object param) {
            synchronized (monitor) {
                if (firstCall) {
                    firstCall = false;
                    firstConsumeStarted = true;
                    monitor.notifyAll();
                    while (!releaseFirst) {
                        try {
                            monitor.wait();
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(exception);
                        }
                    }
                }
            }
            return ExecuteResultStatus.SUCCESS;
        }

        private void awaitFirstConsume() throws InterruptedException {
            long deadline = System.currentTimeMillis() + 5000;
            synchronized (monitor) {
                while (!firstConsumeStarted && System.currentTimeMillis() < deadline) {
                    if (firstFailure != null) {
                        throw new AssertionError("First execution failed before consuming", firstFailure);
                    }
                    monitor.wait(Math.max(1, deadline - System.currentTimeMillis()));
                }
            }
            if (firstFailure != null) {
                throw new AssertionError("First execution failed before consuming", firstFailure);
            }
            assertTrue(firstConsumeStarted);
        }

        private void releaseFirst() {
            synchronized (monitor) {
                releaseFirst = true;
                monitor.notifyAll();
            }
        }
    }

    private static final class LeaseStore implements RetryTaskAccess {
        private final List<String> leases = new ArrayList<>();
        private String executor;
        private int status = RetryTaskStatus.WAITING.getCode();
        private int retryNum = 1;
        private Date nextPlanTime;
        private boolean rejectTerminalWrites;

        @Override
        public synchronized int claimRetryTask(Long id, String executor, Date nextPlanTime, Long shardingKey, Integer expectedRetryNum) {
            if (status == RetryTaskStatus.RUNNING.getCode() || retryNum < 1
                    || retryNum != expectedRetryNum) {
                return 0;
            }
            leases.add(executor);
            this.executor = executor;
            this.status = RetryTaskStatus.RUNNING.getCode();
            this.retryNum--;
            notifyAll();
            return 1;
        }

        @Override
        public synchronized int markRetryTaskTerminal(Long id, int status, String executor, int retryNum,
                                                       Date nextPlanTime, String attribute) {
            if (rejectTerminalWrites) {
                return 0;
            }
            if (!this.executor.equals(executor) || this.retryNum != retryNum) {
                return 0;
            }
            this.status = status;
            this.nextPlanTime = nextPlanTime;
            return 1;
        }

        @Override
        public synchronized int markNullTaskObjectFail(Long id, String executor, int retryNum, String attribute) {
            throw new AssertionError("未注册处理器应复用已持久化计划时间的租约终态路径");
        }

        @Override
        public List<RetryTask> listDeadTask(int maxExecuteTime) {
            return Collections.emptyList();
        }

        @Override
        public List<RetryTask> listRetryTask() {
            return Collections.emptyList();
        }

        @Override
        public List<RetryTask> listRetryTask(Date maxNextPlanTime, int limit) {
            return Collections.emptyList();
        }

        @Override
        public RetryTask getRetryTask(long taskId) {
            return null;
        }

        @Override
        public long saveRetryTask(RetryTask retryTask) {
            return 0;
        }

        @Override
        public void updateRetryTask(RetryTask retryTask) {
        }

        @Override
        public synchronized int reviveDeadRetryTask(Long id, Date deadTaskTime) {
            if (status != RetryTaskStatus.RUNNING.getCode()) {
                return 0;
            }
            status = RetryTaskStatus.WAITING.getCode();
            retryNum++;
            executor = null;
            return 1;
        }

        @Override
        public void deleteRetryTask(long taskId) {
        }

        @Override
        public void stopRetryTask(long taskId) {
        }

        @Override
        public int deleteHistoryRetryTask(int clearBeforeDays, int limitRows) {
            return 0;
        }
    }
}
