package com.spark.monitor.sink;

import com.spark.monitor.model.EventType;
import com.spark.monitor.model.SparkMetricEvent;
import com.spark.monitor.util.HealthClassifier;
import com.spark.monitor.util.ListenerHealth;
import com.spark.monitor.util.MonitorConf;
import org.apache.spark.SparkConf;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * 回归：send/sendDirect 抛 Error（如 zstd 缺类 NoClassDefFoundError、序列化栈溢出）
 * 必须被 catch(Throwable) 接住并计 eventsLost，HealthClassifier 不得误报 HEALTHY。
 */
public class KafkaEventSinkTest {

    private static class CapturingEnqueuer implements com.spark.monitor.sink.ErrorEventEnqueuer {
        final List<SparkMetricEvent> events = new ArrayList<>();
        @Override
        public void enqueueError(SparkMetricEvent event) {
            events.add(event);
        }
    }

    private static class IgnoreHandler implements MonitorErrorHandler {
        @Override
        public void onMonitorError(String t, String m, Map<String, Object> e) {
        }

        @Override
        public void onMonitorErrorSync(String t, String m, Map<String, Object> e) {
        }
    }

    @Test(timeout = 30000)
    public void testErrorDuringSendCountsEventsLost() {
        SparkConf sc = new SparkConf().setAppName("t").setMaster("local[1]");
        sc.set("spark.app.id", "app-test");
        sc.set(MonitorConf.BOOTSTRAP_SERVERS, "localhost:1");
        ListenerHealth health = new ListenerHealth();
        KafkaEventSink sink =
                new KafkaEventSink(new MonitorConf(sc), sc, health, new IgnoreHandler());
        try {
            // 自引用列表让 Jackson 序列化无限递归 -> StackOverflowError（Error 而非 Exception）
            SparkMetricEvent e = new SparkMetricEvent(EventType.HEARTBEAT);
            e.setAppId("app-test");
            List<Object> cyclic = new ArrayList<>();
            cyclic.add(cyclic);
            e.addField("cyclic", cyclic);

            sink.send(e);
            sink.sendDirect(e);
            assertEquals("序列化 Error 必须计 eventsLost",
                    2L, health.getEventsLost());
            // 健康判定必须反映丢失，不得误报 HEALTHY
            assertEquals(HealthClassifier.DEGRADED,
                    HealthClassifier.status(health.snapshot(), false, true, true, true));
        } finally {
            sink.close();
        }
    }

    /** 回归: 分区亲和契约——消息 key 恒为 appId（同应用 → 同 key → 同 partition），绝不产生 null key */
    @Test(timeout = 30000)
    public void testPartitionKeyIsAppId() {
        SparkConf sc = new SparkConf().setAppName("t").setMaster("local[1]");
        sc.set("spark.app.id", "app-test");
        sc.set(MonitorConf.BOOTSTRAP_SERVERS, "localhost:1");
        KafkaEventSink sink = new KafkaEventSink(
                new MonitorConf(sc), sc, new ListenerHealth(), new IgnoreHandler());
        try {
            SparkMetricEvent e = new SparkMetricEvent(EventType.HEARTBEAT);
            e.setAppId("app-123");
            assertEquals("同 appId → 同 key → 同 partition", "app-123", sink.partitionKey(e));

            SparkMetricEvent noId = new SparkMetricEvent(EventType.HEARTBEAT);
            assertEquals("appId 缺失回退 sink appId，绝不 null key", "app-test", sink.partitionKey(noId));

            SparkMetricEvent emptyId = new SparkMetricEvent(EventType.HEARTBEAT);
            emptyId.setAppId("");
            assertEquals("空串同样回退", "app-test", sink.partitionKey(emptyId));
        } finally {
            sink.close();
        }
    }

    /** R-23 回归: kafka_send_failed 与其余 monitor_error 同受总闸（默认关）；health 记账不受闸影响 */
    @Test(timeout = 30000)
    public void testSendFailureEventGatedByDefault() {
        SparkConf sc = new SparkConf().setAppName("t").setMaster("local[1]");
        sc.set("spark.app.id", "app-test");
        sc.set(MonitorConf.BOOTSTRAP_SERVERS, "localhost:1");
        ListenerHealth health = new ListenerHealth();
        KafkaEventSink sink = new KafkaEventSink(
                new MonitorConf(sc), sc, health, new IgnoreHandler());
        CapturingEnqueuer enq = new CapturingEnqueuer();
        sink.setErrorEnqueuer(enq);
        try {
            SparkMetricEvent e = new SparkMetricEvent(EventType.HEARTBEAT);
            e.setAppId("app-test");
            sink.send(e); // producer.send 对不可达 broker 抛异常 → enqueueSendFailure
            assertEquals("总闸默认关：kafka_send_failed 不产生事件", 0, enq.events.size());
            assertTrue("health 记账不受闸影响（发送失败照计 lost）", health.getEventsLost() > 0);
        } finally {
            sink.close();
        }
    }

    /** R-23 回归: 显式开启 monitor_error 后 kafka_send_failed 入错误队列 */
    @Test(timeout = 30000)
    public void testSendFailureEventEmittedWhenEnabled() {
        SparkConf sc = new SparkConf().setAppName("t").setMaster("local[1]");
        sc.set("spark.app.id", "app-test");
        sc.set(MonitorConf.BOOTSTRAP_SERVERS, "localhost:1");
        sc.set("spark.metrics.kafka.event.monitor_error.enabled", "true");
        KafkaEventSink sink = new KafkaEventSink(
                new MonitorConf(sc), sc, new ListenerHealth(), new IgnoreHandler());
        CapturingEnqueuer enq = new CapturingEnqueuer();
        sink.setErrorEnqueuer(enq);
        try {
            SparkMetricEvent e = new SparkMetricEvent(EventType.HEARTBEAT);
            e.setAppId("app-test");
            sink.send(e);
            assertEquals("总闸开：kafka_send_failed 入错误队列", 1, enq.events.size());
            assertEquals(EventType.MONITOR_ERROR.getType(), enq.events.get(0).getEventType());
        } finally {
            sink.close();
        }
    }
}
