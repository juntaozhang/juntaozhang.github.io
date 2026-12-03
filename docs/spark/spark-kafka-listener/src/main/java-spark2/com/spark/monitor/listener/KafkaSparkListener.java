package com.spark.monitor.listener;

import com.spark.monitor.model.EventType;
import com.spark.monitor.model.SparkMetricEvent;
import com.spark.monitor.util.MetricsExtractor;
import org.apache.spark.executor.TaskMetrics;
import org.apache.spark.scheduler.AccumulableInfo;
import org.apache.spark.scheduler.SparkListenerExecutorBlacklisted;
import org.apache.spark.scheduler.SparkListenerExecutorMetricsUpdate;
import org.apache.spark.scheduler.SparkListenerExecutorUnblacklisted;
import org.apache.spark.scheduler.SparkListenerNodeBlacklisted;
import org.apache.spark.scheduler.SparkListenerNodeUnblacklisted;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import scala.Tuple4;

import java.util.HashMap;
import java.util.Map;

/**
 * Spark 2.2.x（Scala 2.11）版本适配入口，{@code spark.extraListeners} 注册本类。
 *
 * <p>版本差异实现：</p>
 * <ul>
 * <li>executor 心跳指标为 {@code (taskId, stageId, stageAttemptId, 累加器增量)}——运行中
 * task 的 TaskMetrics 快照（2.2 尚无 2.3+ 的 ExecutorMetrics 峰值内存/GC 指标），
 * 按 Spark UI 同款 {@code TaskMetrics.fromAccumulatorInfos} 还原为 task 指标同名字段；</li>
 * <li>集群排除事件名为 Blacklisted/Unblacklisted（3.0+ 改名 Excluded/Unexcluded），
 * 对外事件类型名保持 executor_excluded 等不变；</li>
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
            scala.collection.Seq<Tuple4<Object, Object, Object, scala.collection.Seq<AccumulableInfo>>> updates =
                    event.accumUpdates();
            if (updates == null || updates.isEmpty()) {
                return;
            }
            // 按配置概率采样 executor×task 心跳条目，控制大集群事件量；
            // rate>=1 全量，rate<=0 全关。每个条目独立采样
            final double rate = monitorConf != null
                    ? monitorConf.getExecutorMetricsSampleRate() : 1.0;
            int seen = 0;
            int kept = 0;
            for (Tuple4<Object, Object, Object, scala.collection.Seq<AccumulableInfo>> entry :
                    scala.collection.JavaConverters.seqAsJavaListConverter(updates).asJava()) {
                try {
                    seen++;
                    if (rate < 1.0 && Math.random() >= rate) {
                        continue;
                    }
                    SparkMetricEvent e = baseEvent(EventType.EXECUTOR_METRICS);
                    e.addField("executorId", event.execId())
                            .addField("taskId", entry._1())
                            .addField("stageId", entry._2())
                            .addField("stageAttemptId", entry._3())
                            .addField("sampleRate", rate)
                            .addFields(accumUpdateMetrics(entry._4()));
                    emit(e);
                    kept++;
                } catch (Throwable t) {
                    log.warn("Build executor metrics event failed: {}", t.getMessage());
                }
            }
            accountExecutorMetrics(seen, kept);
        });
    }

    /**
     * 心跳增量 -> 与单 task 事件一致的指标字段（Spark UI 同款还原方式）。
     * 增量中混有用户累加器或类型不匹配条目时整体放弃还原，不影响主流程。
     */
    private static Map<String, Object> accumUpdateMetrics(
            scala.collection.Seq<AccumulableInfo> updates) {
        try {
            return MetricsExtractor.taskMetricsMap(TaskMetrics.fromAccumulatorInfos(updates));
        } catch (Throwable t) {
            return new HashMap<>(0);
        }
    }

    // ------------------------------------------------------------------
    // 集群健康: executor / 节点排除（黑名单）与恢复 —— 直接反映可用资源收缩。
    // Spark 2.2 回调名为 Blacklisted/Unblacklisted，对外事件类型名保持
    // executor_excluded 等不变，与 3.x 版本 schema 一致
    // ------------------------------------------------------------------

    @Override
    public void onExecutorBlacklisted(SparkListenerExecutorBlacklisted event) {
        safeRun("onExecutorBlacklisted", () -> {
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
    public void onExecutorUnblacklisted(SparkListenerExecutorUnblacklisted event) {
        safeRun("onExecutorUnblacklisted", () -> {
            if (!ready()) {
                return;
            }
            SparkMetricEvent e = baseEvent(EventType.EXECUTOR_UNEXCLUDED);
            e.addField("executorId", event.executorId()).addField("time", event.time());
            emit(e);
        });
    }

    @Override
    public void onNodeBlacklisted(SparkListenerNodeBlacklisted event) {
        safeRun("onNodeBlacklisted", () -> {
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
    public void onNodeUnblacklisted(SparkListenerNodeUnblacklisted event) {
        safeRun("onNodeUnblacklisted", () -> {
            if (!ready()) {
                return;
            }
            SparkMetricEvent e = baseEvent(EventType.NODE_UNEXCLUDED);
            e.addField("hostId", event.hostId()).addField("time", event.time());
            emit(e);
        });
    }
}
