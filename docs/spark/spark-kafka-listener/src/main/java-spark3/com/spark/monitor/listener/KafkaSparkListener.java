package com.spark.monitor.listener;

import com.spark.monitor.model.EventType;
import com.spark.monitor.model.SparkMetricEvent;
import org.apache.spark.executor.ExecutorMetrics;
import org.apache.spark.scheduler.SparkListenerExecutorExcluded;
import org.apache.spark.scheduler.SparkListenerExecutorMetricsUpdate;
import org.apache.spark.scheduler.SparkListenerExecutorUnexcluded;
import org.apache.spark.scheduler.SparkListenerNodeExcluded;
import org.apache.spark.scheduler.SparkListenerNodeUnexcluded;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import scala.Tuple2;

import java.util.HashMap;
import java.util.Map;

/**
 * Spark 3.x（Scala 2.12）版本适配入口，{@code spark.extraListeners} 注册本类。
 *
 * <p>版本差异实现：</p>
 * <ul>
 * <li>executor 心跳指标为 {@code Map[(stageId, stageAttempt), ExecutorMetrics]}——
 * 峰值内存/GC 等 executor 级指标（2.3+ 引入），逐条展开上报；</li>
 * <li>集群排除事件名为 Excluded/Unexcluded（2.x 为 Blacklisted/Unblacklisted），
 * 对外事件类型名 executor_excluded 等与 2.x 版本一致；</li>
 * </ul>
 */
public class KafkaSparkListener extends AbstractKafkaSparkListener {

    private static final Logger log = LoggerFactory.getLogger(KafkaSparkListener.class);

    @Override
    public void onExecutorMetricsUpdate(SparkListenerExecutorMetricsUpdate event) {
        safeRun("onExecutorMetricsUpdate", () -> {
            if (!ready()) {
                return;
            }
            // Spark 3.x: 事件结构为 execId + executorUpdates: Map[(stageId, stageAttempt), ExecutorMetrics]
            // 每个心跳可能包含多个 stage 的峰值指标，逐条展开上报
            scala.collection.Map<Tuple2<Object, Object>, ExecutorMetrics> updates =
                    event.executorUpdates();
            if (updates == null || updates.isEmpty()) {
                return;
            }
            // 按配置概率采样 executor×stage 心跳条目，控制大集群事件量；
            // rate>=1 全量，rate<=0 全关。每个条目独立采样
            final double rate = monitorConf != null
                    ? monitorConf.getExecutorMetricsSampleRate() : 1.0;
            int[] accounted = new int[2]; // [seen, kept]
            scala.collection.JavaConverters.mapAsJavaMapConverter(updates).asJava()
                    .forEach((key, em) -> {
                        try {
                            accounted[0]++;
                            if (rate < 1.0 && Math.random() >= rate) {
                                return;
                            }
                            SparkMetricEvent e = baseEvent(EventType.EXECUTOR_METRICS);
                            e.addField("executorId", event.execId())
                                    .addField("stageId", key._1())
                                    .addField("stageAttemptId", key._2())
                                    .addField("sampleRate", rate)
                                    .addFields(executorMetricsMap(em));
                            emit(e);
                            accounted[1]++;
                        } catch (Throwable t) {
                            log.warn("Build executor metrics event failed: {}", t.getMessage());
                        }
                    });
            accountExecutorMetrics(accounted[0], accounted[1]);
        });
    }

    /**
     * Executor 级资源指标（ExecutorMetrics，来自心跳，单位均为字节/毫秒）。
     * 指标名严格对应 {@code org.apache.spark.metrics.ExecutorMetricType}。
     * 单个 key 取不到不影响其它指标（不同 Spark 版本 key 集合可能不同）。
     */
    private static Map<String, Object> executorMetricsMap(ExecutorMetrics em) {
        Map<String, Object> d = new HashMap<>(32);
        if (em == null) {
            return d;
        }
        // JVM 堆内/堆外内存（字节）
        putIfPresent(d, em, "jvmHeapMemoryBytes", "JVMHeapMemory");
        putIfPresent(d, em, "jvmOffHeapMemoryBytes", "JVMOffHeapMemory");
        // 进程树 RSS/VMemory（字节）
        putIfPresent(d, em, "processTreeJvmRssBytes", "ProcessTreeJVMRSSMemory");
        putIfPresent(d, em, "processTreeJvmVMemoryBytes", "ProcessTreeJVMVMemory");
        putIfPresent(d, em, "processTreePythonRssBytes", "ProcessTreePythonRSSMemory");
        putIfPresent(d, em, "processTreePythonVMemoryBytes", "ProcessTreePythonVMemory");
        putIfPresent(d, em, "processTreeOtherRssBytes", "ProcessTreeOtherRSSMemory");
        putIfPresent(d, em, "processTreeOtherVMemoryBytes", "ProcessTreeOtherVMemory");
        // 执行/存储/统一内存（字节）
        putIfPresent(d, em, "onHeapExecutionMemoryBytes", "OnHeapExecutionMemory");
        putIfPresent(d, em, "offHeapExecutionMemoryBytes", "OffHeapExecutionMemory");
        putIfPresent(d, em, "onHeapStorageMemoryBytes", "OnHeapStorageMemory");
        putIfPresent(d, em, "offHeapStorageMemoryBytes", "OffHeapStorageMemory");
        putIfPresent(d, em, "onHeapUnifiedMemoryBytes", "OnHeapUnifiedMemory");
        putIfPresent(d, em, "offHeapUnifiedMemoryBytes", "OffHeapUnifiedMemory");
        // 堆外池
        putIfPresent(d, em, "directPoolMemoryBytes", "DirectPoolMemory");
        putIfPresent(d, em, "mappedPoolMemoryBytes", "MappedPoolMemory");
        // GC（次数与累计毫秒）
        putIfPresent(d, em, "minorGcCount", "MinorGCCount");
        putIfPresent(d, em, "minorGcTimeMs", "MinorGCTime");
        putIfPresent(d, em, "majorGcCount", "MajorGCCount");
        putIfPresent(d, em, "majorGcTimeMs", "MajorGCTime");
        return d;
    }

    private static void putIfPresent(Map<String, Object> d, ExecutorMetrics em,
                                     String outputKey, String sparkMetricName) {
        try {
            d.put(outputKey, em.getMetricValue(sparkMetricName));
        } catch (Exception e) {
            // 该 Spark 版本不存在此指标名，跳过
        }
    }

    // ------------------------------------------------------------------
    // 集群健康: executor / 节点排除与恢复 —— 直接反映可用资源收缩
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
}
