package com.smart.retry.core.innovation;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.RetryLinstener;
import com.smart.retry.common.constant.ExecuteResultStatus;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.constant.RetryTaskTypeEnum;
import com.smart.retry.common.exception.RetryException;
import com.smart.retry.common.exception.RetryTaskClaimedException;
import com.smart.retry.common.exception.RetryTaskOwnershipLostException;
import com.smart.retry.common.exception.RetryScheduleException;
import com.smart.retry.common.exception.RetryTaskPersistenceException;
import com.smart.retry.common.innovation.SmartInnovation;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.model.RetryTaskObject;
import com.smart.retry.common.notify.NotifyContext;
import com.smart.retry.common.notify.RetryTaskNotify;
import com.smart.retry.common.utils.ExceptionUtils;
import com.smart.retry.common.utils.GsonTool;
import com.smart.retry.common.utils.IpUtils;
import com.smart.retry.core.cache.RetryCache;
import com.smart.retry.core.nextPlanTimeStrategy.*;
import com.smart.retry.core.RetryMethodResolver;
import org.apache.commons.lang3.ArrayUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.support.AopUtils;

import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.Date;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * @Author xiaoqiang
 * @Version DefaultInnovation.java, v 0.1 2025年02月18日 13:41 xiaoqiang
 * @Description: 单次任务执行体，认领任务、反射调用业务、落终态并通知
 */
public class DefaultInnovation implements SmartInnovation {

    private static final Logger LOGGER = LoggerFactory.getLogger(DefaultInnovation.class);

    private static final int EXECUTOR_MAX_LENGTH = 64;

    /**
     * 探测不到本机 IP 时使用的占位符。
     *
     * <p>{@code IpUtils.getIp()} 在容器、CI 或纯 IPv6 环境可能返回 null
     * （hostname 解析为回环、无可用 IPv4 网卡）。lease executor 仍然要可写库、
     * 可比较，所以这里给一个确定值而不是让 null 一路传到 substring/length。
     */
    private static final String UNRESOLVED_IP = "unknown-ip";

    private final String leaseExecutor = createLeaseExecutor();

    private RetryTask retryTask;

    private RetryConfiguration retryConfiguration;


    private static final Map<Class<? extends RetryTaskNotify>, RetryTaskNotify> retryTaskNotifyMap = new ConcurrentHashMap<>();

    public DefaultInnovation(RetryTask retryTask, RetryConfiguration retryConfiguration) {
        this.retryTask = retryTask;
        this.retryConfiguration = retryConfiguration;
    }


    /**
     * 原子认领任务（乐观锁 CAS）。
     *
     * <p>仅当任务在 DB 中仍为 WAITING(0)/FAIL(3)、{@code retry_num >= 1}
     * 且剩余次数与内存副本一致
     * （且调用方传入的 sharding_key 与任务本身一致）时，
     * 原子地置为 RUNNING(1)、{@code retry_num - 1}，并写入 executor 与 next_plan_time。
     * executor 是每次认领生成的唯一租约令牌，避免同 IP 实例在接管后通过旧租约的 CAS 守卫。
     * 并发（同 JVM delayQueue 残留 + 手动触发，或多实例 Producer）下只有一个调用方受影响行数为 1，
     * 其余认领失败并抛出 {@link RetryTaskClaimedException}，从而保证同一时刻只有一个有效认领。
     * 但超时复活或故障接管无法取消已进入业务代码的旧调用，因此整体仍是至少一次执行语义，
     * 业务副作用必须自行保证幂等。
     *
     * <p>认领成功后同步内存状态，保证内存对象与 DB 一致（finally 写入的也是扣减后的值，幂等）。
     * 认领失败抛出异常且在任何内存变更之前，无副作用。
     */
    private void beforeProcessTask(RetryTask retryTask) {
        int claimed = retryConfiguration.getRetryTaskAcess().claimRetryTask(
                retryTask.getId(),
                leaseExecutor,
                retryTask.getNextPlanTime(),
                retryTask.getShardingKey(),
                retryTask.getRetryNum());
        if (claimed != 1) {
            throw new RetryTaskClaimedException(retryTask.getId());
        }
        retryTask.setStatus(RetryTaskStatus.RUNNING.getCode());

        Integer retryNum = retryTask.getRetryNum();
        if (retryNum >= 1) {
            retryTask.setRetryNum(retryNum - 1);
        }
        retryTask.setExecutor(leaseExecutor);
    }

    @Override
    public Object invoke() throws Throwable {

        processNextExecuteTime(retryTask);

        String taskCode = retryTask.getTaskCode();
        RetryTaskObject taskObject = RetryCache.get(taskCode);
        if (taskObject == null) {
            taskObject = RetryMethodResolver.findLegacyTaskObject(taskCode, retryTask.getParameters());
        }
        if (taskObject == null) {
            LOGGER.error("[DefaultInnovation#invoke]taskObject is null, taskCode:{}", taskCode);
            processNullTaskObject();
            return null;
        }
        // 原子认领任务（CAS）：认领移出 try/finally。
        // 认领失败抛 RetryTaskClaimedException 直接向外传播，绝不进入 finally，
        // 避免败者把胜者的 RUNNING 覆盖成 FAIL，避免旧执行方干扰当前租约状态。
        beforeProcessTask(retryTask);

        Method method = taskObject.getMethod();

        Throwable throwable = null;


        ExecuteResultStatus executeResultStatus = ExecuteResultStatus.SUCCESS;
        NotifyContext notifyContext = new NotifyContext();
        notifyContext.setRetryTask(retryTask);
        try {
            Object result = doInvoke(taskObject, retryTask, method);
            RetryTaskTypeEnum retryTaskTypeEnum = taskObject.getRetryType();

            if (result == null) {
                executeResultStatus = ExecuteResultStatus.SUCCESS;
            }
            if (result != null && !(result instanceof ExecuteResultStatus)) {
                executeResultStatus = ExecuteResultStatus.SUCCESS;
            }
            if (result != null && (result instanceof ExecuteResultStatus)) {
                executeResultStatus = (ExecuteResultStatus) result;
            }
            notifyContext.setResult(result);
            return result;
        } catch (Throwable ex) {
            throwable = ex;
            LOGGER.error("[DefaultInnovation#invoke]taskCode:{} invoke error", taskCode, ex);
            executeResultStatus = ExecuteResultStatus.FAIL;
            notifyContext.setThrowable(ex);
            throw ex;
        } finally {
            String exceptionMsg = ExceptionUtils.createConciseStackTraceMessage(throwable);
            if (exceptionMsg != null) {
                retryTask.setAttribute(exceptionMsg);
            }
            //更新任务状态为执行完成
            if (executeResultStatus == ExecuteResultStatus.SUCCESS) {
                retryTask.setStatus(RetryTaskStatus.SUCCESS.getCode());
            }
            if (executeResultStatus == ExecuteResultStatus.FAIL) {
                retryTask.setStatus(RetryTaskStatus.FAIL.getCode());
            }
            // 条件化写入终态（乐观锁 CAS 守卫）：仅当仍由本执行方持有租约（executor 匹配）
            // 且 retry_num 无漂移（== 认领后扣减值）时生效，防止 stale 副本覆盖
            // DeadLetterTask 复活后的状态（retry_num 已 +1）或新租约持有者写入的 RUNNING。
            // 写入失败说明任务已被复活/转交他人，不触发通知，避免重复或错误通知。
            int terminal;
            try {
                terminal = retryConfiguration.getRetryTaskAcess().markRetryTaskTerminal(
                        retryTask.getId(),
                        retryTask.getStatus(),
                        leaseExecutor,
                        retryTask.getRetryNum(),
                        retryTask.getNextPlanTime(),
                        retryTask.getAttribute());
            } catch (RuntimeException persistenceFailure) {
                RetryTaskPersistenceException failure = new RetryTaskPersistenceException(
                        retryTask.getId(), "markRetryTaskTerminal", persistenceFailure);
                if (throwable != null) {
                    failure.addSuppressed(throwable);
                }
                throw failure;
            }
            if (terminal == 1) {
                // 仅当终态写入成功（仍持有租约）时触发通知，避免重复或错误通知。
                // 注意：不得在 finally 中 return（invoke 返回 Object，finally 的 return 会覆盖 try 返回值）。
                notify(taskObject, taskCode, notifyContext, executeResultStatus, throwable);
            } else {
                LOGGER.warn("[DefaultInnovation#invoke] markTerminal skipped, task may be "
                        + "revived or claimed by another executor, taskId:{}, status:{}",
                        retryTask.getId(), retryTask.getStatus());
                RetryTaskOwnershipLostException ownershipLost = new RetryTaskOwnershipLostException(retryTask.getId());
                if (throwable != null) {
                    throwable.addSuppressed(ownershipLost);
                } else {
                    throw ownershipLost;
                }
            }
        }
    }

    private void processNullTaskObject() {
        beforeProcessTask(retryTask);
        String attribute = "taskObject is null";
        retryTask.setAttribute(attribute);
        retryTask.setStatus(RetryTaskStatus.FAIL.getCode());
        int updated;
        try {
            updated = retryConfiguration.getRetryTaskAcess().markRetryTaskTerminal(
                    retryTask.getId(),
                    retryTask.getStatus(),
                    leaseExecutor,
                    retryTask.getRetryNum(),
                    retryTask.getNextPlanTime(),
                    attribute);
        } catch (RuntimeException persistenceFailure) {
            throw new RetryTaskPersistenceException(retryTask.getId(), "markRetryTaskTerminal", persistenceFailure);
        }
        if (updated != 1) {
            LOGGER.warn("[DefaultInnovation#processNullTaskObject] mark fail skipped, "
                    + "task may be claimed/revived, taskId:{}", retryTask.getId());
            throw new RetryTaskOwnershipLostException(retryTask.getId());
        }
    }


    static String createLeaseExecutor() {
        String leaseId = UUID.randomUUID().toString();
        String ip = IpUtils.getIp();
        if (ip == null) {
            ip = UNRESOLVED_IP;
        }
        int ipMaxLength = EXECUTOR_MAX_LENGTH - leaseId.length() - 1;
        return ip.substring(0, Math.min(ip.length(), ipMaxLength)) + "@" + leaseId;
    }


    private void processNextExecuteTime(RetryTask retryTask) {
        try {
            Date nextPlanTime = NextPlanTimeStrategyManager.nextTime(retryTask);
            retryTask.setNextPlanTime(nextPlanTime);
        } catch (RetryException exception) {
            disableInvalidSchedule(retryTask, exception);
        }
    }

    private void disableInvalidSchedule(RetryTask retryTask, RetryException exception) {
        Integer retryNum = retryTask.getRetryNum();
        int currentRetryNum = retryNum == null ? 0 : retryNum;
        String attribute = "invalid retry schedule: " + exception.getMessage();
        int disabled;
        try {
            disabled = retryConfiguration.getRetryTaskAcess()
                    .disableInvalidRetryTask(retryTask.getId(), currentRetryNum, attribute);
        } catch (RuntimeException disableException) {
            exception.addSuppressed(disableException);
            throw exception;
        }
        if (disabled != 1) {
            throw new RetryTaskOwnershipLostException(retryTask.getId());
        }
        retryTask.setStatus(RetryTaskStatus.FAIL.getCode());
        retryTask.setRetryNum(0);
        retryTask.setAttribute(attribute);
        throw new RetryScheduleException(attribute, exception);
    }

    private Object doInvoke(RetryTaskObject taskObject, RetryTask retryTask, Method method) throws Throwable {
        RetryTaskTypeEnum retryTaskTypeEnum = taskObject.getRetryType();

        if (retryTaskTypeEnum == RetryTaskTypeEnum.CLASS) {
            Object parameterValue = null;
            if (retryTask.getParameters() == null) {
                parameterValue = null;
            }
            Type type = getRealType(taskObject);

            parameterValue = GsonTool.fromJson(retryTask.getParameters(), type);
            Object[] args = new Object[1];
            args[0] = parameterValue;

            return invokeRetryLinstener(taskObject, args[0]);
        }
        if (retryTaskTypeEnum == RetryTaskTypeEnum.METHOD) {
            Method sourceMethod = RetryMethodResolver.serializingMethod(taskObject);
            Object[] args = retryConfiguration.getSmartSerializer().deSerializer(sourceMethod,
                    retryTask.getParameters());
            Method invocableMethod = RetryMethodResolver.invocableMethod(method, taskObject.getTargetObj());
            return AopUtils.invokeJoinpointUsingReflection(taskObject.getTargetObj(), invocableMethod, args);
        }
        throw new RetryException("retryTaskTypeEnum is not support");
    }

    private ExecuteResultStatus invokeRetryLinstener(RetryTaskObject taskObject, Object args) throws Throwable {

        RetryLinstener retryLinstener = (RetryLinstener) taskObject.getTargetObj();
        try {

            retryLinstener.beforeConsume(args);
        } catch (Exception ex) {
            LOGGER.error("retry-task listener beforeConsume {}", ex.getMessage(), ex);
        }

        ExecuteResultStatus consumeStatus = null;
        try {
            consumeStatus = retryLinstener.consume(args);
            return consumeStatus;
        } finally {
            try {
                retryLinstener.afterConsume(consumeStatus, args);
            }catch (Exception ex){
                LOGGER.error("retry-task listener afterConsume {}", ex.getMessage(), ex);
            }
        }

    }

    /**
     * 获取真实的参数类型
     * @param taskObject
     * @return
     */

    private Type getRealType(RetryTaskObject taskObject) {
        Object targetObj = taskObject.getTargetObj();
        Class<?> clazz = targetObj.getClass();
        //判断对象是否是代理对象
        if (AopUtils.isAopProxy(targetObj)) {
            clazz = AopUtils.getTargetClass(targetObj);
        }
        Type targetType = RetryListenerTypeResolver.resolve(clazz);
        if (targetType == Object.class) {
            LOGGER.warn("[getRealType] Failed to resolve generic type for: {}", clazz.getName());
        } else {
            LOGGER.debug("[getRealType] Resolved generic type: {}", targetType.getTypeName());
        }
        return targetType;
    }
    /*private  Type getRealType(RetryTaskObject taskObject) {
        Type superClass = taskObject.getTargetObj().getClass().getGenericSuperclass();
        ParameterizedType parameterizedType = (ParameterizedType) superClass;
        Type[] actualTypeArguments = parameterizedType.getActualTypeArguments();
        Type type = TypeToken.get(actualTypeArguments[0]).getType();
        return type;
    }*/

    private void notify(RetryTaskObject taskObject, String taskCode, NotifyContext notifyContext, ExecuteResultStatus executeResultStatus, Throwable throwable) {
        if (taskObject == null) {
            return;
        }
        Class<? extends RetryTaskNotify>[] clazzs = taskObject.getRetryTaskNotify();
        if (ArrayUtils.isEmpty(clazzs)) {
            return;
        }
        notifyContext.setExecutionStatus(executeResultStatus);
        notifyContext.setThrowable(throwable);
        //1.m每次执行结束
        Arrays.stream(clazzs).forEach(clazz -> {
            RetryTaskNotify notify = retryTaskNotifyMap.get(clazz);
            if (notify == null) {
                notify = generateNotify(taskCode, clazz);
                if (notify == null) {
                    return;
                }
            }
            try {
                notify.oneTimeNotify(notifyContext);
            } catch (Throwable ex) {
                LOGGER.warn("[DefaultInnovation#notify] oneTimeNotify invoke error,taskCode:{} ", taskCode, ex);
            }
            if (retryTask.getRetryNum() == 0) {
                try {
                    notify.allRetryTaskFinishNotify(notifyContext);
                } catch (Throwable ex) {
                    LOGGER.warn("[DefaultInnovation#notify]taskCode:{} finishTaskNotify invoke error,taskCode:{} ", taskCode, ex);
                }
            }
        });
    }

    private static RetryTaskNotify generateNotify(String taskCode, Class<? extends RetryTaskNotify> clazz) {
        RetryTaskNotify notify = null;
        try {
            notify = clazz.newInstance();
        } catch (Exception e) {
            LOGGER.warn("[DefaultInnovation#notify] notify instance error,taskCode:{} ", taskCode, e);
            return notify;
        }
        retryTaskNotifyMap.put(clazz, notify);
        return notify;
    }

}


