package com.smart.retry.core;

import com.google.gson.reflect.TypeToken;
import com.smart.retry.common.annotation.RetryOnMethod;
import com.smart.retry.common.model.RetryTaskObject;
import com.smart.retry.common.serializer.SerializerObject;
import com.smart.retry.common.utils.GsonTool;
import com.smart.retry.core.cache.RetryCache;
import org.apache.commons.codec.digest.DigestUtils;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.aop.support.AopUtils;
import org.springframework.core.annotation.AnnotatedElementUtils;

import java.lang.reflect.Modifier;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

public final class RetryMethodResolver {

    private RetryMethodResolver() {
    }

    public static Method mostSpecificMethod(MethodInvocation methodInvocation) {
        Method method = methodInvocation.getMethod();
        Object target = methodInvocation.getThis();
        if (target == null) {
            return AopUtils.getMostSpecificMethod(method, method.getDeclaringClass());
        }
        return AopUtils.getMostSpecificMethod(method, AopUtils.getTargetClass(target));
    }

    public static RetryOnMethod findRetryOnMethod(Method method) {
        return AnnotatedElementUtils.findMergedAnnotation(method, RetryOnMethod.class);
    }

    public static Method invocableMethod(Method method, Object target) {
        if (target == null || method.getDeclaringClass().isInstance(target)) {
            return method;
        }
        Method invocableMethod = AopUtils.selectInvocableMethod(method, target.getClass());
        if (invocableMethod != null) {
            return invocableMethod;
        }
        return method;
    }

    public static Method serializingMethod(RetryTaskObject taskObject) {
        if (taskObject.getOriginalMethod() != null) {
            return taskObject.getOriginalMethod();
        }
        Object target = taskObject.getTargetObj();
        if (target != null && AopUtils.isJdkDynamicProxy(target)
                && !taskObject.getMethod().getDeclaringClass().isInstance(target)) {
            return AopUtils.getMostSpecificMethod(taskObject.getMethod(), AopUtils.getTargetClass(target));
        }
        return taskObject.getMethod();
    }

    public static String taskCode(Method method) {
        return taskCode(method, overloadedMethods(method.getDeclaringClass()));
    }

    public static String taskCode(Method method, Set<String> overloadedMethods) {
        String taskCode = legacyTaskCode(method);
        if (!overloadedMethods.contains(method.getName())) {
            return taskCode.length() <= 128 ? taskCode : shortTaskCode(taskCode);
        }
        StringJoiner signature = new StringJoiner(",", "(", ")");
        for (Class<?> parameterType : method.getParameterTypes()) {
            signature.add(parameterType.getTypeName());
        }
        String suffix = "#" + DigestUtils.sha256Hex(signature.toString()).substring(0, 16);
        if (taskCode.length() + suffix.length() > 128) {
            return shortTaskCode(taskCode + signature);
        }
        return taskCode + suffix;
    }

    public static String legacyTaskCode(Method method) {
        return method.getDeclaringClass().getName() + "#" + method.getName();
    }

    public static Set<String> overloadedMethods(Class<?> targetClass) {
        Map<String, Set<String>> signatures = new HashMap<>();
        Class<?> currentClass = targetClass;
        while (currentClass != null && currentClass != Object.class) {
            for (Method method : currentClass.getDeclaredMethods()) {
                addSignature(signatures, method);
            }
            currentClass = currentClass.getSuperclass();
        }
        for (Class<?> contract : targetClass.getInterfaces()) {
            for (Method method : contract.getMethods()) {
                addSignature(signatures, method);
            }
        }
        Set<String> result = new HashSet<>();
        signatures.forEach((name, methodSignatures) -> {
            if (methodSignatures.size() > 1) {
                result.add(name);
            }
        });
        return Collections.unmodifiableSet(result);
    }

    public static RetryTaskObject findLegacyTaskObject(String taskCode, String serializedParameters) {
        List<RetryTaskObject> candidates = new ArrayList<>();
        for (RetryTaskObject taskObject : RetryCache.getAll().values()) {
            if (taskCode.equals(taskObject.getLegacyTaskCode())) {
                candidates.add(taskObject);
            }
        }
        if (candidates.size() == 1) {
            return candidates.get(0);
        }
        RetryTaskObject matched = null;
        for (RetryTaskObject candidate : candidates) {
            if (!matchesParameters(candidate.getMethod(), serializedParameters)) {
                continue;
            }
            if (matched != null) {
                return null;
            }
            matched = candidate;
        }
        return matched;
    }

    private static void addSignature(Map<String, Set<String>> signatures, Method method) {
        if (!Modifier.isPublic(method.getModifiers()) || method.isBridge() || method.isSynthetic()) {
            return;
        }
        StringJoiner signature = new StringJoiner(",", "(", ")");
        for (Class<?> parameterType : method.getParameterTypes()) {
            signature.add(parameterType.getTypeName());
        }
        signatures.computeIfAbsent(method.getName(), key -> new HashSet<>()).add(signature.toString());
    }

    private static boolean matchesParameters(Method method, String serializedParameters) {
        if (method.getParameterCount() == 0) {
            return serializedParameters == null || serializedParameters.isEmpty()
                    || "[]".equals(serializedParameters);
        }
        if (serializedParameters == null || serializedParameters.isEmpty()) {
            return false;
        }
        try {
            List<SerializerObject> values = GsonTool.fromJson(serializedParameters,
                    new TypeToken<List<SerializerObject>>() {
                    }.getType());
            if (values == null || values.size() != method.getParameterCount()) {
                return false;
            }
            for (SerializerObject value : values) {
                if (value.getIndex() == null || value.getIndex() < 0
                        || value.getIndex() >= method.getParameterCount()) {
                    return false;
                }
                String expected = method.getParameters()[value.getIndex()]
                        .getParameterizedType().getTypeName();
                if (!expected.equals(value.getClassName())) {
                    return false;
                }
            }
            return true;
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private static String shortTaskCode(String value) {
        return "m" + DigestUtils.sha256Hex(value).substring(0, 32);
    }
}
