package com.smart.retry.core;

import java.util.HashMap;
import java.util.Map;

/**
 * 任务实例内存去重缓存。
 *
 * <p>key = 数据库任务 ID。调度路径为每次占位附加所有权令牌，释放时校验身份，
 * 避免旧调度项或旧执行方误删新占位。所有方法使用同一把锁，保证内存上限校验与
 * 去重标记原子完成。
 *
 * @Author xiaoqiang
 * @Version RetryTaskCache.java, v 0.2 2025年06月26日 xiaoqiang
 */
public class RetryTaskCache {

    /** 正在处理中的任务实例集合，key = 数据库任务 ID */
    private static final Map<String, Placeholder> IN_MEMORY_TASKS = new HashMap<>();

    /**
     * 尝试将任务标记为"内存中"（首次入队/去重）。
     * @param taskKey 数据库任务 ID
     * @return true=标记成功（任务不存在），false=已在内存中
     */
    public synchronized static boolean tryMark(String taskKey) {
        if (IN_MEMORY_TASKS.containsKey(taskKey)) {
            return false;
        }
        return markIfAbsent(taskKey, new Placeholder(new Object()));
    }

    /**
     * 仅当内存任务数未达上限时，尝试将任务标记为"内存中"。
     *
     * <p>size 检查与 add 在同一把锁内原子完成，可保证并发下内存任务数不超过 max，
     * 避免"先查 size 再 add"的 check-then-act 竞态导致超限。
     *
     * @param taskKey 数据库任务 ID
     * @param max     内存任务数上限
     * @return true=标记成功（任务不存在且未达上限），false=已在内存中或已达上限
     */
    public synchronized static boolean tryMarkIfBelowLimit(String taskKey, int max) {
        if (IN_MEMORY_TASKS.size() >= max) {
            return false;
        }
        if (IN_MEMORY_TASKS.containsKey(taskKey)) {
            return false;
        }
        return markIfAbsent(taskKey, new Placeholder(new Object()));
    }

    static boolean trySchedule(String taskKey, Object owner, int max) {
        return tryMarkIfBelowLimit(taskKey, owner, max);
    }

    private synchronized static boolean tryMarkIfBelowLimit(String taskKey, Object owner, int max) {
        if (IN_MEMORY_TASKS.size() >= max) {
            return false;
        }
        return markIfAbsent(taskKey, new Placeholder(owner));
    }

    private static boolean markIfAbsent(String taskKey, Placeholder placeholder) {
        if (IN_MEMORY_TASKS.containsKey(taskKey)) {
            return false;
        }
        IN_MEMORY_TASKS.put(taskKey, placeholder);
        return true;
    }

    static synchronized Object claimExecution(String taskKey) {
        Placeholder current = IN_MEMORY_TASKS.get(taskKey);
        if (current != null && current.executing) {
            return null;
        }
        Object owner = new Object();
        Placeholder execution = new Placeholder(owner);
        execution.executing = true;
        IN_MEMORY_TASKS.put(taskKey, execution);
        return owner;
    }

    static synchronized boolean isOwner(String taskKey, Object owner) {
        Placeholder current = IN_MEMORY_TASKS.get(taskKey);
        return current != null && current.owner == owner;
    }

    static synchronized boolean markQueued(String taskKey, Object owner) {
        Placeholder current = IN_MEMORY_TASKS.get(taskKey);
        if (current == null || current.owner != owner) {
            return false;
        }
        current.executing = false;
        return true;
    }

    /**
     * 移除任务的"内存中"标记。
     */
    public synchronized   static void unmark(String taskKey) {
        IN_MEMORY_TASKS.remove(taskKey);
    }

    static synchronized void unmark(String taskKey, Object owner) {
        Placeholder current = IN_MEMORY_TASKS.get(taskKey);
        if (current != null && current.owner == owner) {
            IN_MEMORY_TASKS.remove(taskKey);
        }
    }

    /**
     * 当前内存中的任务实例总数。
     */
    public synchronized static int size() {
        return IN_MEMORY_TASKS.size();
    }

    /**
     * 清空内存任务占位，供容器停止时释放调度队列对应的任务。
     */
    public synchronized static void clear() {
        IN_MEMORY_TASKS.clear();
    }

    private static final class Placeholder {
        private final Object owner;
        private boolean executing;

        private Placeholder(Object owner) {
            this.owner = owner;
        }
    }

}
