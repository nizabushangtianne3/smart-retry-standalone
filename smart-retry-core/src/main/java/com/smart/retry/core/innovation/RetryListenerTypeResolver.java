package com.smart.retry.core.innovation;

import com.google.gson.reflect.TypeToken;
import com.smart.retry.common.RetryLinstener;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * @Author Codex
 * @Version RetryListenerTypeResolver.java, v 0.1 2026年12月13日 Codex
 * @Description: 解析监听器完整继承层级中的消费参数类型
 */
final class RetryListenerTypeResolver {

    private static final Map<Class<?>, Type> RESOLVED_TYPES = new ConcurrentHashMap<>();

    private RetryListenerTypeResolver() {
    }

    static Type resolve(Class<?> listenerClass) {
        return RESOLVED_TYPES.computeIfAbsent(listenerClass, key -> {
            Type resolved = resolveHierarchy(key, Collections.emptyMap());
            return resolved == null ? Object.class : resolved;
        });
    }

    private static Type resolveHierarchy(Type hierarchyType, Map<TypeVariable<?>, Type> parentBindings) {
        if (hierarchyType instanceof Class<?>) {
            return resolveHierarchy((Class<?>) hierarchyType, parentBindings);
        }
        if (!(hierarchyType instanceof ParameterizedType)) {
            return null;
        }
        ParameterizedType parameterizedType = (ParameterizedType) hierarchyType;
        Class<?> rawClass = (Class<?>) parameterizedType.getRawType();
        TypeVariable<?>[] variables = rawClass.getTypeParameters();
        Type[] arguments = parameterizedType.getActualTypeArguments();
        Map<TypeVariable<?>, Type> bindings = new HashMap<>(parentBindings);
        for (int index = 0; index < variables.length; index++) {
            bindings.put(variables[index], substitute(arguments[index], parentBindings));
        }
        if (rawClass == RetryLinstener.class) {
            return substitute(bindings.get(variables[0]), bindings);
        }
        return resolveHierarchy(rawClass, bindings);
    }

    private static Type resolveHierarchy(Class<?> currentClass, Map<TypeVariable<?>, Type> bindings) {
        for (Type genericInterface : currentClass.getGenericInterfaces()) {
            Type resolved = resolveHierarchy(genericInterface, bindings);
            if (resolved != null) {
                return resolved;
            }
        }
        Type genericSuperclass = currentClass.getGenericSuperclass();
        return genericSuperclass == null ? null : resolveHierarchy(genericSuperclass, bindings);
    }

    private static Type substitute(Type type, Map<TypeVariable<?>, Type> bindings) {
        if (type instanceof TypeVariable<?>) {
            Type replacement = bindings.get(type);
            if (replacement == null || replacement.equals(type)) {
                return Object.class;
            }
            return substitute(replacement, bindings);
        }
        if (type instanceof ParameterizedType) {
            ParameterizedType parameterizedType = (ParameterizedType) type;
            Type[] arguments = parameterizedType.getActualTypeArguments();
            Type[] resolvedArguments = new Type[arguments.length];
            for (int index = 0; index < arguments.length; index++) {
                resolvedArguments[index] = substitute(arguments[index], bindings);
            }
            return TypeToken.getParameterized((Class<?>) parameterizedType.getRawType(), resolvedArguments).getType();
        }
        if (type instanceof GenericArrayType) {
            Type componentType = substitute(((GenericArrayType) type).getGenericComponentType(), bindings);
            return TypeToken.getArray(componentType).getType();
        }
        return type;
    }
}
