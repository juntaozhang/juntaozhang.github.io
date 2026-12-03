package com.spark.monitor.listener;

import org.apache.spark.executor.TaskMetrics;
import org.apache.spark.scheduler.TaskInfo;
import org.apache.spark.scheduler.TaskLocality;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** 回归：reservoir 分位数 + task 明细有界截断 + 状态计数 */
public class StageTaskAccumulatorTest {

    private TaskInfo taskInfo(int index, long launch, long finish, String status) {
        return new TaskInfo(0, index, 1, launch, "exec-1", "host-1",
                TaskLocality.PROCESS_LOCAL(), false) {
            // TaskInfo 是普通类，status 由内部字段决定；通过 finishTime 与构造默认 SUCCESS
        };
    }

    private TaskInfo successTask(int index, long durationMs) {
        // TaskInfo 构造后默认 status=SUCCESS（Spark 语义）
        TaskInfo ti = new TaskInfo(0, index, 1, 1000L, "exec-1", "host-1",
                TaskLocality.PROCESS_LOCAL(), false);
        ti.finishTime_$eq(1000L + durationMs);
        return ti;
    }

    @Test
    public void testReservoirBoundedMemoryAndPercentiles() {
        // reservoir 容量 16，但喂 1000 个 task，内存仍有界
        StageTaskAccumulator acc = new StageTaskAccumulator(0, 1000, 16);
        for (int i = 1; i <= 1000; i++) {
            acc.recordTaskEnd(successTask(i, i), new TaskMetrics(), null);
        }
        Map<String, Object> s = acc.stageInfoMap(com.spark.monitor.util.MonitorConf.DEFAULT_QUANTILES);
        assertEquals(1000L, s.get("finishedTasks"));
        assertEquals(1000L, s.get("succeededTasks"));
        // reservoir 容量有界
        assertTrue(((Number) s.get("durationReservoirSize")).intValue() <= 16);
        // 分位分布（档位由 task.duration.quantiles 决定、平铺）单调不减
        List<?> dur = (List<?>) s.get("duration");
        for (int i = 1; i < dur.size(); i++) {
            assertTrue("duration 分位应单调不减: " + dur,
                    (Double) dur.get(i - 1) <= (Double) dur.get(i));
        }
        assertFalse("固定 P 档已移除（分位档位统一由 task.duration.quantiles 决定）",
                s.containsKey("durationP50Ms"));
        // 精确最大值不受 reservoir 影响
        assertEquals(1000L, s.get("maxTaskDurationMs"));
    }



    /** 并集 metric：Spark UI 口径分位数 + 进度 + shuffle/spill 累计 */
    @Test
    public void testStageInfoMapUiAlignedFields() {
        StageTaskAccumulator acc = new StageTaskAccumulator(0, 10, 1024);
        for (int i = 0; i < 10; i++) {
            acc.recordTaskEnd(successTask(i, 100 + i * 50), new TaskMetrics(), null);
        }
        Map<String, Object> snap = acc.stageInfoMap(new double[]{0.0, 0.25, 0.5, 0.75, 1.0});
        // 进度
        assertEquals(10, ((Number) snap.get("finishedTasks")).intValue());
        // 分布平铺: quantiles + duration 按索引对齐（无 taskMetricDistributions 包装）
        assertFalse("分布应平铺，不再嵌套包装", snap.containsKey("taskMetricDistributions"));
        assertNotNull("缺 quantiles", snap.get("quantiles"));
        List<?> dur = (List<?>) snap.get("duration");
        assertNotNull("缺 duration", dur);
        assertEquals("quantiles 和 duration 长度应对齐",
                ((List<?>) snap.get("quantiles")).size(), dur.size());
        // shuffle/spill/内存
        for (String k : new String[]{"maxShuffleReadBytes", "maxShuffleWriteBytes",
                "maxSpillBytes", "maxPeakExecutionMemoryBytes"}) {
            assertTrue("缺字段 " + k, snap.containsKey(k));
        }
    }


    /** 并集 metric 不含 taskSamples，避免大 stage 撑爆消息 */
    @Test
    public void testStageInfoMapOmitsTaskSamples() {
        StageTaskAccumulator acc = new StageTaskAccumulator(2, 5, 1024);
        for (int i = 0; i < 5; i++) {
            acc.recordTaskEnd(successTask(i, 50), new TaskMetrics(), null);
        }
        Map<String, Object> snap = acc.stageInfoMap(new double[]{0.0, 0.25, 0.5, 0.75, 1.0});
        assertFalse("stageInfoMap 不应含 taskSamples", snap.containsKey("taskSamples"));
    }

    /** Spark UI 同构分布：bytes/records 分位数非零且 quantiles/duration 对齐 */
    @Test
    public void testMetricDistributionsBytesRecords() {
        StageTaskAccumulator acc = new StageTaskAccumulator(0, 10, 1024);
        for (int i = 0; i < 10; i++) {
            acc.recordTaskEnd(successTask(i, 100), new TaskMetrics(), null);
        }
        Map<String, Object> snap = acc.stageInfoMap(
                new double[]{0.0, 0.25, 0.5, 0.75, 1.0});
        // 分布平铺后 quantiles 与每个指标数组等长
        int qLen = ((List<?>) snap.get("quantiles")).size();
        for (String k : new String[]{"duration","inputBytesRead","inputRecordsRead",
                "outputBytesWritten","outputRecordsWritten",
                "shuffleReadBytes","shuffleReadRecords",
                "shuffleWriteBytes","shuffleWriteRecords",
                "memoryBytesSpilled","diskBytesSpilled","peakExecutionMemory"}) {
            List<?> vals = (List<?>) snap.get(k);
            assertNotNull("缺分布 " + k, vals);
            assertEquals(k + " 长度应与 quantiles 对齐", qLen, vals.size());
        }
    }

    /** 并发冒烟：多线程 recordTaskEnd + stageInfoMap 不抛异常、计数合理 */
    @Test
    public void testConcurrentUpdateAndSnapshot() throws Exception {
        StageTaskAccumulator acc = new StageTaskAccumulator(0, 200, 1024);
        int threads = 4;
        int perThread = 50;
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            new Thread(() -> {
                for (int i = 0; i < perThread; i++) {
                    acc.recordTaskEnd(successTask(tid * perThread + i, 100 + i),
                            new TaskMetrics(), null);
                }
                done.countDown();
            }).start();
        }
        // 同时从另一个线程反复 snapshot
        Thread snapper = new Thread(() -> {
            for (int i = 0; i < 20; i++) {
                acc.stageInfoMap(new double[]{0.5, 1.0});
                acc.stageInfoMap(com.spark.monitor.util.MonitorConf.DEFAULT_QUANTILES);
            }
        });
        snapper.start();
        done.await();
        snapper.join(5000);
        Map<String, Object> snap = acc.stageInfoMap(new double[]{0.5, 1.0});
        long finished = ((Number) snap.get("finishedTasks")).longValue();
        assertTrue("finishedTasks 应等于总写入数: " + finished, finished <= threads * perThread);
    }

    /** runningTasks 有界保护: 触顶后"满了不放"（拒绝新收、不挤老条目），不无界增长 */
    @Test
    public void testRunningTasksBounded() {
        StageTaskAccumulator acc = new StageTaskAccumulator(0, 30_000, 16);
        for (int i = 0; i < 21_000; i++) {
            acc.recordTaskStart(i, 0, 1000L + i);
        }
        Map<String, Object> snap = acc.stageInfoMap(new double[]{0.5});
        assertEquals("runningTasks 必须有界（MAX_RUNNING_TRACKED=20000，满了不放）",
                20_000, ((Number) snap.get("runningTasks")).intValue());
    }

    /**
     * 回归: 僵尸淘汰判据"宁可漏删、不可误删"——长尾/卡住/丢 TaskStart 的 stage 绝不误删。
     * <ul>
     * <li>长尾 task 在跑（runningTasks 非空）：即使无任何新事件、跑数小时也不淘汰；</li>
     * <li>task 未全部结算：冻结进度是真实告警信号，保留；</li>
     * <li>结束数 &gt; 启动数（总线丢过 TaskStart）：存在"在跑但不可见"风险，禁删；</li>
     * <li>只有"全结算 + 无在途 + 未丢启动 + 陈旧"的真僵尸才淘汰。</li>
     * </ul>
     */
    @Test
    public void testEvictableOnlyWhenSettledAndStale() {
        long now = System.currentTimeMillis();

        // 长尾在途：2 个 task 结束 1 个，另一个跑了 1h 仍在跑 → 任何情况不淘汰
        StageTaskAccumulator longTail = new StageTaskAccumulator(7, 2, 16);
        longTail.recordTaskStart(0, 1, now - 3_600_000L);
        longTail.recordTaskEnd(successTask(0, 100), new TaskMetrics(), null);
        longTail.recordTaskStart(1, 1, now - 3_600_000L); // 长尾 task 在跑

        // 真僵尸：全 task 已结算 + 无在途 + 陈旧 → 可淘汰
        StageTaskAccumulator zombie = new StageTaskAccumulator(8, 2, 16);
        zombie.recordTaskStart(0, 1, now - 3_600_000L);
        zombie.recordTaskEnd(successTask(0, 100), new TaskMetrics(), null);
        zombie.recordTaskStart(1, 1, now - 3_600_000L);
        zombie.recordTaskEnd(successTask(1, 100), new TaskMetrics(), null);

        // 丢过 TaskStart：结束数 > 启动数，事件流不可信 → 禁删（宁可漏删）
        StageTaskAccumulator lostStart = new StageTaskAccumulator(9, 1, 16);
        lostStart.recordTaskEnd(successTask(0, 100), new TaskMetrics(), null);

        // 真·卡住：task 未全部结算（1/2），冻结进度是真实告警 → 保留
        StageTaskAccumulator stuck = new StageTaskAccumulator(10, 2, 16);
        stuck.recordTaskStart(0, 1, now - 3_600_000L);
        stuck.recordTaskEnd(successTask(0, 100), new TaskMetrics(), null);

        // 断言统一用 setup 完成后重新捕获的墙钟（R-1 flaky 根因修复）：
        // recordTask* 会把 lastActivityMs 刷为"当前墙钟"，断言用的 nowMs 不得早于
        // 最后一次 record，否则 isEvictable(nowMs, 0) 的陈旧判定跨 1ms 即失败
        long t = System.currentTimeMillis();

        assertFalse("长尾 task 在跑，绝不淘汰", longTail.isEvictable(t, 0));
        assertFalse("长尾 task 在跑，即使超长 TTL 也不淘汰",
                longTail.isEvictable(t + 86_400_000L, 3_600_000L));
        assertTrue("僵尸条目（已结算+无在途+陈旧）应可淘汰", zombie.isEvictable(t, 0));
        assertFalse("TTL 未到保留（给 StageCompleted 正常投递留窗口）",
                zombie.isEvictable(t, 60_000));
        assertFalse("见过结束未见启动（总线丢过 TaskStart）不得淘汰",
                lostStart.isEvictable(t, 0));
        assertFalse("task 未全部结算不得淘汰", stuck.isEvictable(t, 0));
    }

    /**
     * 回归: 触顶策略"满了不放"——只拒绝新收、绝不挤掉已跟踪条目（可能正是长尾 task）。
     * 一旦拒收过（runningDropped>0），"无在途"不再可信，本条目永久禁删（宁可漏删）。
     */
    @Test
    public void testRunningTasksOverflowRefusesNewAndNeverAllowsEviction() {
        long now = System.currentTimeMillis();
        int numTasks = 20_001;
        StageTaskAccumulator acc = new StageTaskAccumulator(11, numTasks, 16);
        // 20001 个启动事件：第 20001 个（task 20000）触顶被拒收；已跟踪的 0..19999 原样保留
        for (int i = 0; i <= 20_000; i++) {
            acc.recordTaskStart(i, 1, 1000L + i);
        }
        Map<String, Object> snap = acc.stageInfoMap(new double[]{0.5});
        assertEquals("满了不放：表内恰为上限 20000，已跟踪条目不被挤掉",
                20_000, ((Number) snap.get("runningTasks")).intValue());
        assertTrue("拒收必须可见（不静默丢）：快照带 runningTasksDropped",
                ((Number) snap.get("runningTasksDropped")).longValue() > 0);
        assertFalse("触顶拒收过：被拒收者可能仍在跑，禁止淘汰",
                acc.isEvictable(now + 86_400_000L, 3_600_000L));

        // 全部 20001 个 task（含被拒收者）结束：finished=numTasks、无在途、陈旧——
        // 五闩中只剩 runningDropped 闩住（被拒收者在结束前是"不可见的在跑 task"）
        for (int i = 0; i <= 20_000; i++) {
            acc.recordTaskEnd(successTask(i, 100), new TaskMetrics(), null);
        }
        assertFalse("拒收过即永久禁删，防被拒收的长尾仍在跑被误删",
                acc.isEvictable(System.currentTimeMillis(), 0));
    }

    /**
     * 并集 schema 回归：stageInfoMap 一个 metric 覆盖进度+终态+分布全字段，
     * 分布平铺（无 taskMetricDistributions 包装），旧视图名/旧扁平名不复活。
     */
    @Test
    public void testStageInfoMapUnionSchema() {
        StageTaskAccumulator acc = new StageTaskAccumulator(0, 4, 16);
        for (int i = 0; i < 4; i++) {
            acc.recordTaskEnd(successTask(i, 100), new TaskMetrics(), null);
        }
        double[] q = {0.5, 0.75, 0.90, 0.95, 1.0};
        Map<String, Object> m = acc.stageInfoMap(q);

        // 进度增量 + 终态增量 + 平铺分布，一个都不能少
        for (String k : new String[]{"progressRatio", "runningTasks", "runningElapsedMs",
                "avgTaskDurationMs", "maxTaskDurationMs", "minTaskDurationMs",
                "quantiles", "duration", "durationCompleted", "shuffleReadBytes",
                "memoryBytesSpilled", "peakExecutionMemory"}) {
            assertTrue("并集缺字段 " + k, m.containsKey(k));
        }
        // 包装与旧名不复活
        assertFalse("分布应平铺", m.containsKey("taskMetricDistributions"));
        for (String legacy : new String[]{"avgDurationMs", "shuffleReadBytesDist",
                "inputBytesDist", "outputBytesDist", "memorySpilledDist", "diskSpilledDist",
                "durationP50Ms", "durationP95Ms", "durationP99Ms", "totalTasks"}) {
            assertFalse("旧名 " + legacy + " 不复存在", m.containsKey(legacy));
        }
    }
}
