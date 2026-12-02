package com.spark.monitor.sink;

import com.spark.monitor.model.EventType;
import com.spark.monitor.model.SparkMetricEvent;
import com.spark.monitor.util.ListenerHealth;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** R7: 双队列优先级、错误事件计数（R1）、有界丢弃（M1）回归 */
public class AsyncSinkDispatcherTest {

    /** 无阻塞快 sink：收集事件，不做真实 IO */
    static class FakeSink implements EventSink {
        final List<SparkMetricEvent> received = new ArrayList<>();
        @Override public synchronized void send(SparkMetricEvent event) {
            received.add(event);
        }
        @Override public void close() { }
    }

    /** 可门控的假 sink：第一次消费前阻塞，保证测试能确定性地填满队列 */
    static class GatedSink implements EventSink {
        final List<SparkMetricEvent> received = new ArrayList<>();
        volatile CountDownLatch gate;
        @Override public synchronized void send(SparkMetricEvent event) {
            CountDownLatch g = gate;
            if (g != null) {
                try { g.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            received.add(event);
        }
        @Override public void close() { }
    }

    static class FakeErrorHandler implements MonitorErrorHandler {
        final AtomicInteger asyncCalls = new AtomicInteger();
        final AtomicInteger syncCalls = new AtomicInteger();
        @Override public void onMonitorError(String t, String m, Map<String,Object> e) {
            asyncCalls.incrementAndGet();
        }
        @Override public void onMonitorErrorSync(String t, String m, Map<String,Object> e) {
            syncCalls.incrementAndGet();
        }
    }

    private SparkMetricEvent event(EventType type) {
        SparkMetricEvent e = new SparkMetricEvent(type);
        e.setAppId("app-test");
        return e;
    }

    @Test
    public void testErrorEventCountedInEnqueued() throws Exception {
        GatedSink sink = new GatedSink();
        ListenerHealth health = new ListenerHealth();
        FakeErrorHandler handler = new FakeErrorHandler();
        AsyncSinkDispatcher dispatcher = new AsyncSinkDispatcher(sink, 100, health, handler);

        dispatcher.send(event(EventType.HEARTBEAT));
        dispatcher.enqueueError(event(EventType.MONITOR_ERROR));
        dispatcher.close(2000);

        assertEquals("普通+错误事件都计入 eventsEnqueued", 2L, health.getEventsEnqueued());
        assertEquals("错误事件单独子计数", 1L, health.getErrorEventsEnqueued());
        assertEquals(2, sink.received.size());
    }

    @Test
    public void testErrorQueueDeliveredIndependently() throws Exception {
        // 确定性验证 errorQueue 独立通路：仅投递 monitor_error，应被 worker 正常消费
        GatedSink sink = new GatedSink();
        ListenerHealth health = new ListenerHealth();
        FakeErrorHandler handler = new FakeErrorHandler();
        AsyncSinkDispatcher dispatcher = new AsyncSinkDispatcher(sink, 100, health, handler);
        dispatcher.enqueueError(event(EventType.MONITOR_ERROR));
        dispatcher.close(2000);
        assertEquals(1, sink.received.size());
        assertEquals(EventType.MONITOR_ERROR.getType(), sink.received.get(0).getEventType());
        assertEquals(1L, health.getErrorEventsEnqueued());
    }

    @Test
    public void testErrorEventAccountedWhenMixed() throws Exception {
        // 普通 + 错误事件混合：总 enqueued 含两类，各自子计数正确
        GatedSink sink = new GatedSink();
        ListenerHealth health = new ListenerHealth();
        FakeErrorHandler handler = new FakeErrorHandler();
        AsyncSinkDispatcher dispatcher = new AsyncSinkDispatcher(sink, 100, health, handler);
        for (int i = 0; i < 10; i++) {
            dispatcher.send(event(EventType.HEARTBEAT));
        }
        for (int i = 0; i < 3; i++) {
            dispatcher.enqueueError(event(EventType.MONITOR_ERROR));
        }
        dispatcher.close(3000);
        assertEquals("总入队=普通10+错误3", 13L, health.getEventsEnqueued());
        assertEquals(3L, health.getErrorEventsEnqueued());
        assertEquals(13, sink.received.size());
    }

    @Test
    public void testBoundedQueueDropsOldestAndCounts() throws Exception {
        // 用不阻塞的快 sink（与独立诊断同模式），容量 2 灌 50，验证无静默丢失
        FakeSink sink = new FakeSink();
        ListenerHealth health = new ListenerHealth();
        FakeErrorHandler handler = new FakeErrorHandler();
        AsyncSinkDispatcher dispatcher = new AsyncSinkDispatcher(sink, 2, health, handler);
        final int total = 50;
        for (int i = 0; i < total; i++) {
            dispatcher.send(event(EventType.HEARTBEAT));
        }
        dispatcher.close(5000);
        // FakeErrorHandler 空实现，不会把 queue_full 回调转成 errorQueue 事件
        assertEquals(0L, health.getErrorEventsEnqueued());
        // 每个用户事件必有去向：被 sink 消费或在有界队列中被 dropped，无静默丢失
        long accounted = sink.received.size() + health.getEventsDropped()
                + health.getEventsAbandonedOnShutdown();
        assertEquals("50 个事件全部有去向（消费+丢弃+放弃），无静默丢失", total, accounted);
        assertTrue("容量 2 灌入 50 必然触发丢弃", health.getEventsDropped() > 0);
    }

    @Test
    public void testStrictQueueEquationEnqueuedEqualsDispatchedPlusAbandoned() throws Exception {
        // R1 核心：入队成功事件的去向严格互斥（dispatched 或 abandoned）。
        // 队列容量足够大，避免 dropped 干扰，专测 enqueued 的两个互斥去向
        FakeSink sink = new FakeSink();
        ListenerHealth health = new ListenerHealth();
        FakeErrorHandler handler = new FakeErrorHandler();
        AsyncSinkDispatcher dispatcher = new AsyncSinkDispatcher(sink, 100, health, handler);
        for (int i = 0; i < 20; i++) {
            dispatcher.send(event(EventType.HEARTBEAT));
        }
        dispatcher.close(5000);
        assertEquals(0L, health.getEventsDropped());
        long enqueued = health.getEventsEnqueued();
        long equation = health.getEventsDispatched() + health.getEventsAbandonedOnShutdown();
        assertEquals("enqueued = dispatched + abandoned（去向互斥）", enqueued, equation);
        assertEquals(20L, enqueued);
    }

    @Test
    public void testAbortStopsWorkerAndClearsQueues() {
        GatedSink sink = new GatedSink();
        ListenerHealth health = new ListenerHealth();
        FakeErrorHandler handler = new FakeErrorHandler();
        AsyncSinkDispatcher dispatcher = new AsyncSinkDispatcher(sink, 100, health, handler);
        for (int i = 0; i < 10; i++) {
            dispatcher.send(event(EventType.HEARTBEAT));
        }
        dispatcher.abort();
        assertEquals(0, dispatcher.getQueueSize());
    }
}
