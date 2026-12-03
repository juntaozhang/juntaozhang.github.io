package com.spark.monitor.util;

import org.apache.spark.SparkConf;

/**
 * Listener 配置项，全部通过 Spark 配置（spark-defaults.conf / --conf）传入，统一前缀
 * {@code spark.metrics.kafka.*}，无需额外配置文件，随应用分发。
 */
public final class MonitorConf {

    /**
     * 统一日志入口，避免方法内重复 LoggerFactory.getLogger 调用
     */
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(MonitorConf.class);

    public static final String PREFIX = "spark.metrics.kafka.";

    /**
     * Kafka bootstrap servers，必填
     */
    public static final String BOOTSTRAP_SERVERS = PREFIX + "bootstrap.servers";

    /**
     * 监控事件 topic，默认 spark-metrics-events
     */
    public static final String TOPIC = PREFIX + "topic";

    /**
     * 生产者 acks，默认 1；对数据可靠性要求高可设 all
     */
    public static final String ACKS = PREFIX + "acks";

    /**
     * 批量发送大小（字节），默认 32KB
     */
    public static final String BATCH_SIZE = PREFIX + "batch.size";

    /**
     * 累计多少毫秒的批次后发送，默认 200ms（延迟与吞吐的平衡）
     */
    public static final String LINGER_MS = PREFIX + "linger.ms";

    /**
     * linger.ms 默认值（钳制的回退值）
     */
    public static final long DEFAULT_LINGER_MS = 200L;

    /**
     * 发送缓冲区内存，默认 64MB
     */
    public static final String BUFFER_MEMORY = PREFIX + "buffer.memory";

    /**
     * 压缩方式，默认 lz4（CPU 开销低、压缩比好，Kafka 生态通用）
     */
    public static final String COMPRESSION = PREFIX + "compression.type";

    /**
     * 发送失败重试次数，默认 3
     */
    public static final String RETRIES = PREFIX + "retries";

    /**
     * Executor 心跳指标事件采样率。默认 1.0 全量；大集群可降到 0.1~0.3
     * 控制 executor_metrics 事件量（默认心跳 10s × executor 数 × active stage 数）。
     * 注意这是概率采样，每个 executor×stage 条目独立按概率保留。
     */
    public static final String EXECUTOR_METRICS_SAMPLE_RATE =
            PREFIX + "executor.metrics.sample.rate";


    /**
     * 初始化失败最大重试次数（后续事件触发重试），超过才永久 disabled
     */
    public static final String INIT_MAX_RETRIES = PREFIX + "init.max.retries";

    /**
     * 耗时分位数 reservoir 容量（固定内存，替代无界 list + 全量排序）
     */
    public static final String DURATION_RESERVOIR_SIZE = PREFIX + "duration.reservoir.size";

    /**
     * 静态信息总开关：environment（含全部 Spark/Hadoop 配置）、executor_added（资源信息）、
     * block_manager_added（存储资源）等静态事件默认不发送，打开后随其它事件一起发送。
     * 关注动态指标（job/stage/task/shuffle/资源健康）时保持 false，减少事件量与敏感信息泄露。
     */
    public static final String SEND_STATIC_INFO = PREFIX + "send.static.info";

    /**
     * environment 事件单独开关（默认关闭，受 send.static.info 嵌套控制：单独开启无效）。
     * 属性可能含敏感配置，发送前按键名脱敏（见 AbstractKafkaSparkListener.SENSITIVE_KEY_PARTS）
     */
    public static final String ENV_ENABLED = PREFIX + "environment.enabled";

    /**
     * 心跳间隔秒数，默认 30；&lt;=0 关闭心跳
     */
    public static final String HEARTBEAT_INTERVAL_SEC = PREFIX + "heartbeat.interval.sec";

    /**
     * stage 运行中进度/长尾快照上报周期（秒）；<=0 关闭该实时上报
     */
    public static final String STAGE_PROGRESS_INTERVAL_SEC = PREFIX + "stage.progress.interval.sec";

    /**
     * 任务耗时分位数集合（逗号分隔），默认 0.5,0.75,0.90,0.95,1.0；
     * 可按需配置为 Spark UI TaskMetricDistributions 口径的 0.0,0.25,0.5,0.75,1.0
     */
    public static final String TASK_DURATION_QUANTILES = PREFIX + "task.duration.quantiles";

    /**
     * 分位档默认值（单一档位源）：未配置/全非法时兜底，也是 StageTaskAccumulator
     * 无参视图的档位来源；与 README 配置表一致
     */
    public static final double[] DEFAULT_QUANTILES = {0.5, 0.75, 0.90, 0.95, 1.0};

    /**
     * 异步分发队列容量（事件先入队再由独立线程发 Kafka），默认 10000，满了丢最老事件
     */
    public static final String QUEUE_CAPACITY = PREFIX + "queue.capacity";

    /**
     * 应用结束时等待 Kafka 排空的最长时间（秒），默认 15。
     * 超时后队列中剩余事件全部放弃并补发一条 monitor_error，绝不拖慢/挂住 driver 关闭。
     */
    public static final String SHUTDOWN_DRAIN_TIMEOUT_SEC = PREFIX + "shutdown.drain.timeout.sec";

    /**
     * sidecar 报告写 HDFS/对象存储的硬超时（秒），防止远端 FS 挂起拖死 driver 退出
     */
    public static final String SIDECAR_WRITE_TIMEOUT_SEC = PREFIX + "sidecar.write.timeout.sec";

    /**
     * 同类 monitor_error 事件两次上报的最小间隔（秒），默认 30，防止 Kafka 故障时告警风暴
     */
    public static final String MONITOR_ERROR_MIN_INTERVAL_SEC =
            PREFIX + "monitor.error.min.interval.sec";


    /**
     * Sidecar 健康报告目录（方案 A）。留空（默认）时自动取 spark.eventLog.dir；
     * 两者都没有则不写报告。支持本地路径与 hdfs:// 等 Hadoop FileSystem 路径。
     */
    public static final String HEALTH_REPORT_DIR = PREFIX + "health.report.dir";

    /**
     * Sidecar 报告文件名后缀的前缀分组，默认空（文件名 {appId}.listener-health.json）
     */
    public static final String HEALTH_REPORT_FILENAME_PREFIX =
            PREFIX + "health.report.filename.prefix";

    private final SparkConf conf;

    public MonitorConf(SparkConf conf) {
        this.conf = conf;
    }

    public String getBootstrapServers() {
        return conf.get(BOOTSTRAP_SERVERS, "localhost:29092");
    }

    /**
     * 是否显式配置了 bootstrap.servers（用于区分"有意用默认"与"漏配"）
     */
    public boolean isBootstrapExplicitlyConfigured() {
        return conf.contains(BOOTSTRAP_SERVERS);
    }

    /**
     * 校验：仅当“显式配置(contains=true)但值为空白”才判配置错误并抛出，
     * 由上层 init catch 记 init_failed 并写 disabled sidecar 报告。
     * 未配置时 get(key,"") 也返回空串，必须用 contains 区分，避免误杀默认回退路径。
     */
    public void validateBootstrap() {
        if (conf.contains(BOOTSTRAP_SERVERS)
                && conf.get(BOOTSTRAP_SERVERS, "").trim().isEmpty()) {
            throw new IllegalArgumentException(
                    BOOTSTRAP_SERVERS + " is configured but empty; please set a valid Kafka broker list");
        }
    }

    public String getTopic() {
        return conf.get(TOPIC, "spark-metrics-events");
    }

    public String getAcks() {
        return conf.get(ACKS, "1");
    }

    public int getBatchSize() {
        return (int) conf.getLong(BATCH_SIZE, 32 * 1024L);
    }

    public long getLingerMs() {
        return conf.getLong(LINGER_MS, DEFAULT_LINGER_MS);
    }

    /**
     * linger.ms 合法性钳制（纯函数，供 KafkaEventSink 构造期调用）。
     *
     * <p>kafka 在 producer 构造期校验 {@code delivery.timeout >= linger + request.timeout}，
     * 越界（或负值）会抛 ConfigException 令初始化必败、监控静默 disabled。
     * 非法时回退 {@link #DEFAULT_LINGER_MS}，合法值原样返回（含边界相等）。</p>
     */
    public static long clampLingerMs(long lingerMs, long deliveryTimeoutMs, long requestTimeoutMs) {
        long maxLinger = deliveryTimeoutMs - requestTimeoutMs;
        if (lingerMs < 0 || lingerMs > maxLinger) {
            return DEFAULT_LINGER_MS;
        }
        return lingerMs;
    }

    public long getBufferMemory() {
        return conf.getLong(BUFFER_MEMORY, 64L * 1024L * 1024L);
    }

    public String getCompression() {
        return conf.get(COMPRESSION, "lz4");
    }

    public int getRetries() {
        return (int) conf.getLong(RETRIES, 3L);
    }

    public double getExecutorMetricsSampleRate() {
        double rate = conf.getDouble(EXECUTOR_METRICS_SAMPLE_RATE, 1.0);
        if (rate < 0.0) {
            return 0.0;
        }
        return Math.min(rate, 1.0);
    }

    public int getInitMaxRetries() {
        return Math.max(0, (int) conf.getLong(INIT_MAX_RETRIES, 3L));
    }


    public int getDurationReservoirSize() {
        return Math.max(10, (int) conf.getLong(DURATION_RESERVOIR_SIZE, 1024L));
    }


    /** 静态信息是否发送（总开关，默认关闭） */
    public boolean isStaticInfoEnabled() {
        return conf.getBoolean(SEND_STATIC_INFO, false);
    }

    /** environment 事件是否发送（受总开关控制，总开关关闭则一律不发） */
    public boolean isEnvEnabled() {
        return isStaticInfoEnabled() && conf.getBoolean(ENV_ENABLED, false);
    }

    /**
     * 按事件类型逐个开关：{@code spark.metrics.kafka.event.<eventType>.enabled}，默认 false。
     * 所有事件按类型显式开启才发送（集群统一开启建议写 spark-defaults.conf）；
     * 与专用开关叠加生效（如 executor_added 还需 send.static.info=true、
     * stage_progress 还需 stage.progress.interval.sec>0），全部满足才发送
     */
    public boolean isEventEnabled(String eventType) {
        return conf.getBoolean(PREFIX + "event." + eventType + ".enabled", false);
    }

    public long getHeartbeatIntervalSec() {
        return conf.getLong(HEARTBEAT_INTERVAL_SEC, 30L);
    }

    public long getStageProgressIntervalSec() {
        return conf.getLong(STAGE_PROGRESS_INTERVAL_SEC, 0L);
    }

    /**
     * 返回分位数数组。档位统一由 task.duration.quantiles 决定——未配置或全部非法时
     * 兜底 {@link #DEFAULT_QUANTILES}（单一档位源，无第二处默认值）
     */
    public double[] getTaskDurationQuantiles() {
        String raw = conf.get(TASK_DURATION_QUANTILES, null);
        if (raw == null) {
            return DEFAULT_QUANTILES.clone();
        }
        String[] parts = raw.split(",");
        java.util.List<Double> parsed = new java.util.ArrayList<>();
        for (String p : parts) {
            try {
                double v = Double.parseDouble(p.trim());
                if (v < 0.0 || v > 1.0) {
                    // 越界钳制到 [0,1]，Snapshot.getValue 只接受此范围
                    v = Math.max(0.0, Math.min(1.0, v));
                    LOG.warn("Quantile value out of [0,1], clamped to {}: {}", v, p.trim());
                }
                parsed.add(v);
            } catch (NumberFormatException e) {
                LOG.warn("Invalid quantile entry '{}' in {}, skipping", p.trim(), TASK_DURATION_QUANTILES);
            }
        }
        if (parsed.isEmpty()) {
            // 全部非法时兜底默认值，不杀整个监控
            LOG.warn("No valid quantiles in '{}', using defaults {}",
                    raw, java.util.Arrays.toString(DEFAULT_QUANTILES));
            return DEFAULT_QUANTILES.clone();
        }
        double[] q = new double[parsed.size()];
        for (int i = 0; i < q.length; i++) {
            q[i] = parsed.get(i);
        }
        return q;
    }


    public int getQueueCapacity() {
        return (int) conf.getLong(QUEUE_CAPACITY, 10_000L);
    }

    public long getShutdownDrainTimeoutSec() {
        // Java Thread.join(0)=永久等待！钳制 >=1ms，0/负值立即放弃排空
        // 默认 60s→15s。driver 退出最坏预算 ≈47s（分项合计）：heartbeat 与 stage-progress 调度各
        // awaitTermination(5s)（共 10s）+drain(15s)+drain超时分支告警(≤7s)+producer
        // close(5s)+sidecar(≤10s)。该预算 1:1 计入 SparkContext.stop()
        long v = conf.getLong(SHUTDOWN_DRAIN_TIMEOUT_SEC, 15L);
        return v <= 0 ? 1L : v;
    }

    public long getSidecarWriteTimeoutMs() {
        // 同上，t.join(0)=永久等待，钳制 >=1ms
        long v = conf.getLong(SIDECAR_WRITE_TIMEOUT_SEC, 10L) * 1000L;
        return v <= 0 ? 1L : v;
    }

    public long getMonitorErrorMinIntervalSec() {
        return conf.getLong(MONITOR_ERROR_MIN_INTERVAL_SEC, 30L);
    }


    /**
     * sidecar 报告输出目录：优先显式配置 health.report.dir，否则回退 spark.eventLog.dir。
     * 返回空串表示无可用目录（未启用 event log 且未显式配置），调用方应跳过写报告。
     */
    public String getHealthReportDir() {
        String explicit = conf.get(HEALTH_REPORT_DIR, "");
        if (explicit != null && !explicit.isEmpty()) {
            return explicit;
        }
        return conf.get("spark.eventLog.dir", "");
    }

    public String getHealthReportFilenamePrefix() {
        return conf.get(HEALTH_REPORT_FILENAME_PREFIX, "");
    }

    /**
     * 透传所有 spark.metrics.kafka.producer.* 到 Kafka Producer 原生参数
     */
    public String getProducerOverridesPrefix() {
        return PREFIX + "producer.";
    }
}
