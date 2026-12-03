package com.spark.monitor.listener;

import com.spark.monitor.model.EventType;
import com.spark.monitor.model.SparkMetricEvent;
import com.spark.monitor.sink.EventSink;
import org.apache.spark.TaskEndReason;
import org.apache.spark.executor.TaskMetrics;
import org.apache.spark.scheduler.SparkListenerStageSubmitted;
import org.apache.spark.scheduler.SparkListenerTaskEnd;
import org.apache.spark.scheduler.StageInfo;
import org.apache.spark.scheduler.TaskInfo;
import org.apache.spark.scheduler.TaskLocality;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.Assert.*;

/**
 * 回归：
 * <ul>
 * <li>迟到 TaskEnd（stageCompleted 已处理/事件丢失）绝不新建 accumulator（防 ~30KB/份 泄漏）；</li>
 * <li>事件发送与统计解耦——无 accumulator 时 shuffle_fetch_failure 照发；</li>
 * <li>stage 级不设容量上限（生命周期天然有界），stage_start 必发（runningTasks
 * 的有界保护见 {@link StageTaskAccumulatorTest}）。</li>
 * </ul>
 *
 * <p>通过反射注入就绪状态（initialized/sink），单测无需 SparkEnv/Kafka。</p>
 */
public class KafkaSparkListenerTest {

    private static KafkaSparkListener readyListener(final List<SparkMetricEvent> out)
            throws Exception {
        KafkaSparkListener listener = new KafkaSparkListener();
        setField(listener, "initialized", true);
        // 测试基座：逐类型开启全部事件（生产默认全关、opt-in）
        org.apache.spark.SparkConf conf = new org.apache.spark.SparkConf();
        for (EventType t : EventType.values()) {
            conf.set("spark.metrics.kafka.event." + t.getType() + ".enabled", "true");
        }
        setField(listener, "monitorConf", new com.spark.monitor.util.MonitorConf(conf));
        setField(listener, "sink", new EventSink() {
            @Override
            public void send(SparkMetricEvent event) {
                out.add(event);
            }

            @Override
            public void close() {
            }
        });
        return listener;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = AbstractKafkaSparkListener.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, StageTaskAccumulator> trackedStagesMap(
            KafkaSparkListener listener) throws Exception {
        Field f = AbstractKafkaSparkListener.class.getDeclaredField("stageAccumulators");
        f.setAccessible(true);
        return (Map<Integer, StageTaskAccumulator>) f.get(listener);
    }

    private static TaskInfo finishedTaskInfo() {
        TaskInfo ti = new TaskInfo(1, 0, 0, 1000L, "exec-1", "host-1",
                TaskLocality.PROCESS_LOCAL(), false);
        ti.finishTime_$eq(2000L);
        return ti;
    }

    private static SparkListenerTaskEnd taskEnd(int stageId, TaskEndReason reason) {
        return new SparkListenerTaskEnd(stageId, 0, "ResultTask", reason,
                finishedTaskInfo(), new org.apache.spark.executor.ExecutorMetrics(),
                new TaskMetrics());
    }

    /** 用原始类名含 FetchFailed 的失败原因，验证 shuffle 事件按类名识别 */
    private static TaskEndReason fetchFailedReason() {
        scala.Option<org.apache.spark.ThrowableSerializationWrapper> none =
                scala.Option$.MODULE$.<org.apache.spark.ThrowableSerializationWrapper>apply(null);
        return new org.apache.spark.ExceptionFailure(
                "org.apache.spark.shuffle.FetchFailedException", "boom",
                new StackTraceElement[0], "full", none,
                org.apache.spark.ExceptionFailure.apply$default$6(),
                org.apache.spark.ExceptionFailure.apply$default$7(),
                org.apache.spark.ExceptionFailure.apply$default$8());
    }

    @SuppressWarnings("unchecked")
    private static <T> scala.collection.Seq<T> emptySeq() {
        return (scala.collection.Seq<T>) scala.collection.immutable.Nil$.MODULE$;
    }

    private static StageInfo stageInfo(int stageId, int numTasks) {
        return new StageInfo(stageId, 0, "test-stage", numTasks,
                emptySeq(), emptySeq(), "details",
                StageInfo.$lessinit$greater$default$8(),
                StageInfo.$lessinit$greater$default$9(),
                StageInfo.$lessinit$greater$default$10(),
                0);
    }

    @Test
    public void testLateTaskEndDoesNotLeakAccumulator() throws Exception {
        List<SparkMetricEvent> out = new ArrayList<>();
        KafkaSparkListener listener = readyListener(out);
        // stage 42 从未收到 StageSubmitted（迟到/事件丢失路径）：只跳过统计，不新建
        listener.onTaskEnd(taskEnd(42, org.apache.spark.Success$.MODULE$));
        assertEquals("迟到 TaskEnd 不应创建 accumulator（防泄漏回归）",
                0, trackedStagesMap(listener).size());
    }

    @Test
    public void testShuffleFetchFailureEmittedWithoutAccumulator() throws Exception {
        List<SparkMetricEvent> out = new ArrayList<>();
        KafkaSparkListener listener = readyListener(out);
        listener.onTaskEnd(taskEnd(43, fetchFailedReason()));
        assertEquals("shuffle_fetch_failure 事件与统计解耦，无 accumulator 也照发",
                1, out.size());
        assertEquals(EventType.SHUFFLE_FETCH_FAILURE.getType(), out.get(0).getEventType());
        assertEquals("统计仍不应新建", 0, trackedStagesMap(listener).size());
    }

    /**
     * 定案：stage 级不设容量上限——生命周期有界（建于 StageSubmitted、
     * 删于 StageCompleted），task 明细不持久化；容量上限会静默丢在途 stage 统计。
     * 僵尸残留（StageCompleted 事件丢失）不靠容量上限治理，由陈旧淘汰兜底
     * （见 {@link #testStaleSettledAccumulatorEvictedWithoutEmission}）。
     */
    @Test
    public void testStageStartAlwaysEmittedAndNoCapTracking() throws Exception {
        List<SparkMetricEvent> out = new ArrayList<>();
        KafkaSparkListener listener = readyListener(out);
        Map<Integer, StageTaskAccumulator> map = trackedStagesMap(listener);
        // 超出原 MAX_TRACKED_STAGES(2000) 的存量统计也不影响新 stage 跟踪与事件上报
        for (int i = 0; i < 2500; i++) {
            map.put(i, new StageTaskAccumulator(i, 4, 1));
        }
        listener.onStageSubmitted(
                new SparkListenerStageSubmitted(stageInfo(9999, 4), new Properties()));
        assertEquals("stage_start 必发（事件与统计解耦）", 1, out.size());
        assertEquals(EventType.STAGE_START.getType(), out.get(0).getEventType());
        assertEquals("无容量上限：新旧 stage 全部保留", 2501, map.size());
        assertTrue("新 stage 必须被跟踪", map.containsKey(9999));
        assertTrue("存量 stage 不被容量上限淘汰", map.containsKey(0));
    }

    /**
     * 回归: StageCompleted 事件丢失产生的僵尸条目按"全 task 已结算 + 无在途 +
     * 未丢 TaskStart + 陈旧"淘汰（宁可漏删不可误删，见 StageTaskAccumulatorTest）。
     * 淘汰为纯清理：不补发任何事件（日志留痕），未结算的真实在途条目保留。
     */
    @Test
    public void testStaleSettledAccumulatorEvictedWithoutEmission() throws Exception {
        List<SparkMetricEvent> out = new ArrayList<>();
        KafkaSparkListener listener = readyListener(out);
        Map<Integer, StageTaskAccumulator> map = trackedStagesMap(listener);

        // 僵尸场景：stage 11 唯一 task 已启动并结束，StageCompleted 事件丢失（不再送达）
        listener.onStageSubmitted(new SparkListenerStageSubmitted(stageInfo(11, 1), new Properties()));
        map.get(11).recordTaskStart(0, 0, 1000L); // 与 taskEnd 的 TaskInfo(index=0,attempt=0) 配对
        listener.onTaskEnd(taskEnd(11, org.apache.spark.Success$.MODULE$));
        // 真实在途场景：stage 12 两个 task 只启动并结束一个
        listener.onStageSubmitted(new SparkListenerStageSubmitted(stageInfo(12, 2), new Properties()));
        map.get(12).recordTaskStart(0, 0, 1000L);
        listener.onTaskEnd(taskEnd(12, org.apache.spark.Success$.MODULE$));
        out.clear();

        // ttlMs=0 判定"已陈旧"（确定性测试注入；生产用固定 30min 阈值
        // STALE_ACCUMULATOR_TTL_MS，宁可漏删不可误删）
        listener.evictStaleAccumulators(System.currentTimeMillis(), 0L);

        assertFalse("已结算的僵尸条目应被淘汰", map.containsKey(11));
        assertTrue("未结算的真实在途条目不得淘汰", map.containsKey(12));
        assertEquals("纯清理不补发事件（审计走 driver 日志）", 0, out.size());
    }

    /** R-12 回归: 敏感键黑名单覆盖 jaas/passwd/pwd/private.key/keystore 等变体 */
    @Test
    public void testSensitiveKeyBlacklistCoversJaasAndVariants() throws Exception {
        KafkaSparkListener listener = new KafkaSparkListener();
        java.lang.reflect.Method m = AbstractKafkaSparkListener.class
                .getDeclaredMethod("isSensitive", String.class);
        m.setAccessible(true);
        for (String key : new String[]{"spark.sasl.jaas.config", "spark.foo.passwd",
                "spark.foo.pwd", "spark.ssl.key.private.key", "spark.ssl.keystore",
                "spark.secret.key", "spark.password", "spark.hadoop.fs.s3a.access.key"}) {
            assertTrue(key + " 应被脱敏", (Boolean) m.invoke(listener, key));
        }
        for (String key : new String[]{"spark.master", "spark.executor.cores"}) {
            assertFalse(key + " 不应被脱敏", (Boolean) m.invoke(listener, key));
        }
    }

    /** 回归: 按事件类型总闸——关闭的类型不发事件，统计与其余类型照常 */
    @Test
    public void testPerEventToggleGatesEmissionOnly() throws Exception {
        List<SparkMetricEvent> out = new ArrayList<>();
        KafkaSparkListener listener = new KafkaSparkListener();
        setField(listener, "initialized", true);
        // 基座全开、单独关掉 stage_start
        org.apache.spark.SparkConf conf = new org.apache.spark.SparkConf();
        for (EventType t : EventType.values()) {
            conf.set("spark.metrics.kafka.event." + t.getType() + ".enabled", "true");
        }
        conf.set("spark.metrics.kafka.event.stage_start.enabled", "false");
        setField(listener, "monitorConf", new com.spark.monitor.util.MonitorConf(conf));
        setField(listener, "sink", new EventSink() {
            @Override public void send(SparkMetricEvent event) { out.add(event); }
            @Override public void close() { }
        });

        listener.onStageSubmitted(new SparkListenerStageSubmitted(stageInfo(21, 1), new Properties()));
        assertEquals("stage_start 已关闭：不发事件", 0, out.size());
        assertTrue("统计照常跟踪（总闸只管发送）", trackedStagesMap(listener).containsKey(21));

        // 其余类型不受影响：shuffle_fetch_failure 照发
        listener.onTaskEnd(taskEnd(21, fetchFailedReason()));
        assertEquals("其余类型照常发送", 1, out.size());
        assertEquals(EventType.SHUFFLE_FETCH_FAILURE.getType(), out.get(0).getEventType());
    }
}
