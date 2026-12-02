package com.spark.monitor.util;

import org.apache.spark.SparkConf;
import org.junit.Test;
import static org.junit.Assert.*;

/** #2 回归：quantiles 解析容错（非法跳过/越界钳制/空串兜底） */
public class MonitorConfTest {

    private MonitorConf confWith(String quantiles) {
        SparkConf sc = new SparkConf().setAppName("test").setMaster("local[1]");
        sc.set(MonitorConf.TASK_DURATION_QUANTILES, quantiles);
        return new MonitorConf(sc);
    }

    @Test
    public void testValidQuantiles() {
        double[] q = confWith("0.0,0.25,0.5,0.75,1.0").getTaskDurationQuantiles();
        assertEquals(5, q.length);
        assertEquals(0.0, q[0], 1e-9);
        assertEquals(1.0, q[4], 1e-9);
    }

    @Test
    public void testInvalidEntrySkipped() {
        double[] q = confWith("0.5,abc,1.0").getTaskDurationQuantiles();
        assertEquals(2, q.length);
        assertEquals(0.5, q[0], 1e-9);
    }

    @Test
    public void testOutOfRangeClamped() {
        double[] q = confWith("-0.5,1.5,0.5").getTaskDurationQuantiles();
        assertEquals(3, q.length);
        assertEquals(0.0, q[0], 1e-9);  // -0.5 → 0.0
        assertEquals(1.0, q[1], 1e-9);  // 1.5 → 1.0
        assertEquals(0.5, q[2], 1e-9);
    }

    @Test
    public void testAllInvalidFallsBackToDefault() {
        double[] q = confWith("foo,bar,baz").getTaskDurationQuantiles();
        assertEquals(5, q.length);
        assertEquals(0.5, q[0], 1e-9);
        assertEquals(1.0, q[4], 1e-9);
    }

    @Test
    public void testEmptyStringFallsBackToDefault() {
        double[] q = confWith("").getTaskDurationQuantiles();
        assertTrue("空串应兜底默认值", q.length > 0);
    }

    @Test
    public void testShutdownDrainTimeoutClamped() {
        SparkConf sc = new SparkConf().setAppName("t").setMaster("local[1]");
        sc.set(MonitorConf.SHUTDOWN_DRAIN_TIMEOUT_SEC, "0");
        MonitorConf mc = new MonitorConf(sc);
        assertTrue("drain=0 应被钳制为>=1", mc.getShutdownDrainTimeoutSec() >= 1);

        sc.set(MonitorConf.SHUTDOWN_DRAIN_TIMEOUT_SEC, "-5");
        mc = new MonitorConf(sc);
        assertTrue("drain=-5 应被钳制为>=1", mc.getShutdownDrainTimeoutSec() >= 1);
    }
}
