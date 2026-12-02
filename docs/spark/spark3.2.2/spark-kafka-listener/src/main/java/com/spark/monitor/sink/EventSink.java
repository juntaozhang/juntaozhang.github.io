package com.spark.monitor.sink;

import com.spark.monitor.model.SparkMetricEvent;

/**
 * 事件输出通道抽象。当前实现 {@link KafkaEventSink}，
 * 后续可扩展 OpenTelemetry、HTTP 等实现而不改 Listener 主体。
 */
public interface EventSink {

    /**
     * 异步发送一个事件，实现需保证线程安全且不阻塞 Spark 事件总线线程
     */
    void send(SparkMetricEvent event);

    /**
     * flush 缓冲并释放资源，在应用结束（onApplicationEnd）时调用
     */
    void close();

    /**
     * 快速中止（init 重试释放用），默认委托 close()。
     * KafkaEventSink 覆写为 close(Duration.ofSeconds(1))，避免 abort 时走 close(5s) 的完整排空。
     * 此接口方法消除 AsyncSinkDispatcher.abort() 对具体 sink 的向下转型耦合。
     */
    default void closeFast() {
        close();
    }
}
