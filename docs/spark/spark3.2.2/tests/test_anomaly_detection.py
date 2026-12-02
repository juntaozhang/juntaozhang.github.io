#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
三类异常 pattern 识别的单元测试（标准库 unittest，零三方依赖）。

运行（仓库根目录）：
    python3 -m unittest discover -s tests -v
或：
    python3 -m unittest tests.test_anomaly_detection -v

覆盖：
  - Pattern 1 容量收缩型：executor/node/BlockManager/FetchFailed 的「低于门槛放行 / 等于门槛拦截 / 超过门槛拦截」
  - Pattern 2 共享 IO 压力型：溢写 / Shuffle 量 / fetch 饱和的边界
  - Pattern 3 单机影响型：单点事件归 INFRA/APP、Driver 心跳失联、跨 app 机器归因
  - 反向用例：健康作业零误报、坏事件容错、未登记事件不识别
  - 模拟 Kafka 消费：内存假事件源 → 识别全链路
  - 漂移守卫：本模块阈值与 scripts/spark-job-alerter.py 保持一致
"""
import importlib.util
import os
import sys
import unittest

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SCRIPTS_DIR = os.path.join(REPO_ROOT, "scripts")
sys.path.insert(0, SCRIPTS_DIR)

import anomaly_detection as ad  # noqa: E402
from anomaly_detection import (  # noqa: E402
    AnomalyDetector, Anomaly, detect_events, anomalies_by_pattern,
    CAPACITY_COLLAPSE, SHARED_IO_PRESSURE, SINGLE_NODE_IMPACT,
    CLUSTER, APP, INFRA, DEFAULT_THRESHOLDS,
)

GB = 1024 ** 3


# ---------------------------------------------------------------------------
# 事件构造辅助（模拟 spark-kafka-listener 的统一信封）
# ---------------------------------------------------------------------------
def ev(event_type, app_id, payload, ts=1000, app_name="job", user="u"):
    return {
        "eventType": event_type, "timestamp": ts, "appId": app_id,
        "appName": app_name, "sparkUser": user, "master": "yarn",
        "deployMode": "cluster", "driverHost": "10.0.0.1", "payload": payload,
    }


def start_app(detector, app, ts=1000):
    return detector.process(ev("app_start", app, {"startTime": ts}, ts))


def add_executors(detector, app, n, ts=1000):
    out = []
    for i in range(1, n + 1):
        out += detector.process(
            ev("executor_added", app, {"executorId": str(i), "host": f"n{i}"}, ts + i))
    return out


def rule_ids(anomalies):
    return [a.rule_id for a in anomalies]


def patterns(anomalies):
    return {a.pattern for a in anomalies}


# ---------------------------------------------------------------------------
# Pattern 1：容量收缩型
# ---------------------------------------------------------------------------
class TestCapacityCollapse(unittest.TestCase):

    def test_executor_exclusion_below_threshold_is_single_node(self):
        d = AnomalyDetector()
        add_executors(d, "a", 10)
        # 1/10 = 10% < 20% → 单机影响，不是容量收缩
        out = d.process(ev("executor_excluded", "a",
                           {"executorId": "3", "taskFailures": 4}))
        self.assertEqual(rule_ids(out), ["SINGLE_EXECUTOR_EXCLUDED"])
        self.assertEqual(out[0].pattern, SINGLE_NODE_IMPACT)
        self.assertEqual(out[0].category, INFRA)

    def test_executor_exclusion_at_threshold_is_capacity_collapse(self):
        d = AnomalyDetector()
        add_executors(d, "a", 5)
        # 1/5 = 20% 恰好等于门槛 → 容量收缩
        out = d.process(ev("executor_excluded", "a",
                           {"executorId": "3", "taskFailures": 4}))
        self.assertEqual(rule_ids(out), ["EXCLUSION_SPREAD"])
        self.assertEqual(out[0].pattern, CAPACITY_COLLAPSE)
        self.assertEqual(out[0].category, CLUSTER)
        self.assertEqual(out[0].severity, "P0")
        self.assertEqual(out[0].detail["excludedRatio"], "20%")

    def test_executor_exclusion_above_threshold_stays_capacity(self):
        d = AnomalyDetector()
        add_executors(d, "a", 5)
        d.process(ev("executor_excluded", "a", {"executorId": "3"}))
        out = d.process(ev("executor_excluded", "a", {"executorId": "4"}))
        # 第二个排除：40%，仍是容量收缩（同 app 去重后继续报 EXCLUSION_SPREAD）
        self.assertEqual(rule_ids(out), ["EXCLUSION_SPREAD"])
        self.assertEqual(out[0].detail["excludedRatio"], "40%")

    def test_node_exclusion_single_then_spread_at_two(self):
        d = AnomalyDetector()
        # 第一个节点：单机影响
        out1 = d.process(ev("node_excluded", "a", {"hostId": "n3"}))
        self.assertEqual(rule_ids(out1), ["SINGLE_NODE_EXCLUDED"])
        self.assertEqual(out1[0].pattern, SINGLE_NODE_IMPACT)
        # 第二个节点：达到 2 节点门槛 → 容量收缩
        out2 = d.process(ev("node_excluded", "a", {"hostId": "n4"}))
        self.assertIn("NODE_SPREAD", rule_ids(out2))
        spread = [a for a in out2 if a.rule_id == "NODE_SPREAD"][0]
        self.assertEqual(spread.pattern, CAPACITY_COLLAPSE)
        self.assertEqual(spread.detail["excludedNodes"], 2)

    def test_block_manager_single_then_storm_at_two(self):
        d = AnomalyDetector()
        out1 = d.process(ev("block_manager_removed", "a",
                            {"host": "n3", "executorId": "3"}))
        self.assertEqual(rule_ids(out1), ["SINGLE_BLOCK_MANAGER_LOST"])
        self.assertEqual(out1[0].pattern, SINGLE_NODE_IMPACT)
        out2 = d.process(ev("block_manager_removed", "a",
                            {"host": "n4", "executorId": "4"}))
        self.assertEqual(rule_ids(out2), ["BLOCK_MANAGER_STORM"])
        self.assertEqual(out2[0].pattern, CAPACITY_COLLAPSE)
        self.assertEqual(out2[0].detail["removedCount"], 2)

    def test_fetch_failed_two_single_then_storm_at_three(self):
        d = AnomalyDetector()
        r1 = d.process(ev("stage_task_metrics", "a",
                          {"shuffleFailure": True, "stageId": 10}))
        r2 = d.process(ev("stage_task_metrics", "a",
                          {"shuffleFailure": True, "stageId": 11}))
        self.assertEqual(rule_ids(r1), ["SINGLE_FETCH_FAILED"])
        self.assertEqual(rule_ids(r2), ["SINGLE_FETCH_FAILED"])
        # 第三次达到风暴门槛
        r3 = d.process(ev("stage_task_metrics", "a",
                          {"shuffleFailure": True, "stageId": 12,
                           "failureClass": "FetchFailed"}))
        self.assertEqual(rule_ids(r3), ["FETCH_FAILED_STORM"])
        self.assertEqual(r3[0].pattern, CAPACITY_COLLAPSE)
        self.assertEqual(r3[0].detail["fetchFailedCount"], 3)

    def test_node_unexcluded_closes_dedup_window(self):
        d = AnomalyDetector()
        d.process(ev("node_excluded", "a", {"hostId": "n3"}))
        d.process(ev("node_unexcluded", "a", {"hostId": "n3"}))
        # 恢复后同一节点再次被拉黑，应能重新报单点
        out = d.process(ev("node_excluded", "a", {"hostId": "n3"}))
        self.assertEqual(rule_ids(out), ["SINGLE_NODE_EXCLUDED"])


# ---------------------------------------------------------------------------
# Pattern 2：共享 IO 压力型
# ---------------------------------------------------------------------------
class TestSharedIoPressure(unittest.TestCase):

    def _stage_end(self, detector, app, disk_spill=0, shuffle_read=0,
                   fetch_wait=0, duration_ms=100000):
        return detector.process(ev("stage_end", app, {
            "stageId": 0, "stageDurationMs": duration_ms,
            "diskBytesSpilled": disk_spill,
            "memoryBytesSpilled": 0,
            "shuffleReadTotalBytes": shuffle_read,
            "shuffleReadFetchWaitMs": fetch_wait,
        }))

    def test_disk_spill_boundary(self):
        # 低于 2GB（300MB）：本规则不触发
        d = AnomalyDetector()
        low = self._stage_end(d, "a", disk_spill=300 * 1024 ** 2)
        self.assertNotIn("SHARED_DISK_SPILL", rule_ids(low))
        # 恰好 2GB：触发
        d2 = AnomalyDetector()
        at = self._stage_end(d2, "a", disk_spill=2 * GB)
        self.assertIn("SHARED_DISK_SPILL", rule_ids(at))
        self.assertEqual(at[0].pattern, SHARED_IO_PRESSURE)
        # 超过 2GB（3GB）：触发
        d3 = AnomalyDetector()
        above = self._stage_end(d3, "a", disk_spill=3 * GB)
        self.assertIn("SHARED_DISK_SPILL", rule_ids(above))

    def test_heavy_shuffle_boundary(self):
        d = AnomalyDetector()
        self.assertEqual(self._stage_end(d, "a", shuffle_read=99 * GB), [])
        d2 = AnomalyDetector()
        at = self._stage_end(d2, "a", shuffle_read=100 * GB)
        self.assertEqual(rule_ids(at), ["HEAVY_SHUFFLE_IO"])
        self.assertEqual(at[0].category, CLUSTER)
        d3 = AnomalyDetector()
        above = self._stage_end(d3, "a", shuffle_read=150 * GB)
        self.assertIn("HEAVY_SHUFFLE_IO", rule_ids(above))

    def test_fetch_saturation_boundary(self):
        # 49% 不触发；50% 恰好触发（duration=100s）
        d = AnomalyDetector()
        low = self._stage_end(d, "a", fetch_wait=49000, duration_ms=100000)
        self.assertNotIn("SHUFFLE_FETCH_SATURATION", rule_ids(low))
        d2 = AnomalyDetector()
        at = self._stage_end(d2, "a", fetch_wait=50000, duration_ms=100000)
        self.assertEqual(rule_ids(at), ["SHUFFLE_FETCH_SATURATION"])
        self.assertEqual(at[0].pattern, SHARED_IO_PRESSURE)

    def test_combined_io_pressure_all_three(self):
        d = AnomalyDetector()
        out = self._stage_end(d, "a", disk_spill=3 * GB,
                              shuffle_read=150 * GB, fetch_wait=60000)
        ids = rule_ids(out)
        self.assertEqual(set(ids),
                         {"SHARED_DISK_SPILL", "HEAVY_SHUFFLE_IO",
                          "SHUFFLE_FETCH_SATURATION"})
        self.assertTrue(all(a.pattern == SHARED_IO_PRESSURE for a in out))


# ---------------------------------------------------------------------------
# Pattern 3：单机影响型 + 跨 app 归因 + 心跳
# ---------------------------------------------------------------------------
class TestSingleNodeImpact(unittest.TestCase):

    def test_cross_app_same_host_marks_faulty_machine(self):
        d = AnomalyDetector()
        # 第一个作业拉黑 n9：只报单点
        o1 = d.process(ev("node_excluded", "app-a", {"hostId": "n9"}))
        self.assertEqual(rule_ids(o1), ["SINGLE_NODE_EXCLUDED"])
        # 第二个不同作业也拉黑 n9：额外触发跨 app 机器佐证
        o2 = d.process(ev("node_excluded", "app-b", {"hostId": "n9"}))
        ids = rule_ids(o2)
        self.assertIn("NODE_FAULTY_CROSS_APP", ids)
        cross = [a for a in o2 if a.rule_id == "NODE_FAULTY_CROSS_APP"][0]
        self.assertEqual(cross.pattern, SINGLE_NODE_IMPACT)
        self.assertEqual(cross.category, INFRA)
        self.assertEqual(cross.detail["excludedByApps"], 2)
        # 两个 app 都不应产生集群级 pattern
        for a in o1 + o2:
            self.assertNotEqual(a.pattern, CAPACITY_COLLAPSE)

    def test_heartbeat_lost_is_app_level_single_node(self):
        d = AnomalyDetector()
        start_app(d, "a", ts=1000)
        d.process(ev("heartbeat", "a", {}, ts=31000))
        # 89s：不报
        self.assertEqual(d.check_heartbeat_timeout(now_ms=31000 + 89000), [])
        # 91s（>90s 门槛）：报 Driver 失联，归 APP/单机影响
        out = d.check_heartbeat_timeout(now_ms=31000 + 91000)
        self.assertEqual(rule_ids(out), ["DRIVER_HEARTBEAT_LOST"])
        self.assertEqual(out[0].pattern, SINGLE_NODE_IMPACT)
        self.assertEqual(out[0].category, APP)

    def test_heartbeat_not_fired_after_app_end(self):
        d = AnomalyDetector()
        start_app(d, "a", ts=1000)
        d.process(ev("app_end", "a", {"durationMs": 1000}, ts=2000))
        self.assertEqual(d.check_heartbeat_timeout(now_ms=10 ** 9), [])


# ---------------------------------------------------------------------------
# 反向用例：健康零误报、容错
# ---------------------------------------------------------------------------
class TestNegativeAndRobustness(unittest.TestCase):

    def test_healthy_job_produces_no_anomaly(self):
        d = AnomalyDetector()
        start_app(d, "a")
        add_executors(d, "a", 5)
        d.process(ev("heartbeat", "a", {"activeStages": 0}))
        d.process(ev("stage_end", "a", {
            "stageId": 0, "stageDurationMs": 20000,
            "diskBytesSpilled": 0, "shuffleReadTotalBytes": 50 * 1024 ** 2,
            "shuffleReadFetchWaitMs": 200}))
        d.process(ev("stage_task_metrics", "a", {
            "numTasks": 10, "succeededTasks": 10, "failedTasks": 0,
            "avgTaskDurationMs": 1900, "maxTaskDurationMs": 2100,
            "durationP50Ms": 1900, "durationP99Ms": 2100,
            "localityDistribution": {"PROCESS_LOCAL": 10}}))
        d.process(ev("app_end", "a", {"totalJobs": 1}))
        self.assertEqual(d.all_anomalies, [])  # 健康作业零误报

    def test_malformed_and_irrelevant_events_ignored(self):
        d = AnomalyDetector()
        self.assertEqual(d.process("not-a-dict"), [])
        self.assertEqual(d.process({}), [])
        self.assertEqual(d.process({"eventType": "stage_end"}), [])  # 缺 appId
        self.assertEqual(d.process({"appId": "a"}), [])               # 缺 eventType
        # 已登记但本模块不处理的事件类型（如 job_end / monitor_error）→ 空
        self.assertEqual(d.process(ev("job_end", "a", {"failed": True})), [])
        self.assertEqual(d.process(ev("monitor_error", "a",
                                      {"errorType": "init_failed"})), [])

    def test_non_numeric_metrics_do_not_crash(self):
        d = AnomalyDetector()
        # 缺失 / None / 字符串字段都应被安全兜底，不误报
        out = d.process(ev("stage_end", "a", {
            "stageId": 0, "stageDurationMs": 0,
            "diskBytesSpilled": None, "shuffleReadTotalBytes": "x",
            "shuffleReadFetchWaitMs": None}))
        self.assertEqual(out, [])

    def test_anomaly_to_dict_and_bucketing(self):
        d = AnomalyDetector()
        add_executors(d, "a", 5)
        d.process(ev("executor_excluded", "a", {"executorId": "3"}))
        d.process(ev("block_manager_removed", "a", {"host": "n1"}))
        all_a = d.all_anomalies
        serializable = [a.to_dict() for a in all_a]
        self.assertTrue(all(isinstance(x, dict) and "ruleId" in x
                            for x in serializable))
        buckets = anomalies_by_pattern(all_a)
        self.assertEqual(set(buckets), set(ad.PATTERNS))
        self.assertTrue(buckets[CAPACITY_COLLAPSE])
        self.assertTrue(buckets[SINGLE_NODE_IMPACT])
        self.assertEqual(buckets[SHARED_IO_PRESSURE], [])


# ---------------------------------------------------------------------------
# 模拟 Kafka 消费 → 识别全链路（无真实 Kafka，内存假事件源）
# ---------------------------------------------------------------------------
class FakeKafkaEventSource:
    """模拟 KafkaConsumer.poll：把一批信封事件按分区记录形式吐出。"""

    def __init__(self, events):
        self._records = [{"partition": 0, "offset": i, "value": e}
                         for i, e in enumerate(events)]
        self._idx = 0

    def poll(self, max_records=100):
        batch = self._records[self._idx:self._idx + max_records]
        self._idx += len(batch)
        return {0: batch} if batch else {}

    def drained(self):
        return self._idx >= len(self._records)


class TestSimulatedKafkaPipeline(unittest.TestCase):

    def test_consume_then_detect_three_patterns(self):
        # 构造一份混合事件流：三类异常 + 一个健康 app
        events = []
        # 健康 app
        events += [ev("app_start", "healthy", {}, 1000),
                   ev("stage_end", "healthy",
                      {"stageId": 0, "stageDurationMs": 10000,
                       "diskBytesSpilled": 0,
                       "shuffleReadTotalBytes": 10 * 1024 ** 2,
                       "shuffleReadFetchWaitMs": 100}, 2000),
                   ev("app_end", "healthy", {}, 3000)]
        # 容量收缩 app：5 executor 排除 1（20%）
        events.append(ev("app_start", "killer", {}, 4000))
        for i in range(1, 6):
            events.append(ev("executor_added", "killer",
                             {"executorId": str(i)}, 4000 + i))
        events.append(ev("executor_excluded", "killer",
                         {"executorId": "3", "taskFailures": 4}, 5000))
        # IO 压力 app：单 stage 3GB 溢写
        events += [ev("app_start", "iojob", {}, 6000),
                   ev("stage_end", "iojob",
                      {"stageId": 0, "stageDurationMs": 100000,
                       "diskBytesSpilled": 3 * GB,
                       "shuffleReadTotalBytes": 0,
                       "shuffleReadFetchWaitMs": 0}, 7000),
                   ev("app_end", "iojob", {}, 8000)]
        # 单机影响 app：单节点拉黑
        events += [ev("app_start", "victim", {}, 9000),
                   ev("node_excluded", "victim", {"hostId": "n7"}, 9100),
                   ev("app_end", "victim", {}, 9200)]

        source = FakeKafkaEventSource(events)
        detector = AnomalyDetector()
        collected = []
        # 这就是常驻消费循环的无 IO 版本：poll → 取 value → process
        while not source.drained():
            for _tp, records in source.poll().items():
                for r in records:
                    collected.extend(detector.process(r["value"]))

        by_app = {}
        for a in collected:
            by_app.setdefault(a.app_id, set()).add(a.pattern)

        self.assertEqual(by_app.get("healthy"), None)          # 零误报
        self.assertEqual(by_app["killer"], {CAPACITY_COLLAPSE})
        self.assertEqual(by_app["iojob"], {SHARED_IO_PRESSURE})
        self.assertEqual(by_app["victim"], {SINGLE_NODE_IMPACT})

    def test_detect_events_helper(self):
        events = [
            ev("block_manager_removed", "a", {"host": "n1"}),
            ev("block_manager_removed", "a", {"host": "n2"}),
        ]
        out = detect_events(events)
        self.assertEqual(rule_ids(out),
                         ["SINGLE_BLOCK_MANAGER_LOST", "BLOCK_MANAGER_STORM"])


# ---------------------------------------------------------------------------
# 漂移守卫：与 scripts/spark-job-alerter.py 的同名词阈值保持一致
# ---------------------------------------------------------------------------
class TestThresholdDriftGuard(unittest.TestCase):

    def test_thresholds_match_alerter(self):
        alerter_path = os.path.join(SCRIPTS_DIR, "spark-job-alerter.py")
        spec = importlib.util.spec_from_file_location("spark_job_alerter", alerter_path)
        alerter = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(alerter)
        alerter_t = alerter.THRESHOLDS
        for key, value in DEFAULT_THRESHOLDS.items():
            self.assertIn(key, alerter_t, f"告警器缺少阈值 {key}")
            self.assertEqual(alerter_t[key], value,
                             f"阈值 {key} 漂移：识别模块={value} 告警器={alerter_t[key]}")

    def test_rule_catalog_patterns_valid(self):
        for rule_id, meta in ad.RULE_CATALOG.items():
            self.assertIn(meta["pattern"], ad.PATTERNS)
            self.assertIn(meta["category"], (CLUSTER, APP, INFRA))
            self.assertIn(meta["severity"], ("P0", "P1", "P2"))
        # 两个集群级 pattern 的规则必须都是 CLUSTER 责任域
        for rule_id, meta in ad.RULE_CATALOG.items():
            if meta["pattern"] in (CAPACITY_COLLAPSE, SHARED_IO_PRESSURE):
                self.assertEqual(meta["category"], CLUSTER,
                                 f"{rule_id} 是集群级 pattern，责任域必须是 CLUSTER")


if __name__ == "__main__":
    unittest.main(verbosity=2)
