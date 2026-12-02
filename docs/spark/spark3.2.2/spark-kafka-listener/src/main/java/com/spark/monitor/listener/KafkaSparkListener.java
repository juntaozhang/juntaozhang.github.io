package com.spark.monitor.listener;

import com.spark.monitor.model.EventType;
import com.spark.monitor.model.SparkMetricEvent;
import com.spark.monitor.sink.AsyncSinkDispatcher;
import com.spark.monitor.sink.EventSink;
import com.spark.monitor.sink.KafkaEventSink;
import com.spark.monitor.sink.ErrorEventEnqueuer;
import com.spark.monitor.sink.MonitorErrorHandler;
import com.spark.monitor.util.HealthReportWriter;
import com.spark.monitor.util.ListenerHealth;
import com.spark.monitor.util.HealthClassifier;
import com.spark.monitor.util.MetricsExtractor;
import com.spark.monitor.util.MonitorConf;
import com.spark.monitor.util.SqlEventParser;
import org.apache.hadoop.conf.Configuration;
import org.apache.spark.SparkConf;
import org.apache.spark.SparkEnv;
import org.apache.spark.TaskEndReason;
import org.apache.spark.ExceptionFailure;
import org.apache.spark.executor.ExecutorMetrics;
import org.apache.spark.executor.TaskMetrics;
import org.apache.spark.scheduler.SparkListener;
import org.apache.spark.scheduler.SparkListenerApplicationEnd;
import org.apache.spark.scheduler.SparkListenerApplicationStart;
import org.apache.spark.scheduler.SparkListenerBlockManagerAdded;
import org.apache.spark.scheduler.SparkListenerBlockManagerRemoved;
import org.apache.spark.scheduler.SparkListenerEnvironmentUpdate;
import org.apache.spark.scheduler.SparkListenerEvent;
import org.apache.spark.scheduler.SparkListenerExecutorExcluded;
import org.apache.spark.scheduler.SparkListenerExecutorUnexcluded;
import org.apache.spark.scheduler.SparkListenerNodeExcluded;
import org.apache.spark.scheduler.SparkListenerNodeUnexcluded;
import org.apache.spark.scheduler.SparkListenerUnpersistRDD;
import org.apache.spark.scheduler.SparkListenerExecutorAdded;
import org.apache.spark.scheduler.SparkListenerExecutorMetricsUpdate;
import org.apache.spark.scheduler.SparkListenerExecutorRemoved;
import org.apache.spark.scheduler.SparkListenerJobEnd;
import org.apache.spark.scheduler.SparkListenerJobStart;
import org.apache.spark.scheduler.SparkListenerStageCompleted;
import org.apache.spark.scheduler.SparkListenerStageSubmitted;
import org.apache.spark.scheduler.SparkListenerTaskEnd;
import org.apache.spark.scheduler.SparkListenerTaskStart;
import org.apache.spark.scheduler.JobFailed;
import org.apache.spark.scheduler.TaskInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import scala.Tuple2;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 通用 Spark 监控 Listener。
 *
 * <p>通过 {@code spark.extraListeners} 注册后，对任意 Spark 作业零侵入生效，覆盖：</p>
 * <ul>
 *   <li>应用 / Job / Stage / Task 的开始与结束事件；</li>
 *   <li>每个 Stage 的 Task 运行统计：成功失败、p50/p95/p99、长尾与倾斜分区；</li>
 *   <li>资源开销：peakExecutionMemory、spill、JVM 堆/非堆、GC、CPU；</li>
 *   <li>Shuffle 读写全量指标（字节、记录、block、fetch wait、落盘）；</li>
 *   <li>Executor 增减与心跳级资源指标、BlockManager 存储资源；</li>
 *   <li>环境信息（脱敏后的 Spark 属性）与周期性心跳保活。</li>
 * </ul>
 *
 * <p>所有事件以 JSON 异步写入 Kafka；监控链路任何异常都被隔离，不影响业务作业。</p>
 */
public class KafkaSparkListener extends SparkListener implements MonitorErrorHandler {

    private static final Logger log = LoggerFactory.getLogger(KafkaSparkListener.class);

    private static final List<String> SENSITIVE_KEY_PARTS =
            Arrays.asList("password", "secret", "token", "credential", "access.key");

    private volatile boolean initialized = false;
    private volatile boolean disabled = false;

    private MonitorConf monitorConf;
    private EventSink sink;
    private KafkaEventSink kafkaSink;
    /**
     * 监控组件自监控状态（计数/最近错误/健康快照）
     */
    private final ListenerHealth health = new ListenerHealth();

    private String appId = "unknown";
    private String appAttemptId = "";
    private String appName = "unknown";
    private String sparkUser = "";
    private String master = "";
    private String deployMode = "";
    private String driverHost = "";
    private long appStartTime = 0L;

    /** stageId -> 该 stage 的 task 实时累加器 */
    /**
     * L8: 防御性上限，正常路径 stage 完成即 remove，上限只兜底事件缺失导致的无界增长
     */
    private static final int MAX_TRACKED_STAGES = 2_000;
    private static final int MAX_TRACKED_SQL = 10_000;
    private final Map<Integer, StageTaskAccumulator> stageAccumulators = new ConcurrentHashMap<>();

    /**
     * SQL executionId -> 开始时间，用于在 end 事件计算 SQL 运行时长
     */
    private final Map<Long, Long> sqlStartTimes = new ConcurrentHashMap<>();

    private final AtomicLong totalJobs = new AtomicLong();
    private final AtomicLong failedJobs = new AtomicLong();
    private final AtomicLong totalStages = new AtomicLong();
    private final AtomicLong totalTasks = new AtomicLong();

    private ScheduledExecutorService heartbeatExecutor;
    /**
     * stage 运行中进度/长尾快照调度器
     */
    private ScheduledExecutorService stageProgressExecutor;

    /**
     * C 方案: 固定前缀日志标记，便于日志采集（ELK/Loki/grep）检索 listener 真实结局
     */
    public static final String HEALTH_LOG_PREFIX = "SPARK_LISTENER_HEALTH";
    /**
     * 关闭排空结果，供 sidecar 报告记录
     */
    private volatile boolean shutdownDrained = false;
    private volatile long shutdownDrainTimeoutMs = -1L;
    private volatile long shutdownAbandoned = 0L;
    private volatile long initTimeMs = 0L;
    /**
     * L6: 缓存 reservoir 容量，避免 getOrCreateAccumulator 每次解析 SparkConf
     */
    private volatile int cachedReservoirSize = 1024;
    /**
     * M4: 初始化重试状态（仅事件总线单线程访问，volatile 保证可见性）
     */
    private volatile int initAttempts = 0;
    /**
     * R6: 初始化是否曾成功（sink 建立），用于区分 INIT_INCOMPLETE 与 DEGRADED
     */
    private volatile boolean initSucceeded = false;
    private volatile long lastInitAttemptMs = 0L;
    private volatile SparkConf sparkConf;

    /**
     * 保证每个 JVM（app attempt 实例）只写一次 sidecar 报告，避免重复/多文件
     */
    private final java.util.concurrent.atomic.AtomicBoolean sidecarWritten =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile String sidecarReportPath = null;
    /**
     * M3: executor 心跳指标采样观测计数（入 sidecar 报告，供评估采样是否过激）
     */
    private final java.util.concurrent.atomic.AtomicLong executorMetricsSeen =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong executorMetricsKept =
            new java.util.concurrent.atomic.AtomicLong();
    /**
     * 报告文件名使用的 appId。YARN/K8s 的 appId 全局唯一，原样使用；
     * local 模式 appId 为 local-<毫秒>，同机并发会同毫秒撞名，追加 JVM 内固定的短 UUID 消歧
     * （同一 JVM 内多次写仍指向同一文件）。报告正文始终保留 Spark 原始 appId 字段。
     */
    private volatile String reportFileAppId = null;

    /**
     * 计算用于文件命名的确定性 appId（JVM 内只算一次，保证覆盖写同一文件）
     */
    private synchronized String resolveReportFileAppId() {
        if (reportFileAppId != null) {
            return reportFileAppId;
        }
        String id = appId;
        if (id == null || id.isEmpty() || "unknown".equals(id)) {
            id = "unknown-" + Integer.toHexString(System.identityHashCode(this));
        } else if (id.startsWith("local-")) {
            // 仅 local 测试模式消歧；集群模式 application_xxx 全局唯一，不加后缀
            String suffix = java.util.UUID.randomUUID().toString().substring(0, 8);
            id = id + "-" + suffix;
        }
        reportFileAppId = id;
        return id;
    }

    // ------------------------------------------------------------------
    // Spark 通过无参构造反射实例化 extraListeners，初始化延迟到首个事件
    // ------------------------------------------------------------------
    public KafkaSparkListener() {
    }

    private synchronized void ensureInitialized() {
        if (initialized || disabled) {
            return;
        }
        SparkEnv env = SparkEnv.get();
        if (env == null || env.conf() == null) {
            // 极早期事件，等下一个事件再初始化
            return;
        }
        // M4: 退避——距上次失败不足 backoffMs 则跳过本次事件触发的重试（由后续事件再试）
        if (initAttempts > 0 && lastInitAttemptMs > 0) {
            long backoffMs = Math.min(30_000L, 1_000L * (1L << Math.min(initAttempts, 5)));
            if (System.currentTimeMillis() - lastInitAttemptMs < backoffMs) {
                return;
            }
        }
        initAttempts++;
        lastInitAttemptMs = System.currentTimeMillis();
        SparkConf conf = env.conf();
        this.sparkConf = conf;
        // 配置与基础字段先建立（不依赖 Kafka），保证后续任何失败路径都能写 sidecar 报告
        this.monitorConf = new MonitorConf(conf);
        this.master = conf.get("spark.master", "");
        this.deployMode = conf.get("spark.submit.deployMode", "");
        this.driverHost = conf.get("spark.driver.host", "");
        this.appAttemptId = conf.get("spark.app.attempt.id", "");
        this.appId = conf.getAppId();
        this.appName = conf.get("spark.app.name", "unknown");

        try {
            // L11: 显式配空直接 fail（抛异常走本 catch → init_failed + sidecar 留痕）；
            // 未配置用默认值时强 WARN。必须在 try 内，否则异常会逃逸到 Spark 事件队列
            this.monitorConf.validateBootstrap();
            if (!this.monitorConf.isBootstrapExplicitlyConfigured()) {
                log.warn("{} {} not explicitly set, falling back to default {} — verify this is intended",
                        HEALTH_LOG_PREFIX, MonitorConf.BOOTSTRAP_SERVERS,
                        this.monitorConf.getBootstrapServers());
            }
            // 1) 底层 Kafka sink，注入健康状态与错误处理器
            this.kafkaSink = new KafkaEventSink(monitorConf, conf, health, this);
            // 2) 异步队列隔离: 即使 Kafka 不可用，事件线程也只做非阻塞入队
            AsyncSinkDispatcher dispatcher = new AsyncSinkDispatcher(
                    kafkaSink, monitorConf.getQueueCapacity(), health, this);
            this.sink = dispatcher;
            // 回注错误入队器，打破 sink<->dispatcher 循环依赖；
            // 此后 KafkaEventSink 的运行期失败把 monitor_error 异步送入 dispatcher 错误队列
            this.kafkaSink.setErrorEnqueuer(dispatcher);
            startHeartbeatIfNeeded();
            startStageProgressReporter();
            this.cachedReservoirSize = monitorConf.getDurationReservoirSize();
            this.initialized = true;
            this.initSucceeded = true;
            this.initTimeMs = System.currentTimeMillis();
            log.info("{} action=init_success appId={} bootstrap={} topic={} version={}",
                    HEALTH_LOG_PREFIX, appId, monitorConf.getBootstrapServers(),
                    monitorConf.getTopic(), HealthReportWriter.LISTENER_VERSION);
        } catch (Throwable t) {
            // 监控初始化失败绝不允许拖垮作业。M4: 有限重试，不立即永久 disabled
            int maxRetries = monitorConf != null ? monitorConf.getInitMaxRetries() : 3;
            // 确定性配置错误（参数非法）重试无意义，直接判定失败；网络/连接类异常才走有限重试
            boolean nonRetryable = t instanceof IllegalArgumentException;
            boolean giveUp = nonRetryable || initAttempts > maxRetries;
            health.recordError("init_failed", t.getClass().getName() + ": " + t.getMessage(),
                    0L);
            if (!giveUp) {
                // 可重试：记录但不 disable，下次事件（退避后）再试，监控有机会自愈
                log.warn("{} action=init_retry appId={} attempt={}/{} err={}: {} (job unaffected)",
                        HEALTH_LOG_PREFIX, appId, initAttempts, maxRetries,
                        t.getClass().getSimpleName(), t.getMessage());
                // R2: 释放本次失败已构造的 producer/dispatcher 线程，避免重试累积资源泄漏
                releaseInitResources();
                return;
            }
            // 最终失败也要释放本次已构造的资源（sidecar 不依赖它们）
            releaseInitResources();
            // 重试耗尽：永久禁用并留持久化痕迹
            disabled = true;
            health.setDisabled(true);
            log.error("{} action=init_failed appId={} retries={} err={}: {} (monitoring disabled, job unaffected)",
                    HEALTH_LOG_PREFIX, appId, maxRetries, t.getClass().getName(), t.getMessage(), t);
            try {
                // 即使初始化失败也写 sidecar 报告（disabled=true），避免监控整体失效却无持久化痕迹
                this.initFailureReason = t.getClass().getName() + ": " + t.getMessage();
                String p = callWithTimeout("sidecar-write",
                        monitorConf != null ? monitorConf.getSidecarWriteTimeoutMs() : 10_000L,
                        this::writeSidecarReport);
                log.error("{} action=init_failure_report path={}", HEALTH_LOG_PREFIX,
                        p == null ? "(not-written)" : p);
            } catch (Throwable ignore) {
                // 自监控兜底也失败时只保留日志
            }
        }
    }

    /**
     * 初始化失败原因，写入 sidecar 报告；正常运行为 null
     */
    private volatile String initFailureReason = null;

    /** 在独立守护线程执行任务并限时，超时放弃；任何异常只记日志，绝不影响关闭流程 */
    /**
     * P1: 带返回值的限时执行，用于 sidecar 写 HDFS/对象存储等可能无界阻塞的调用
     */
    private <T> T callWithTimeout(String name, long timeoutMs, java.util.concurrent.Callable<T> task) {
        java.util.concurrent.atomic.AtomicReference<T> result =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                result.set(task.call());
            } catch (Throwable th) {
                log.warn("{} {} task error: {}", HEALTH_LOG_PREFIX, name, th.getMessage());
            }
        }, "spark-kafka-listener-" + name);
        t.setDaemon(true);
        t.start();
        try {
            t.join(timeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (t.isAlive()) {
            // 不 interrupt 在途 FS IO（与 dispatcher 策略一致），daemon 线程不挡 JVM 退出
            log.warn("{} {} timed out after {}ms, abandon sidecar write",
                    HEALTH_LOG_PREFIX, name, timeoutMs);
            return null;
        }
        return result.get();
    }

    private void runWithTimeout(String name, long timeoutMs, Runnable task) {
        Thread t = new Thread(task, "spark-kafka-listener-" + name);
        t.setDaemon(true);
        t.start();
        try {
            t.join(timeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (t.isAlive()) {
            log.warn("{} {} timed out after {}ms, abandon", HEALTH_LOG_PREFIX, name, timeoutMs);
        }
    }

    /**
     * R2: 初始化失败/重试前释放已构造的 sink 资源。
     * KafkaEventSink.close() 限时关闭 producer（最多 5s），dispatcher.close() 停 worker 线程；
     * 任何异常都吞掉，保证不影响重试与作业本身。
     */
    private void releaseInitResources() {
        try {
            if (sink != null) {
                // 用极短超时，仅停 worker，不做完整 drain（本次初始化本就失败）
                if (sink instanceof AsyncSinkDispatcher) {
                    // R2: 快速中止，不能用 close(0)（Thread.join(0) 会永久等待）
                    ((AsyncSinkDispatcher) sink).abort();
                } else {
                    sink.close();
                }
            } else if (kafkaSink != null) {
                kafkaSink.close();
            }
        } catch (Throwable rel) {
            log.warn("{} release init resource error: {}", HEALTH_LOG_PREFIX, rel.getMessage());
        } finally {
            this.sink = null;
            this.kafkaSink = null;
        }
    }


    /**
     * 初始化失败时在 sidecar 报告中留痕
     */

    // ------------------------------------------------------------------
    // MonitorErrorHandler: 监控组件自身故障的统一出口（限频 + 直发 + 落盘）
    // ------------------------------------------------------------------
    @Override
    public void onMonitorError(String errorType, String message, Map<String, Object> extra) {
        // H2 修复：运行期（事件总线/dispatcher 线程）只做限频 + 非阻塞入错误队列，
        // 不做任何同步 Kafka/磁盘 IO，避免反向压垮 Spark ListenerBus
        try {
            long minIntervalMs = monitorConf != null
                    ? monitorConf.getMonitorErrorMinIntervalSec() * 1000L : 30_000L;
            if (!health.recordError(errorType, message, minIntervalMs)) {
                return;
            }
            SparkMetricEvent err = buildMonitorErrorEvent(errorType, message, extra);
            if (sink instanceof ErrorEventEnqueuer) {
                ((ErrorEventEnqueuer) sink).enqueueError(err);
            } else if (kafkaSink != null) {
                kafkaSink.send(err);
            }
        } catch (Throwable t) {
            log.warn("Enqueue monitor_error failed: {}", t.getMessage());
        }
    }

    @Override
    public void onMonitorErrorSync(String errorType, String message, Map<String, Object> extra) {
        // 仅 shutdown 阶段调用：允许带超时的同步直发，受关闭总预算兜底
        try {
            health.recordError(errorType, message, 0L);
            SparkMetricEvent err = buildMonitorErrorEvent(errorType, message, extra);
            if (kafkaSink != null) {
                kafkaSink.sendDirect(err);
            }
        } catch (Throwable t) {
            log.warn("Emit sync monitor_error failed: {}", t.getMessage());
        }
    }

    private SparkMetricEvent buildMonitorErrorEvent(String errorType, String message,
                                                    Map<String, Object> extra) {
        SparkMetricEvent err = baseEvent(EventType.MONITOR_ERROR);
        err.addField("errorType", errorType)
                .addField("message", message)
                .addField("health", health.snapshot());
        if (extra != null) {
            err.addFields(extra);
        }
        return err;
    }

    /**
     * stage 运行中进度/长尾快照：周期性遍历活跃 stage 的内存累积器，发 stage_progress 事件，
     * 让长尾在 stage 结束前就能被实时感知。仅在有活跃 stage 时发消息，避免空转事件。
     */
    private void startStageProgressReporter() {
        long intervalSec = monitorConf.getStageProgressIntervalSec();
        if (intervalSec <= 0) {
            return;
        }
        stageProgressExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread th = new Thread(r, "spark-kafka-listener-stage-progress");
            th.setDaemon(true);
            return th;
        });
        final double[] quantiles = monitorConf.getTaskDurationQuantiles();
        stageProgressExecutor.scheduleAtFixedRate(() -> {
            try {
                if (stageAccumulators.isEmpty()) {
                    return;
                }
                for (Map.Entry<Integer, StageTaskAccumulator> entry : stageAccumulators.entrySet()) {
                    Map<String, Object> snap = entry.getValue().progressSnapshot(quantiles);
                    SparkMetricEvent e = baseEvent(EventType.STAGE_PROGRESS);
                    e.addField("snapshotTime", System.currentTimeMillis());
                    e.addFields(snap);
                    emit(e);
                }
            } catch (Throwable t) {
                log.warn("Stage progress report failed: {}", t.getMessage());
            }
        }, intervalSec, intervalSec, TimeUnit.SECONDS);
    }

    private void startHeartbeatIfNeeded() {
        long intervalSec = monitorConf.getHeartbeatIntervalSec();
        if (intervalSec <= 0) {
            return;
        }
        heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread th = new Thread(r, "spark-kafka-listener-heartbeat");
            th.setDaemon(true);
            return th;
        });
        heartbeatExecutor.scheduleAtFixedRate(() -> {
            try {
                SparkMetricEvent hb = baseEvent(EventType.HEARTBEAT);
                hb.addField("uptimeMs", System.currentTimeMillis() - appStartTime)
                        .addField("totalJobs", totalJobs.get())
                        .addField("totalStages", totalStages.get())
                        .addField("totalTasks", totalTasks.get())
                        .addField("activeStages", stageAccumulators.size())
                        // 自监控健康快照: 下游据此判断 listener 是否正常工作
                        .addField("listenerHealth", health.snapshot());
                sink.send(hb);
            } catch (Throwable t) {
                log.warn("Heartbeat send failed: {}", t.getMessage());
            }
        }, intervalSec, intervalSec, TimeUnit.SECONDS);
    }

    /**
     * P4: 回调统一兜底模板。Spark 的 NonFatal 只捕获 Exception，但 Error
     * （LinkageError/StackOverflowError 等）若从 listener 逃逸，会被
     * AsyncEventQueue 的 tryOrStopSparkContext 捕获后 stop 整个 SparkContext
     * = 杀掉用户 job。safeRun 用 catch(Throwable) 把 Error 也拦下。
     */
    private void safeRun(String eventName, Runnable body) {
        try {
            body.run();
        } catch (Throwable t) {
            log.warn("{} listener handle {} failed (isolated, job unaffected): {}",
                    HEALTH_LOG_PREFIX, eventName, t.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 应用级
    // ------------------------------------------------------------------
    @Override
    public void onApplicationStart(SparkListenerApplicationStart event) {
        safeRun("onApplicationStart", () -> {
            ensureInitialized();
            if (!ready()) {
                return;
            }
            if (event.appId().isDefined()) {
                this.appId = event.appId().get();
            }
            this.appName = event.appName();
            this.sparkUser = event.sparkUser();
            this.appStartTime = event.time();

            SparkMetricEvent e = baseEvent(EventType.APP_START);
            e.addField("appName", appName)
                    .addField("sparkUser", sparkUser)
                    .addField("startTime", event.time())
                    .addField("master", master)
                    .addField("deployMode", deployMode)
                    .addField("driverHost", driverHost);
            emit(e);

        });
    }

    @Override
    public void onApplicationEnd(SparkListenerApplicationEnd event) {
        safeRun("onApplicationEnd", () -> {
            if (!ready()) {
                // 初始化失败/重试未耗尽：不发事件，但仍尝试写一份 sidecar 健康报告留痕，
                // 避免该应用在持久化层面"静默无监控"（M4 覆盖缺口）
                try {
                    if (monitorConf != null && initAttempts > 0) {
                        this.initFailureReason = this.initFailureReason != null ? this.initFailureReason
                                : ("initialization not completed after " + initAttempts + " attempt(s)");
                        callWithTimeout("sidecar-write",
                                monitorConf != null ? monitorConf.getSidecarWriteTimeoutMs() : 10_000L,
                                this::writeSidecarReport);
                    }
                } catch (Throwable ignore) {
                    // 报告失败不阻塞 driver 关闭
                }
                return;
            }
            SparkMetricEvent e = baseEvent(EventType.APP_END);
            e.addField("endTime", event.time())
                    .addField("durationMs", event.time() - appStartTime)
                    .addField("totalJobs", totalJobs.get())
                    .addField("totalStages", totalStages.get())
                    .addField("totalTasks", totalTasks.get())
                    .addField("listenerHealth", health.snapshot());
            emit(e);
            // 严格限时关闭: 超时丢弃剩余事件并补发 monitor_error，绝不让监控拖住作业退出
            shutdown();

        });
    }

    // ------------------------------------------------------------------
    // Job 级
    // ------------------------------------------------------------------
    @Override
    public void onJobStart(SparkListenerJobStart event) {
        safeRun("onJobStart", () -> {
            ensureInitialized();
            if (!ready()) {
                return;
            }
            totalJobs.incrementAndGet();
            SparkMetricEvent e = baseEvent(EventType.JOB_START);
            List<Map<String, Object>> stages = new ArrayList<>();
            event.stageInfos().foreach(si -> {
                stages.add(MetricsExtractor.stageInfoMap(si));
                return null;
            });
            e.addField("jobId", event.jobId())
                    .addField("submissionTime", event.time())
                    .addField("stageIds",
                            scala.collection.JavaConverters.seqAsJavaList(event.stageIds()))
                    .addField("stageCount", stages.size())
                    .addField("stages", stages);
            emit(e);

        });
    }

    @Override
    public void onJobEnd(SparkListenerJobEnd event) {
        safeRun("onJobEnd", () -> {
            if (!ready()) {
                return;
            }
            SparkMetricEvent e = baseEvent(EventType.JOB_END);
            String resultName = event.jobResult().getClass().getSimpleName();
            if (resultName.endsWith("$")) {
                // Scala 单例 object 的类名带 $，去掉后更干净（JobSucceeded$ -> JobSucceeded）
                resultName = resultName.substring(0, resultName.length() - 1);
            }
            e.addField("jobId", event.jobId())
                    .addField("completionTime", event.time())
                    .addField("result", resultName);

            // JobFailed 携带 Java Exception，JobSucceeded 无异常字段
            if (event.jobResult() instanceof JobFailed) {
                Exception ex = ((JobFailed) event.jobResult()).exception();
                // 业务作业失败计数：与监控通道故障完全独立，不触碰 monitorErrorCount
                failedJobs.incrementAndGet();
                e.addField("failed", true)
                        .addField("exceptionClass", ex.getClass().getName())
                        .addField("exceptionMessage", ex.getMessage());
            } else {
                e.addField("failed", false);
            }
            emit(e);

        });
    }

    /**
     * R4: 统一的 accumulator 获取/创建入口，两处调用共用 MAX_TRACKED_STAGES 容量保护，
     * 防止 stageCompleted 缺失等异常路径下 stageAccumulators 无界增长。
     * 达到上限时返回 null，调用方应跳过本次统计。
     */
    private StageTaskAccumulator getOrCreateAccumulator(int stageId, int numTasks) {
        StageTaskAccumulator existing = stageAccumulators.get(stageId);
        if (existing != null) {
            return existing;
        }
        if (stageAccumulators.size() >= MAX_TRACKED_STAGES) {
            log.warn("{} stageAccumulators reached cap {}, skip tracking stage {}",
                    HEALTH_LOG_PREFIX, MAX_TRACKED_STAGES, stageId);
            return null;
        }
        return stageAccumulators.computeIfAbsent(stageId,
                id -> new StageTaskAccumulator(id, numTasks, cachedReservoirSize));
    }

    // ------------------------------------------------------------------
    // Stage 级
    // ------------------------------------------------------------------
    @Override
    public void onStageSubmitted(SparkListenerStageSubmitted event) {
        safeRun("onStageSubmitted", () -> {
            ensureInitialized();
            if (!ready()) {
                return;
            }
            totalStages.incrementAndGet();
            int stageId = event.stageInfo().stageId();
            StageTaskAccumulator acc0 = getOrCreateAccumulator(stageId, event.stageInfo().numTasks());
            if (acc0 == null) {
                return;
            }

            SparkMetricEvent e = baseEvent(EventType.STAGE_START);
            e.addFields(MetricsExtractor.stageInfoMap(event.stageInfo()));
            emit(e);

        });
    }

    @Override
    public void onStageCompleted(SparkListenerStageCompleted event) {
        safeRun("onStageCompleted", () -> {
            if (!ready()) {
                return;
            }
            int stageId = event.stageInfo().stageId();

            // 1) Stage 结束事件: Spark 自身聚合的全量 task 指标（含 shuffle/spill/内存）
            SparkMetricEvent end = baseEvent(EventType.STAGE_END);
            end.addFields(MetricsExtractor.stageInfoMap(event.stageInfo()));
            end.addFields(MetricsExtractor.stageAggregatedMetrics(event.stageInfo()));
            emit(end);

            // 2) 本 Listener 实时统计的 task 分布摘要（分位数/倾斜/locality/失败原因）
            StageTaskAccumulator acc = stageAccumulators.remove(stageId);
            if (acc != null) {
                SparkMetricEvent tm = baseEvent(EventType.STAGE_TASK_METRICS);
                tm.addFields(acc.summary());
                emit(tm);
            }

        });
    }

    // ------------------------------------------------------------------
    // Task 级
    // ------------------------------------------------------------------
    @Override
    public void onTaskStart(SparkListenerTaskStart event) {
        safeRun("onTaskStart", () -> {
            totalTasks.incrementAndGet();
            try {
                StageTaskAccumulator acc = stageAccumulators.get(event.stageId());
                if (acc != null) {
                    acc.recordTaskStart(event.taskInfo().index(), event.taskInfo().attemptNumber(), event.taskInfo().launchTime());
                }
            } catch (Throwable ignore) {
            }

        });
    }

    @Override
    public void onTaskEnd(SparkListenerTaskEnd event) {
        safeRun("onTaskEnd", () -> {
            if (!ready()) {
                return;
            }
            int stageId = event.stageId();
            StageTaskAccumulator acc = getOrCreateAccumulator(stageId, -1);
            if (acc == null) {
                return;
            }

            TaskInfo info = event.taskInfo();
            TaskMetrics metrics = event.taskMetrics();
            TaskEndReason reason = event.reason();

            // ExceptionFailure 携带任务失败的类名与描述（exception 实例可能因不可序列化而为空）
            String failureClass;
            String failureMessage = null;
            if (reason instanceof ExceptionFailure) {
                ExceptionFailure ef = (ExceptionFailure) reason;
                failureClass = ef.className();
                failureMessage = ef.description();
            } else {
                failureClass = reason.getClass().getName();
            }
            acc.recordTaskEnd(info, metrics, failureClass);

            // FetchFailed 等 shuffle 故障单独发事件，便于下游实时告警（基于原始类名判断）
            String reasonName = reason.getClass().getSimpleName();
            if (MetricsExtractor.isShuffleFailureClass(failureClass)
                    || reasonName.contains("FetchFailed")) {
                SparkMetricEvent sf = baseEvent(EventType.SHUFFLE_FETCH_FAILURE);
                sf.addField("stageId", stageId)
                        .addField("stageAttemptId", event.stageAttemptId())
                        .addField("shuffleFailure", true)
                        .addField("reason", reasonName)
                        .addField("failureClass", failureClass)
                        .addField("failureMessage", failureMessage)
                        .addField("task", MetricsExtractor.taskInfoMap(info));
                emit(sf);
            }

        });
    }

    // ------------------------------------------------------------------
    // Executor / 资源
    // ------------------------------------------------------------------
    @Override
    public void onExecutorAdded(SparkListenerExecutorAdded event) {
        safeRun("onExecutorAdded", () -> {
            ensureInitialized();
            if (!ready()) {
                return;
            }
            SparkMetricEvent e = baseEvent(EventType.EXECUTOR_ADDED);
            e.addField("executorId", event.executorId())
                    .addField("host", event.executorInfo().executorHost())
                    .addField("totalCores", event.executorInfo().totalCores())
                    .addField("resourceProfileId", event.executorInfo().resourceProfileId())
                    .addField("logUrls",
                            scala.collection.JavaConverters.mapAsJavaMapConverter(
                                    event.executorInfo().logUrlMap()).asJava());
            emit(e);

        });
    }

    @Override
    public void onExecutorRemoved(SparkListenerExecutorRemoved event) {
        safeRun("onExecutorRemoved", () -> {
            if (!ready()) {
                return;
            }
            SparkMetricEvent e = baseEvent(EventType.EXECUTOR_REMOVED);
            e.addField("executorId", event.executorId())
                    .addField("reason", event.reason());
            emit(e);

        });
    }

    @Override
    public void onExecutorMetricsUpdate(SparkListenerExecutorMetricsUpdate event) {
        safeRun("onExecutorMetricsUpdate", () -> {
            if (!ready()) {
                return;
            }
            // Spark 3.2: 事件结构为 execId + executorUpdates: Map[(stageId, stageAttempt), ExecutorMetrics]
            // 每个心跳可能包含多个 stage 的峰值指标，逐条展开上报
            scala.collection.Map<Tuple2<Object, Object>, ExecutorMetrics> updates =
                    event.executorUpdates();
            if (updates == null || updates.isEmpty()) {
                return;
            }
            // M3: 按配置概率采样 executor×stage 心跳条目，控制大集群事件量；
            // rate>=1 全量，rate<=0 全关。每个条目独立采样
            final double rate = monitorConf != null
                    ? monitorConf.getExecutorMetricsSampleRate() : 1.0;
            final java.util.concurrent.atomic.AtomicInteger kept =
                    new java.util.concurrent.atomic.AtomicInteger();
            final java.util.concurrent.atomic.AtomicInteger seen =
                    new java.util.concurrent.atomic.AtomicInteger();
            scala.collection.JavaConverters.mapAsJavaMapConverter(updates).asJava()
                    .forEach((key, em) -> {
                        try {
                            seen.incrementAndGet();
                            if (rate < 1.0 && Math.random() >= rate) {
                                return;
                            }
                            SparkMetricEvent e = baseEvent(EventType.EXECUTOR_METRICS);
                            e.addField("executorId", event.execId())
                                    .addField("stageId", key._1())
                                    .addField("stageAttemptId", key._2())
                                    .addField("sampleRate", rate)
                                    .addFields(MetricsExtractor.executorMetricsMap(em));
                            emit(e);
                            kept.incrementAndGet();
                        } catch (Throwable t) {
                            log.warn("Build executor metrics event failed: {}", t.getMessage());
                        }
                    });
            executorMetricsSeen.addAndGet(seen.get());
            executorMetricsKept.addAndGet(kept.get());

        });
    }

    @Override
    public void onBlockManagerAdded(SparkListenerBlockManagerAdded event) {
        safeRun("onBlockManagerAdded", () -> {
            ensureInitialized();
            if (!ready()) {
                return;
            }
            SparkMetricEvent e = baseEvent(EventType.BLOCK_MANAGER_ADDED);
            e.addField("blockManager", true)
                    .addField("blockManagerId", event.blockManagerId().toString())
                    .addField("host", event.blockManagerId().host())
                    .addField("executorId", event.blockManagerId().executorId())
                    .addField("maxMemBytes", event.maxMem())
                    .addField("maxOnHeapMemBytes",
                            event.maxOnHeapMem().isDefined() ? event.maxOnHeapMem().get() : null)
                    .addField("maxOffHeapMemBytes",
                            event.maxOffHeapMem().isDefined() ? event.maxOffHeapMem().get() : null);
            emit(e);

        });
    }

    @Override
    public void onBlockManagerRemoved(SparkListenerBlockManagerRemoved event) {
        safeRun("onBlockManagerRemoved", () -> {
            if (!ready()) {
                return;
            }
            // BlockManager 注销意味着该节点的缓存/Shuffle 服务能力丢失，集群存储健康信号
            SparkMetricEvent e = baseEvent(EventType.BLOCK_MANAGER_REMOVED);
            e.addField("blockManagerId", event.blockManagerId().toString())
                    .addField("host", event.blockManagerId().host())
                    .addField("executorId", event.blockManagerId().executorId())
                    .addField("time", event.time());
            emit(e);

        });
    }

    // ------------------------------------------------------------------
    // 集群健康: executor / 节点排除（黑名单）与恢复 —— 直接反映可用资源收缩
    // ------------------------------------------------------------------
    @Override
    public void onExecutorExcluded(SparkListenerExecutorExcluded event) {
        safeRun("onExecutorExcluded", () -> {
            if (!ready()) {
                return;
            }
            SparkMetricEvent e = baseEvent(EventType.EXECUTOR_EXCLUDED);
            e.addField("executorId", event.executorId())
                    .addField("taskFailures", event.taskFailures())
                    .addField("time", event.time());
            emit(e);

        });
    }

    @Override
    public void onExecutorUnexcluded(SparkListenerExecutorUnexcluded event) {
        safeRun("onExecutorUnexcluded", () -> {
            if (!ready()) {
                return;
            }
            SparkMetricEvent e = baseEvent(EventType.EXECUTOR_UNEXCLUDED);
            e.addField("executorId", event.executorId()).addField("time", event.time());
            emit(e);

        });
    }

    @Override
    public void onNodeExcluded(SparkListenerNodeExcluded event) {
        safeRun("onNodeExcluded", () -> {
            if (!ready()) {
                return;
            }
            SparkMetricEvent e = baseEvent(EventType.NODE_EXCLUDED);
            e.addField("hostId", event.hostId())
                    .addField("executorFailures", event.executorFailures())
                    .addField("time", event.time());
            emit(e);

        });
    }

    @Override
    public void onNodeUnexcluded(SparkListenerNodeUnexcluded event) {
        safeRun("onNodeUnexcluded", () -> {
            if (!ready()) {
                return;
            }
            SparkMetricEvent e = baseEvent(EventType.NODE_UNEXCLUDED);
            e.addField("hostId", event.hostId()).addField("time", event.time());
            emit(e);

        });
    }

    @Override
    public void onUnpersistRDD(SparkListenerUnpersistRDD event) {
        safeRun("onUnpersistRDD", () -> {
            if (!ready()) {
                return;
            }
            // 缓存被驱逐/释放: 后续引用该 RDD 的作业将触发重算，是缓存健康的重要信号
            SparkMetricEvent e = baseEvent(EventType.RDD_UNPERSIST);
            e.addField("rddId", event.rddId());
            emit(e);

        });
    }

    // ------------------------------------------------------------------
    // Spark SQL 事件（spark-sql 在 classpath 时由 onOtherEvent 反射接入）
    // ------------------------------------------------------------------
    @Override
    public void onOtherEvent(SparkListenerEvent event) {
        safeRun("onOtherEvent", () -> {
            if (!ready()) {
                return;
            }
            String sqlType = SqlEventParser.sqlEventType(event);
            if (sqlType == null) {
                return;
            }
            try {
                Map<String, Object> fields = SqlEventParser.parse(event);
                if ("sql_execution_start".equals(sqlType)) {
                    Object id = fields.get("executionId");
                    if (id instanceof Long) {
                        // P3: 容量守卫，防止 SQL end 缺失/长流作业下 sqlStartTimes 无界增长
                        if (sqlStartTimes.size() >= MAX_TRACKED_SQL && !sqlStartTimes.containsKey(id)) {
                            Long oldest = sqlStartTimes.keySet().stream()
                                    .min(Long::compareTo).orElse(null);
                            if (oldest != null) {
                                sqlStartTimes.remove(oldest);
                                health.incSqlTrackingEvicted();
                                log.warn("{} sqlStartTimes reached cap {}, evict executionId {}",
                                        HEALTH_LOG_PREFIX, MAX_TRACKED_SQL, oldest);
                            }
                        }
                        sqlStartTimes.put((Long) id, System.currentTimeMillis());
                    }
                    SparkMetricEvent e = baseEvent(EventType.SQL_EXECUTION_START);
                    e.addFields(fields);
                    emit(e);
                } else {
                    SparkMetricEvent e = baseEvent(EventType.SQL_EXECUTION_END);
                    e.addFields(fields);
                    Object id = fields.get("executionId");
                    Long start = id instanceof Long ? sqlStartTimes.remove(id) : null;
                    if (start != null) {
                        e.addField("durationMs", System.currentTimeMillis() - start);
                    }
                    emit(e);
                }
            } catch (Throwable t) {
                log.warn("Handle SQL event failed: {}", t.getMessage());
            }

        });
    }

    // ------------------------------------------------------------------
    // 环境信息（脱敏）
    // ------------------------------------------------------------------
    @Override
    public void onEnvironmentUpdate(SparkListenerEnvironmentUpdate event) {
        safeRun("onEnvironmentUpdate", () -> {
            ensureInitialized();
            if (!ready() || !monitorConf.isEnvEnabled()) {
                return;
            }
            Map<String, Object> details = new HashMap<>(4);
            event.environmentDetails().foreach(entry -> {
                String section = entry._1();
                List<Map<String, String>> kvs = new ArrayList<>();
                // Classpath 可能非常长，只保留精简章节
                if ("Classpath Entries".equals(section)) {
                    return null;
                }
                for (Tuple2<String, String> kv :
                        scala.collection.JavaConverters.seqAsJavaList(entry._2())) {
                    if (!isSensitive(kv._1())) {
                        Map<String, String> m = new HashMap<>(2);
                        m.put("key", kv._1());
                        m.put("value", kv._2());
                        kvs.add(m);
                    }
                }
                details.put(section, kvs);
                return null;
            });

            SparkMetricEvent e = baseEvent(EventType.ENVIRONMENT);
            e.addField("details", details);
            emit(e);

        });
    }

    // ------------------------------------------------------------------
    // 内部工具
    // ------------------------------------------------------------------
    private boolean isSensitive(String key) {
        String lower = key.toLowerCase();
        for (String part : SENSITIVE_KEY_PARTS) {
            if (lower.contains(part)) {
                return true;
            }
        }
        return false;
    }

    private SparkMetricEvent baseEvent(EventType type) {
        SparkMetricEvent e = new SparkMetricEvent(type);
        e.setAppId(appId);
        e.setAppAttemptId(appAttemptId);
        e.setAppName(appName);
        e.setSparkUser(sparkUser);
        e.setMaster(master);
        e.setDeployMode(deployMode);
        e.setDriverHost(driverHost);
        e.setSparkVersion(sparkVersion());
        return e;
    }

    /**
     * 获取 Spark 运行时版本，填入每条事件信封
     */
    private static String sparkVersion() {
        try {
            return org.apache.spark.package$.MODULE$.SPARK_VERSION();
        } catch (Throwable t) {
            return "unknown";
        }
    }

    private void emit(SparkMetricEvent event) {
        try {
            sink.send(event);
        } catch (Throwable t) {
            // 最后的兜底: 监控异常永不影响作业
            log.warn("Emit metric event {} failed: {}", event.getEventType(), t.getMessage());
        }
    }

    private boolean ready() {
        return initialized && !disabled && sink != null;
    }

    private void stopScheduler(ScheduledExecutorService exec) throws InterruptedException {
        if (exec == null) {
            return;
        }
        exec.shutdown();
        if (!exec.awaitTermination(5, TimeUnit.SECONDS)) {
            exec.shutdownNow();
        }
    }

    private void shutdown() {
        // 1) 先停心跳与 stage 进度调度，避免关闭期间继续入队
        try {
            stopScheduler(heartbeatExecutor);
            stopScheduler(stageProgressExecutor);
        } catch (Exception e) {
            log.warn("Scheduled executor shutdown error: {}", e.getMessage());
        }

        // 2) 严格限时排空（默认 60s），超时放弃剩余事件并由 dispatcher 补发 monitor_error
        try {
            if (sink instanceof AsyncSinkDispatcher) {
                long timeoutMs = monitorConf != null
                        ? monitorConf.getShutdownDrainTimeoutSec() * 1000L : 60_000L;
                this.shutdownDrainTimeoutMs = timeoutMs;
                AsyncSinkDispatcher asd = (AsyncSinkDispatcher) sink;
                this.shutdownDrained = asd.close(timeoutMs);
                // dispatched 已由 dispatcher 消费时实时计入 health，无需回写
                if (!shutdownDrained) {
                    this.shutdownAbandoned = health.getEventsAbandonedOnShutdown();
                    log.error("{} action=shutdown_drain_timeout timeoutMs={} abandoned={}",
                            HEALTH_LOG_PREFIX, timeoutMs, shutdownAbandoned);
                }
            } else if (sink != null) {
                sink.close();
                this.shutdownDrained = true;
            }
        } catch (Exception e) {
            // 最后兜底: 任何关闭异常都不能影响 driver 退出
            log.warn("Sink close error: {}", e.getMessage());
        }

        // 4) 方案 A: 写 sidecar 健康报告到 event log 同目录（本地/HDFS，原子写，失败不影响作业）
        // P1: sidecar 写 HDFS/对象存储可能无界阻塞，整体包硬超时（默认10s），超时放弃不挂 driver
        String reportPath = callWithTimeout("sidecar-write",
                monitorConf != null ? monitorConf.getSidecarWriteTimeoutMs() : 10_000L,
                this::writeSidecarReport);

        initialized = false;
        // 方案 C: 固定前缀的最终结局日志，日志采集系统可据此对账每个 listener 实例
        log.info("{} action=shutdown_finished appId={} drained={} abandoned={} report={} finalHealth={}",
                HEALTH_LOG_PREFIX, appId, shutdownDrained, shutdownAbandoned,
                reportPath == null ? "(not-written)" : reportPath, health.snapshot());
    }

    /**
     * 方案 A：生成并写入 sidecar 健康报告。
     * 目录优先取 spark.metrics.kafka.health.report.dir，否则回退 spark.eventLog.dir。
     */
    /**
     * M5: 从 SparkConf 构造 Hadoop 配置，透传 spark.hadoop.* 下发项
     * （NameNode HA、Kerberos、s3a endpoint/AKSK 等），使 sidecar 写入与 event log 同配置。
     */
    private Configuration buildHadoopConf(SparkConf conf) {
        Configuration hadoopConf = new Configuration();
        if (conf == null) {
            return hadoopConf;
        }
        String prefix = "spark.hadoop.";
        for (scala.Tuple2<String, String> kv : conf.getAllWithPrefix(prefix)) {
            hadoopConf.set(kv._1(), kv._2());
        }
        return hadoopConf;
    }

    private String writeSidecarReport() {
        try {
            // 单写守卫：同一 JVM 内无论从 init-failed 还是 shutdown 路径进入，都只写一次，
            // 保证每个 app（attempt 实例）恰好一个 .listener-health.json 文件
            if (!sidecarWritten.compareAndSet(false, true)) {
                log.info("{} action=report_skipped reason=already_written appId={} path={}",
                        HEALTH_LOG_PREFIX, appId, sidecarReportPath);
                return sidecarReportPath;
            }
            String dir = monitorConf != null ? monitorConf.getHealthReportDir() : "";
            if (dir == null || dir.isEmpty()) {
                // 没有目录时回滚守卫，允许后续配置就绪后再写（当前生命周期内一般不会再触发）
                sidecarWritten.set(false);
                log.info("{} action=report_skipped reason=no_eventlog_dir appId={}",
                        HEALTH_LOG_PREFIX, appId);
                return null;
            }
            // appId 兜底：local 模式并发消歧，集群模式保持纯 appId（一 app 一文件名）
            String safeAppId = resolveReportFileAppId();
            String prefix = monitorConf.getHealthReportFilenamePrefix();
            // 文件名由（可能消歧后的）appId 决定，不含时间戳，同 JVM 重写覆盖、不新增文件
            String fileName = (prefix == null ? "" : prefix)
                    + safeAppId + ".listener-health.json";

            Map<String, Object> report = new HashMap<>(16);
            report.put("reportType", "SparkKafkaListenerHealthReport");
            report.put("listenerVersion", HealthReportWriter.LISTENER_VERSION);
            report.put("generatedAt", System.currentTimeMillis());
            report.put("appId", appId);
            report.put("reportFileAppId", safeAppId);
            report.put("appAttemptId", appAttemptId);
            report.put("appName", appName);
            report.put("sparkUser", sparkUser);
            report.put("master", master);
            report.put("deployMode", deployMode);
            report.put("driverHost", driverHost);
            report.put("appStartTime", appStartTime);
            report.put("appEndTime", System.currentTimeMillis());
            report.put("totalJobs", totalJobs.get());
            report.put("succeededJobs", totalJobs.get() - failedJobs.get());
            report.put("failedJobs", failedJobs.get());
            report.put("totalStages", totalStages.get());
            report.put("totalTasks", totalTasks.get());
            report.put("executorMetricsSeen", executorMetricsSeen.get());
            report.put("executorMetricsKept", executorMetricsKept.get());
            report.put("shutdownDrained", shutdownDrained);
            report.put("shutdownDrainTimeoutMs", shutdownDrainTimeoutMs);
            report.put("shutdownAbandonedEvents", shutdownAbandoned);
            report.put("disabled", disabled);
            if (initFailureReason != null) {
                report.put("initFailureReason", initFailureReason);
            }
            report.put("bootstrapServers", monitorConf.getBootstrapServers());
            report.put("topic", monitorConf.getTopic());
            report.put("health", health.snapshot());

            // ★ 单字段直判 listener 自身状态，与业务 job 成败完全解耦
            Map<String, Object> h = health.snapshot();
            String status = HealthClassifier.status(h, disabled, initAttempts > 0, initSucceeded, shutdownDrained);
            report.put("listenerStatus", status);
            // healthy: 无真实数据丢失（HEALTHY 或瞬时抖动已恢复 RECOVERED 都算健康）
            boolean healthy = "HEALTHY".equals(status) || "RECOVERED".equals(status);
            report.put("listenerHealthy", healthy);
            // 是否发生过真实监控数据丢失（丢弃/放弃/兜底写失败/未排空），告警只看这个
            report.put("monitoringDataLoss",
                    HealthClassifier.DEGRADED.equals(status));
            report.put("monitoringUnavailable",
                    HealthClassifier.DISABLED.equals(status)
                            || HealthClassifier.INIT_INCOMPLETE.equals(status));
            report.put("listenerFailureCategory", HealthClassifier.failureCategory(
                    h, disabled, initAttempts > 0, initSucceeded, shutdownDrained));

            String path = HealthReportWriter.writeReport(dir, fileName, report, buildHadoopConf(sparkConf));
            if (path != null) {
                this.sidecarReportPath = path;
            } else {
                // 写入失败回滚守卫，允许关闭阶段重试一次
                sidecarWritten.set(false);
            }
            return path;
        } catch (Throwable t) {
            // 报告写入绝不能影响 driver 退出；回滚守卫以便后续可重试
            sidecarWritten.set(false);
            log.warn("{} action=report_error appId={} err={}: {}",
                    HEALTH_LOG_PREFIX, appId, t.getClass().getSimpleName(), t.getMessage());
            return null;
        }
    }

}
