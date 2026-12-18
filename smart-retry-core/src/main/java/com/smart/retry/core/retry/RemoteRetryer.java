package com.smart.retry.core.retry;

import com.smart.retry.common.RetryConfiguration;
import com.smart.retry.common.annotation.RetryOnMethod;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.exception.RetryException;
import com.smart.retry.common.identifier.Identifier;
import com.smart.retry.common.model.RetryAttemptContext;
import com.smart.retry.common.model.RetryTask;
import com.smart.retry.common.retry.IRetryer;
import com.smart.retry.common.serializer.SmartSerializer;
import com.smart.retry.common.utils.IpUtils;
import com.smart.retry.core.RetryMethodResolver;
import com.smart.retry.core.ShardingContextHolder;
import com.smart.retry.core.SimpleContainer;
import org.aopalliance.intercept.MethodInvocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.Date;

/**
 * @Author xiaoqiang
 * @Version RemoteRetryer.java, v 0.1 2025年02月14日 19:24 xiaoqiang
 * @Description: IRetryer 实现，把失败任务转为异步重试交由容器后续调度执行
 */
public class RemoteRetryer implements IRetryer {
    private static final Logger log = LoggerFactory.getLogger(RemoteRetryer.class);

    private MethodInvocation methodInvocation;


    private RetryOnMethod retryable;

    private RetryAttemptContext retryAttemptContext;

    private RetryConfiguration retryConfiguration;

    private final Method method;

    public RemoteRetryer(RetryConfiguration retryConfiguration,MethodInvocation methodInvocation,
                         RetryOnMethod retryable,
                         RetryAttemptContext retryAttemptContext) {
        this.retryConfiguration = retryConfiguration;
        this.methodInvocation = methodInvocation;
        this.retryable = retryable;
        this.retryAttemptContext = retryAttemptContext;
        this.method = RetryMethodResolver.mostSpecificMethod(methodInvocation);
    }

    //借助guava的开源组件进行重试
    @Override
    public Object retry() throws Throwable{
        registerRemoteRetyTask();
        if (retryAttemptContext.getThrowable() != null) {
            throw retryAttemptContext.getThrowable();
        }
        return retryAttemptContext.getResult();
    }


    /**
     * 远程重试，注册到服务中心
     *
     * @return
     */
    private void registerRemoteRetyTask() {
        validateRetryAnnotation();
        RetryTask retryTask = new RetryTask();
        retryTask.setRetryNum(retryable.maxAttempt());
        retryTask.setDelaySecond(retryable.firstDelaySecond());
        retryTask.setOriginRetryNum(retryable.maxAttempt());
        retryTask.setCreator(IpUtils.getIp());
        retryTask.setStatus(RetryTaskStatus.WAITING.getCode());
        String taskCode = RetryMethodResolver.taskCode(method);
        retryTask.setTaskCode(taskCode);
        // getArgs() 每次都会完整序列化一遍 method 参数（逐个 toJsonStringIgnoreNull
        // 再整体序列化），两次调用结果必然相同。提取成局部变量省掉一次全量序列化。
        String serializedArgs = getArgs();
        retryTask.setParameters(serializedArgs);
        retryTask.setUniqueKey(getUniqueKey(taskCode, serializedArgs));
        retryTask.setShardingKey(ShardingContextHolder.getRandomShardingIndex());
        retryTask.setNextPlanTimeStrategy(retryable.nextPlanTimeStragy().getCode());
        retryTask.setIntervalSecond(retryable.intervalSecond());

        try {
            long delayMillis = Math.multiplyExact(retryable.firstDelaySecond(), 1000L);
            retryTask.setNextPlanTime(new Date(System.currentTimeMillis() + delayMillis));
        } catch (ArithmeticException exception) {
            throw new RetryException("retry first delay exceeds supported time range", exception);
        }

       long taskId = retryConfiguration.getRetryTaskAcess().saveRetryTask(retryTask);
       if (taskId <= 0) {
           throw new RetryException("retry task was not persisted, invalid taskId: " + taskId);
       }
       retryTask.setId(taskId);

       if (SimpleContainer.canSchedulePersistedTask(retryTask)) {
           SimpleContainer.enqueueAfterCommit(retryTask);
       }

    }

    private void validateRetryAnnotation() {
        if (retryable.maxAttempt() <= 0) {
            throw new RetryException("retry maxAttempt must be greater than 0");
        }
        if (retryable.firstDelaySecond() <= 0) {
            throw new RetryException("retry firstDelaySecond must be greater than 0");
        }
        if (retryable.intervalSecond() <= 0) {
            throw new RetryException("retry intervalSecond must be greater than 0");
        }
    }

    /**
     * 序列化重试任务的参数
     *
     * @return
     */
    private String getArgs() {
        Object []args = methodInvocation.getArguments();
        SmartSerializer serializer = retryConfiguration.getSmartSerializer();

        return serializer.serializer(method, args);

    }


    /**
     * 获取uniqueKey
     *
     * @param taskCode
     * @param argsStr
     * @return
     */
    private String getUniqueKey( String taskCode, String argsStr) {

        Identifier identifier = retryConfiguration.getIdentifier();
        return identifier.identify(taskCode, argsStr);

    }
}
