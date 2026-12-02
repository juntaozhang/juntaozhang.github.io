#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Spark Kafka 监控事件 —— 三类异常 pattern 纯识别模块（零三方依赖）
==================================================================

只做一件事：消费 spark-kafka-listener 上报的统一信封事件（dict），识别三类异常 pattern，
输出结构化 Anomaly。本模块不依赖 Kafka / 文件 / 控制台，输入是事件、输出是识别结果，
因此可以在单测里用内存假事件源完整模拟「消费 Kafka → 识别」的全链路。

三类异常 pattern（按影响面划分，与 docs/JOB_ALERTING.md 口径一致）：
  1. CAPACITY_COLLAPSE 容量收缩型 —— 作业把集群容量大面积吃掉 / 重算风暴，CLUSTER 级
  2. SHARED_IO_PRESSURE 共享 IO 压力型 —— 大溢写 / 大 Shuffle / 拉取饱和打满共享磁盘网络，CLUSTER 级
  3. SINGLE_NODE_IMPACT 单机影响型 —— 单节点 / 单 executor / 单 BlockManager 故障，INFRA/APP 级

设计要点：
  - 同一个原始事件，单点归「单机影响」，越过规模门槛才升级为集群级 pattern（容量收缩/IO 压力）。
  - 阈值集中在 DEFAULT_THRESHOLDS，可整体注入覆盖；本字典与 spark-job-alerter.py 的 THRESHOLDS
    同源同值，tests/test_anomaly_detection.py 里有漂移守卫断言两者一致。
  - 纯识别：不打印、不写文件、不连 Kafka，便于在任何事件源（Kafka/文件/stdin/内存桩）上复用。
"""

from dataclasses import dataclass, field
from typing import Callable, Dict, Iterable, List, Optional

# ---------------------------------------------------------------------------
# 三类异常 pattern 与责任域
# ---------------------------------------------------------------------------
CAPACITY_COLLAPSE = "CAPACITY_COLLAPSE"        # 容量收缩型
SHARED_IO_PRESSURE = "SHARED_IO_PRESSURE"      # 共享 IO 压力型
SINGLE_NODE_IMPACT = "SINGLE_NODE_IMPACT"      # 单机影响型

CLUSTER = "CLUSTER"
APP = "APP"
INFRA = "INFRA"

PATTERNS = (CAPACITY_COLLAPSE, SHARED_IO_PRESSURE, SINGLE_NODE_IMPACT)

# ---------------------------------------------------------------------------
# 规模门槛（与 spark-job-alerter.py THRESHOLDS 同值；改一处需同步，漂移由单测守卫）
# ---------------------------------------------------------------------------
DEFAULT_THRESHOLDS: Dict[str, float] = {
    # 容量收缩型：越过规模门槛才从「单机影响」升级为集群级
    "excluded_executor_ratio_cluster": 0.20,
    "excluded_node_count_cluster": 2,
    "infra_cross_app_node_cluster": 2,
    "block_manager_removed_count_cluster": 2,
    "fetch_failed_count_cluster": 3,
    # 共享 IO 压力型
    "disk_spill_cluster_bytes": 2 * 1024 ** 3,   # 单 stage 磁盘溢写 2GB
    "disk_spill_app_bytes": 256 * 1024 ** 2,     # 单机/作业层面的溢写下界
    "shuffle_bytes_cluster": 100 * 1024 ** 3,    # 单 stage shuffle 读 100GB
    "fetch_wait_ratio_cluster": 0.50,
    "fetch_wait_ratio_app": 0.30,
    # Driver 心跳失联（应用级，单机影响 pattern 的进程维度）
    "heartbeat_timeout_sec": 90,
}

# 每条规则归属哪个 pattern / 责任域 / 严重度，集中登记，便于按 pattern 过滤与断言
RULE_CATALOG: Dict[str, Dict[str, str]] = {
    # 容量收缩型（CLUSTER）
    "EXCLUSION_SPREAD":        {"pattern": CAPACITY_COLLAPSE, "category": CLUSTER, "severity": "P0"},
    "NODE_SPREAD":             {"pattern": CAPACITY_COLLAPSE, "category": CLUSTER, "severity": "P0"},
    "BLOCK_MANAGER_STORM":     {"pattern": CAPACITY_COLLAPSE, "category": CLUSTER, "severity": "P0"},
    "FETCH_FAILED_STORM":      {"pattern": CAPACITY_COLLAPSE, "category": CLUSTER, "severity": "P0"},
    # 共享 IO 压力型（CLUSTER）
    "SHARED_DISK_SPILL":       {"pattern": SHARED_IO_PRESSURE, "category": CLUSTER, "severity": "P1"},
    "HEAVY_SHUFFLE_IO":        {"pattern": SHARED_IO_PRESSURE, "category": CLUSTER, "severity": "P1"},
    "SHUFFLE_FETCH_SATURATION": {"pattern": SHARED_IO_PRESSURE, "category": CLUSTER, "severity": "P1"},
    # 单机影响型（INFRA / APP）
    "SINGLE_EXECUTOR_EXCLUDED": {"pattern": SINGLE_NODE_IMPACT, "category": INFRA, "severity": "P2"},
    "SINGLE_NODE_EXCLUDED":     {"pattern": SINGLE_NODE_IMPACT, "category": INFRA, "severity": "P2"},
    "NODE_FAULTY_CROSS_APP":    {"pattern": SINGLE_NODE_IMPACT, "category": INFRA, "severity": "P1"},
    "SINGLE_BLOCK_MANAGER_LOST": {"pattern": SINGLE_NODE_IMPACT, "category": INFRA, "severity": "P2"},
    "SINGLE_FETCH_FAILED":      {"pattern": SINGLE_NODE_IMPACT, "category": APP, "severity": "P2"},
    "DRIVER_HEARTBEAT_LOST":    {"pattern": SINGLE_NODE_IMPACT, "category": APP, "severity": "P1"},
}


def num(d: dict, key: str, default=0):
    """安全取数值：None / 缺失 / 布尔 / 非数字一律回退 default。"""
    v = d.get(key)
    if isinstance(v, bool) or not isinstance(v, (int, float)):
        return default
    return v


def human_bytes(n) -> str:
    n = float(n)
    for unit in ("B", "KB", "MB", "GB", "TB"):
        if abs(n) < 1024.0 or unit == "TB":
            return f"{n:.1f}{unit}" if unit != "B" else f"{int(n)}B"
        n /= 1024.0
    return f"{n:.1f}TB"


def human_ms(ms) -> str:
    ms = float(ms)
    if ms < 1000:
        return f"{ms:.0f}ms"
    s = ms / 1000.0
    if s < 60:
        return f"{s:.1f}s"
    m = s / 60.0
    if m < 60:
        return f"{m:.1f}m"
    return f"{m / 60.0:.1f}h"


@dataclass
class Anomaly:
    """一条识别结果。rule_id 是稳定标识，pattern 是三类异常之一，category 是责任域。"""
    rule_id: str
    pattern: str
    category: str
    severity: str
    reason: str
    app_id: str
    app_name: str = ""
    spark_user: str = ""
    event_type: str = ""
    timestamp: int = 0
    detail: Dict[str, object] = field(default_factory=dict)

    def to_dict(self) -> dict:
        """序列化为下游 JSON 口径（camelCase，与 spark-job-alerter 的告警字段一致）。"""
        return {
            "ruleId": self.rule_id,
            "pattern": self.pattern,
            "category": self.category,
            "severity": self.severity,
            "reason": self.reason,
            "appId": self.app_id,
            "appName": self.app_name,
            "sparkUser": self.spark_user,
            "eventType": self.event_type,
            "timestamp": self.timestamp,
            "detail": self.detail,
        }


class _AppTrack:
    """单个 appId 的累计状态（识别所需的最小状态集）。"""

    def __init__(self, app_id: str):
        self.app_id = app_id
        self.executors_total = 0
        self.executors_excluded = set()
        self.nodes_excluded = set()
        self.block_manager_removed = 0
        self.fetch_failed = 0
        self.last_heartbeat_ms = 0
        self.ended = False
        # app 维度去重，避免同一 executor/node 在一次排除里重复发
        self.alerted_exec = set()
        self.alerted_node = set()


class AnomalyDetector:
    """
    三类异常识别器。用法：
        det = AnomalyDetector()
        for event in event_source:          # Kafka poll / 文件 / 内存桩，统一喂 dict
            anomalies = det.process(event)  # 每个事件返回 0..N 条 Anomaly
        # 常驻消费另需周期性调用 det.check_heartbeat_timeout(now_ms) 做死信检测
    """

    def __init__(self, thresholds: Optional[Dict[str, float]] = None):
        self.t = dict(DEFAULT_THRESHOLDS)
        if thresholds:
            self.t.update(thresholds)
        self.apps: Dict[str, _AppTrack] = {}
        # 跨 app 机器归因：host -> 排除过它的 appId 集合
        self.node_excluding_apps: Dict[str, set] = {}
        self.cross_alerted_node: set = set()
        # 全量识别结果历史（消费侧可据此做零误报断言、聚合、对账）
        self.all_anomalies: List[Anomaly] = []

    # -- 对外主入口 ---------------------------------------------------------
    def process(self, envelope: dict) -> List[Anomaly]:
        if not isinstance(envelope, dict):
            return []
        et = envelope.get("eventType")
        app_id = envelope.get("appId")
        if not et or not app_id:
            return []
        payload = envelope.get("payload") or {}
        st = self.apps.setdefault(app_id, _AppTrack(app_id))
        ts = num(envelope, "timestamp")

        handler = {
            "app_start": self._on_app_start,
            "app_end": self._on_app_end,
            "heartbeat": self._on_heartbeat,
            "executor_added": self._on_exec_added,
            "executor_excluded": self._on_exec_excluded,
            "executor_unexcluded": self._on_exec_unexcluded,
            "node_excluded": self._on_node_excluded,
            "node_unexcluded": self._on_node_unexcluded,
            "block_manager_removed": self._on_block_manager_removed,
            "stage_end": self._on_stage_end,
            "stage_task_metrics": self._on_stage_task,
        }.get(et)
        if not handler:
            return []
        found = handler(envelope, payload, st, ts) or []
        self.all_anomalies.extend(found)
        return found

    def check_heartbeat_timeout(self, now_ms: Optional[int] = None) -> List[Anomaly]:
        """常驻消费周期调用：超过 heartbeat_timeout_sec 无心跳的活跃 app 判 Driver 失联。"""
        import time as _time
        now_ms = now_ms if now_ms is not None else int(_time.time() * 1000)
        timeout_ms = self.t["heartbeat_timeout_sec"] * 1000
        out: List[Anomaly] = []
        for app_id, st in self.apps.items():
            if st.ended or st.last_heartbeat_ms == 0:
                continue
            if now_ms - st.last_heartbeat_ms > timeout_ms:
                out.append(self._mk(
                    "DRIVER_HEARTBEAT_LOST",
                    {"appId": app_id, "appName": "", "sparkUser": "",
                     "eventType": "heartbeat", "timestamp": now_ms},
                    {"silentFor": human_ms(now_ms - st.last_heartbeat_ms)},
                    "Driver 心跳失联（应用挂死，重启该作业即可，非集群问题）"))
                st.last_heartbeat_ms = now_ms  # 重设，下周期仍失联再报
        self.all_anomalies.extend(out)
        return out

    # -- 构造 Anomaly -------------------------------------------------------
    def _mk(self, rule_id: str, envelope: dict, detail: dict, reason: str) -> Anomaly:
        cat = RULE_CATALOG[rule_id]
        return Anomaly(
            rule_id=rule_id, pattern=cat["pattern"], category=cat["category"],
            severity=cat["severity"], reason=reason,
            app_id=envelope.get("appId", "?"),
            app_name=envelope.get("appName", ""),
            spark_user=envelope.get("sparkUser", ""),
            event_type=envelope.get("eventType", ""),
            timestamp=num(envelope, "timestamp"),
            detail=detail,
        )

    # -- 生命周期 -----------------------------------------------------------
    def _on_app_start(self, env, p, st: _AppTrack, ts):
        st.last_heartbeat_ms = ts
        return []

    def _on_heartbeat(self, env, p, st: _AppTrack, ts):
        st.last_heartbeat_ms = ts
        return []

    def _on_app_end(self, env, p, st: _AppTrack, ts):
        st.ended = True
        st.last_heartbeat_ms = ts
        return []

    def _on_exec_added(self, env, p, st: _AppTrack, ts):
        if p.get("executorId") != "driver":
            st.executors_total += 1
        return []

    # -- Pattern 1：容量收缩（executor / node 规模排除）--------------------
    def _on_exec_excluded(self, env, p, st: _AppTrack, ts):
        eid = str(p.get("executorId", "?"))
        key = (st.app_id, eid)
        st.executors_excluded.add(eid)
        ratio = (len(st.executors_excluded) / st.executors_total
                 if st.executors_total else 0.0)
        if ratio >= self.t["excluded_executor_ratio_cluster"]:
            if key in st.alerted_exec:
                return []
            st.alerted_exec.add(key)
            return [self._mk("EXCLUSION_SPREAD", env, {
                "executorId": eid, "taskFailures": p.get("taskFailures"),
                "excludedRatio": f"{ratio:.0%}",
                "excludedExecutors": len(st.executors_excluded),
            }, "作业 Executor 被大面积拉黑（集群可用容量收缩）")]
        # 未达规模：单机影响
        if key in st.alerted_exec:
            return []
        st.alerted_exec.add(key)
        return [self._mk("SINGLE_EXECUTOR_EXCLUDED", env, {
            "executorId": eid, "taskFailures": p.get("taskFailures"),
        }, "单个 Executor 被拉黑（疑似宿主/进程问题，机器通道主责）")]

    def _on_exec_unexcluded(self, env, p, st: _AppTrack, ts):
        eid = str(p.get("executorId", "?"))
        st.executors_excluded.discard(eid)
        st.alerted_exec.discard((st.app_id, eid))
        return []

    def _on_node_excluded(self, env, p, st: _AppTrack, ts):
        host = str(p.get("hostId", "?"))
        app_key = (st.app_id, host)
        st.nodes_excluded.add(host)
        out: List[Anomaly] = []

        # 跨 app 归因：同一 host 被多个不同作业排除 → 机器故障的 Spark 侧佐证（单机影响）
        apps = self.node_excluding_apps.setdefault(host, set())
        apps.add(st.app_id)
        if (len(apps) >= self.t["infra_cross_app_node_cluster"]
                and host not in self.cross_alerted_node):
            self.cross_alerted_node.add(host)
            out.append(self._mk("NODE_FAULTY_CROSS_APP", env, {
                "host": host, "excludedByApps": len(apps),
            }, "同一节点被多个作业拉黑（机器故障的 Spark 侧佐证，机器通道主责）"))

        # 单作业内多节点被排除 → 容量收缩；单节点 → 单机影响
        if len(st.nodes_excluded) >= self.t["excluded_node_count_cluster"]:
            if app_key not in st.alerted_node:
                st.alerted_node.add(app_key)
                out.append(self._mk("NODE_SPREAD", env, {
                    "host": host, "excludedNodes": len(st.nodes_excluded),
                    "executorFailures": p.get("executorFailures"),
                }, "作业同时拉黑多个节点（容量大面积收缩，疑似作业引发雪崩）"))
        elif app_key not in st.alerted_node:
            st.alerted_node.add(app_key)
            out.append(self._mk("SINGLE_NODE_EXCLUDED", env, {
                "host": host, "executorFailures": p.get("executorFailures"),
            }, "单个节点被拉黑（机器问题，走基础设施告警，不重复打扰）"))
        return out

    def _on_node_unexcluded(self, env, p, st: _AppTrack, ts):
        host = str(p.get("hostId", "?"))
        st.nodes_excluded.discard(host)
        st.alerted_node.discard((st.app_id, host))
        return []

    def _on_block_manager_removed(self, env, p, st: _AppTrack, ts):
        st.block_manager_removed += 1
        if st.block_manager_removed >= self.t["block_manager_removed_count_cluster"]:
            return [self._mk("BLOCK_MANAGER_STORM", env, {
                "host": p.get("host"), "executorId": p.get("executorId"),
                "removedCount": st.block_manager_removed,
            }, "多个 BlockManager/Shuffle 服务丢失（重算风暴风险）")]
        return [self._mk("SINGLE_BLOCK_MANAGER_LOST", env, {
            "host": p.get("host"), "executorId": p.get("executorId"),
        }, "单个 BlockManager 丢失（节点失联，机器通道主责）")]

    # -- Pattern 2：共享 IO 压力（stage_end 规模门槛）----------------------
    def _on_stage_end(self, env, p, st: _AppTrack, ts):
        stage_id = p.get("stageId", "?")
        dur = max(num(p, "stageDurationMs"), 1)
        disk_spill = num(p, "diskBytesSpilled")
        shuffle_read = num(p, "shuffleReadTotalBytes")
        fetch_wait = num(p, "shuffleReadFetchWaitMs")
        out: List[Anomaly] = []

        if disk_spill >= self.t["disk_spill_cluster_bytes"]:
            out.append(self._mk("SHARED_DISK_SPILL", env, {
                "stageId": stage_id, "diskSpill": human_bytes(disk_spill),
                "diskSpillBytes": disk_spill,
                "memSpill": human_bytes(num(p, "memoryBytesSpilled")),
            }, "大规模磁盘溢写（打满节点共享磁盘IO，拖慢同机所有作业）"))

        if shuffle_read >= self.t["shuffle_bytes_cluster"]:
            out.append(self._mk("HEAVY_SHUFFLE_IO", env, {
                "stageId": stage_id, "shuffleRead": human_bytes(shuffle_read),
                "shuffleReadBytes": shuffle_read,
            }, "超大 Shuffle 读写（集群网络/磁盘压力）"))

        if fetch_wait > 0:
            ratio = fetch_wait / dur
            if ratio >= self.t["fetch_wait_ratio_cluster"]:
                out.append(self._mk("SHUFFLE_FETCH_SATURATION", env, {
                    "stageId": stage_id, "fetchWaitRatio": f"{ratio:.0%}",
                    "fetchWaitRatioValue": round(ratio, 4),
                    "fetchWait": human_ms(fetch_wait),
                }, "Shuffle 拉取长时间占满（网络/shuffle服务饱和）"))
        return out

    # -- FetchFailed 风暴（容量收缩）vs 单次（单机影响）--------------------
    def _on_stage_task(self, env, p, st: _AppTrack, ts):
        if p.get("shuffleFailure") is not True:
            return []
        st.fetch_failed += 1
        if st.fetch_failed >= self.t["fetch_failed_count_cluster"]:
            return [self._mk("FETCH_FAILED_STORM", env, {
                "stageId": p.get("stageId", "?"),
                "fetchFailedCount": st.fetch_failed,
                "failureClass": p.get("failureClass", "?"),
            }, "FetchFailed 风暴（整 stage 反复重算，放大集群IO/网络）")]
        return [self._mk("SINGLE_FETCH_FAILED", env, {
            "stageId": p.get("stageId", "?"),
            "reason": str(p.get("reason", ""))[:120],
        }, "单次 FetchFailed（未达风暴规模，多由单点机器问题引发）")]


# ---------------------------------------------------------------------------
# 便捷函数：直接对一个事件可迭代对象跑识别，返回全部 Anomaly
# ---------------------------------------------------------------------------
def detect_events(events: Iterable[dict],
                  thresholds: Optional[Dict[str, float]] = None) -> List[Anomaly]:
    det = AnomalyDetector(thresholds=thresholds)
    result: List[Anomaly] = []
    for event in events:
        result.extend(det.process(event))
    return result


def anomalies_by_pattern(anomalies: Iterable[Anomaly]) -> Dict[str, List[Anomaly]]:
    """按三类 pattern 分桶，便于看板/路由直接取用。"""
    buckets: Dict[str, List[Anomaly]] = {p: [] for p in PATTERNS}
    for a in anomalies:
        buckets.setdefault(a.pattern, []).append(a)
    return buckets
