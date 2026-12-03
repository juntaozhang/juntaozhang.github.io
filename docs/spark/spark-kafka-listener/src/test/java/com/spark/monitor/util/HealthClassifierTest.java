package com.spark.monitor.util;

import org.junit.Test;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * 直接测试生产纯函数 HealthClassifier（不再复刻逻辑）。
 * 重点锁住 eventsLost 必须让状态变为 DEGRADED。
 */
public class HealthClassifierTest {

    private Map<String, Object> h(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    @Test
    public void testHealthy() {
        assertEquals(HealthClassifier.HEALTHY,
                HealthClassifier.status(h(), false, false, false, true));
        assertEquals(HealthClassifier.CAT_NONE,
                HealthClassifier.failureCategory(h(), false, false, false, true));
    }

    @Test
    public void testRecoveredTransientFailureNoLoss() {
        Map<String, Object> m = h("eventsSendFailed", 2L, "monitorErrorCount", 1L);
        assertEquals(HealthClassifier.RECOVERED,
                HealthClassifier.status(m, false, true, true, true));
    }

    @Test
    public void testEventsLostMustBeDegradedNotHealthy() {
        // 核心回归：发送失败计 eventsLost，必须判数据丢失
        Map<String, Object> m = h("eventsLost", 4L, "eventsDropped", 0L,
                "eventsAbandonedOnShutdown", 0L);
        String status = HealthClassifier.status(m, false, true, true, true);
        assertEquals(HealthClassifier.DEGRADED, status);
        assertEquals(HealthClassifier.CAT_EVENTS_LOST,
                HealthClassifier.failureCategory(m, false, true, true, true));
        assertTrue(HealthClassifier.dataLoss(m, false, true, true, true));
    }

    @Test
    public void testDroppedAndAbandonedAreDataLoss() {
        assertEquals(HealthClassifier.DEGRADED,
                HealthClassifier.status(h("eventsDropped", 1L), false, true, true, true));
        assertEquals(HealthClassifier.DEGRADED,
                HealthClassifier.status(h("eventsAbandonedOnShutdown", 7L), false, true, true, true));
        assertEquals(HealthClassifier.DEGRADED,
                HealthClassifier.status(h(), false, true, true, false)); // 未排空
    }

    /** R-11 回归: 关闭后迟到事件丢弃（eventsDroppedAfterClose）不算数据丢失、不误报 DEGRADED */
    @Test
    public void testDroppedAfterCloseIsNotDataLoss() {
        Map<String, Object> m = h("eventsDroppedAfterClose", 5L);
        assertEquals("关闭后迟到事件是正常截断，不判 DEGRADED",
                HealthClassifier.HEALTHY,
                HealthClassifier.status(m, false, true, true, true));
        assertFalse(HealthClassifier.dataLoss(m, false, true, true, true));
    }

    @Test
    public void testDisabledAndInitIncomplete() {
        assertEquals(HealthClassifier.DISABLED,
                HealthClassifier.status(h(), true, true, false, true));
        assertEquals(HealthClassifier.INIT_INCOMPLETE,
                HealthClassifier.status(h(), false, true, false, true));
        // INIT_INCOMPLETE 属于监控不可用
        // INIT_INCOMPLETE 不算 dataLoss（对齐 sidecar monitoringDataLoss=仅DEGRADED）
        assertFalse(HealthClassifier.dataLoss(h(), false, true, false, true));
    }

    @Test
    public void testQueueFullCategory() {
        assertEquals(HealthClassifier.CAT_QUEUE_FULL,
                HealthClassifier.failureCategory(h("eventsDropped", 1L),
                        false, true, true, true));
    }

    /** 回归：序列化失败计 eventsLost，分类器必须判 DEGRADED */
    @Test
    public void testSerializationFailureCountsAsDataLoss() {
        Map<String, Object> m = h("eventsLost", 1L, "eventsSendFailed", 1L,
                "eventsDropped", 0L, "eventsAbandonedOnShutdown", 0L);
        assertEquals(HealthClassifier.DEGRADED,
                HealthClassifier.status(m, false, true, true, true));
        assertEquals(HealthClassifier.CAT_EVENTS_LOST,
                HealthClassifier.failureCategory(m, false, true, true, true));
    }
}
