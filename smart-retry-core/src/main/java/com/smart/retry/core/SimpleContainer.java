package com.smart.retry.core;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryContainer;
import com.smart.retry.common.SmartRetryExit;
import com.smart.retry.common.SmartRetryRunFlag;
import com.smart.retry.common.constant.ExecuteResultStatus;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.exception.RetryTaskClaimedException;
import com.smart.retry.common.exception.RetryTaskOwnershipLostException;
import com.smart.retry.common.exception.RetryScheduleException;
import com.smart.retry.common.exception.RetryTaskPersistenceException;
import com.smart.retry.common.model.TaskExecutionResult;
import com.smart.retry.core.cache.RetryCache;
import com.smart.retry.core.config.SmartExecutorConfigure;
import com.smart.retry.core.innovation.DefaultInnovation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.CollectionUtils;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * @Author xiaoqiang
 * @Version SimpleContainer.java, v 0.1 2025年02月18日 00:24 xiaoqiang
 * @Description: 重试调度容器，驱动延迟队列、兜底扫描与执行线程池
 */
public class SimpleContainer implements RetryContainer {

    /** 线程池拒绝后重投入队的退避间隔：既避免已过期任务立即回队造成空转，
     *  又远小于 ProducerTask 的兜底扫描周期，让被拒任务尽快重试。 */
    private static final long REJECTED_REQUEUE_DELAY_MILLIS = 500L;

    private static final Logger LOGGER = org.slf4j.LoggerFactory.getLogger(SimpleContainer.class);

    // ========== DelayQueue 精准调度相关字段 ==========

    /**
     * 内存精准调度队列
     */
    private static final DelayQueue<ScheduledTask> delayQueue = new DelayQueue<>();

    /**
     * 调度线程
     */
    private static Thread schedulerThread;

    private static Thread producerThread;

    private static Thread deadLetterThread;

    private static volatile boolean running;

    /**
     * 预加载窗口毫秒数
     */
    private static volatile long preloadWindowMs;

    private static RetryConfiguration retryConfiguration;

    private static SmartExecutorConfigure smartConfigure;

    private static ThreadPoolExecutor consumerExecutor;

    private static BlockingQueue<Runnable> consumerQueue;

    private static ThreadPoolTaskScheduler taskScheduler;

    private static final ConcurrentMap<String, Object> EXECUTION_OWNERS = new ConcurrentHashMap<>();

    /**
     * 容器生命周期代次。
     *
     * <p>{@link #running} 是静态开关：容器销毁后立即重启时，旧线程可能尚未来得及
     * 观察到 running=false，新一轮 start() 又把它置回 true，旧线程便会复活。
     * 中断标志还会让它的下一轮 sleep 立即返回，最终形成零间隔忙循环。
     *
     * <p>每次启动或停止都递增代次，线程只允许在创建自己的那一代中运行；
     * 重启后旧线程即使错过 running=false 的瞬间，也会因代次不匹配而退出。
     */
    private static final AtomicLong LIFECYCLE_GENERATION = new AtomicLong();

    public SimpleContainer(RetryConfiguration retryConfiguration, SmartExecutorConfigure smartExecutorConfigure) {
        this.retryConfiguration = retryConfiguration;
        this.smartConfigure = smartExecutorConfigure;
    }


    static {
        Runtime.getRuntime().addShutdownHook(new Thread(SimpleContainer::shutdown));
    }


    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        LIFECYCLE_GENERATION.incrementAndGet();
        try {
            initTaskExecutor(smartConfigure);

            // 初始化预加载窗口
            preloadWindowMs = (long) smartConfigure.getTaskFindInterval() * smartConfigure.getScanPreloadMultiplier() * 1000L;

            // Producer 兜底扫描线程（低频，仅加载到 DelayQueue）
            producerThread = new Thread(new ProducerTask(), "smart-retry-producer");
            producerThread.start();

            // SchedulerThread 调度线程（从 DelayQueue 消费，精准触发）
            schedulerThread = new Thread(new SchedulerThread(), "smart-retry-scheduler");
            schedulerThread.start();

            if (smartConfigure.getDeadTask().getDeadTaskCheck()) {
                deadLetterThread = new Thread(new DeadLetterTask());
                deadLetterThread.start();
            }

            if (smartConfigure.getClearTask().getEnabled()) {
                initTaskScheduler();
                CronTrigger trigger = new CronTrigger(smartConfigure.getClearTask().getCron());
                taskScheduler.schedule(new ClearTask(), trigger);
            }
        } catch (RuntimeException | Error e) {
            shutdown();
            throw e;
        }
    }


    private synchronized static void initTaskExecutor(SmartExecutorConfigure smartConfigure) {

        if (consumerExecutor != null) {
            return;
        }

        int corePoolSize = smartConfigure.getExecutor().getCorePoolSize();
        int maxPoolSize = smartConfigure.getExecutor().getMaxPoolSize();
        if (maxPoolSize < corePoolSize) {
            throw new IllegalArgumentException("maxPoolSize(" + maxPoolSize
                    + ") must be greater than corePoolSize(" + corePoolSize + ")");
        }
        int queueSize = smartConfigure.getMaxInMemory();
        String name = smartConfigure.getExecutor().getName();
        consumerQueue = new ArrayBlockingQueue<>(queueSize+100);


        consumerExecutor = new ThreadPoolExecutor(corePoolSize,
                maxPoolSize,
                smartConfigure.getExecutor().getKeepAliveSeconds(), TimeUnit.SECONDS,
                consumerQueue,
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        return new Thread(r, name);
                    }
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    private void initTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("clear-task-scheduler-");
        scheduler.initialize();
        taskScheduler = scheduler;
    }


    @Override
    public void destroy() {
        shutdown();
    }

    private static void shutdown() {
        synchronized (SimpleContainer.class) {
            if (!running && producerThread == null && schedulerThread == null
                    && deadLetterThread == null && consumerExecutor == null && taskScheduler == null) {
                return;
            }
            running = false;
            // 立即让当前代次的线程失效，避免 destroy 后马上 start 时旧线程复活。
            LIFECYCLE_GENERATION.incrementAndGet();
            interrupt(producerThread);
            interrupt(schedulerThread);
            interrupt(deadLetterThread);
            producerThread = null;
            schedulerThread = null;
            deadLetterThread = null;

            ThreadPoolTaskScheduler scheduler;
            ThreadPoolExecutor executor;
            scheduler = taskScheduler;
            taskScheduler = null;
            executor = consumerExecutor;
            consumerExecutor = null;
            consumerQueue = null;
            if (scheduler != null) {
                scheduler.shutdown();
            }
            if (executor != null) {
                executor.shutdownNow();
            }
            // 预加载窗口属于本次启动周期的配置；停机后必须复位，
            // 否则下一次未 start 的调用会误用上一轮的窗口值。
            preloadWindowMs = 0L;
            delayQueue.clear();
            RetryTaskCache.clear();
            EXECUTION_OWNERS.clear();
        }
    }

    private static void interrupt(Thread thread) {
        if (thread != null) {
            thread.interrupt();
        }
    }

    private static boolean isCurrentLifecycle(long generation) {
        return running && LIFECYCLE_GENERATION.get() == generation;
    }

    static String getUniqueKey(RetryTask retryTask) {
        return String.valueOf(retryTask.getId());
    }

    /**
     * DelayQueue 元素，按 next_plan_time 排序
     */
    static class ScheduledTask implements Delayed {
        private final RetryTask task;
        private final long executeTimeMillis;
        private final Object owner;

        ScheduledTask(RetryTask task) {
            this(task, new Object());
        }

        ScheduledTask(RetryTask task, Object owner) {
            this.task = task;
            this.executeTimeMillis = task.getNextPlanTime().getTime();
            this.owner = owner;
        }

        /**
         * 以重投延迟构造：线程池饱和被拒时不立即回到队首，否则该任务的
         * executeTimeMillis 已过期，take() 会立刻返回并再次触发提交，
         * 在仍饱和的情况下形成空转。
         */
        ScheduledTask(RetryTask task, Object owner, long retryDelayMillis) {
            this.task = task;
            this.executeTimeMillis = System.currentTimeMillis() + retryDelayMillis;
            this.owner = owner;
        }

        RetryTask getTask() {
            return task;
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return unit.convert(
                    executeTimeMillis - System.currentTimeMillis(),
                    TimeUnit.MILLISECONDS);
        }

        @Override
        public int compareTo(Delayed o) {
            return Long.compare(this.executeTimeMillis,
                    ((ScheduledTask) o).executeTimeMillis);
        }
    }

    /**
     * 将任务加入 DelayQueue，自动去重。
     * 内存上限（maxInMemory）在此处精确校验：size 检查与去重标记在同一把锁内原子完成。
     *
     * @param task 重试任务
     * @return true=入队成功，false=未入队（已在内存中或已达内存上限）
     */
    public synchronized static boolean enqueue(RetryTask task) {
        if (!running) {
            return false;
        }
        String key = getUniqueKey(task);
        // 内存上限精确控制 + 去重：两者在同一把锁内原子完成，并发下内存任务数不会超过 maxInMemory
        ScheduledTask scheduledTask = new ScheduledTask(task);
        if (!RetryTaskCache.trySchedule(key, scheduledTask.owner, smartConfigure.getMaxInMemory())) {
            return false;
        }
        EXECUTION_OWNERS.put(key, scheduledTask.owner);
        delayQueue.put(scheduledTask);
        return true;
    }

    /**
     * 静态方法：任务写入 DB 后调用，窗口内则入队
     * 供 RemoteRetryer 和 SimpleRetryTaskOperator 使用
     *
     * @param task 重试任务
     */
    public static void enqueueIfInWindow(RetryTask task) {
        if (task == null || task.getNextPlanTime() == null) {
            return;
        }

        // 内存上限快速失败：超过 maxInMemory 时拒绝入队，任务留在 DB 由 Producer 兜底扫描。
        // enqueue() 内还会在 synchronized 锁中做精确校验，保证并发下不超限。
        int currentSize = RetryTaskCache.size();
        int maxInMemory = smartConfigure.getMaxInMemory();
        if (currentSize >= maxInMemory) {
            LOGGER.warn("[SimpleContainer#enqueueIfInWindow] 内存任务数已达到上限，"
                            + "任务留在 DB 等待 Producer 兜底扫描。"
                            + "taskId={}, currentSize={}, maxInMemory={}",
                    task.getId(), currentSize, maxInMemory);
            return;
        }

        long effectiveWindowMs = preloadWindowMs;

        long nextPlanTime = task.getNextPlanTime().getTime();
        long windowEnd = System.currentTimeMillis() + effectiveWindowMs;
        if (nextPlanTime <= windowEnd) {
            enqueue(task);
            return;
        }
        if (smartConfigure.shouldLogInfo()) {
            LOGGER.info("[SimpleContainer#enqueueIfInWindow] 任务不在预加载窗口内，等待 Producer 兜底。"
                            + "taskId={}, nextPlanTime={}, windowEnd={}, preloadWindowMs={}",
                    task.getId(), task.getNextPlanTime(), windowEnd, effectiveWindowMs);
        }
    }

    /**
     * 事务提交后入队（若当前在活跃事务中）；否则立即入队。
     *
     * <p>用于"业务数据 + 重试任务同事务持久化"的创建入口（如 createTask）：
     * 内存入队属于非事务副作用，若在事务内直接入队，调用方事务回滚时会产生
     * <ul>
     *     <li><b>幽灵任务</b>：DB 无记录但 delayQueue 已入队，消费时认领失败被跳过，产生无谓调度；</li>
     *     <li><b>脏去重 key</b>：{@link RetryTaskCache#tryMark(String)} 预标记的 key 无事务回调释放，
     *     永久残留在内存去重集合，后续同 uniqueKey 的 createTask 被拦截无法入队，只能靠 Producer 兜底。</li>
     * </ul>
     * 通过 {@link TransactionSynchronization#afterCommit()} 将入队推迟到提交后，回滚时自然跳过。
     * 无活跃事务（代理未生效 / 直接调用）时立即入队，保持兼容。
     *
     * @param task 已写入 DB 并回填 id 的重试任务
     */
    public static void enqueueAfterCommit(RetryTask task) {
        if (!isSchedulable(task)) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    if (isSchedulable(task)) {
                        enqueueIfInWindow(task);
                    }
                }
            });
        } else {
            enqueueIfInWindow(task);
        }
    }

    private static boolean isSchedulable(RetryTask task) {
        return task != null && task.getId() != null && task.getId() > 0
                && (RetryTaskStatus.WAITING.getCode().equals(task.getStatus())
                || RetryTaskStatus.FAIL.getCode().equals(task.getStatus()))
                && task.getRetryNum() != null && task.getRetryNum() > 0;
    }

    public static boolean canSchedulePersistedTask(RetryTask task) {
        return isSchedulable(task);
    }

    /**
     * 任务执行完毕后的回调。
     * 注意：此时 DB 已更新 (status/retryNum/nextPlanTime)
     *
     * <p>关键设计：不在方法开头移除 inMemoryTaskKeys，而是保留 key 作为"占位锁"，
     * 阻止 Producer 在竞态窗口中重复加载同一任务。只有在确定不再重入队时才移除 key。
     *
     * <p>单次执行模型：失败且未到终态的任务放入 DelayQueue，
     * 后续重试由 SchedulerThread/Producer 异步调度推进，不再同步循环。
     *
     * @param task 已执行完毕的任务
     * @return true=已重新入队等待异步重试，false=已到达终态（unmark）
     */
    static boolean afterExecute(RetryTask task) {
        return afterExecute(task, null);
    }

    static boolean afterExecute(RetryTask task, Object owner) {

        String key = getUniqueKey(task);
        Integer status = task.getStatus();
        // 成功或重试次数耗尽 → 移除占位，结束
        if (RetryTaskStatus.SUCCESS.getCode().equals(status)) {
            release(key, owner);
            return false;
        }
        Integer retryNum = task.getRetryNum();
        if (retryNum <= 0) {
            release(key, owner);
            return false;
        }
        // 如果taskCode在RetryCache中不存在，说明无法执行，不重新入队
        // 由Producer兜底扫描后续处理
        if (RetryCache.get(task.getTaskCode()) == null
                && RetryMethodResolver.findLegacyTaskObject(task.getTaskCode(), task.getParameters()) == null) {
            release(key, owner);
            return false;
        }
        Date nextPlanTime = task.getNextPlanTime();
        // 使用与 enqueueIfInWindow 一致的防御逻辑
        boolean inWindow = isInWindow(nextPlanTime);
        synchronized (SimpleContainer.class) {
            if (!running || !inWindow) {
                release(key, owner);
                return false;
            }
            if (owner == null) {
                owner = EXECUTION_OWNERS.get(key);
            }
            if (owner != null && !RetryTaskCache.isOwner(key, owner)) {
                return false;
            }
            // 与 shutdown 共用锁，避免清理队列后又被在途任务放回一条重试记录。
            if (owner != null && !RetryTaskCache.markQueued(key, owner)) {
                return false;
            }
            delayQueue.put(new ScheduledTask(task, owner));
            return true;
        }
    }

    private static void release(String key, Object owner) {
        if (owner == null) {
            EXECUTION_OWNERS.remove(key);
            RetryTaskCache.unmark(key);
            return;
        }
        EXECUTION_OWNERS.remove(key, owner);
        RetryTaskCache.unmark(key, owner);
    }

    static Object claimExecution(String taskKey) {
        synchronized (SimpleContainer.class) {
            Object owner = RetryTaskCache.claimExecution(taskKey);
            if (owner != null) {
                EXECUTION_OWNERS.put(taskKey, owner);
            }
            return owner;
        }
    }

    private static void trackExecutionOwner(String taskKey, Object owner) {
        synchronized (SimpleContainer.class) {
            if (RetryTaskCache.isOwner(taskKey, owner)) {
                EXECUTION_OWNERS.put(taskKey, owner);
            }
        }
    }

    private static boolean isInWindow(Date nextPlanTime) {
        if (nextPlanTime == null) {
            return false;
        }
        long effectiveWindowMs = preloadWindowMs;
        // 防御：容器未启动时 preloadWindowMs 为 0，回退到配置值计算
        if (effectiveWindowMs <= 0) {
            effectiveWindowMs = (long) smartConfigure.getTaskFindInterval()
                    * smartConfigure.getScanPreloadMultiplier() * 1000L;
        }
        boolean inWindow = nextPlanTime.getTime()
                <= System.currentTimeMillis() + effectiveWindowMs;
        return inWindow;
    }

    /**
     * 执行前校验 DB 状态，防止无效执行
     *
     * @param task 待执行任务
     * @return true=可以执行，false=跳过该任务
     */
    static boolean validateTaskInDB(RetryTask task, RetryConfiguration configuration) {
        return validateTaskInDB(task, configuration, false);
    }

    static boolean validateTaskInDB(RetryTask task, RetryConfiguration configuration,
                                    boolean requireFreshSchedule) {
        try {
            RetryTask dbTask = configuration.getRetryTaskAcess().getRetryTask(task.getId());
            if (dbTask == null) {
                return false;
            }
            Integer status = dbTask.getStatus();
            if (!RetryTaskStatus.WAITING.getCode().equals(status)
                    && !RetryTaskStatus.FAIL.getCode().equals(status)) {
                return false;
            }
            if (dbTask.getRetryNum() == null || dbTask.getRetryNum() <= 0) {
                return false;
            }
            if (requireFreshSchedule) {
                Integer scheduledStatus = task.getStatus();
                if (!RetryTaskStatus.WAITING.getCode().equals(scheduledStatus)
                        && !RetryTaskStatus.FAIL.getCode().equals(scheduledStatus)) {
                    return false;
                }
                Date scheduledTime = task.getNextPlanTime();
                Date persistedTime = dbTask.getNextPlanTime();
                if (scheduledTime == null || persistedTime == null
                        || scheduledTime.getTime() != persistedTime.getTime()) {
                    return false;
                }
            }
            List<Long> shardingIndexList = ShardingContextHolder.shardingIndex();
            if (shardingIndexList == null || !shardingIndexList.contains(dbTask.getShardingKey())) {
                return false;
            }
            return true;
        } catch (Exception e) {
            LOGGER.warn("[validateTaskInDB#validateTaskInDB] check failed for task:{}", task.getId(), e);
            return false;
        }
    }

    /**
     * 调度线程：从 DelayQueue 中 take() 到期任务，仅做内存级分片校验后分发。
     *
     * <p>不做 DB 查询，保持调度路径轻量。完整 DB 校验下沉到 ConsumerTask 工作线程中。
     */
    class SchedulerThread implements Runnable {
        private final long lifecycleGeneration = LIFECYCLE_GENERATION.get();

        @Override
        public void run() {
            while (SmartRetryExit.isRunning() && isCurrentLifecycle(lifecycleGeneration)) {
                try {
                    dispatchOnce();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    LOGGER.error("[SchedulerThread] error", e);
                }
            }
        }

        /**
         * 执行一轮派发：阻塞取一个到期任务，连同 drainTo 取得的其他到期任务一起分发。
         *
         * <p>抽成包内可见是为让测试同步驱动一轮，避免依赖真实线程的 take() 时序：
         * 不同平台下线程调度差异会让“任务是否已被取走”这类断言不稳定
         * （本地绿而 CI 稳定红即由此而来）。
         */
        void dispatchOnce() throws InterruptedException {
            ScheduledTask scheduled = delayQueue.take();  // 阻塞取第一个
            List<ScheduledTask> batch = new ArrayList<>(101);
            batch.add(scheduled);
            delayQueue.drainTo(batch, 100);  // 非阻塞取更多到期任务

            for (ScheduledTask scheduledTask : batch) {
                RetryTask task = scheduledTask.getTask();
                String taskKey = getUniqueKey(task);
                if (scheduledTask.owner != null
                        && !RetryTaskCache.isOwner(taskKey, scheduledTask.owner)) {
                    continue;
                }

                // 仅做内存级分片检查，避免 DB 查询阻塞调度线程
                if (!checkShardingInMemory(task)) {
                    release(taskKey, scheduledTask.owner);
                    continue;
                }

                ThreadPoolExecutor executor = consumerExecutor;
                if (executor == null) {
                    release(taskKey, scheduledTask.owner);
                    continue;
                }
                try {
                    executor.execute(new ConsumerTask(task, retryConfiguration, scheduledTask.owner, true));
                } catch (RejectedExecutionException e) {
                    // 线程池饱和：立即以退避重新入队，而不是只释放占位等 Producer
                    // 下一轮（taskFindInterval 默认 20s，且该轮可能因内存槽位不足整轮跳过）
                    // 才把任务捞回来。
                    requeueAfterRejection(taskKey, scheduledTask);
                    if (running) {
                        LOGGER.warn("[SchedulerThread] task submission rejected, taskId:{}", task.getId());
                    }
                }
            }
        }
    }

    /**
     * 内存级分片归属检查：当前实例是否负责该任务的分片。
     *
     * <p>仅使用 ShardingContextHolder 的内存数据，不查询 DB，
     * 保证调度路径零 DB 开销。
     *
     * @param task 待执行任务
     * @return true=当前实例负责该分片
     */
    static boolean checkShardingInMemory(RetryTask task) {
        List<Long> shardingIndexList = ShardingContextHolder.shardingIndex();
        // 分片为空表示当前实例没有可处理的分片，不能提前放行，否则可能执行其他实例的任务。
        if (shardingIndexList.isEmpty()) {
            return false;
        }
        return shardingIndexList.contains(task.getShardingKey());
    }

    class ClearTask implements Runnable {

        @Override
        public void run() {
            try {
                int deleteCount = retryConfiguration.getRetryTaskAcess().deleteHistoryRetryTask(smartConfigure.getClearTask().getBeforeDays(), smartConfigure.getClearTask().getLimitRows());
                if (smartConfigure.shouldLogInfo()) {
                    LOGGER.info("[ClearTask#run] delete expired retry task count {},expire days {},limit rows {} ", deleteCount, smartConfigure.getClearTask().getBeforeDays(), smartConfigure.getClearTask().getLimitRows());
                }
            } catch (Exception e) {
                LOGGER.error("[ClearTask#run] error ", e);
            }
        }


    }

    /**
     * 死信处理任务
     * 死信任务：当任务已经变更状态为执行中，20分钟后，任务状态没有变更，则认为任务执行失败，进行死信处理
     * 处理逻辑是：将任务状态设置为失败，并记录失败原因，通知相关人员进行处理
     */
    class DeadLetterTask implements Runnable {
        private final long lifecycleGeneration = LIFECYCLE_GENERATION.get();

        @Override
        public void run() {

            while (SmartRetryExit.isRunning() && isCurrentLifecycle(lifecycleGeneration)) {
                try {
                    TimeUnit.SECONDS.sleep(15);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (!smartConfigure.getDeadTask().getDeadTaskCheck()) {
                    continue;
                }
                try {

                    List<RetryTask> allRetryTask = retryConfiguration.getRetryTaskAcess().listDeadTask(smartConfigure.getDeadTask().getTaskMaxExecuteTimeout());
                    if (CollectionUtils.isEmpty(allRetryTask)) {
                        continue;
                    }
                    //将任务重新设置为待执行状态,
                    // TODO 考虑超时的任务是否需要在内存中做线程的中断
                    // 统一超时判定时间点，避免循环处理期间时间漂移
                    Date deadTaskTime = new Date(System.currentTimeMillis()
                            - smartConfigure.getDeadTask().getTaskMaxExecuteTimeout() * 1000L);
                    for (RetryTask retryTask : allRetryTask) {

                        // 条件化复活（乐观锁 CAS 守卫）：仅当任务仍为 RUNNING(1) 且
                        // 距数据库当前时间已超过由 deadTaskTime 换算出的超时秒数
                        // （确认超时）时才被复活，
                        // 防止复活已终态任务，或覆盖认领方在超时窗口内刚写入的终态。
                        int revived = reviveDeadTask(retryTask, deadTaskTime);
                        if (revived != 1) {
                            // 已被处理（认领方已写终态 / 已被其他实例复活），跳过
                            if (smartConfigure.shouldLogInfo()) {
                                LOGGER.info("[DeadLetterTask] revive skipped, task:{}", retryTask.getId());
                            }
                        }

                    }

                } catch (Exception e) {
                    LOGGER.error("[SimpleContainer#DeadLetterTask]run error,error msg {} ", e.getMessage(), e);

                }
            }

        }
    }

    static int reviveDeadTask(RetryTask retryTask, Date deadTaskTime) {
        int revived = retryConfiguration.getRetryTaskAcess()
                .reviveDeadRetryTask(retryTask.getId(), deadTaskTime);
        if (revived != 1) {
            return revived;
        }

        RetryTask persistedTask = null;
        RuntimeException lookupFailure = null;
        try {
            persistedTask = retryConfiguration.getRetryTaskAcess()
                    .getRetryTask(retryTask.getId());
        } catch (RuntimeException exception) {
            lookupFailure = exception;
        }

        synchronized (SimpleContainer.class) {
            String taskKey = getUniqueKey(retryTask);
            Object oldOwner = EXECUTION_OWNERS.get(taskKey);
            if (oldOwner != null) {
                release(taskKey, oldOwner);
            }
            if (running && isSchedulable(persistedTask)
                    && isInWindow(persistedTask.getNextPlanTime())) {
                enqueue(persistedTask);
            }
        }
        if (lookupFailure != null) {
            throw lookupFailure;
        }
        return revived;
    }

    /**
     * 兜底扫描线程：低频扫描 DB，将遗漏任务加入 DelayQueue
     * 不再直接提交任务到 executor
     */
    class ProducerTask implements Runnable {
        private long sleepBaseTimeMilliseconds;
        private final long lifecycleGeneration = LIFECYCLE_GENERATION.get();

        ProducerTask() {
            this.sleepBaseTimeMilliseconds = smartConfigure.getTaskFindInterval() * 1000L;
        }

        @Override
        public void run() {

            LOGGER.info("[ProducerTask#run] start run producer task,sleepBaseTimeMilliseconds {}", sleepBaseTimeMilliseconds);
            while (SmartRetryExit.isRunning() && isCurrentLifecycle(lifecycleGeneration)) {
                if (!SmartRetryRunFlag.getFlag()) {
                    sleepOneInterval();
                    continue;
                }

                try {
                    int currentSize = RetryTaskCache.size();
                    int availableSlots = smartConfigure.getMaxInMemory() - currentSize;
                    if (availableSlots <= 0) {
                        LOGGER.warn("[ProducerTask#run] 内存任务数达到上限 {}, 跳过本轮扫描,当前任务{}",
                                smartConfigure.getMaxInMemory(), currentSize);
                        sleepOneInterval();
                        continue;
                    }

                    // 防御：容器未完全初始化时 preloadWindowMs 可能为 0，使用配置值兜底
                    long effectiveWindowMs = preloadWindowMs;
                    if (effectiveWindowMs <= 0) {
                        effectiveWindowMs = (long) smartConfigure.getTaskFindInterval()
                                * smartConfigure.getScanPreloadMultiplier() * 1000L;
                    }
                    Date maxNextPlanTime = new Date(
                            System.currentTimeMillis() + effectiveWindowMs);
                    int enqueued = scanAvailableTasks(maxNextPlanTime, availableSlots);

                    if (smartConfigure.shouldLogInfo() && enqueued > 0) {
                        LOGGER.info("[ProducerTask#run] 兜底扫描加载 {} 个任务到 DelayQueue, 内存中任务数: {}",
                                enqueued, RetryTaskCache.size());
                    }
                    sleepOneInterval();
                } catch (Exception e) {
                    if (!isCurrentLifecycle(lifecycleGeneration)) {
                        break;
                    }
                    LOGGER.error("[ProducerTask#run] producer task exception errMsg,{}", e.getMessage(), e);
                    sleepOneInterval();
                }
            }
        }

        private void sleepOneInterval() {
            try {
                TimeUnit.MILLISECONDS.sleep(sleepBaseTimeMilliseconds);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        int scanAvailableTasks(Date maxNextPlanTime, int availableSlots) {
            int enqueued = 0;
            int remainingSlots = availableSlots;
            Date cursorNextPlanTime = null;
            Long cursorId = null;
            while (running && remainingSlots > 0) {
                int pageSize = Math.min(remainingSlots, 500);
                List<RetryTask> page = retryConfiguration.getRetryTaskAcess()
                        .listRetryTaskAfter(maxNextPlanTime, cursorNextPlanTime, cursorId, pageSize);
                if (CollectionUtils.isEmpty(page)) {
                    break;
                }
                if (!isAfterCursor(page, cursorNextPlanTime, cursorId)) {
                    LOGGER.warn("[ProducerTask#run] persistence cursor is not supported or page is unordered; "
                            + "stop this scan to avoid repeatedly reading the first page");
                    break;
                }
                for (RetryTask retryTask : page) {
                    if (enqueue(retryTask)) {
                        enqueued++;
                        remainingSlots--;
                    }
                }
                RetryTask last = page.get(page.size() - 1);
                if (last.getNextPlanTime() == null || last.getId() == null
                        || (cursorNextPlanTime != null
                        && last.getNextPlanTime().equals(cursorNextPlanTime)
                        && last.getId().equals(cursorId))) {
                    break;
                }
                cursorNextPlanTime = last.getNextPlanTime();
                cursorId = last.getId();
                if (page.size() < pageSize) {
                    break;
                }
            }
            return enqueued;
        }

        private boolean isAfterCursor(List<RetryTask> page, Date cursorNextPlanTime, Long cursorId) {
            Date previousTime = cursorNextPlanTime;
            Long previousId = cursorId;
            for (RetryTask task : page) {
                if (task.getNextPlanTime() == null || task.getId() == null) {
                    return false;
                }
                if (previousTime != null) {
                    int timeComparison = task.getNextPlanTime().compareTo(previousTime);
                    if (timeComparison < 0
                            || (timeComparison == 0 && task.getId() <= previousId)) {
                        return false;
                    }
                }
                previousTime = task.getNextPlanTime();
                previousId = task.getId();
            }
            return true;
        }
    }

    // ========== 监控方法（测试 & 运维） ==========


    /**
     * 线程池拒绝后立即重投入队。
     *
     * <p>被拒任务的 next_plan_time 通常已过期，若原样重投，getDelay() <= 0
     * 会让 take() 立刻返回并再次提交，在线程池仍饱和时形成空转；故带
     * 一个退避间隔重排，等队列真正消化后再试。这比只释放占位依赖
     * ProducerTask 下一轮（taskFindInterval 默认 20s，且该轮可能因内存槽位
     * 不足整轮跳过）把任务捞回来快一个数量级。
     */
    private static void requeueAfterRejection(String taskKey, ScheduledTask scheduledTask) {
        long retryDelayMillis = REJECTED_REQUEUE_DELAY_MILLIS;
        try {
            delayQueue.put(new ScheduledTask(scheduledTask.getTask(), scheduledTask.owner,
                    retryDelayMillis));
        } catch (Exception requeueFailure) {
            // 重投也失败：退回原有兜底路径 —— 释放占位，交由 ProducerTask 扫描恢复。
            release(taskKey, scheduledTask.owner);
            LOGGER.warn("[SchedulerThread] requeue after rejection failed, taskId:{}, error:{}",
                    scheduledTask.getTask().getId(), requeueFailure.toString());
        }
    }

    private static void initTaskConsumerExecutor(SmartExecutorConfigure smartConfigure) {
        if (consumerExecutor != null) {
            return;
        }
        initTaskExecutor(smartConfigure);
    }

    /**
     * 手动触发一次任务，在线程池可用时异步执行。
     *
     * <p>手动补偿保留调用线程兜底：队列饱和由线程池拒绝策略执行，
     * 线程池停用时直接执行；两者都可能阻塞调用线程。此行为不同于
     * Scheduler 停机时释放占位并丢弃本次调度，避免手动补偿被静默忽略。
     *
     * <p>提交阶段若被线程池拒绝，仅释放当前 owner 的占位，
     * 未执行的任务由后续调度重新推进。
     *
     * @param retryTask          待执行的任务
     * @param retryConfiguration 重试配置
     * @param smartConfigure     执行器配置
     */
    static void invokeTaskAsync(RetryTask retryTask,
                                RetryConfiguration retryConfiguration,
                                SmartExecutorConfigure smartConfigure) {
        initTaskConsumerExecutor(smartConfigure);
        String taskKey = getUniqueKey(retryTask);
        Object owner = claimExecution(taskKey);
        if (owner == null) {
            return;
        }
        ConsumerTask consumer = new ConsumerTask(retryTask, retryConfiguration, owner);
        ThreadPoolExecutor executor = consumerExecutor;
        try {
            if (executor == null) {
                throw new RejectedExecutionException("smart retry container is stopped");
            }
            executor.execute(consumer);
        } catch (RuntimeException e) {
            release(taskKey, owner);
            throw e;
        }
    }

    /**
     * 同步执行一次任务（不循环重试）。
     * 在当前线程直接执行，仅执行一次。失败后的继续重试由 Producer/调度器异步推进。
     *
     * @param retryTask          待执行的任务
     * @param retryConfiguration 重试配置
     * @return 本次执行结果；null=未执行（被去重拦截 / getTriggerableTask 拒绝）
     */
    static TaskExecutionResult invokeTaskOnceSync(RetryTask retryTask,
                                                  RetryConfiguration retryConfiguration) {
        Object owner = claimExecution(getUniqueKey(retryTask));
        if (owner == null) {
            if (smartConfigure.shouldLogInfo()) {
                LOGGER.info("[SimpleContainer#invokeTaskOnceSync] task already executing, taskId:{}",
                        retryTask.getId());
            }
            return null;
        }
        // 仅执行一次，后续重试由 afterExecute 放入 delayQueue 异步推进
        ConsumerTask task = new ConsumerTask(retryTask, retryConfiguration, owner);
        task.run();
        return task.getResult();
    }

    /**
     * 单次执行任务消费者。
     *
     * <p>只执行一轮：DB 校验 → 反射调用 → 回调 {@link SimpleContainer#afterExecute}。
     * 执行失败且未到终态时，由 {@code afterExecute} 将任务重新放入 DelayQueue，
     * 后续重试交给 SchedulerThread/Producer 异步调度，不再在当前线程循环。
     *
     * <p>同步/异步的区别仅在调用方线程（当前线程 {@code run()} vs 提交线程池），
     * 本类不感知调用方，始终保持"单次执行"语义。
     *
     * @Author xiaoqiang
     * @Version ConsumerTask.java, v 0.1 2025年08月27日 xiaoqiang
     * @Description: 单轮任务消费者，校验后反射执行并据结果决定入队或释放
     */
    public static class ConsumerTask implements Runnable {

        private static final Logger LOGGER = LoggerFactory.getLogger(ConsumerTask.class);

        private final RetryTask retryTask;
        private final RetryConfiguration retryConfiguration;
        private final Object owner;
        private final boolean requireFreshSchedule;

        /** run() 执行完毕后的结果；未执行（被校验/去重拒绝）时为 null */
        private volatile TaskExecutionResult result;

        public ConsumerTask(RetryTask retryTask, RetryConfiguration retryConfiguration) {
            this(retryTask, retryConfiguration, null, false);
        }

        public ConsumerTask(RetryTask retryTask, RetryConfiguration retryConfiguration, Object owner) {
            this(retryTask, retryConfiguration, owner, false);
        }

        ConsumerTask(RetryTask retryTask, RetryConfiguration retryConfiguration, Object owner,
                     boolean requireFreshSchedule) {
            this.retryTask = retryTask;
            this.retryConfiguration = retryConfiguration;
            this.owner = owner;
            this.requireFreshSchedule = requireFreshSchedule;
        }

        @Override
        public void run() {
            String taskKey = getUniqueKey(retryTask);
            Object executionOwner = owner;
            if (executionOwner == null) {
                executionOwner = claimExecution(taskKey);
                if (executionOwner == null) {
                    this.result = null;
                    return;
                }
            } else {
                trackExecutionOwner(taskKey, executionOwner);
            }
            // 1. DB 校验：只放行 WAITING/FAIL + retryNum>0 + 分片归属
            if (!validateTaskInDB(retryTask, retryConfiguration, requireFreshSchedule)) {
                RetryTaskCache.unmark(taskKey, executionOwner);
                EXECUTION_OWNERS.remove(taskKey, executionOwner);
                this.result = null;
                return;
            }
            // 2. 反射调用：捕获业务返回值；异常时业务结果置 null
            Object businessResult = null;
            try {
                businessResult = new DefaultInnovation(retryTask, retryConfiguration).invoke();
            } catch (RetryTaskClaimedException e) {
                // 认领竞争失败：任务已由其他执行方接管（同 JVM 残留 delayQueue/手动触发，
                // 或跨实例的 Producer），本实例不执行业务。
                // 不调用 afterExecute，避免给胜者再制造一次冗余调度。
                LOGGER.info("[ConsumerTask#run] retry task already claimed by other executor, skip, taskId:{}",
                        retryTask.getId());
                RetryTaskCache.unmark(taskKey, executionOwner);
                EXECUTION_OWNERS.remove(taskKey, executionOwner);
                this.result = null;
                return;
            } catch (RetryTaskOwnershipLostException e) {
                LOGGER.info("[ConsumerTask#run] retry task lease lost before terminal update, skip rescheduling, taskId:{}",
                        retryTask.getId());
                RetryTaskCache.unmark(taskKey, executionOwner);
                EXECUTION_OWNERS.remove(taskKey, executionOwner);
                this.result = null;
                return;
            } catch (RetryScheduleException e) {
                LOGGER.error("[ConsumerTask#run] retry schedule is invalid, task disabled, taskId:{}",
                        retryTask.getId(), e);
                RetryTaskCache.unmark(taskKey, executionOwner);
                EXECUTION_OWNERS.remove(taskKey, executionOwner);
                this.result = new TaskExecutionResult(resolveStatus(retryTask), null);
                return;
            } catch (RetryTaskPersistenceException e) {
                LOGGER.error("[ConsumerTask#run] task outcome persistence failed, "
                        + "skip in-memory rescheduling, taskId:{}", retryTask.getId(), e);
                release(taskKey, executionOwner);
                this.result = null;
                throw e;
            } catch (Throwable e) {
                LOGGER.error("[ConsumerTask#run] consumer error, taskId:{}", retryTask.getId(), e);
                for (Throwable suppressed : e.getSuppressed()) {
                    if (suppressed instanceof RetryTaskOwnershipLostException
                            || suppressed instanceof RetryTaskPersistenceException) {
                        release(taskKey, executionOwner);
                        this.result = null;
                        if (suppressed instanceof RetryTaskPersistenceException) {
                            throw (RetryTaskPersistenceException) suppressed;
                        }
                        return;
                    }
                }
            }
            // 3. 终态→unmark；非终态→入队 delayQueue（保留占位锁）由调度器异步重试
            boolean requeued = afterExecute(retryTask, executionOwner);
            if (!requeued) {
                EXECUTION_OWNERS.remove(taskKey, executionOwner);
            }
            // 4. 记录本次结果（状态以 DefaultInnovation 写入内存 task 的 status 为准）
            this.result = new TaskExecutionResult(resolveStatus(retryTask), businessResult);
        }

        /**
         * 获取本次执行结果。仅在 run() 执行完毕后有效；未执行时返回 null。
         *
         * @return 本次执行结果（status + businessResult），未执行时为 null
         */
        public TaskExecutionResult getResult() {
            return result;
        }

        private static ExecuteResultStatus resolveStatus(RetryTask task) {
            return RetryTaskStatus.SUCCESS.getCode().equals(task.getStatus())
                    ? ExecuteResultStatus.SUCCESS
                    : ExecuteResultStatus.FAIL;
        }
    }
}
