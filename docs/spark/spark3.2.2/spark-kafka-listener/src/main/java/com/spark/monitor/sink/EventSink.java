package com.spark.monitor.sink;

import com.spark.monitor.model.SparkMetricEvent;

/**
 * 事件输出通道抽象。当前实现 {@link KafkaEventSink}，
 * 后续可扩展 OpenTelemetry、HTTP 等实现而不改 Listener 主体。
 */
public interface EventSink {

    /** 异步发送一个事件，实现需保证线程安全且不阻塞 Spark 事件总线线程 */
    void send(SparkMetricEvent event);

    /** flush 缓冲并释放资源，在应用结束（onApplicationEnd）时调用 */
    void close();
}
