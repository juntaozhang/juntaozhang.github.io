package com.spark.monitor.sink;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.spark.monitor.model.EventType;
import com.spark.monitor.model.SparkMetricEvent;
import com.spark.monitor.util.ListenerHealth;
import com.spark.monitor.util.MonitorConf;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.spark.SparkConf;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Kafka 事件输出实现。
 *
 * <ul>
 * <li>生产者内部已异步，常规发送经 {@link AsyncSinkDispatcher} 的 worker 线程调用；</li>
 * <li>消息 key = appId，保证同一应用的事件有序落入同一分区；</li>
 * <li>Kafka 不可用时不影响作业：失败计数、限频告警、计 eventsLost（sidecar 报告审计）；</li>
 * <li>{@link #sendDirect(SparkMetricEvent)} 供关闭超时等紧急 monitor_error 直发，
 * 绕开已停止接收的队列，本身也限时，绝不无限阻塞；</li>
 * <li>所有计数写入 {@link ListenerHealth}，同时暴露给心跳/错误事件。</li>
 * </ul>
 */
public class KafkaEventSink implements EventSink {

    private static final Logger log = LoggerFactory.getLogger(KafkaEventSink.class);

    private final MonitorConf monitorConf;
    private final KafkaProducer<String, String> producer;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String topic;
    private final ListenerHealth health;
    private final MonitorErrorHandler errorHandler;
    private volatile ErrorEventEnqueuer errorEnqueuer;
    private final String appId;


    private final AtomicLong successCount = new AtomicLong();
    private final AtomicLong failureCount = new AtomicLong();
    /**
     * 第二轮 kafka_send_failed 入错误队列的限频（毫秒），防止故障风暴灌爆 errorQueue
     */
    private static final long SEND_FAILURE_MIN_INTERVAL_MS = 5_000L;
    private final java.util.concurrent.atomic.AtomicLong lastSendFailureEnqueuedMs =
            new java.util.concurrent.atomic.AtomicLong(0L);

    public KafkaEventSink(MonitorConf monitorConf, SparkConf sparkConf,
                          ListenerHealth health, MonitorErrorHandler errorHandler) {
        this.monitorConf = monitorConf;
        this.health = health;
        this.errorHandler = errorHandler;
        this.errorEnqueuer = null;
        this.topic = monitorConf.getTopic();
        this.appId = sparkConf.getAppId();

        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, monitorConf.getBootstrapServers());
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.ACKS_CONFIG, monitorConf.getAcks());
        props.put(ProducerConfig.BATCH_SIZE_CONFIG, monitorConf.getBatchSize());
        props.put(ProducerConfig.LINGER_MS_CONFIG, monitorConf.getLingerMs());
        props.put(ProducerConfig.BUFFER_MEMORY_CONFIG, monitorConf.getBufferMemory());
        props.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, monitorConf.getCompression());
        props.put(ProducerConfig.RETRIES_CONFIG, monitorConf.getRetries());
        // 监控数据优先不阻塞业务: 元数据获取/缓冲最多阻塞 2s，调用方是异步 dispatcher 线程
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 2000);
        // delivery.timeout.ms 上限受 REQUEST_TIMEOUT + RETRIES 约束，默认 120s 过长；
        // 监控场景快速失败，避免关闭时长时间等待
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, PROTECTED_DELIVERY_TIMEOUT_MS);
        props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, PROTECTED_REQUEST_TIMEOUT_MS);
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "false");
        props.put(ProducerConfig.CLIENT_ID_CONFIG,
                "spark-kafka-listener-" + sparkConf.getAppId());

        // 透传 spark.metrics.kafka.producer.xxx 原生参数（去掉前缀）。
        // 关键参数受保护，禁止用户覆盖，防止击穿"关闭不挂 driver/不阻塞业务"的硬承诺
        for (scala.Tuple2<String, String> e :
                sparkConf.getAllWithPrefix(monitorConf.getProducerOverridesPrefix())) {
            if (PROTECTED_PRODUCER_KEYS.contains(e._1())) {
                log.warn("Ignore protected producer override '{}' (managed by KafkaSparkListener)", e._1());
                continue;
            }
            props.put(e._1(), e._2());
        }
        // 受保护参数在用户透传之后强制写回，确保硬限时/序列化/客户端标识不被篡改
        applyProtectedProps(props, sparkConf);
        // linger.ms 与受保护超时的组合钳制（见 applyLingerGuard）
        applyLingerGuard(props);

        this.producer = new KafkaProducer<>(props);
        log.info("KafkaEventSink initialized, bootstrap={}, topic={}",
                monitorConf.getBootstrapServers(), topic);
    }

    /**
     * 受保护的快速失败超时（毫秒）：与 applyProtectedProps 写回值同源，
     * linger 钳制据此计算合法上界，避免两处魔数漂移。
     * 必须保持 int：kafka 的 delivery.timeout.ms/request.timeout.ms 为 INT 型配置，
     * 传 Long 会在 producer 构造期抛 ConfigException
     */
    private static final int PROTECTED_DELIVERY_TIMEOUT_MS = 15000;
    private static final int PROTECTED_REQUEST_TIMEOUT_MS = 10000;

    /**
     * linger.ms 钳制。kafka 在 producer 构造期校验
     * {@code delivery.timeout >= linger + request.timeout}，linger 越界（如 >5s）会抛
     * ConfigException 令 init 必败、监控静默 disabled。非法（负值/越界）回退默认 200ms 并 WARN。
     */
    private void applyLingerGuard(Properties props) {
        Object raw = props.get(ProducerConfig.LINGER_MS_CONFIG);
        long linger;
        try {
            linger = Long.parseLong(String.valueOf(raw));
        } catch (NumberFormatException e) {
            log.warn("Invalid linger.ms '{}' (not a number), fallback to default {}", raw,
                    MonitorConf.DEFAULT_LINGER_MS);
            linger = Long.MIN_VALUE;
        }
        long guarded = MonitorConf.clampLingerMs(linger,
                PROTECTED_DELIVERY_TIMEOUT_MS, PROTECTED_REQUEST_TIMEOUT_MS);
        if (guarded != linger) {
            log.warn("Adjust linger.ms {} -> {}: must satisfy linger + request.timeout({}) <= delivery.timeout({})",
                    raw, guarded, PROTECTED_REQUEST_TIMEOUT_MS, PROTECTED_DELIVERY_TIMEOUT_MS);
        }
        props.put(ProducerConfig.LINGER_MS_CONFIG, guarded);
    }

    /**
     * 受保护的 producer 参数：这些直接关系到"作业线程不被阻塞、关闭有硬上界"的核心保证，
     * 不允许通过 spark.metrics.kafka.producer.* 覆盖。
     */
    private static final java.util.Set<String> PROTECTED_PRODUCER_KEYS = new java.util.HashSet<>(
            java.util.Arrays.asList(
                    ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                    ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG,
                    ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG,
                    ProducerConfig.MAX_BLOCK_MS_CONFIG,
                    ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG,
                    ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG,
                    ProducerConfig.CLIENT_ID_CONFIG,
                    ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG));

    private void applyProtectedProps(Properties props, SparkConf sparkConf) {
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, monitorConf.getBootstrapServers());
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        // 监控数据优先不阻塞业务: 元数据获取/缓冲最多阻塞 2s，调用方是异步 dispatcher 线程
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 2000);
        // 快速失败，避免关闭时长时间等待
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, PROTECTED_DELIVERY_TIMEOUT_MS);
        props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, PROTECTED_REQUEST_TIMEOUT_MS);
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "false");
        props.put(ProducerConfig.CLIENT_ID_CONFIG,
                "spark-kafka-listener-" + sparkConf.getAppId());
    }

    /**
     * 分区亲和契约：消息 key = appId，同应用事件经默认分区器稳定映射同一 partition。
     * appId 缺失/为空时回退 sink 自身 appId——绝不发 null key（null key 走
     * sticky/round-robin 打散分区，破坏同应用同分区的保证）。
     */
    String partitionKey(SparkMetricEvent event) {
        String id = event.getAppId();
        if (id != null && !id.isEmpty()) {
            return id;
        }
        return (appId == null || appId.isEmpty()) ? "unknown" : appId;
    }

    @Override
    public void send(SparkMetricEvent event) {
        final String json;
        try {
            json = objectMapper.writeValueAsString(event);
        } catch (Throwable e) {
            // catch Throwable——zstd 缺类等 Error 逃逸会让事件静默丢失
            // 且不计 eventsLost，HealthClassifier 误报 HEALTHY
            log.warn("Failed to serialize metric event {}, skip. err={}",
                    event.getEventType(), e.getMessage());
            failureCount.incrementAndGet();
            health.incSendFailed();
            // 序列化失败 = 事件永久丢失，必须计入 eventsLost 闭合健康判定
            health.incEventsLost();
            return;
        }
        try {
            ProducerRecord<String, String> record =
                    new ProducerRecord<>(topic, partitionKey(event), json);
            producer.send(record, (metadata, exception) -> {
                if (exception == null) {
                    successCount.incrementAndGet();
                    health.incSentOk();
                } else {
                    long fails = failureCount.incrementAndGet();
                    health.incSendFailed();
                    log.warn("Send metric event to kafka failed (total fails={}): {}",
                            fails, exception.getMessage());
                    handleSendFailure();
                    // 失败计 eventsLost + 异步入 error 队列，回调线程零文件 IO
                    enqueueSendFailure(exception.getClass().getSimpleName()
                            + ": " + exception.getMessage());
                }
            });
        } catch (Throwable e) {
            // catch Throwable（含 Error），失败统一计 eventsLost
            // 缓冲满/元数据不可用等: 绝不让监控影响作业
            failureCount.incrementAndGet();
            health.incSendFailed();
            log.warn("Kafka producer buffer full or unavailable: {}", e.getMessage());
            handleSendFailure();
            enqueueSendFailure(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * 由 AsyncSinkDispatcher 创建后回注，打破 sink<->dispatcher 循环依赖
     */
    public void setErrorEnqueuer(ErrorEventEnqueuer enqueuer) {
        this.errorEnqueuer = enqueuer;
    }

    /**
     * 运行期发送失败：构造 monitor_error 事件并非阻塞入独立错误队列。
     * 不在调用线程做同步 Kafka 发送或阻塞，队列满由 enqueueError 内部计数丢弃。
     */
    private void enqueueSendFailure(String message) {
        try {
            // kafka_send_failed 事件与其余 monitor_error 路径同一总闸（默认关 opt-in）；
            // health 记账不受闸影响（限频、monitorErrorCount 照常）
            boolean eventEnabled = monitorConf.isEventEnabled(EventType.MONITOR_ERROR.getType());
            if (eventEnabled && errorEnqueuer == null) {
                log.warn("error enqueuer not ready, drop kafka_send_failed: {}", message);
                return;
            }
            // 第二轮 限频，Kafka 持续故障时每 5s 最多入一条错误事件，避免灌爆 errorQueue；
            // 实际失败次数仍由 failureCount/eventsSendFailed 完整计数，不丢失统计
            long now = System.currentTimeMillis();
            long prev = lastSendFailureEnqueuedMs.get();
            if (now - prev < SEND_FAILURE_MIN_INTERVAL_MS) {
                return;
            }
            if (!lastSendFailureEnqueuedMs.compareAndSet(prev, now)) {
                return;
            }
            if (eventEnabled) {
                SparkMetricEvent err = new SparkMetricEvent(EventType.MONITOR_ERROR);
                err.setAppId(appId);
                err.addField("errorType", "kafka_send_failed").addField("message", message);
                errorEnqueuer.enqueueError(err);
            }
            // 限流通过后同步更新 health 记账（纯内存非阻塞），让 monitorErrorCount/
            // lastErrorType 反映最高频的 Kafka 故障，分类器与心跳/sidecar 不再对该故障失真
            health.recordError("kafka_send_failed", message, SEND_FAILURE_MIN_INTERVAL_MS);
        } catch (Throwable t) {
            log.warn("Enqueue kafka_send_failed monitor_error failed: {}", t.getMessage());
        }
    }

    /**
     * 紧急直发（关闭超时等 monitor_error 使用）：绕开队列，同步限时发送。
     * 失败计 eventsLost 并记日志，不抛异常、不递归告警。
     */
    public void sendDirect(SparkMetricEvent event) {
        String json;
        try {
            json = objectMapper.writeValueAsString(event);
        } catch (Throwable e) {
            log.warn("Direct event serialize failed: {}", e.getMessage());
            health.incSendFailed();
            // 序列化失败 = 事件永久丢失，必须计入 eventsLost 闭合健康判定
            health.incEventsLost();
            return;
        }
        try {
            // 紧急直发限时 5s：控制关闭总预算，绝不因最后一条告警把 driver 拖住
            producer.send(new ProducerRecord<>(topic, partitionKey(event), json)).get(5, TimeUnit.SECONDS);
            successCount.incrementAndGet();
            health.incSentOk();
        } catch (Throwable e) {
            log.warn("Direct monitor_error send failed: {}", e.getMessage());
            handleSendFailure();
        }
    }


    /**
     * 发送失败直接计 eventsLost（sidecar HDFS 报告负责事后审计）。
     * 已派发事件的失败回调（含关闭 flush 窗口）一律计 lost：abandoned 只统计关闭时
     * 队列残留（从未派发），与本计数不重叠，不存在重复计数——关闭窗口漏计会让
     * 真实丢失被健康判定误报 HEALTHY/RECOVERED
     */
    private void handleSendFailure() {
        health.incEventsLost();
    }


    /**
     * 快速中止（init 重试释放用），最多等 1s，放弃在途消息
     */
    public void closeFast() {
        try {
            producer.close(Duration.ofSeconds(1));
        } catch (Throwable e) {
            log.warn("Fast close kafka producer error: {}", e.getMessage());
        }
    }

    @Override
    public void close() {
        try {
            // close(Duration) 内部含 flush 且有硬超时，去掉冗余 flush 消除无超时阻塞点
            producer.close(Duration.ofSeconds(5));
        } catch (Throwable e) {
            log.warn("Close kafka producer error: {}", e.getMessage());
        }
        log.info("KafkaEventSink closed. sentOk={}, sentFailed={}",
                successCount.get(), failureCount.get());
    }

    public long getSuccessCount() {
        return successCount.get();
    }

    public long getFailureCount() {
        return failureCount.get();
    }
}
