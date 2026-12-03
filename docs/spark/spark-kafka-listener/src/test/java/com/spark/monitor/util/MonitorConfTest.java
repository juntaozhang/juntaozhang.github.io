package com.spark.monitor.util;

import org.apache.spark.SparkConf;
import org.junit.Test;
import static org.junit.Assert.*;

/** 回归：quantiles 解析容错（非法跳过/越界钳制/空串兜底） */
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

    /** 回归: linger 越界/负值会让 producer 构造必败(ConfigException)，必须钳制回默认 */
    @Test
    public void testLingerMsClampedToDeliveryRequestWindow() {
        assertEquals(3000L, MonitorConf.clampLingerMs(3000L, 15000L, 10000L));
        assertEquals("边界相等合法（kafka 允许 linger + request == delivery）",
                5000L, MonitorConf.clampLingerMs(5000L, 15000L, 10000L));
        assertEquals("越界回退默认 200ms", MonitorConf.DEFAULT_LINGER_MS,
                MonitorConf.clampLingerMs(6000L, 15000L, 10000L));
        assertEquals("负值回退默认 200ms", MonitorConf.DEFAULT_LINGER_MS,
                MonitorConf.clampLingerMs(-5L, 15000L, 10000L));
        assertEquals("0 合法（立即发送）", 0L, MonitorConf.clampLingerMs(0L, 15000L, 10000L));
    }

    private MonitorConf confWithPairs(String... kv) {
        SparkConf sc = new SparkConf().setAppName("test").setMaster("local[1]");
        for (int i = 0; i < kv.length; i += 2) {
            sc.set(kv[i], kv[i + 1]);
        }
        return new MonitorConf(sc);
    }

    /** 回归: send.static.info / environment.enabled 嵌套语义——总开关默认关闭，env 单独开启无效 */
    @Test
    public void testStaticInfoAndEnvNestedSemantics() {
        MonitorConf def = confWithPairs();
        assertFalse("send.static.info 默认关闭", def.isStaticInfoEnabled());
        assertFalse("environment.enabled 默认关闭", def.isEnvEnabled());

        MonitorConf envOnly = confWithPairs(MonitorConf.ENV_ENABLED, "true");
        assertFalse("单独开 environment.enabled 无效（受 send.static.info 嵌套控制）",
                envOnly.isEnvEnabled());

        MonitorConf staticOnly = confWithPairs(MonitorConf.SEND_STATIC_INFO, "true");
        assertTrue(staticOnly.isStaticInfoEnabled());
        assertFalse("总开关开、env 关：不发 environment", staticOnly.isEnvEnabled());

        MonitorConf both = confWithPairs(MonitorConf.SEND_STATIC_INFO, "true",
                MonitorConf.ENV_ENABLED, "true");
        assertTrue("两者都开才发 environment", both.isEnvEnabled());
    }

    /** 回归: 按事件类型逐个开关，默认关（opt-in）、按类型显式开启、互不影响 */
    @Test
    public void testPerEventToggle() {
        MonitorConf def = confWithPairs();
        assertFalse("默认关闭（按类型显式开启）", def.isEventEnabled("stage_task_metrics"));

        MonitorConf on = confWithPairs(
                "spark.metrics.kafka.event.stage_task_metrics.enabled", "true");
        assertTrue("按类型显式开启", on.isEventEnabled("stage_task_metrics"));
        assertFalse("其余类型仍默认关", on.isEventEnabled("stage_end"));
        assertFalse("未知类型默认关", on.isEventEnabled("no_such_type"));
    }
}
