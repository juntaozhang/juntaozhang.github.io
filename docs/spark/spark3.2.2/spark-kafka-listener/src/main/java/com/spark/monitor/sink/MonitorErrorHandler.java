package com.spark.monitor.sink;

import java.util.Map;

/**
 * 监控组件自身故障的上报入口（由 KafkaSparkListener 实现）。
 * 实现方负责限频、发 monitor_error 事件，并保证该过程本身不抛异常。
 */
public interface MonitorErrorHandler {

    /**
     * 异步错误上报：运行期（Spark 事件总线线程 / dispatcher worker 线程）调用，
     * 实现必须非阻塞——错误事件进独立队列由 worker 发送，禁止在调用线程做同步 Kafka/磁盘 IO。
     *
     * @param errorType 故障类别：kafka_send_failed / queue_full ...
     * @param message   故障描述
     * @param extra     附加字段（如丢弃条数），可为 null
     */
    void onMonitorError(String errorType, String message, Map<String, Object> extra);

    /**
     * 同步错误上报：仅允许在应用关闭（shutdown）阶段调用，可用带超时的直发，
     * 受关闭总预算兜底；运行期热路径不得调用。
     */
    void onMonitorErrorSync(String errorType, String message, Map<String, Object> extra);
}
