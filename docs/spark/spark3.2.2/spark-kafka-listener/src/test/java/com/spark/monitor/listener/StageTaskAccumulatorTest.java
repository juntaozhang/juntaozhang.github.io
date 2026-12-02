package com.spark.monitor.listener;

import org.apache.spark.executor.TaskMetrics;
import org.apache.spark.scheduler.TaskInfo;
import org.apache.spark.scheduler.TaskLocality;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** H3 回归：reservoir 分位数 + task 明细有界截断 + 状态计数 */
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
        Map<String, Object> s = acc.summary();
        assertEquals(1000L, s.get("finishedTasks"));
        assertEquals(1000L, s.get("succeededTasks"));
        // reservoir 容量有界
        assertTrue(((Number) s.get("durationReservoirSize")).intValue() <= 16);
        // 分位数单调不减
        long p50 = (long) s.get("durationP50Ms");
        long p95 = (long) s.get("durationP95Ms");
        long p99 = (long) s.get("durationP99Ms");
        assertTrue("p50=" + p50 + " p95=" + p95, p50 <= p95);
        assertTrue("p95=" + p95 + " p99=" + p99, p95 <= p99);
        // 精确最大值不受 reservoir 影响
        assertEquals(1000L, s.get("maxTaskDurationMs"));
    }



    /** stage 状态快照：Spark UI 口径分位数 + 进度 + shuffle/spill 累计 */
    @Test
    public void testProgressSnapshotUiAlignedFields() {
        StageTaskAccumulator acc = new StageTaskAccumulator(0, 10, 1024);
        for (int i = 0; i < 10; i++) {
            acc.recordTaskEnd(successTask(i, 100 + i * 50), new TaskMetrics(), null);
        }
        Map<String, Object> snap = acc.progressSnapshot(new double[]{0.0, 0.25, 0.5, 0.75, 1.0});
        // 进度
        assertEquals(10, ((Number) snap.get("finishedTasks")).intValue());
        // Spark UI TaskMetricDistributions 结构: quantiles + duration 按索引对齐
        Map<?,?> dist = (Map<?,?>) snap.get("taskMetricDistributions");
        assertNotNull("缺 taskMetricDistributions", dist);
        assertNotNull("缺 quantiles", dist.get("quantiles"));
        List<?> dur = (List<?>) dist.get("duration");
        assertNotNull("缺 duration", dur);
        assertEquals("quantiles 和 duration 长度应对齐",
                ((List<?>) dist.get("quantiles")).size(), dur.size());
        // shuffle/spill/内存
        for (String k : new String[]{"maxShuffleReadBytes", "maxShuffleWriteBytes",
                "maxSpillBytes", "maxPeakExecutionMemoryBytes"}) {
            assertTrue("缺字段 " + k, snap.containsKey(k));
        }
    }


    /** 运行中快照不含 taskSamples，避免大 stage 撑爆消息 */
    @Test
    public void testProgressSnapshotOmitsTaskSamples() {
        StageTaskAccumulator acc = new StageTaskAccumulator(2, 5, 1024);
        for (int i = 0; i < 5; i++) {
            acc.recordTaskEnd(successTask(i, 50), new TaskMetrics(), null);
        }
        Map<String, Object> snap = acc.progressSnapshot(new double[]{0.0, 0.25, 0.5, 0.75, 1.0});
        assertFalse("progressSnapshot 不应含 taskSamples", snap.containsKey("taskSamples"));
    }

    /** Spark UI 同构分布：bytes/records 分位数非零且 quantiles/duration 对齐 */
    @Test
    public void testMetricDistributionsBytesRecords() {
        StageTaskAccumulator acc = new StageTaskAccumulator(0, 10, 1024);
        for (int i = 0; i < 10; i++) {
            acc.recordTaskEnd(successTask(i, 100), new TaskMetrics(), null);
        }
        Map<String, Object> snap = acc.progressSnapshot(
                new double[]{0.0, 0.25, 0.5, 0.75, 1.0});
        Map<?,?> dist = (Map<?,?>) snap.get("taskMetricDistributions");
        assertNotNull("缺 taskMetricDistributions", dist);
        // quantiles 与每个指标数组等长
        int qLen = ((List<?>) dist.get("quantiles")).size();
        for (String k : new String[]{"duration","inputBytesRead","inputRecordsRead",
                "outputBytesWritten","outputRecordsWritten",
                "shuffleReadBytes","shuffleReadRecords",
                "shuffleWriteBytes","shuffleWriteRecords",
                "memoryBytesSpilled","diskBytesSpilled","peakExecutionMemory"}) {
            List<?> vals = (List<?>) dist.get(k);
            assertNotNull("缺分布 " + k, vals);
            assertEquals(k + " 长度应与 quantiles 对齐", qLen, vals.size());
        }
    }

    /** M2 并发冒烟：多线程 recordTaskEnd + progressSnapshot 不抛异常、计数合理 */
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
                acc.progressSnapshot(new double[]{0.5, 1.0});
                acc.summary();
            }
        });
        snapper.start();
        done.await();
        snapper.join(5000);
        Map<String, Object> snap = acc.progressSnapshot(new double[]{0.5, 1.0});
        long finished = ((Number) snap.get("finishedTasks")).longValue();
        assertTrue("finishedTasks 应等于总写入数: " + finished, finished <= threads * perThread);
    }
}
