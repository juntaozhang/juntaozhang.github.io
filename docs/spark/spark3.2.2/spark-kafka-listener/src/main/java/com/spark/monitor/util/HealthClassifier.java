package com.spark.monitor.util;

import java.util.Map;

/**
 * listener 健康状态分类的纯函数（P8 提纯：可被单测直接调用，不再由测试复刻逻辑）。
 *
 * <p>只依赖传入的 health 快照与少量标志位，不持有可变状态，线程安全。</p>
 *
 * <p>五态语义：</p>
 * <ul>
 *   <li>DISABLED        ：初始化最终失败，监控整体没起来；</li>
 *   <li>INIT_INCOMPLETE ：初始化尝试过但从未成功（重试未耗尽作业即结束）；</li>
 *   <li>DEGRADED        ：发生真实数据丢失/通道不可用（含 eventsLost，P2/N1 修复）；</li>
 *   <li>RECOVERED       ：出现过发送失败但已恢复、无数据丢失（瞬时抖动）；</li>
 *   <li>HEALTHY         ：全程无任何故障。</li>
 * </ul>
 */
public final class HealthClassifier {

    public static final String DISABLED = "DISABLED";
    public static final String INIT_INCOMPLETE = "INIT_INCOMPLETE";
    public static final String DEGRADED = "DEGRADED";
    public static final String RECOVERED = "RECOVERED";
    public static final String HEALTHY = "HEALTHY";

    public static final String CAT_INIT_FAILED = "INIT_FAILED";
    public static final String CAT_INIT_INCOMPLETE = "INIT_INCOMPLETE";
    public static final String CAT_EVENTS_LOST = "EVENTS_LOST";
    public static final String CAT_SEND_FAILED = "SEND_FAILED";
    public static final String CAT_QUEUE_FULL = "QUEUE_FULL";
    public static final String CAT_TRANSIENT_RECOVERED = "TRANSIENT_RECOVERED";
    public static final String CAT_NONE = "NONE";

    private HealthClassifier() {
    }

    private static long lng(Map<String, Object> m, String key) {
        Object v = m == null ? null : m.get(key);
        return v instanceof Number ? ((Number) v).longValue() : 0L;
    }

    /**
     * @param h              health 快照
     * @param disabled       是否初始化最终失败被禁用
     * @param initAttempted  是否尝试过初始化（initAttempts>0）
     * @param initSucceeded 是否曾初始化成功
     * @param drained        关闭时是否正常排空队列
     */
    public static String status(Map<String, Object> h, boolean disabled,
                                boolean initAttempted, boolean initSucceeded, boolean drained) {
        if (disabled) {
            return DISABLED;
        }
        if (initAttempted && !initSucceeded) {
            return INIT_INCOMPLETE;
        }
        // P2/N1: eventsLost 是"事件永久丢失"，必须计入 dataLoss
        boolean dataLoss = lng(h, "eventsDropped") > 0
                || lng(h, "eventsAbandonedOnShutdown") > 0
                || lng(h, "eventsLost") > 0
                || !drained;
        if (dataLoss) {
            return DEGRADED;
        }
        if (lng(h, "eventsSendFailed") > 0 || lng(h, "monitorErrorCount") > 0) {
            return RECOVERED;
        }
        return HEALTHY;
    }

    public static String failureCategory(Map<String, Object> h, boolean disabled,
                                         boolean initAttempted, boolean initSucceeded,
                                         boolean drained) {
        if (disabled) {
            return CAT_INIT_FAILED;
        }
        if (initAttempted && !initSucceeded) {
            return CAT_INIT_INCOMPLETE;
        }
        if (lng(h, "eventsLost") > 0) {
            return CAT_EVENTS_LOST;
        }
        if (!drained || lng(h, "eventsAbandonedOnShutdown") > 0) {
            return CAT_SEND_FAILED;
        }
        if (lng(h, "eventsDropped") > 0) {
            return CAT_QUEUE_FULL;
        }
        if (lng(h, "eventsSendFailed") > 0 || lng(h, "monitorErrorCount") > 0) {
            return CAT_TRANSIENT_RECOVERED;
        }
        return CAT_NONE;
    }

    /**
     * 是否发生过真实监控数据丢失（对齐 sidecar monitoringDataLoss 语义）：
     * 仅 DEGRADED 算数据丢失；DISABLED/INIT_INCOMPLETE 是"监控不可用"，由
     * monitoringUnavailable 单列，不混入 dataLoss。
     */
    public static boolean dataLoss(Map<String, Object> h, boolean disabled,
                                   boolean initAttempted, boolean initSucceeded,
                                   boolean drained) {
        return DEGRADED.equals(status(h, disabled, initAttempted, initSucceeded, drained));
    }
}
