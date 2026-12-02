package com.spark.monitor.util;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Spark SQL 事件反射解析器。
 *
 * <p>SQL 事件类（{@code SparkListenerSQLExecutionStart/End}、
 * {@code SparkListenerDriverAccumUpdates}）位于 spark-sql 模块，而本组件只 provided
 * 依赖 spark-core。为了在纯 RDD 作业（无 spark-sql jar）环境也能加载，这里通过反射
 * 按类名识别并读取字段：classpath 上有 spark-sql 时自动生效，没有则静默跳过。</p>
 */
public final class SqlEventParser {

    /**
     * 反射 Method 缓存，避免长流作业高频 SQL 事件反复 getMethod
     */
    private static final ConcurrentHashMap<String, Method> METHOD_CACHE =
            new ConcurrentHashMap<>();

    private static Method cachedMethod(Object target, String name) {
        String key = target.getClass().getName() + "#" + name;
        Method m = METHOD_CACHE.get(key);
        if (m == null) {
            try {
                m = target.getClass().getMethod(name);
                METHOD_CACHE.putIfAbsent(key, m);
            } catch (NoSuchMethodException e) {
                return null;
            }
        }
        return m;
    }

    private SqlEventParser() {
    }

    /**
     * 返回事件类型标识；非 SQL 事件返回 null
     */
    public static String sqlEventType(Object event) {
        if (event == null) {
            return null;
        }
        String name = event.getClass().getSimpleName();
        if ("SparkListenerSQLExecutionStart".equals(name)) {
            return "sql_execution_start";
        }
        if ("SparkListenerSQLExecutionEnd".equals(name)) {
            return "sql_execution_end";
        }
        return null;
    }

    /**
     * 反射提取 SQL 事件字段为可序列化的 Map；任何异常返回空 Map，绝不影响主流程
     */
    public static Map<String, Object> parse(Object event) {
        Map<String, Object> d = new HashMap<>(8);
        try {
            String name = event.getClass().getSimpleName();
            if ("SparkListenerSQLExecutionStart".equals(name)) {
                d.put("executionId", invokeLong(event, "executionId"));
                d.put("description", invokeStr(event, "description"));
                d.put("physicalPlanDescription",
                        abbreviate(invokeStr(event, "physicalPlanDescription"), 4000));
                d.put("startTime", invokeLong(event, "time"));
            } else if ("SparkListenerSQLExecutionEnd".equals(name)) {
                d.put("executionId", invokeLong(event, "executionId"));
                d.put("endTime", invokeLong(event, "time"));
            }
        } catch (Throwable t) {
            d.put("parseError", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        return d;
    }

    private static Long invokeLong(Object target, String method) {
        try {
            Method m = cachedMethod(target, method);
            if (m == null) return null;
            Object v = m.invoke(target);
            return v == null ? null : ((Number) v).longValue();
        } catch (Exception e) {
            return null;
        }
    }

    private static String invokeStr(Object target, String method) {
        try {
            Method m = cachedMethod(target, method);
            if (m == null) return null;
            Object v = m.invoke(target);
            return v == null ? null : v.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max) + "...[truncated]";
    }
}
