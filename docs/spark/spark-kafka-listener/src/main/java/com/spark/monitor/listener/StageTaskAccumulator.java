package com.spark.monitor.listener;

import com.codahale.metrics.UniformReservoir;
import org.apache.spark.executor.TaskMetrics;
import org.apache.spark.scheduler.TaskInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * 每个 Stage 一份，随 task 结束实时累加，stage 结束时产出统计摘要。
 *
 * <p>重构要点：</p>
 * <ul>
 * <li>耗时分位数改用固定容量 {@link UniformReservoir}（默认 1024），
 * 内存有界、一次 snapshot 取分位（档位由 task.duration.quantiles 决定），
 * 不再无界 list + 全量三次排序；</li>
 * <li>事件不含 task 明细样本（stageInfoMap 只发聚合与分布），
 * 避免超大 stage 单条消息超过 Kafka message.max.bytes；</li>
 * <li>聚合计数（成功/失败/Shuffle/Spill 最大值等）全量精确，不受采样影响。</li>
 * </ul>
 *
 * <p>线程模型：recordTaskEnd 由 Spark 事件总线单线程调用；stageInfoMap 由
 * stage-progress 调度线程调用。计数字段为普通 long：lastActivityMs（volatile）在
 * record 方法<b>末尾</b>写入，淘汰判定（isEvictable）读到该值即附带读到本次调用的
 * 全部计数更新（volatile piggyback，最坏保守不淘汰）；
 * stageInfoMap 直接读计数字段，快照值可能陈旧/轻微撕裂——仅影响监控精度，不影响业务。
 * UniformReservoir 内部非同步（update 在总线线程，getSnapshot 在调度线程），同上容忍。</p>
 */
class StageTaskAccumulator {

    private final int stageId;
    private final int numTasks;
    /**
     * 运行中 task: taskIndex:attempt -> launchTime。实际并发受 executor slot 限制
     * （约等于总核数），Map 天然很小；上限兜底防 task 启动了却没收到 onTaskEnd
     * （丢 TaskEnd 的极端路径）导致无界增长。
     * 触顶策略 = <b>满了不放</b>：只拒绝新收，绝不挤掉已跟踪条目（可能正是长尾 task）。
     * 上限取 2 万 = 万核集群真实并发（~1 万）的 2 倍冗余，真实负载不触顶。
     */
    private static final int MAX_RUNNING_TRACKED = 20_000;
    private final Map<String, Long> runningTasks = new ConcurrentHashMap<>();
    /**
     * 触顶（≥MAX_RUNNING_TRACKED）拒收过新条目。被拒收的可能是仍在跑的长尾 task
     * （只是不被跟踪），"无在途 task"不再可信 → {@link #isEvictable} 永久禁删本条目。
     */
    private final LongAdder runningDropped = new LongAdder();
    /**
     * 最后一次 task 活动时间（task 启动/结束，毫秒）。用于僵尸条目陈旧淘汰判定
     * （见 {@link #isEvictable}）。volatile：淘汰判定在调度线程，写入在事件总线线程。
     */
    private volatile long lastActivityMs = System.currentTimeMillis();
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
    /**
     * 收到的 task 启动事件数（含推测/重试 attempt）。与结束数对账：
     * 结束数 > 启动数 说明总线丢过 TaskStart（该 stage 的事件流不可信），禁止淘汰。
     */
    private final LongAdder started = new LongAdder();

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
        // duration 保持高精度（1024），其余 11 个 reservoir 降为 256。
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

    /**
     * 记录 task 启动时间，供运行中 task 纳入分布计算。
     * 键用 index:attempt，避免推测执行双 attempt 同 index 互相覆盖/误删。
     */
    void recordTaskStart(int taskIndex, int attemptNumber, long launchTime) {
        String key = taskIndex + ":" + attemptNumber;
        started.increment();
        if (runningTasks.size() >= MAX_RUNNING_TRACKED) {
            // 满了不放：只拒绝新收，绝不挤掉已跟踪条目。被拒收的可能是仍在跑的
            // 长尾 task（只是不被跟踪）→ 标记降级，本条目永久禁删（宁可漏删不可误删）
            runningDropped.increment();
        } else {
            runningTasks.put(key, launchTime);
        }
        // 末尾写 volatile：读到 lastActivityMs 即附带读到上面全部计数/跟踪更新（R-14 JMM 闭合）
        lastActivityMs = System.currentTimeMillis();
    }

    void recordTaskEnd(TaskInfo info, TaskMetrics metrics, String failureClass) {
        long duration = info.finishTime() - info.launchTime();
        // 被拒收（满了不放）的 task 结束时 remove 返回 null，正常跳过
        runningTasks.remove(info.index() + ":" + info.attemptNumber());

        // 只用 Spark 原始类名（failureClass 由调用方保证非空），移除包装 Throwable 死参数

        switch (info.status()) {
            case "SUCCESS":
                succeeded++;
                break;
            case "KILLED":
                killed++;
                break;
            default:
                failed++;
                if (failureClass != null) {
                    String simple = simpleName(failureClass);
                    failureReasonCount.merge(simple, 1L, Long::sum);
                }
                break;
        }
        if (info.speculative()) {
            speculative++;
        }


        sumDurationMs += Math.max(duration, 0L);
        // 固定容量 reservoir，update O(1)，内存不随 task 数增长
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
        // 末尾写 volatile：读到 lastActivityMs 即附带读到上面全部计数/统计更新（R-14 JMM 闭合）
        lastActivityMs = System.currentTimeMillis();
    }


    /**
     * 僵尸条目陈旧淘汰判定。僵尸 = StageCompleted 事件被 Spark 总线溢出丢弃后残留的
     * 条目：全量 task 已结算、无在途 task、且超过 ttlMs 无任何 task 活动。
     *
     * <p>判据按"<b>宁可漏删、不可误删</b>"设计，长尾任务多道闩保护：</p>
     * <ul>
     * <li>长尾 stage：仍有 task 在跑（runningTasks 非空）→ 永不淘汰，进度快照继续，
     * 即使该 task 已跑数小时、无任何新事件也一样（不按"纯无活动时长"淘汰）；</li>
     * <li>真·卡住 stage：task 未全部结算（finished &lt; numTasks）→ 保留，
     * 冻结进度是真实告警信号；</li>
     * <li>总线丢过 TaskStart 的 stage：结束数 &gt; 启动数（见过结束未见启动）→
     * 事件流不可信，存在"在跑但不可见"的 task，禁止淘汰——即使它已结算且陈旧；</li>
     * <li>runningTasks 触顶拒收过新条目（{@code runningDropped > 0}）：满了不放时
     * 被拒收的可能是仍在跑的长尾 task（只是不被跟踪），"无在途"不再可信 →
     * 永久禁删本条目。</li>
     * </ul>
     *
     * <p>残余不可判窗口：TaskStart 被丢且该 attempt 的 TaskEnd 尚未到达时无证据可查，
     * 需同时满足 attempt 膨胀过 numTasks + TTL 内无活动才会误删，靠保守的 30min TTL 兜底
     * （见 AbstractKafkaSparkListener.STALE_ACCUMULATOR_TTL_MS）；
     * 漏删方向的代价只是多留一个条目，绝不静默丢在途统计。</p>
     *
     * @param nowMs  当前时间毫秒
     * @param ttlMs  无 task 活动的陈旧阈值（调用方传入，测试可注入 0 模拟已陈旧）
     */
    boolean isEvictable(long nowMs, long ttlMs) {
        long finished = succeeded + failed + killed;
        return nowMs - lastActivityMs >= ttlMs
                && runningTasks.isEmpty()
                && runningDropped.intValue() == 0
                && finished >= numTasks
                && finished <= started.intValue();
    }

    /**
     * 取全限定类名的 simple name，兼容 Scala 模块类（含 $ 的情况）
     */
    private static String simpleName(String className) {
        int dot = className.lastIndexOf('.');
        String n = dot >= 0 ? className.substring(dot + 1) : className;
        int dollar = n.indexOf('$');
        return dollar >= 0 ? n.substring(0, dollar) : n;
    }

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

    /**
     * 运行中 task 的当前已运行时长列表
     */
    private List<Long> runningElapsedList() {
        long now = System.currentTimeMillis();
        List<Long> list = new ArrayList<>();
        for (Long launch : runningTasks.values()) {
            list.add(Math.max(0, now - launch));
        }
        Collections.sort(list);
        return list;
    }

    /**
     * 从 reservoir 按给定分位数取值列表（Spark UI TaskMetricDistributions 同构）
     */
    private List<Double> quantileList(UniformReservoir res, double[] quantiles) {
        com.codahale.metrics.Snapshot snap = res.getSnapshot();
        List<Double> vals = new ArrayList<>();
        for (double q : quantiles) {
            vals.add((double) Math.round(snap.getValue(q)));
        }
        return vals;
    }

    /**
     * duration 分位提取的内部口径（completed-only，毫秒四舍五入）。
     * 并集 metric 的 "duration" 槽在此基础上混入运行中 task 已运行时长
     * （见 {@link #durationWithRunningQuantiles}，长尾感知）——唯一的口径差异。
     */
    private List<Double> durationQuantiles(double[] quantiles) {
        return quantileList(durationReservoir, quantiles);
    }

    /**
     * stage 指标全集（summary ∪ progressSnapshot 并集），分布字段直接平铺
     * （不再嵌套 taskMetricDistributions 包装，也无 totalTasks 冗余——等于 finishedTasks）。
     * 两个上报时机共用同一 schema：stage_progress 周期上报 与
     * stage_task_metrics（stage 结束 / 陈旧淘汰）上报，下游只认这一个 metric。
     *
     * <p>分位档位统一由 task.duration.quantiles 决定：{@code quantiles} 数组与各分位
     * 数组按索引对齐（Spark UI TaskMetricDistributions 的 quantiles 对齐结构；指标为
 * task 墙钟时长口径，不等同 UI 的 executorRunTime 语义）；{@code duration} 混入
     * 运行中 task 已运行时长（长尾感知），stage 结束时在途已清空自然收敛为
     * completed-only（{@code durationCompleted} 为纯 completed 口径）。</p>
     */
    Map<String, Object> stageInfoMap(double[] quantiles) {
        Map<String, Object> d = new HashMap<>(48);
        long finished = succeeded + failed + killed;

        // —— 计数 / 失败原因 / 极值 ——
        d.put("stageId", stageId);
        d.put("numTasks", numTasks);
        d.put("succeededTasks", succeeded);
        d.put("failedTasks", failed);
        d.put("killedTasks", killed);
        d.put("speculativeTasks", speculative);
        d.put("finishedTasks", finished);
        // 满了不放的拒收计数：>0 表示在途跟踪已退化（分布/计数偏旧）——不静默丢，
        // 下游可见；同时该值>0 也是淘汰禁删闩的依据
        d.put("runningTasksDropped", runningDropped);
        if (!failureReasonCount.isEmpty()) {
            d.put("failureReasonDistribution", new HashMap<>(failureReasonCount));
        }
        // shuffle/spill/内存累计（Spark UI 展示的同款指标）
        d.put("maxShuffleReadBytes", maxShuffleReadBytes);
        d.put("maxShuffleWriteBytes", maxShuffleWriteBytes);
        d.put("maxSpillBytes", maxSpillBytes);
        d.put("maxPeakExecutionMemoryBytes", maxPeakExecMem);

        // —— 进度（周期上报与终态同一 schema）——
        d.put("progressRatio", numTasks > 0 ? (double) finished / numTasks : 0.0);
        d.put("runningTasks", runningTasks.size());
        d.put("runningElapsedMs", runningElapsedList());

        // —— 终态统计（周期上报时为"至今为止"值）——
        if (finished > 0) {
            // 用 double 计算避免整数除法丢精度，输出仍为毫秒
            d.put("avgTaskDurationMs", (double) sumDurationMs / finished);
            d.put("maxTaskDurationMs", maxDurationMs == Long.MIN_VALUE ? 0 : maxDurationMs);
            d.put("minTaskDurationMs", minDurationMs == Long.MAX_VALUE ? 0 : minDurationMs);
            d.put("maxDurationTaskIndex", maxDurationTaskIndex);
            d.put("durationReservoirSize", durationReservoir.getSnapshot().size());
        }
        // 极值所在 task 分区（字节极值见上），定位倾斜
        d.put("maxShuffleReadTaskIndex", maxShuffleReadTaskIndex);
        d.put("maxShuffleWriteTaskIndex", maxShuffleWriteTaskIndex);
        d.put("maxSpillTaskIndex", maxSpillTaskIndex);
        d.put("maxPeakExecMemTaskIndex", maxPeakExecMemTaskIndex);

        // —— 分位分布（平铺，档位由 task.duration.quantiles 决定）——
        if (finished > 0) {
            List<Double> qList = new ArrayList<>();
            for (double q : quantiles) {
                qList.add(q);
            }
            d.put("quantiles", qList);
            d.put("duration", durationWithRunningQuantiles(quantiles));
            // task 墙钟时长（finish−launch）的 completed-only 口径。注意不是 Spark UI
            // 的 executorRunTime（executor 运行时间，见 stage_end 聚合事件 executorRunTimeMs）
            d.put("durationCompleted", durationQuantiles(quantiles));
            d.put("inputBytesRead", quantileList(inputBytesReservoir, quantiles));
            d.put("inputRecordsRead", quantileList(inputRecordsReservoir, quantiles));
            d.put("outputBytesWritten", quantileList(outputBytesReservoir, quantiles));
            d.put("outputRecordsWritten", quantileList(outputRecordsReservoir, quantiles));
            d.put("shuffleReadBytes", quantileList(shuffleReadBytesReservoir, quantiles));
            d.put("shuffleReadRecords", quantileList(shuffleReadRecordsReservoir, quantiles));
            d.put("shuffleWriteBytes", quantileList(shuffleWriteBytesReservoir, quantiles));
            d.put("shuffleWriteRecords", quantileList(shuffleWriteRecordsReservoir, quantiles));
            d.put("memoryBytesSpilled", quantileList(memorySpilledReservoir, quantiles));
            d.put("diskBytesSpilled", quantileList(diskSpilledReservoir, quantiles));
            d.put("peakExecutionMemory", quantileList(peakExecMemReservoir, quantiles));
        }
        return d;
    }
}
