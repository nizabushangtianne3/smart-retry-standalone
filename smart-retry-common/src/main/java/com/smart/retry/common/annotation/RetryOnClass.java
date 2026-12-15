package com.smart.retry.common.annotation;

import com.smart.retry.common.IRetryCallback;
import com.smart.retry.common.notify.RetryTaskNotify;
import org.springframework.stereotype.Component;

import java.lang.annotation.*;

/**
 * @Author xiaoqiang
 * @Version RetryOnClass.java, v 0.1 2025年02月14日 09:52 xiaoqiang
 * @Description: 类级重试注解，声明任务编码、任务描述与通知实现
 */
@Target({ElementType.TYPE, ElementType.ANNOTATION_TYPE})
@Retention(RetentionPolicy.RUNTIME)
@Inherited
@Documented
@Component
public @interface RetryOnClass {

    /**
     * 任务名称
     *
     * @return
     */
    String taskCode();

    String taskDesc() default "";

    Class<? extends RetryTaskNotify>[] retryTaskNotifies() default {};

}
