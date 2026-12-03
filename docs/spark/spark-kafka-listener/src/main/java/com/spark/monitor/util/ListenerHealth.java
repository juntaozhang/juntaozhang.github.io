package com.spark.monitor.util;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Listener 自监控（self-observability）的唯一状态源。
 *
 * <p>设计参考业界 telemetry SDK（OpenTelemetry / Micrometer / Datadog agent）的做法：
 * 监控组件自身的运行指标集中管理，同时通过三条通道对外暴露——</p>
 * <ol>
 *
 * <li>心跳事件里的健康快照（Kafka 推送，下游做 dead-man's-switch）；</li>
 * <li>{@code monitor_error} 异常事件（故障即时推送，限频防告警风暴）。</li>
 * </ol>
 * 全部字段线程安全：事件总线线程、dispatcher 线程、producer 回调线程都会写。
 */
public class ListenerHealth {

    private final AtomicLong eventsEnqueued = new AtomicLong();
    private final AtomicLong eventsSentOk = new AtomicLong();
    private final AtomicLong eventsSendFailed = new AtomicLong();
    private final AtomicLong eventsDropped = new AtomicLong();
    /**
     * 关闭后到达的迟到事件丢弃数：正常关闭的必然截断，非监控数据丢失，
     * 不参与 DEGRADED 判定（与队列满丢弃 eventsDropped 分账）
     */
    private final AtomicLong eventsDroppedAfterClose = new AtomicLong();
    private final AtomicLong eventsAbandonedOnShutdown = new AtomicLong();
    /**
     * 发送失败未被 Kafka 接收的事件数，闭合事件级对账等式
     */
    private final AtomicLong eventsLost = new AtomicLong();
    /**
     * 关闭时 errorQueue 中未发出的派生 monitor_error 数（独立于业务事件等式）
     */
    private final AtomicLong abandonedErrorEvents = new AtomicLong();
    /**
     * dispatcher 已交给 sink 的事件数，与 enqueued/abandoned 构成队列对账
     * （无丢弃、无 error 事件放弃时严格成立）
     */
    private final AtomicLong eventsDispatched = new AtomicLong();
    private final AtomicLong monitorErrorCount = new AtomicLong();
    /**
     * 进入错误队列的 monitor_error 计数（已包含在 eventsEnqueued 内，单独便于区分）
     */
    private final AtomicLong errorEventsEnqueued = new AtomicLong();
    /**
     * sqlStartTimes 因容量上限被淘汰的 executionId 数
     */
    private final AtomicLong sqlTrackingEvicted = new AtomicLong();

    private volatile long lastSuccessSendTime = 0L;
    private volatile long lastErrorTime = 0L;
    private volatile String lastErrorType = "";
    private volatile String lastErrorMessage = "";
    private volatile boolean disabled = false;
    private volatile long startTimeMs = System.currentTimeMillis();

    /**
     * monitor_error 按错误类型限频：type -> 上次发送时间 ms
     */
    private final Map<String, Long> lastErrorEmitTime = new ConcurrentHashMap<>();

    public void incEnqueued() {
        eventsEnqueued.incrementAndGet();
    }

    /**
     * monitor_error 入错误队列，统一纳入 enqueued 对账口径
     */
    public void incErrorEnqueued() {
        eventsEnqueued.incrementAndGet();
        errorEventsEnqueued.incrementAndGet();
    }

    public void incSentOk() {
        eventsSentOk.incrementAndGet();
        lastSuccessSendTime = System.currentTimeMillis();
    }

    public void incSendFailed() {
        eventsSendFailed.incrementAndGet();
    }

    public void incDropped() {
        eventsDropped.incrementAndGet();
    }

    public void incDroppedAfterClose() {
        eventsDroppedAfterClose.incrementAndGet();
    }

    public void addAbandonedOnShutdown(long n) {
        eventsAbandonedOnShutdown.addAndGet(n);
    }

    public void addAbandonedErrorEvents(long n) {
        abandonedErrorEvents.addAndGet(n);
    }

    public long getAbandonedErrorEvents() {
        return abandonedErrorEvents.get();
    }

    public void incSqlTrackingEvicted() {
        sqlTrackingEvicted.incrementAndGet();
    }

    public void setEventsDispatched(long n) {
        eventsDispatched.set(n);
    }

    public void incEventsDispatched() {
        eventsDispatched.incrementAndGet();
    }

    public long getEventsDispatched() {
        return eventsDispatched.get();
    }


    public void incEventsLost() {
        eventsLost.incrementAndGet();
    }

    public void incMonitorError() {
        monitorErrorCount.incrementAndGet();
    }

    /**
     * 记录一次故障并判断该类型错误现在是否允许发出 monitor_error（限频）。
     *
     * @param errorType     错误类别，如 kafka_send_failed / queue_full / shutdown_timeout
     * @param message       错误描述
     * @param minIntervalMs 同类错误两次上报的最小间隔
     * @return true 表示允许上报；false 表示被限频抑制
     */
    public boolean recordError(String errorType, String message, long minIntervalMs) {
        long now = System.currentTimeMillis();
        lastErrorTime = now;
        lastErrorType = errorType;
        lastErrorMessage = message;
        Long prev = lastErrorEmitTime.get(errorType);
        if (prev != null && now - prev < minIntervalMs) {
            return false;
        }
        lastErrorEmitTime.put(errorType, now);
        monitorErrorCount.incrementAndGet();
        return true;
    }

    public boolean isDisabled() {
        return disabled;
    }

    public void setDisabled(boolean disabled) {
        this.disabled = disabled;
    }

    public long getStartTimeMs() {
        return startTimeMs;
    }

    public long getLastSuccessSendTime() {
        return lastSuccessSendTime;
    }

    public long getLastErrorTime() {
        return lastErrorTime;
    }

    /**
     * 健康快照：用于 heartbeat 事件 payload 与 monitor_error 事件
     */
    public Map<String, Object> snapshot() {
        Map<String, Object> m = new HashMap<>(16);
        m.put("eventsEnqueued", eventsEnqueued.get());
        m.put("errorEventsEnqueued", errorEventsEnqueued.get());
        m.put("eventsSentOk", eventsSentOk.get());
        m.put("eventsSendFailed", eventsSendFailed.get());
        m.put("eventsDropped", eventsDropped.get());
        m.put("eventsDroppedAfterClose", eventsDroppedAfterClose.get());
        m.put("eventsAbandonedOnShutdown", eventsAbandonedOnShutdown.get());
        m.put("eventsLost", eventsLost.get());
        m.put("abandonedErrorEvents", abandonedErrorEvents.get());
        m.put("sqlTrackingEvicted", sqlTrackingEvicted.get());
        m.put("eventsDispatched", eventsDispatched.get());
        m.put("monitorErrorCount", monitorErrorCount.get());
        m.put("lastSuccessSendTime", lastSuccessSendTime);
        m.put("millisSinceLastSuccessSend",
                lastSuccessSendTime == 0 ? -1L : System.currentTimeMillis() - lastSuccessSendTime);
        m.put("lastErrorTime", lastErrorTime);
        m.put("lastErrorType", lastErrorType);
        m.put("lastErrorMessage", lastErrorMessage);
        m.put("disabled", disabled);
        m.put("monitorUptimeMs", System.currentTimeMillis() - startTimeMs);
        return m;
    }

    // ---- 供 sidecar/心跳快照读取的 getter ----
    public long getErrorEventsEnqueued() {
        return errorEventsEnqueued.get();
    }

    public long getEventsEnqueued() {
        return eventsEnqueued.get();
    }

    public long getEventsSentOk() {
        return eventsSentOk.get();
    }

    public long getEventsSendFailed() {
        return eventsSendFailed.get();
    }

    public long getEventsDropped() {
        return eventsDropped.get();
    }

    public long getEventsDroppedAfterClose() {
        return eventsDroppedAfterClose.get();
    }

    public long getEventsAbandonedOnShutdown() {
        return eventsAbandonedOnShutdown.get();
    }


    public long getEventsLost() {
        return eventsLost.get();
    }

    public long getMonitorErrorCount() {
        return monitorErrorCount.get();
    }
}
