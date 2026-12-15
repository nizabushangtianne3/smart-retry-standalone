package com.smart.retry.core.scanner;

import com.smart.retry.common.annotation.RetryOnMethod;
import com.smart.retry.common.constant.RetryTaskTypeEnum;
import com.smart.retry.common.model.RetryTaskObject;
import com.smart.retry.common.scanner.RetryScanner;
import com.smart.retry.core.RetryMethodResolver;
import com.smart.retry.core.cache.RetryCache;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.ApplicationContext;
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotationUtils;

import java.lang.reflect.Method;
import java.util.Map;

/**
 * @Author xiaoqiang
 * @Version MethodScanner.java, v 0.1 2025年02月14日 09:49 xiaoqiang
 * @Description: 扫描类中带重试注解的方法，解析出方法级重试配置
 */
public class RetryMethodScanner implements RetryScanner {

    @Override
    public void scan(ApplicationContext applicationContext) {
        String[] allBeanNames = applicationContext.getBeanDefinitionNames();
        for (String beanName : allBeanNames) {
            Object bean = applicationContext.getBean(beanName);

            //1、查找标有注解@see RetryableOnMethod 的方法
            resolveMethodAnnotation(bean);
        }

    }



    private void resolveMethodAnnotation(Object bean) {
        Class<?> targetClass = AopUtils.getTargetClass(bean);
        Map<Method, RetryOnMethod> methodTMap = MethodIntrospector.selectMethods(targetClass,
                new MethodIntrospector.MetadataLookup<RetryOnMethod>() {
                    @Override
                    public RetryOnMethod inspect(Method method) {
                        return AnnotationUtils.findAnnotation(method, RetryOnMethod.class);
                    }
                });
        if (methodTMap == null || methodTMap.isEmpty()) {
            return;
        }


        methodTMap.forEach((method, retryOnMethod) -> {
            String taskCode = RetryMethodResolver.taskCode(method,
                    RetryMethodResolver.overloadedMethods(targetClass));
            RetryTaskObject retryTaskObject =
                    RetryTaskObject.of().withRetryCallback(retryOnMethod.retryCallback())
                            .withTaskCode(taskCode)
                            .withLegacyTaskCode(RetryMethodResolver.legacyTaskCode(method))
                            .withMethod(method)
                            .withOriginalMethod(method)
                            .withExcludes(retryOnMethod.exclude())
                            .withBeanObj(bean)
                            .withRetryTaskNotify(retryOnMethod.retryTaskNotifies())
                            .withParams(method.getParameters())
                            .withRetryType(RetryTaskTypeEnum.METHOD);
            RetryCache.put(taskCode, retryTaskObject);
        });
    }

}
