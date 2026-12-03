package com.spark.monitor.util;

import org.apache.spark.executor.TaskMetrics;
import org.apache.spark.scheduler.StageInfo;
import org.apache.spark.scheduler.TaskInfo;
import scala.Option;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Spark 内部指标 -> 通用 Map 结构的提取器。
 *
 * <p>覆盖业界 Spark 监控关注的四类指标：</p>
 * <ol>
 * <li>耗时: 反序列化/运行/GC/序列化/Shuffle 读写等待；</li>
 * <li>资源: peakExecutionMemory、CPU 时间、JVM GC；</li>
 * <li>Shuffle: 读写字节/记录、拉取 block、本地/远程、落盘；</li>
 * <li>IO 与溢写: input/output 字节、memory/disk spill。</li>
 * </ol>
 *
 * <p>Spark 2.2 与 3.x 的少量访问器存在差异（stage 尝试号命名、resourceProfileId、
 * remoteBytesReadToDisk 等），这里经 {@link #invokeOptional} 反射兼容，两侧共用一份代码。
 * executor 心跳指标的事件形态差异较大，由各版本适配子类处理。</p>
 */
public final class MetricsExtractor {

    private MetricsExtractor() {
    }

    /**
     * Task 级全量指标（单 task 结束时用，也用于 stage 聚合指标复用同一套字段名）
     */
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
            // Spark 3.x 才有 remoteBytesReadToDisk（落盘量），2.2 自动缺席
            Object toDisk = invokeOptional(sr, "remoteBytesReadToDisk");
            if (toDisk != null) {
                d.put("shuffleReadRemoteBytesToDisk", toDisk);
            }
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

    /**
     * TaskInfo 通用字段
     */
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

    /**
     * StageInfo 基础字段（不含指标，指标取 {@link StageInfo#taskMetrics()} 聚合值）
     */
    public static Map<String, Object> stageInfoMap(StageInfo s) {
        Map<String, Object> d = new HashMap<>(16);
        d.put("stageId", s.stageId());
        // stage 尝试号：3.x 访问器为 attemptNumber()、2.2 为 attemptId()，
        // 输出字段名统一为 attemptNumber，下游 schema 不随 Spark 版本变化
        Object attempt = invokeOptional(s, "attemptNumber");
        if (attempt == null) {
            attempt = invokeOptional(s, "attemptId");
        }
        d.put("attemptNumber", attempt != null ? attempt : 0);
        d.put("stageName", s.name());
        d.put("numTasks", s.numTasks());
        // 无 rddIds 访问器，从 rddInfos 提取 RDD id 列表
        // （Scala 2.11 的 foreach 需要 Function1 实例，Java 侧用 JavaConverters 转 List 遍历）
        List<Integer> rddIds = new ArrayList<>();
        for (org.apache.spark.storage.RDDInfo ri :
                scala.collection.JavaConverters.seqAsJavaListConverter(s.rddInfos()).asJava()) {
            rddIds.add(ri.id());
        }
        d.put("rddIds", rddIds);
        d.put("parentStageIds",
                scala.collection.JavaConverters.seqAsJavaListConverter(s.parentIds()).asJava());
        // resourceProfileId 为 Spark 3.x 字段，2.2 自动缺席
        Object rpid = invokeOptional(s, "resourceProfileId");
        if (rpid != null) {
            d.put("resourceProfileId", rpid);
        }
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
        // 这里取的是 stage 总 task 数（含未完成/重试），正确命名为 numTasks；
        d.put("numTasks", s.numTasks());
        // @Deprecated 兼容字段：语义实为总 task 数（非完成数），下游请改用 numTasks，后续大版本移除
        d.put("numCompleteTasks", s.numTasks());
        return d;
    }

    /**
     * 反射调用无参访问器；方法不存在（版本差异）或调用失败时返回 null。
     * 用于兼容 Spark 2.2 / 3.x 的可选字段，null 字段由事件信封自动省略。
     * 查找结果（含"方法不存在"负面结果）按 类#方法 缓存：Spark 2.2 上
     * remoteBytesReadToDisk 等永远不存在，负面缓存避免每次调用都走
     * NoSuchMethodException 异常路径（含栈填充开销）。
     */
    private static final ConcurrentHashMap<String, Optional<Method>> METHOD_CACHE =
            new ConcurrentHashMap<>();

    public static Object invokeOptional(Object target, String method) {
        if (target == null) {
            return null;
        }
        try {
            Class<?> cls = target.getClass();
            Optional<Method> cached = METHOD_CACHE.computeIfAbsent(
                    cls.getName() + "#" + method, k -> {
                        try {
                            return Optional.of(cls.getMethod(method));
                        } catch (NoSuchMethodException e) {
                            return Optional.empty();
                        }
                    });
            return cached.isPresent() ? cached.get().invoke(target) : null;
        } catch (Throwable ignore) {
            return null;
        }
    }

    /**
     * 判断 task 失败是否与 shuffle 拉取相关（下游告警可据此识别数据倾斜/节点故障）
     */
    public static boolean isShuffleFailure(Throwable reason) {
        if (reason == null) {
            return false;
        }
        return isShuffleFailureClass(reason.getClass().getName());
    }

    /**
     * 基于原始失败类名判断是否为 Shuffle 拉取故障。
     * 必须使用 Spark 给出的原始类名（如 ExceptionFailure.className 或 reason 类名），
     * 不能用上层包装后的 RuntimeException——否则类名信息丢失会导致恒为 false。
     * 覆盖 org.apache.spark.FetchFailed、FetchFailedException、
     * MetadataFetchFailedException 等。
     * 只认 FetchFailed/MetadataFetchFailed 系，类名含 "Shuffle"
     * 的业务异常（如 com.biz.CustomShuffleException）不会误报 shuffle_fetch_failure。
     */
    public static boolean isShuffleFailureClass(String failureClass) {
        if (failureClass == null || failureClass.isEmpty()) {
            return false;
        }
        return failureClass.contains("FetchFailed") || failureClass.contains("MetadataFetchFailed");
    }

    private static Object opt(Option<?> o) {
        return o.isDefined() ? o.get() : null;
    }
}
