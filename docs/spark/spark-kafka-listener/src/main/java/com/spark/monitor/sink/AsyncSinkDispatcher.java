package com.spark.monitor.sink;

import com.spark.monitor.model.EventType;
import com.spark.monitor.model.SparkMetricEvent;
import com.spark.monitor.util.ListenerHealth;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 异步事件分发器：把 Spark 事件总线线程与 Kafka 发送彻底隔离。
 *
 * <ul>
 * <li>{@link #send(SparkMetricEvent)} 只做非阻塞入队，微秒级返回，绝不拖慢作业；</li>
 * <li>双队列：普通事件队列 + 独立高优先级 monitor_error 队列，worker 优先消费错误；</li>
 * <li>运行期 {@link MonitorErrorHandler#onMonitorError} 仅把错误事件异步入队，
 * <b>事件总线线程上零 Kafka/磁盘同步 IO</b>；</li>
 * <li>有界队列，Kafka 长时间不可用时丢弃最老监控事件并计数、限频告警，内存不膨胀；</li>
 * <li>{@link #close(long)} 严格限时：超时后剩余事件全部放弃并补发 monitor_error，
 * <b>保证应用关闭流程在固定时间内结束，绝不挂住 driver</b>。</li>
 * </ul>
 */
public class AsyncSinkDispatcher implements EventSink, ErrorEventEnqueuer {

    private static final Logger log = LoggerFactory.getLogger(AsyncSinkDispatcher.class);

    /**
     * 错误队列容量：错误事件量小且限频，独立小队列避免被普通事件淹没
     */
    private static final int ERROR_QUEUE_CAPACITY = 256;

    private final EventSink delegate;
    private final ListenerHealth health;
    private final MonitorErrorHandler errorHandler;
    private final LinkedBlockingQueue<SparkMetricEvent> queue;
    private final LinkedBlockingQueue<SparkMetricEvent> errorQueue;
    private final int queueCapacity;
    private final Thread worker;
    private volatile boolean running = true;
    /**
     * 关闭标志：停止接收新事件，但 worker 会把在途的一次发送写完
     */
    private volatile boolean draining = false;

    private final AtomicLong enqueuedTotal = new AtomicLong();
    /**
     * worker 实际消费（交给 sink）的事件数，与 enqueued/abandoned 构成队列对账
     * （无丢弃、无 error 事件放弃时严格成立；queue_full 丢最老另计 dropped）
     */
    private final AtomicLong dispatchedTotal = new AtomicLong();

    public AsyncSinkDispatcher(EventSink delegate, int queueCapacity,
                               ListenerHealth health, MonitorErrorHandler errorHandler) {
        this.delegate = delegate;
        this.queueCapacity = queueCapacity;
        this.health = health;
        this.errorHandler = errorHandler;
        this.queue = new LinkedBlockingQueue<>(queueCapacity);
        this.errorQueue = new LinkedBlockingQueue<>(ERROR_QUEUE_CAPACITY);
        this.worker = new Thread(this::runLoop, "spark-kafka-listener-dispatcher");
        this.worker.setDaemon(true);
        this.worker.start();
    }

    @Override
    public void send(SparkMetricEvent event) {
        if (!running) {
            // 关闭中不再接收：直接丢弃，绝不阻塞调用方（业务线程）。
            // 迟到事件是正常关闭的必然截断，走独立计数、不入 dataLoss（不误报 DEGRADED）
            health.incDroppedAfterClose();
            return;
        }
        // monitor_error 进独立高优先级队列；普通事件进主队列
        if (EventType.MONITOR_ERROR.getType().equals(event.getEventType())) {
            offerError(event);
            return;
        }
        // offer 非阻塞: 队列满时丢弃最老事件腾位置（监控可丢，业务不可阻塞）
        if (!queue.offer(event)) {
            SparkMetricEvent oldest = queue.poll();
            if (oldest != null) {
                health.incDropped();
                Map<String, Object> extra = new HashMap<>(2);
                extra.put("queueCapacity", queueCapacity);
                extra.put("droppedTotal", health.getEventsDropped());
                // 仅异步入错误队列，不在事件线程做任何同步 IO
                errorHandler.onMonitorError("queue_full",
                        "Monitor event queue full, oldest event dropped", extra);
            }
            // 修复：第二次 offer 也可能失败（worker 并发 poll 腾位竞态），
            // 必须检查返回值，失败计 dropped，不能静默丢失也不能虚增 enqueued
            if (!queue.offer(event)) {
                health.incDropped();
                return;
            }
        }
        // 只有真正入队成功才计数，保证 eventsEnqueued 与下游可对账
        enqueuedTotal.incrementAndGet();
        health.incEnqueued();
    }

    /**
     * 错误事件入独立队列，队列满也只计数丢弃，绝不阻塞调用线程
     */
    private void offerError(SparkMetricEvent errorEvent) {
        if (!errorQueue.offer(errorEvent)) {
            health.incDropped();
            log.warn("Monitor error queue full, drop one monitor_error event");
            return;
        }
        // monitor_error 同样计入 eventsEnqueued，保证对账等式覆盖错误事件
        enqueuedTotal.incrementAndGet();
        health.incErrorEnqueued();
    }

    @Override
    public void enqueueError(SparkMetricEvent event) {
        if (!running) {
            // 与 send() 口径一致（R-17）：关闭后迟到的 error 事件是正常截断，
            // 不进 eventsDropped（不入 dataLoss）；真实丢失已由源侧 eventsLost 记账
            health.incDroppedAfterClose();
            return;
        }
        offerError(event);
    }

    private void runLoop() {
        while (running || !queue.isEmpty() || !errorQueue.isEmpty()) {
            try {
                SparkMetricEvent event = pollNext();
                if (event != null) {
                    try {
                        delegate.send(event);
                    } catch (Throwable sendErr) {
                        // sink 投递抛错（含 Error）= 事件已出队但未送达，
                        // 必须计 eventsLost（否则 HealthClassifier 误报 HEALTHY）
                        health.incEventsLost();
                        log.warn("Async dispatch error (event lost): {}", sendErr.getMessage());
                    }
                    dispatchedTotal.incrementAndGet();
                    // 消费即记账，health 实时反映 dispatched，不依赖外部 shutdown 回写；
                    // 投递失败的事件同样计入 dispatched（已完成出队交付），保持
                    // eventsEnqueued = eventsDispatched + eventsAbandonedOnShutdown 对账等式
                    health.incEventsDispatched();
                }
            } catch (InterruptedException e) {
                // 中断处理。running=true 时不能 re-interrupt（否则 poll 立即再抛 = 100% CPU）；
                // running=false 时保留中断标志并退出，由 close 的 join 超时兜底
                if (!running) {
                    Thread.currentThread().interrupt();
                    break;
                }
            } catch (Throwable t) {
                log.warn("Async dispatch error: {}", t.getMessage());
            }
        }
    }

    /**
     * 优先取错误队列（高优先级），否则取普通队列；排空阶段短轮询
     */
    private SparkMetricEvent pollNext() throws InterruptedException {
        long pollMs = draining ? 100 : 500;
        SparkMetricEvent err = errorQueue.poll();
        if (err != null) {
            return err;
        }
        return queue.poll(pollMs, TimeUnit.MILLISECONDS);
    }

    /**
     * 限时关闭。
     *
     * @param drainTimeoutMs 最多等待多少毫秒让队列排空（用户配置，默认 60000ms）
     * @return true=正常排空；false=超时，有事件被放弃（已补发 monitor_error）
     */
    public boolean close(long drainTimeoutMs) {
        // 先置 draining：停止接收新事件，worker 短轮询排空剩余队列
        draining = true;
        running = false;
        boolean drained;
        try {
            worker.join(drainTimeoutMs);
            drained = !worker.isAlive();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            drained = false;
        }

        long abandoned = 0;
        if (!drained) {
            // 超时：放弃队列里剩余事件。仅清空队列，不 interrupt worker——
            // 它可能正在做 Kafka 发送，强制中断会导致数据丢失；
            // worker 是 daemon 线程，处理完当前一次后会因队列空+running=false 自行退出
            // abandoned 只统计普通业务事件队列；errorQueue 是派生诊断事件，
            // 其原始事件已在发送失败路径计数，纳入会重复，故单独丢弃不进事件级等式
            // drainTo 原子摘取：size()/clear() 之间若被 worker poll 走，同一事件会
            // 既计 abandoned 又计 dispatched（≤1 条/次的对账瑕疵）；摘取后各归其位
            List<SparkMetricEvent> rest = new ArrayList<>();
            List<SparkMetricEvent> restErrors = new ArrayList<>();
            queue.drainTo(rest);
            errorQueue.drainTo(restErrors);
            abandoned = rest.size();
            int abandonedErrors = restErrors.size();
            health.addAbandonedOnShutdown(abandoned);
            if (abandonedErrors > 0) {
                health.addAbandonedErrorEvents(abandonedErrors);
            }
            log.error("Shutdown drain timeout after {}ms, abandoned {} monitor events",
                    drainTimeoutMs, abandoned);
            Map<String, Object> extra = new HashMap<>(3);
            extra.put("drainTimeoutMs", drainTimeoutMs);
            extra.put("abandonedEvents", abandoned);
            extra.put("health", health.snapshot());
            // shutdown 阶段允许同步直发（受总超时兜底），这是唯一合法的同步调用点
            errorHandler.onMonitorErrorSync("shutdown_timeout",
                    "Gave up sending remaining monitor events after shutdown timeout", extra);
        }

        // 底层 producer 自身也限时关闭（秒级），避免二次阻塞
        delegate.close();
        log.info("AsyncSinkDispatcher closed. enqueued={}, abandoned={}, dropped={}",
                enqueuedTotal.get(), abandoned, health.getEventsDropped());
        return drained;
    }

    /**
     * 兼容旧签名：默认 15s 排空超时，与 MonitorConf.getShutdownDrainTimeoutSec 默认值一致。
     * 调用方应优先使用 close(long drainTimeoutMs) 传入实际配置值。
     */
    @Override
    public void close() {
        close(15_000L);
    }

    /**
     * 初始化失败重试前的快速中止——立即停止接收、清空队列、短等待 worker 退出。
     * 不做 drain、不补发 shutdown 事件（本次初始化本就失败，无有效事件需要保留），
     * 避免 close(0) 被 Thread.join(0) 当成永久等待。
     */
    public void abort() {
        running = false;
        draining = true;
        int abandoned = queue.size();
        int abandonedErrors = errorQueue.size();
        queue.clear();
        errorQueue.clear();
        if (abandoned > 0) {
            health.addAbandonedOnShutdown(abandoned);
        }
        if (abandonedErrors > 0) {
            health.addAbandonedErrorEvents(abandonedErrors);
        }
        try {
            worker.join(1_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // abort 用快速关闭语义（≤1s），不走 close(5s) 的完整排空
        delegate.closeFast();
    }

    public int getQueueSize() {
        return queue.size() + errorQueue.size();
    }

    /**
     * 已交给 sink 的事件数（队列对账用）
     */
    public long getDispatchedTotal() {
        return dispatchedTotal.get();
    }
}
