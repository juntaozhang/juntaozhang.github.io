package com.spark.monitor.util;

import org.apache.spark.executor.ExecutorMetrics;
import org.apache.spark.executor.TaskMetrics;
import org.apache.spark.scheduler.StageInfo;
import org.apache.spark.scheduler.TaskInfo;
import org.apache.spark.scheduler.TaskLocality;
import scala.Option;
import scala.Tuple2;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Spark 内部指标 -> 通用 Map 结构的提取器。
 *
 * <p>覆盖业界 Spark 监控关注的四类指标：</p>
 * <ol>
 *   <li>耗时: 反序列化/运行/GC/序列化/Shuffle 读写等待；</li>
 *   <li>资源: peakExecutionMemory、JVM 堆/非堆内存、GC、CPU 时间；</li>
 *   <li>Shuffle: 读写字节/记录、拉取 block、本地/远程、落盘；</li>
 *   <li>IO 与溢写: input/output 字节、memory/disk spill。</li>
 * </ol>
 */
public final class MetricsExtractor {

    private MetricsExtractor() {
    }

    /** Task 级全量指标（单 task 结束时用，也用于 stage 聚合指标复用同一套字段名） */
    public static Map<String, Object> taskMetricsMap(TaskMetrics m) {
        Map<String, Object> d = new HashMap<>(32);
        if (m == null) {
            return d;
        }
        // ---- 耗时（毫秒，CPU 时间为纳秒）----
        d.put("executorDeserializeTimeMs", m.executorDeserializeTime());
        d.put("executorDeserializeCpuTimeNs", m.executorDeserializeCpuTime());
        d.put("executorRunTimeMs", m.executorRunTime());
        d.put("executorCpuTimeNs", m.executorCpuTime());
        d.put("jvmGcTimeMs", m.jvmGCTime());
        d.put("resultSerializationTimeMs", m.resultSerializationTime());
        d.put("resultSizeBytes", m.resultSize());

        // ---- 内存 / 溢写（资源开销核心）----
        d.put("peakExecutionMemoryBytes", m.peakExecutionMemory());
        d.put("memoryBytesSpilled", m.memoryBytesSpilled());
        d.put("diskBytesSpilled", m.diskBytesSpilled());

        // ---- 输入 ----
        d.put("inputBytesRead", m.inputMetrics().bytesRead());
        d.put("inputRecordsRead", m.inputMetrics().recordsRead());

        // ---- 输出 ----
        d.put("outputBytesWritten", m.outputMetrics().bytesWritten());
        d.put("outputRecordsWritten", m.outputMetrics().recordsWritten());

        // ---- Shuffle Read ----
        Object sr = m.shuffleReadMetrics();
        if (sr != null) {
            d.put("shuffleReadTotalBytes", m.shuffleReadMetrics().totalBytesRead());
            d.put("shuffleReadLocalBytes", m.shuffleReadMetrics().localBytesRead());
            d.put("shuffleReadRemoteBytes", m.shuffleReadMetrics().remoteBytesRead());
            d.put("shuffleReadRemoteBytesToDisk", m.shuffleReadMetrics().remoteBytesReadToDisk());
            d.put("shuffleReadFetchWaitMs", m.shuffleReadMetrics().fetchWaitTime());
            d.put("shuffleReadRecords", m.shuffleReadMetrics().recordsRead());
            d.put("shuffleReadTotalBlocks", m.shuffleReadMetrics().totalBlocksFetched());
            d.put("shuffleReadLocalBlocks", m.shuffleReadMetrics().localBlocksFetched());
            d.put("shuffleReadRemoteBlocks", m.shuffleReadMetrics().remoteBlocksFetched());
        }

        // ---- Shuffle Write ----
        Object sw = m.shuffleWriteMetrics();
        if (sw != null) {
            d.put("shuffleWriteBytes", m.shuffleWriteMetrics().bytesWritten());
            d.put("shuffleWriteRecords", m.shuffleWriteMetrics().recordsWritten());
            d.put("shuffleWriteTimeMs",
                    m.shuffleWriteMetrics().writeTime() / 1_000_000L); // 纳秒 -> 毫秒
        }
        return d;
    }

    /** TaskInfo 通用字段 */
    public static Map<String, Object> taskInfoMap(TaskInfo t) {
        Map<String, Object> d = new HashMap<>(16);
        d.put("taskId", t.taskId());
        d.put("taskIndex", t.index());
        d.put("attemptNumber", t.attemptNumber());
        d.put("launchTime", t.launchTime());
        d.put("finishTime", t.finishTime());
        d.put("durationMs", t.finishTime() - t.launchTime());
        d.put("executorId", t.executorId());
        d.put("host", t.host());
        d.put("status", t.status());
        d.put("locality", t.taskLocality().toString());
        d.put("speculative", t.speculative());
        d.put("gettingResultTimeMs", t.gettingResultTime());
        return d;
    }

    /** StageInfo 基础字段（不含指标，指标取 {@link StageInfo#taskMetrics()} 聚合值） */
    public static Map<String, Object> stageInfoMap(StageInfo s) {
        Map<String, Object> d = new HashMap<>(16);
        d.put("stageId", s.stageId());
        d.put("attemptNumber", s.attemptNumber());
        d.put("stageName", s.name());
        d.put("numTasks", s.numTasks());
        // Spark 3.2 无 rddIds 访问器，从 rddInfos 提取 RDD id 列表
        List<Integer> rddIds = new ArrayList<>();
        s.rddInfos().foreach(ri -> {
            rddIds.add(ri.id());
            return null;
        });
        d.put("rddIds", rddIds);
        d.put("parentStageIds",
                scala.collection.JavaConverters.seqAsJavaList(s.parentIds()));
        d.put("resourceProfileId", s.resourceProfileId());
        d.put("submissionTime", opt(s.submissionTime()));
        d.put("completionTime", opt(s.completionTime()));
        d.put("failureReason", opt(s.failureReason()));
        if (s.submissionTime().isDefined() && s.completionTime().isDefined()) {
            d.put("stageDurationMs",
                    (Long) s.completionTime().get() - (Long) s.submissionTime().get());
        }
        return d;
    }

    /**
     * Stage 完成时的聚合指标。Spark 的 LiveStage 在投递 stageCompleted 前已把
     * 全部 task 的指标汇总到 stageInfo.taskMetrics，字段名与单 task 指标保持一致。
     */
    public static Map<String, Object> stageAggregatedMetrics(StageInfo s) {
        Map<String, Object> d = taskMetricsMap(s.taskMetrics());
        // M2 修复：这里取的是 stage 总 task 数（含未完成/重试），正确命名为 numTasks；
        d.put("numTasks", s.numTasks());
        // @Deprecated 兼容字段：语义实为总 task 数（非完成数），下游请改用 numTasks，后续大版本移除
        d.put("numCompleteTasks", s.numTasks());
        return d;
    }

    /**
     * Executor 级资源指标（Spark 3.2 ExecutorMetrics，来自心跳，单位均为字节/毫秒）。
     * 指标名严格对应 Spark 3.2 {@code org.apache.spark.metrics.ExecutorMetricType}。
     * 单个 key 取不到不影响其它指标（不同 Spark 版本 key 集合可能不同）。
     */
    public static Map<String, Object> executorMetricsMap(ExecutorMetrics em) {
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

    /** 判断 task 失败是否与 shuffle 拉取相关（下游告警可据此识别数据倾斜/节点故障） */
    public static boolean isShuffleFailure(Throwable reason) {
        if (reason == null) {
            return false;
        }
        return isShuffleFailureClass(reason.getClass().getName());
    }

    /**
     * 基于原始失败类名判断是否为 Shuffle 拉取故障。
     * 必须使用 Spark 给出的原始类名（如 ExceptionFailure.className 或 reason 类名），
     * 不能用上层包装后的 RuntimeException——否则类名信息丢失会导致恒为 false（H1 修复）。
     * 覆盖 Spark 3.2.2 的 org.apache.spark.FetchFailed、FetchFailedException、
     * MetadataFetchFailedException 等。
     */
    public static boolean isShuffleFailureClass(String failureClass) {
        if (failureClass == null || failureClass.isEmpty()) {
            return false;
        }
        return failureClass.contains("FetchFailed") || failureClass.contains("Shuffle");
    }

    private static Object opt(Option<?> o) {
        return o.isDefined() ? o.get() : null;
    }
}
