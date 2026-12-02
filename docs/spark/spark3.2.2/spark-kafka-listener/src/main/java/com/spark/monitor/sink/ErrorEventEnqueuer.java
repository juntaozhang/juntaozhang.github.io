package com.spark.monitor.sink;

import com.spark.monitor.model.SparkMetricEvent;

/**
 * 错误事件异步入队接口（H2 修复）。
 * 实现保证非阻塞：仅把 monitor_error 放入独立高优先级队列，由 dispatcher worker 发送，
 * 运行期调用线程（Spark 事件总线线程）不做任何同步 Kafka/磁盘 IO。
 */
public interface ErrorEventEnqueuer {

    /**
     * 非阻塞入队一个 monitor_error 事件；队列满则计数丢弃，不阻塞、不抛异常
     */
    void enqueueError(SparkMetricEvent event);
}
