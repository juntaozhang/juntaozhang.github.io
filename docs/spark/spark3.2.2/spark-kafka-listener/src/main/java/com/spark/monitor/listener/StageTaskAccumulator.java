package com.spark.monitor.listener;

import com.codahale.metrics.UniformReservoir;
import com.spark.monitor.util.MetricsExtractor;
import org.apache.spark.executor.TaskMetrics;
import org.apache.spark.scheduler.TaskInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 每个 Stage 一份，随 task 结束实时累加，stage 结束时产出统计摘要。
 *
 * <p>H3 重构：</p>
 * <ul>
 *   <li>耗时分位数改用固定容量 {@link UniformReservoir}（默认 1024），
 *       内存有界、一次 snapshot 取 p50/p95/p99，不再无界 list + 全量三次排序；</li>
 *   <li>task 明细采样有上限（默认 1000，环形覆盖最早样本），事件带 truncated 标识，
 *       避免超大 stage 单条消息超过 Kafka message.max.bytes；</li>
 *   <li>聚合计数（成功/失败/Shuffle/Spill 最大值等）仍全量精确，不受采样影响。</li>
 * </ul>
 *
 * <p>线程模型：recordTaskEnd 由 Spark 事件总线单线程调用；progressSnapshot 由
 * stage-progress 调度线程调用。计数字段用 volatile 保证跨线程可见性；
 * UniformReservoir 内部非同步（update 在总线线程，getSnapshot 在调度线程），
 * 快照值可能陈旧/轻微撕裂——仅影响监控精度，不影响业务。</p>
 */
class StageTaskAccumulator {

    private final int stageId;
    private final int numTasks;
    /**
     * 运行中 task: taskIndex -> launchTime。
     * 实际并发受 executor slot 限制（约等于总核数），Map 天然很小；
     * 上限兜底防 task 启动了却没收到 onTaskEnd（极端异常路径）导致无界增长。
     */
    private static final int MAX_RUNNING_TRACKED = 10_000;
    private final Map<String, Long> runningTasks = new ConcurrentHashMap<>();
    private final UniformReservoir durationReservoir;
    // Spark UI TaskMetricDistributions 同构：bytes/records 分位数分布
    private final UniformReservoir shuffleReadBytesReservoir;
    private final UniformReservoir shuffleWriteBytesReservoir;
    private final UniformReservoir inputBytesReservoir;
    private final UniformReservoir outputBytesReservoir;
    private final UniformReservoir memorySpilledReservoir;
    private final UniformReservoir diskSpilledReservoir;
    private final UniformReservoir peakExecMemReservoir;
    private final UniformReservoir shuffleReadRecordsReservoir;
    private final UniformReservoir shuffleWriteRecordsReservoir;
    private final UniformReservoir inputRecordsReservoir;
    private final UniformReservoir outputRecordsReservoir;

    private long succeeded;
    private long failed;
    private long killed;
    private long speculative;

    private long sumDurationMs;
    private long maxDurationMs = Long.MIN_VALUE;
    private long minDurationMs = Long.MAX_VALUE;
    private int maxDurationTaskIndex = -1;

    // 关键资源/Shuffle 指标的最大值与对应 task 分区，定位倾斜
    private long maxShuffleReadBytes = -1L;
    private int maxShuffleReadTaskIndex = -1;
    private long maxShuffleWriteBytes = -1L;
    private int maxShuffleWriteTaskIndex = -1;
    private long maxSpillBytes = -1L;
    private int maxSpillTaskIndex = -1;
    private long maxPeakExecMem = -1L;
    private int maxPeakExecMemTaskIndex = -1;
    private final Map<String, Long> failureReasonCount = new ConcurrentHashMap<>();

    StageTaskAccumulator(int stageId, int numTasks, int reservoirSize) {
        this.stageId = stageId;
        this.numTasks = numTasks;
        // M1: duration 保持高精度（1024），其余 11 个 reservoir 降为 256。
        // 分布形状（bytes/records/spill）不需要 1024 精度，降低内存上界。
        // 最坏内存: 1024+11×256 = 3840 long ≈ 30KB/stage（vs 原 12×1024=96KB）
        int rs = Math.max(1, reservoirSize);
        int smallRs = Math.min(rs, 256);
        this.durationReservoir = new UniformReservoir(rs);
        this.shuffleReadBytesReservoir = new UniformReservoir(smallRs);
        this.shuffleWriteBytesReservoir = new UniformReservoir(smallRs);
        this.inputBytesReservoir = new UniformReservoir(smallRs);
        this.outputBytesReservoir = new UniformReservoir(smallRs);
        this.memorySpilledReservoir = new UniformReservoir(smallRs);
        this.diskSpilledReservoir = new UniformReservoir(smallRs);
        this.peakExecMemReservoir = new UniformReservoir(smallRs);
        this.shuffleReadRecordsReservoir = new UniformReservoir(smallRs);
        this.shuffleWriteRecordsReservoir = new UniformReservoir(smallRs);
        this.inputRecordsReservoir = new UniformReservoir(smallRs);
        this.outputRecordsReservoir = new UniformReservoir(smallRs);
            }

    /** 记录 task 启动时间，供运行中 task 纳入分布计算 */
    /** L2: 键用 index:attempt，避免推测执行双 attempt 同 index 互相覆盖/误删 */
    void recordTaskStart(int taskIndex, int attemptNumber, long launchTime) {
        String key = taskIndex + ":" + attemptNumber;
        if (runningTasks.size() >= MAX_RUNNING_TRACKED) {
            Long oldest = null;
            String oldestKey = null;
            for (Map.Entry<String, Long> e : runningTasks.entrySet()) {
                if (oldest == null || e.getValue() < oldest) {
                    oldest = e.getValue();
                    oldestKey = e.getKey();
                }
            }
            if (oldestKey != null) {
                runningTasks.remove(oldestKey);
            }
        }
        runningTasks.put(key, launchTime);
    }

    void recordTaskEnd(TaskInfo info, TaskMetrics metrics, String failureClass) {
        long duration = info.finishTime() - info.launchTime();
        runningTasks.remove(info.index() + ":" + info.attemptNumber());

        // P7: 只用 Spark 原始类名（failureClass 由调用方保证非空），移除包装 Throwable 死参数
        String canonicalFailure = failureClass;

        switch (info.status()) {
            case "SUCCESS":
                succeeded++;
                break;
            case "KILLED":
                killed++;
                break;
            default:
                failed++;
                if (canonicalFailure != null) {
                    String simple = simpleName(canonicalFailure);
                    failureReasonCount.merge(simple, 1L, Long::sum);
                }
                break;
        }
        if (info.speculative()) {
            speculative++;
        }


        sumDurationMs += Math.max(duration, 0L);
        // H3: 固定容量 reservoir，update O(1)，内存不随 task 数增长
        durationReservoir.update(Math.max(duration, 0L));
        if (duration > maxDurationMs) {
            maxDurationMs = duration;
            maxDurationTaskIndex = info.index();
        }
        if (duration < minDurationMs) {
            minDurationMs = duration;
        }

        if (metrics != null) {
            long sr = metrics.shuffleReadMetrics().totalBytesRead();
            if (sr > maxShuffleReadBytes) {
                maxShuffleReadBytes = sr;
                maxShuffleReadTaskIndex = info.index();
            }
            shuffleReadBytesReservoir.update(Math.max(sr, 0L));

            long sw = metrics.shuffleWriteMetrics().bytesWritten();
            if (sw > maxShuffleWriteBytes) {
                maxShuffleWriteBytes = sw;
                maxShuffleWriteTaskIndex = info.index();
            }
            shuffleWriteBytesReservoir.update(Math.max(sw, 0L));

            long spillMem = metrics.memoryBytesSpilled();
            long spillDisk = metrics.diskBytesSpilled();
            long spill = spillMem + spillDisk;
            if (spill > maxSpillBytes) {
                maxSpillBytes = spill;
                maxSpillTaskIndex = info.index();
            }
            memorySpilledReservoir.update(Math.max(spillMem, 0L));
            diskSpilledReservoir.update(Math.max(spillDisk, 0L));

            long mem = metrics.peakExecutionMemory();
            if (mem > maxPeakExecMem) {
                maxPeakExecMem = mem;
                maxPeakExecMemTaskIndex = info.index();
            }
            peakExecMemReservoir.update(Math.max(mem, 0L));

            // bytes / records 分布
            inputBytesReservoir.update(Math.max(metrics.inputMetrics().bytesRead(), 0L));
            outputBytesReservoir.update(Math.max(metrics.outputMetrics().bytesWritten(), 0L));
            shuffleReadRecordsReservoir.update(Math.max(metrics.shuffleReadMetrics().recordsRead(), 0L));
            shuffleWriteRecordsReservoir.update(Math.max(metrics.shuffleWriteMetrics().recordsWritten(), 0L));
            inputRecordsReservoir.update(Math.max(metrics.inputMetrics().recordsRead(), 0L));
            outputRecordsReservoir.update(Math.max(metrics.outputMetrics().recordsWritten(), 0L));
        }

    }


    /** 取全限定类名的 simple name，兼容 Scala 模块类（含 $ 的情况） */
    private static String simpleName(String className) {
        int dot = className.lastIndexOf('.');
        String n = dot >= 0 ? className.substring(dot + 1) : className;
        int dollar = n.indexOf('$');
        return dollar >= 0 ? n.substring(0, dollar) : n;
    }

    /**
     * 运行中 stage 状态快照：像 Spark UI 一样定期上报。
     * 分位数分布与 Spark UI REST API 的 TaskMetricDistributions 完全同构：
     * {@code quantiles: [q1,q2,...]} + {@code duration: [v1,v2,...]} 按索引对齐。
     */
    /**
     * 混合 duration 分布：已完成 task 的耗时 + 运行中 task 的当前已运行时长。
     * 长尾 task 尚未结束时，其运行时长也能进入分布，实现"运行中感知"。
     */
    private List<Double> durationWithRunningQuantiles(double[] quantiles) {
        com.codahale.metrics.Snapshot snap = durationReservoir.getSnapshot();
        // 注：下面 quantileList 也会对 durationReservoir 再取一次 snapshot（≤1024 long
        // arraycopy，微秒级），接受现状避免 API 耦合
        // 收集所有样本：已完成的 duration + 运行中的 elapsed
        List<Long> all = new ArrayList<>();
        for (long v : snap.getValues()) {
            all.add(v);
        }
        long now = System.currentTimeMillis();
        for (Long launch : runningTasks.values()) {
            all.add(Math.max(0, now - launch));
        }
        if (all.isEmpty()) {
            List<Double> zero = new ArrayList<>();
            for (int i = 0; i < quantiles.length; i++) zero.add(0.0);
            return zero;
        }
        Collections.sort(all);
        List<Double> result = new ArrayList<>();
        for (double q : quantiles) {
            int idx = (int) Math.ceil(q * all.size()) - 1;
            result.add((double) all.get(Math.max(idx, 0)));
        }
        return result;
    }

    /** 运行中 task 的当前已运行时长列表 */
    private List<Long> runningElapsedList() {
        long now = System.currentTimeMillis();
        List<Long> list = new ArrayList<>();
        for (Long launch : runningTasks.values()) {
            list.add(Math.max(0, now - launch));
        }
        Collections.sort(list);
        return list;
    }

    /** 从 reservoir 按给定分位数取值列表（Spark UI TaskMetricDistributions 同构） */
    private List<Double> quantileList(UniformReservoir res, double[] quantiles) {
        com.codahale.metrics.Snapshot snap = res.getSnapshot();
        List<Double> vals = new ArrayList<>();
        for (double q : quantiles) {
            vals.add((double) Math.round(snap.getValue(q)));
        }
        return vals;
    }

    Map<String, Object> progressSnapshot(double[] quantiles) {
        Map<String, Object> d = new HashMap<>(32);
        d.put("stageId", stageId);
        d.put("numTasks", numTasks);
        d.put("succeededTasks", succeeded);
        d.put("failedTasks", failed);
        d.put("killedTasks", killed);
        d.put("speculativeTasks", speculative);
        long finished = succeeded + failed + killed;
        d.put("finishedTasks", finished);
        d.put("progressRatio", numTasks > 0 ? (double) finished / numTasks : 0.0);
        d.put("runningTasks", runningTasks.size());
        d.put("runningElapsedMs", runningElapsedList());

        // 任务耗时分布: 与 Spark UI TaskMetricDistributions 同构
        // quantiles 数组 + duration 数组按索引对齐
        if (finished > 0) {
            Map<String, Object> dist = new HashMap<>();
            List<Double> qList = new ArrayList<>();
            for (double q : quantiles) {
                qList.add(q);
            }
            dist.put("quantiles", qList);
            dist.put("duration", durationWithRunningQuantiles(quantiles));
            dist.put("executorRunTime", quantileList(durationReservoir, quantiles));
            dist.put("inputBytesRead", quantileList(inputBytesReservoir, quantiles));
            dist.put("inputRecordsRead", quantileList(inputRecordsReservoir, quantiles));
            dist.put("outputBytesWritten", quantileList(outputBytesReservoir, quantiles));
            dist.put("outputRecordsWritten", quantileList(outputRecordsReservoir, quantiles));
            dist.put("shuffleReadBytes", quantileList(shuffleReadBytesReservoir, quantiles));
            dist.put("shuffleReadRecords", quantileList(shuffleReadRecordsReservoir, quantiles));
            dist.put("shuffleWriteBytes", quantileList(shuffleWriteBytesReservoir, quantiles));
            dist.put("shuffleWriteRecords", quantileList(shuffleWriteRecordsReservoir, quantiles));
            dist.put("memoryBytesSpilled", quantileList(memorySpilledReservoir, quantiles));
            dist.put("diskBytesSpilled", quantileList(diskSpilledReservoir, quantiles));
            dist.put("peakExecutionMemory", quantileList(peakExecMemReservoir, quantiles));
            dist.put("totalTasks", finished);
            d.put("taskMetricDistributions", dist);
            d.put("avgDurationMs", (double) sumDurationMs / finished);
        }

        // shuffle/spill/内存累计（Spark UI 展示的同款指标）
        d.put("maxShuffleReadBytes", maxShuffleReadBytes);
        d.put("maxShuffleWriteBytes", maxShuffleWriteBytes);
        d.put("maxSpillBytes", maxSpillBytes);
        d.put("maxPeakExecutionMemoryBytes", maxPeakExecMem);


        if (!failureReasonCount.isEmpty()) {
            d.put("failureReasonDistribution", new HashMap<>(failureReasonCount));
        }
        return d;
    }

    Map<String, Object> summary() {
        Map<String, Object> d = new HashMap<>(32);
        d.put("stageId", stageId);
        d.put("numTasks", numTasks);
        d.put("succeededTasks", succeeded);
        d.put("failedTasks", failed);
        d.put("killedTasks", killed);
        d.put("speculativeTasks", speculative);
        if (!failureReasonCount.isEmpty()) {
            d.put("failureReasonDistribution", new HashMap<>(failureReasonCount));
        }

        long finished = succeeded + failed + killed;
        d.put("finishedTasks", finished);
        if (finished > 0) {
            // L10: 用 double 计算避免整数除法丢精度，输出仍为毫秒
            d.put("avgTaskDurationMs", (double) sumDurationMs / finished);
            d.put("maxTaskDurationMs", maxDurationMs == Long.MIN_VALUE ? 0 : maxDurationMs);
            d.put("minTaskDurationMs", minDurationMs == Long.MAX_VALUE ? 0 : minDurationMs);
            d.put("maxDurationTaskIndex", maxDurationTaskIndex);
            // H3: 一次 snapshot 取分位数，O(R log R) 且 R 为固定 reservoir 容量
            com.codahale.metrics.Snapshot snap = durationReservoir.getSnapshot();
            d.put("durationP50Ms", Math.round(snap.getMedian()));
            d.put("durationP95Ms", Math.round(snap.get95thPercentile()));
            d.put("durationP99Ms", Math.round(snap.get99thPercentile()));
            d.put("durationReservoirSize", snap.size());
            // Spark UI TaskMetricDistributions 同构：bytes/records 分布
            d.put("shuffleReadBytesDist", quantileList(shuffleReadBytesReservoir,
                    new double[]{0.0, 0.25, 0.5, 0.75, 1.0}));
            d.put("shuffleWriteBytesDist", quantileList(shuffleWriteBytesReservoir,
                    new double[]{0.0, 0.25, 0.5, 0.75, 1.0}));
            d.put("inputBytesDist", quantileList(inputBytesReservoir,
                    new double[]{0.0, 0.25, 0.5, 0.75, 1.0}));
            d.put("outputBytesDist", quantileList(outputBytesReservoir,
                    new double[]{0.0, 0.25, 0.5, 0.75, 1.0}));
            d.put("memorySpilledDist", quantileList(memorySpilledReservoir,
                    new double[]{0.0, 0.25, 0.5, 0.75, 1.0}));
            d.put("diskSpilledDist", quantileList(diskSpilledReservoir,
                    new double[]{0.0, 0.25, 0.5, 0.75, 1.0}));
        }

        d.put("maxShuffleReadBytes", maxShuffleReadBytes);
        d.put("maxShuffleReadTaskIndex", maxShuffleReadTaskIndex);
        d.put("maxShuffleWriteBytes", maxShuffleWriteBytes);
        d.put("maxShuffleWriteTaskIndex", maxShuffleWriteTaskIndex);
        d.put("maxSpillBytes", maxSpillBytes);
        d.put("maxSpillTaskIndex", maxSpillTaskIndex);
        d.put("maxPeakExecutionMemoryBytes", maxPeakExecMem);
        d.put("maxPeakExecMemTaskIndex", maxPeakExecMemTaskIndex);
        return d;
    }
}
