#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Spark 3.2.2 Kafka 监控事件消费者 —— 集群不稳定告警器（按责任域分类）
=====================================================================

设计原则（回应一个核心问题：什么才值得通过 Spark 链路告警？）
  机器硬件/OS 故障（坏盘、网卡、节点宕机）已有独立的基础设施告警通道，
  本组件不重复造轮子。这里只聚焦一件事：**作业的行为是否会让共享集群不稳定**。

每条告警打两个正交标签：
  category 责任域（决定通知谁、走哪条通道、计不计集群分）：
    CLUSTER  集群不稳定 —— 危害越过单作业、传导到共享集群，值班需立即介入（唯一计入集群评分）
    APP      应用自身   —— 只影响这一个作业的成败/SLA，通知作业 owner，不打扰集群值班
    INFRA    机器基础设施 —— 单节点/单进程硬件或服务问题，机器告警通道主责，这里只做关联记录
    MONITOR  监控自身   —— Listener/Kafka 监控管道故障，监控团队自运维，与业务/集群稳定无关
  severity 严重度：P0(立即) / P1(计划内尽快) / P2(提示)

关键判定口径（与"单点机器故障"划清界限）：
  - 单台 node/executor 被拉黑、单个 BlockManager 注销 → INFRA（机器主责，不告警集群）
  - 同一作业内排除占比/节点数超规模阈值 → CLUSTER（作业在大面积消耗集群容量）
  - 同一节点被多个不同作业拉黑（跨 app 归因）→ INFRA 升级提示，机器问题的 Spark 侧佐证
  - FetchFailed/溢写/Shuffle 达到"风暴/IO 打满"规模 → CLUSTER；零星个例 → APP
  - Driver 卡死 → APP（只死这一个作业，容器资源会被 YARN/K8s 回收，不波及集群）
  - Listener 初始化失败/关闭超时 → MONITOR（监控盲区，不是集群不稳定）

三种输入模式（零三方依赖也能用）：
  Kafka 直连（需 pip install kafka-python）：
    python3 scripts/spark-job-alerter.py --bootstrap localhost:29092
  回放 jsonl 事件文件：
    python3 scripts/spark-job-alerter.py --file events.jsonl
  标准输入：
    cat events.jsonl | python3 scripts/spark-job-alerter.py --stdin

常用参数：
  --topic / --group / --from-earliest   Kafka 消费设置
  --alerts-jsonl PATH                   全部告警（含四个 category）机器可读输出
  --summary-json PATH                   app 集群稳定性评分汇总（覆盖写）
  --show-infra                          控制台也打印 INFRA 类（默认只记录不打印，避免与机器告警重复）
  --show-monitor                        控制台也打印 MONITOR 类（默认只记录）
  --no-console                          静默，只写文件
  --config PY                           从该 python 文件加载 THRESHOLDS 覆盖默认阈值
  --heartbeat-timeout S                 Driver 心跳失联秒数，默认 90

退出码（文件/stdin 模式）：出现 CLUSTER 类告警退出 2；仅 APP/INFRA/MONITOR 退出 1；
无告警退出 0；参数/依赖错误退出 3。
"""

import argparse
import json
import os
import sys
import time

# ---------------------------------------------------------------------------
# 阈值（起步值，按集群基线调参；可用 --config 覆盖同名字典）
# 字节单位 byte，时间单位毫秒(ms)。
# ---------------------------------------------------------------------------
THRESHOLDS = {
    # —— CLUSTER：规模门槛，越过才认为影响集群稳定（单点故障归 INFRA）——
    "excluded_executor_ratio_cluster": 0.20,   # 单作业被排除 executor 占比
    "excluded_node_count_cluster": 2,         # 单作业同时被排除的节点数
    "infra_cross_app_node_cluster": 2,        # 同一节点被多少个不同 app 排除→机器问题佐证
    "block_manager_removed_count_cluster": 2, # 单作业 BlockManager 丢失数（多节点 shuffle 服务丢失）
    "fetch_failed_count_cluster": 3,          # 单作业 FetchFailed 次数→重算风暴
    "disk_spill_cluster_bytes": 2 * 1024 ** 3,  # 单 stage 磁盘溢写 2GB→共享磁盘 IO 打满
    "shuffle_bytes_cluster": 100 * 1024 ** 3,   # 单 stage shuffle 读 100GB→网络/磁盘压力
    "fetch_wait_ratio_cluster": 0.50,         # fetch 等待占 stage 时长比例
    # —— APP：应用级阈值 ——
    "disk_spill_app_bytes": 256 * 1024 ** 2,  # 单 stage 磁盘溢写 256MB
    "heap_usage_warn": 0.85,
    "heap_usage_critical": 0.95,
    "rss_usage_warn": 0.90,
    "major_gc_time_ratio": 0.10,
    "fetch_wait_ratio_app": 0.30,
    "skew_duration_ratio": 10.0,
    "skew_shuffle_ratio": 10.0,
    "long_tail_p99_p50_ratio": 5.0,
    "locality_degraded_any_ratio": 0.50,
    "rdd_unpersist_burst": 3,
    "heartbeat_timeout_sec": 90,              # = 3 × heartbeat.interval.sec(30)
}

# 责任域
CLUSTER, APP, INFRA, MONITOR = "CLUSTER", "APP", "INFRA", "MONITOR"
CATEGORIES = (CLUSTER, APP, INFRA, MONITOR)

# 仅 CLUSTER 类计入"集群稳定性评分"。同 app 同类规则首次计基础分，重复按衰减权重累加。
CLUSTER_RULE_WEIGHT = {
    "EXCLUSION_SPREAD": 35,        # 作业大面积消耗集群容量
    "NODE_SPREAD": 35,
    "BLOCK_MANAGER_STORM": 30,     # 多节点 shuffle 服务丢失
    "FETCH_FAILED_STORM": 25,      # 重算风暴
    "SHARED_DISK_SPILL": 20,       # 打满共享磁盘 IO
    "HEAVY_SHUFFLE_IO": 20,        # 打满网络/磁盘
    "SHUFFLE_FETCH_SATURATION": 15,
}
REPEAT_WEIGHT = 0.25
IMPACT_LEVELS = [
    (70, "CRITICAL", "正在引起集群不稳定，需立即介入（容量大面积收缩或 IO/重算风暴）"),
    (35, "HIGH", "已出现集群级压力信号，应尽快处理防止扩散"),
    (1, "MEDIUM", "仅应用自身问题，暂未波及集群"),
    (0, "LOW", "无集群稳定性风险"),
]

# 事件名（与 docs/EVENT_SCHEMA.md 对齐）
ET_APP_START = "app_start"
ET_APP_END = "app_end"
ET_JOB_END = "job_end"
ET_STAGE_END = "stage_end"
ET_STAGE_TASK = "stage_task_metrics"
ET_EXEC_METRICS = "executor_metrics"
ET_EXEC_EXCLUDED = "executor_excluded"
ET_EXEC_UNEXCLUDED = "executor_unexcluded"
ET_NODE_EXCLUDED = "node_excluded"
ET_NODE_UNEXCLUDED = "node_unexcluded"
ET_BLOCK_MANAGER_REMOVED = "block_manager_removed"
ET_RDD_UNPERSIST = "rdd_unpersist"
ET_MONITOR_ERROR = "monitor_error"
ET_HEARTBEAT = "heartbeat"
ET_ENVIRONMENT = "environment"
ET_EXEC_ADDED = "executor_added"


def num(d, key, default=0):
    v = d.get(key)
    if isinstance(v, bool):
        return default
    if isinstance(v, (int, float)):
        return v
    return default


def human_bytes(n):
    n = float(n)
    for unit in ("B", "KB", "MB", "GB", "TB"):
        if abs(n) < 1024.0 or unit == "TB":
            return f"{n:.1f}{unit}" if unit != "B" else f"{int(n)}B"
        n /= 1024.0
    return f"{n:.1f}TB"


def human_ms(ms):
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


class Alert:
    """一条告警。category 定责任域，severity 定紧急度，rule_id 用于去重/计分。"""

    def __init__(self, category, severity, rule_id, title, envelope, payload, detail=None):
        self.category = category
        self.severity = severity
        self.rule_id = rule_id
        self.title = title
        self.detail = detail or {}
        self.app_id = envelope.get("appId", "?")
        self.app_name = envelope.get("appName", "")
        self.spark_user = envelope.get("sparkUser", "")
        self.event_type = envelope.get("eventType", "")
        self.timestamp = envelope.get("timestamp", int(time.time() * 1000))
        self.payload_ref = payload

    def as_dict(self):
        return {
            "category": self.category,
            "severity": self.severity,
            "ruleId": self.rule_id,
            "title": self.title,
            "appId": self.app_id,
            "appName": self.app_name,
            "sparkUser": self.spark_user,
            "eventType": self.event_type,
            "timestamp": self.timestamp,
            "detail": self.detail,
        }


class AppState:
    """单个 appId 的累计状态、计数、集群稳定性评分。"""

    def __init__(self, app_id):
        self.app_id = app_id
        self.last_heartbeat_ms = 0
        self.last_event_ms = 0
        self.executors_total = 0
        self.executors_excluded = set()
        self.nodes_excluded = set()
        self.block_manager_removed = 0
        self.fetch_failed = 0
        self.rdd_unpersist = 0
        self.executor_mem_limit = 0     # environment 解析的 executor 内存上限(byte)
        self.rule_counts = {}           # rule_id -> 次数
        self.cluster_score = 0.0        # 仅 CLUSTER 类累加
        self.categories = set()         # 该 app 出现过哪些责任域
        self.max_cluster_severity = None
        self.ended = False
        self.meta = {}

    def note_alert(self, alert):
        self.categories.add(alert.category)
        self.rule_counts[alert.rule_id] = self.rule_counts.get(alert.rule_id, 0) + 1
        if alert.category != CLUSTER:
            return
        count = self.rule_counts[alert.rule_id]
        base = CLUSTER_RULE_WEIGHT.get(alert.rule_id, 10)
        factor = 1.0 if count == 1 else REPEAT_WEIGHT
        self.cluster_score += base * factor
        if self.max_cluster_severity is None or \
                ("P0,P1,P2".index(alert.severity) <
                 "P0,P1,P2".index(self.max_cluster_severity)):
            self.max_cluster_severity = alert.severity

    def impact(self):
        score = min(100.0, round(self.cluster_score, 1))
        # 有集群分：按 CLUSTER 阈值表定级
        if score > 0:
            for threshold, level, desc in IMPACT_LEVELS:
                if score >= threshold:
                    return {"score": score, "level": level, "desc": desc}
        # 无任何 CLUSTER 信号：集群分恒为 0，按其它责任域给中性结论
        if APP in self.categories:
            return {"score": 0.0, "level": "MEDIUM",
                    "desc": "仅应用自身问题，不影响集群稳定，通知作业 owner"}
        if INFRA in self.categories:
            return {"score": 0.0, "level": "LOW",
                    "desc": "仅单节点基础设施信号，走机器告警通道处理"}
        if MONITOR in self.categories:
            return {"score": 0.0, "level": "LOW",
                    "desc": "仅监控管道问题，由监控团队处理"}
        return {"score": 0.0, "level": "LOW", "desc": "无异常信号"}


class SparkJobAlerter:
    def __init__(self, thresholds, console=True, alerts_fp=None,
                 show_infra=False, show_monitor=False):
        self.t = thresholds
        self.console = console
        self.alerts_fp = alerts_fp
        self.show_infra = show_infra
        self.show_monitor = show_monitor
        self.apps = {}
        self.all_alerts = []
        # 跨 app 机器/作业归因：host -> 排除过它的 appId 集合
        self.node_excluding_apps = {}
        self._cross_alerted_node = set()
        # 已告警的 executor/node，恢复后清除以支持再次告警
        self._alerted_exec = set()
        self._alerted_node = set()

    # -- 输出 ---------------------------------------------------------------
    def emit(self, alert):
        self.all_alerts.append(alert)
        st = self.apps.setdefault(alert.app_id, AppState(alert.app_id))
        st.note_alert(alert)
        # INFRA/MONITOR 默认不打控制台（避免与机器告警/监控自运维重复），但始终写文件
        visible = self.console and (
            alert.category in (CLUSTER, APP)
            or (alert.category == INFRA and self.show_infra)
            or (alert.category == MONITOR and self.show_monitor))
        if visible:
            ts = time.strftime("%H:%M:%S", time.localtime(alert.timestamp / 1000.0))
            line = (f"[{ts}] [{alert.category}/{alert.severity}] {alert.title} "
                    f"app={alert.app_id}({alert.app_name}) user={alert.spark_user}")
            if alert.detail:
                line += " " + " ".join(f"{k}={v}" for k, v in alert.detail.items())
            print(line, flush=True)
        if self.alerts_fp:
            self.alerts_fp.write(json.dumps(alert.as_dict(), ensure_ascii=False) + "\n")
            self.alerts_fp.flush()

    # -- 主入口 -------------------------------------------------------------
    def process(self, envelope):
        if not isinstance(envelope, dict):
            return
        et = envelope.get("eventType")
        app_id = envelope.get("appId")
        if not et or not app_id:
            return
        payload = envelope.get("payload") or {}
        st = self.apps.setdefault(app_id, AppState(app_id))
        st.meta = {k: envelope.get(k) for k in
                   ("appName", "sparkUser", "master", "deployMode")}
        st.last_event_ms = num(envelope, "timestamp", st.last_event_ms)

        handler = {
            ET_APP_START: self._on_app_start,
            ET_APP_END: self._on_app_end,
            ET_JOB_END: self._on_job_end,
            ET_STAGE_END: self._on_stage_end,
            ET_STAGE_TASK: self._on_stage_task,
            ET_EXEC_METRICS: self._on_exec_metrics,
            ET_EXEC_ADDED: self._on_exec_added,
            ET_EXEC_EXCLUDED: self._on_exec_excluded,
            ET_EXEC_UNEXCLUDED: self._on_exec_unexcluded,
            ET_NODE_EXCLUDED: self._on_node_excluded,
            ET_NODE_UNEXCLUDED: self._on_node_unexcluded,
            ET_BLOCK_MANAGER_REMOVED: self._on_block_manager_removed,
            ET_RDD_UNPERSIST: self._on_rdd_unpersist,
            ET_MONITOR_ERROR: self._on_monitor_error,
            ET_HEARTBEAT: self._on_heartbeat,
            ET_ENVIRONMENT: self._on_environment,
        }.get(et)
        if handler:
            handler(envelope, payload, st)

    # -- 生命周期 -----------------------------------------------------------
    def _on_app_start(self, env, p, st):
        st.last_heartbeat_ms = num(env, "timestamp")

    def _on_heartbeat(self, env, p, st):
        st.last_heartbeat_ms = num(env, "timestamp")

    def _on_app_end(self, env, p, st):
        st.ended = True
        st.last_heartbeat_ms = num(env, "timestamp")
        impact = st.impact()
        summary = {
            "kind": "app_impact_summary",
            "appId": st.app_id,
            "appName": st.meta.get("appName", ""),
            "sparkUser": st.meta.get("sparkUser", ""),
            "duration": human_ms(num(p, "durationMs")),
            "totalJobs": num(p, "totalJobs"),
            "totalStages": num(p, "totalStages"),
            "totalTasks": num(p, "totalTasks"),
            "categories": sorted(st.categories),
            "maxClusterSeverity": st.max_cluster_severity,
            "clusterImpact": impact,
            "triggeredRules": st.rule_counts,
        }
        if self.console:
            bar = "=" * 78
            print(f"\n{bar}\nAPP 集群稳定性评估  app={st.app_id} ({summary['appName']}) "
                  f"user={summary['sparkUser']} 运行={summary['duration']}")
            print(f"  集群不稳定评分: {impact['score']}/100  分级: {impact['level']}  "
                  f"责任域: {','.join(sorted(st.categories)) or '无'}  "
                  f"集群最高级别: {st.max_cluster_severity or '无'}")
            print(f"  判定: {impact['desc']}")
            if st.rule_counts:
                print("  命中规则: " + ", ".join(f"{k}×{v}" for k, v in
                      sorted(st.rule_counts.items())))
            print(bar + "\n", flush=True)
        if self.alerts_fp:
            self.alerts_fp.write(json.dumps(summary, ensure_ascii=False) + "\n")
            self.alerts_fp.flush()

    def _on_environment(self, env, p, st):
        details = p.get("details") or {}
        props = details.get("Spark Properties") or {}
        if not isinstance(props, dict):
            return
        mem = self._parse_memory_string(props.get("spark.executor.memory", ""))
        if mem:
            st.executor_mem_limit = mem

    @staticmethod
    def _parse_memory_string(s):
        if not s:
            return 0
        s = str(s).strip().lower()
        mult = 1
        if s.endswith("g"):
            mult, s = 1024 ** 3, s[:-1]
        elif s.endswith("m"):
            mult, s = 1024 ** 2, s[:-1]
        elif s.endswith("k"):
            mult, s = 1024, s[:-1]
        try:
            return int(float(s) * mult)
        except ValueError:
            return 0

    # -- APP：业务失败 ------------------------------------------------------
    def _on_job_end(self, env, p, st):
        if p.get("failed") is True:
            self.emit(Alert(APP, "P1", "JOB_FAILED", "业务 Job 失败（应用自身，非集群问题）",
                            env, p,
                            {"jobId": p.get("jobId"),
                             "exceptionClass": p.get("exceptionClass", "?")}))

    # -- stage 级共享资源压力（CLUSTER / APP 按规模分流）--------------------
    def _on_stage_end(self, env, p, st):
        stage_id = p.get("stageId", "?")
        dur = max(num(p, "stageDurationMs"), 1)
        disk_spill = num(p, "diskBytesSpilled")
        fetch_wait = num(p, "shuffleReadFetchWaitMs")
        gc = num(p, "jvmGcTimeMs")
        shuffle_read = num(p, "shuffleReadTotalBytes")

        # 磁盘溢写：超过集群门槛=打满共享磁盘 IO（P1 压力）；超过应用门槛=作业自身内存不足
        if disk_spill >= self.t["disk_spill_cluster_bytes"]:
            self.emit(Alert(CLUSTER, "P1", "SHARED_DISK_SPILL",
                            "大规模磁盘溢写（打满节点共享磁盘IO，拖慢同机所有作业）",
                            env, p,
                            {"stageId": stage_id, "diskSpill": human_bytes(disk_spill),
                             "memSpill": human_bytes(num(p, "memoryBytesSpilled"))}))
        elif disk_spill >= self.t["disk_spill_app_bytes"]:
            self.emit(Alert(APP, "P1", "HEAVY_DISK_SPILL", "磁盘溢写偏高（作业内存不足）",
                            env, p,
                            {"stageId": stage_id, "diskSpill": human_bytes(disk_spill)}))

        # 超大 Shuffle：网络/磁盘的集群级压力
        if shuffle_read >= self.t["shuffle_bytes_cluster"]:
            self.emit(Alert(CLUSTER, "P1", "HEAVY_SHUFFLE_IO",
                            "超大 Shuffle 读写（集群网络/磁盘压力）",
                            env, p,
                            {"stageId": stage_id,
                             "shuffleRead": human_bytes(shuffle_read)}))

        # Shuffle 拉取饱和度
        if fetch_wait > 0:
            ratio = fetch_wait / dur
            if ratio >= self.t["fetch_wait_ratio_cluster"]:
                self.emit(Alert(CLUSTER, "P1", "SHUFFLE_FETCH_SATURATION",
                                "Shuffle 拉取长时间占满（网络/shuffle服务饱和）",
                                env, p,
                                {"stageId": stage_id, "fetchWaitRatio": f"{ratio:.0%}",
                                 "fetchWait": human_ms(fetch_wait)}))
            elif ratio >= self.t["fetch_wait_ratio_app"]:
                self.emit(Alert(APP, "P2", "SHUFFLE_FETCH_BOTTLENECK",
                                "Shuffle 拉取等待偏高（应用层面）",
                                env, p,
                                {"stageId": stage_id, "fetchWaitRatio": f"{ratio:.0%}"}))

        # GC 占比高：只影响该作业自身效率，归 APP
        if gc > 0 and gc / dur > self.t["major_gc_time_ratio"]:
            self.emit(Alert(APP, "P2", "STAGE_GC_HIGH", "Stage GC 耗时占比偏高",
                            env, p,
                            {"stageId": stage_id, "gcRatio": f"{gc / dur:.0%}",
                             "gcTime": human_ms(gc)}))

    # -- stage 任务聚合：FetchFailed 风暴 / 倾斜 / 长尾（CLUSTER/APP）------
    def _on_stage_task(self, env, p, st):
        if p.get("shuffleFailure") is True:
            st.fetch_failed += 1
            if st.fetch_failed >= self.t["fetch_failed_count_cluster"]:
                self.emit(Alert(CLUSTER, "P0", "FETCH_FAILED_STORM",
                                "FetchFailed 风暴（整 stage 反复重算，放大集群IO/网络）",
                                env, p,
                                {"stageId": p.get("stageId", "?"),
                                 "fetchFailedCount": st.fetch_failed,
                                 "failureClass": p.get("failureClass", "?")}))
            else:
                self.emit(Alert(APP, "P2", "FETCH_FAILED",
                                "单次 FetchFailed（未达风暴规模，多由单点机器问题引发）",
                                env, p,
                                {"stageId": p.get("stageId", "?"),
                                 "reason": str(p.get("reason", ""))[:120]}))

        frd = p.get("failureReasonDistribution")
        if isinstance(frd, dict) and frd:
            total_fail = sum(v for v in frd.values() if isinstance(v, (int, float)))
            if total_fail > 0:
                top = max(frd.items(),
                          key=lambda kv: kv[1] if isinstance(kv[1], (int, float)) else 0)
                self.emit(Alert(APP, "P2", "TASK_FAILURES", "Stage 存在 Task 失败（应用自身）",
                                env, p,
                                {"stageId": p.get("stageId", "?"), "failedTasks": total_fail,
                                 "topReason": f"{top[0]}×{top[1]}"}))

        avg, mx = num(p, "avgTaskDurationMs"), num(p, "maxTaskDurationMs")
        if avg > 0 and mx / avg > self.t["skew_duration_ratio"]:
            self.emit(Alert(APP, "P2", "SKEW_DURATION", "数据倾斜（最大/平均 Task 耗时比过高）",
                            env, p,
                            {"stageId": p.get("stageId", "?"), "ratio": f"{mx / avg:.1f}x",
                             "maxPartition": p.get("maxDurationTaskIndex"),
                             "maxDuration": human_ms(mx), "avgDuration": human_ms(avg)}))

        # Shuffle 量倾斜（有 taskSamples 时估算均值）
        samples = p.get("taskSamples")
        for field, idx_field, rule, title, sample_key in (
            ("maxShuffleReadBytes", "maxShuffleReadTaskIndex",
             "SKEW_SHUFFLE_READ", "数据倾斜（Shuffle Read 分区不均）", "shuffleReadTotalBytes"),
            ("maxShuffleWriteBytes", "maxShuffleWriteTaskIndex",
             "SKEW_SHUFFLE_WRITE", "数据倾斜（Shuffle Write 分区不均）", "shuffleWriteBytes"),
        ):
            mx_shuf = num(p, field)
            if mx_shuf > 0 and isinstance(samples, list) and samples:
                vals = [s.get(sample_key) for s in samples
                        if isinstance(s, dict) and isinstance(s.get(sample_key), (int, float))]
                if vals:
                    mean = sum(vals) / len(vals)
                    if mean > 0 and mx_shuf / mean > self.t["skew_shuffle_ratio"]:
                        self.emit(Alert(APP, "P2", rule, title, env, p,
                                        {"stageId": p.get("stageId", "?"),
                                         "ratio": f"{mx_shuf / mean:.1f}x",
                                         "maxPartition": p.get(idx_field),
                                         "maxBytes": human_bytes(mx_shuf)}))

        p50, p99 = num(p, "durationP50Ms"), num(p, "durationP99Ms")
        if p50 > 0 and p99 / p50 > self.t["long_tail_p99_p50_ratio"]:
            self.emit(Alert(APP, "P2", "LONG_TAIL", "长尾 Task（p99/p50 过高）",
                            env, p,
                            {"stageId": p.get("stageId", "?"), "p99/p50": f"{p99 / p50:.1f}x",
                             "p99": human_ms(p99), "p50": human_ms(p50)}))

        loc = p.get("localityDistribution")
        if isinstance(loc, dict) and loc:
            total = sum(v for v in loc.values() if isinstance(v, (int, float)))
            if total > 0:
                non_local = sum(c for k, c in loc.items()
                                if isinstance(c, (int, float))
                                and k in ("NODE_LOCAL", "RACK_LOCAL", "ANY", "NO_PREF"))
                if non_local / total > self.t["locality_degraded_any_ratio"]:
                    self.emit(Alert(APP, "P2", "LOCALITY_DEGRADED",
                                    "数据本地性退化（网络放大，应用层面）",
                                    env, p,
                                    {"stageId": p.get("stageId", "?"),
                                     "nonLocalRatio": f"{non_local / total:.0%}"}))

    # -- executor 心跳资源：全部归 APP（单作业内存/GC，不直接动摇集群）------
    def _on_exec_metrics(self, env, p, st):
        eid = p.get("executorId", "?")
        heap = num(p, "jvmHeapMemoryBytes")
        if heap > 0 and st.executor_mem_limit > 0:
            ratio = heap / st.executor_mem_limit
            if ratio > self.t["heap_usage_critical"]:
                self.emit(Alert(APP, "P1", "HEAP_CRITICAL", "JVM 堆使用率逼近上限（OOM 风险）",
                                env, p, {"executorId": eid, "heapUsage": f"{ratio:.0%}",
                                         "heap": human_bytes(heap)}))
            elif ratio > self.t["heap_usage_warn"]:
                self.emit(Alert(APP, "P2", "HEAP_HIGH", "JVM 堆使用率偏高",
                                env, p, {"executorId": eid, "heapUsage": f"{ratio:.0%}"}))

        rss = (num(p, "processTreeJvmRssBytes") + num(p, "processTreePythonRssBytes")
               + num(p, "processTreeOtherRssBytes"))
        if rss > 0 and st.executor_mem_limit > 0:
            ratio = rss / st.executor_mem_limit
            if ratio > self.t["rss_usage_warn"]:
                self.emit(Alert(APP, "P1", "RSS_NEAR_LIMIT",
                                "进程 RSS 逼近容器上限（OOMKilled 风险）",
                                env, p, {"executorId": eid, "rssUsage": f"{ratio:.0%}",
                                         "rss": human_bytes(rss)}))

        if num(p, "majorGcCount") > 0 and num(p, "majorGcTimeMs") > 0:
            self.emit(Alert(APP, "P2", "MAJOR_GC", "Executor 发生 Full GC（内存压力）",
                            env, p, {"executorId": eid,
                                     "majorGcCount": num(p, "majorGcCount"),
                                     "majorGcTime": human_ms(num(p, "majorGcTimeMs"))}))

    # -- 容量收缩：单点→INFRA，规模→CLUSTER，跨 app→机器问题佐证 -----------
    def _on_exec_added(self, env, p, st):
        if p.get("executorId") != "driver":
            st.executors_total += 1

    def _on_exec_excluded(self, env, p, st):
        eid = str(p.get("executorId", "?"))
        key = (st.app_id, eid)   # 去重按 app 维度，executor id 跨 app 会重复
        st.executors_excluded.add(eid)
        ratio = (len(st.executors_excluded) / st.executors_total
                 if st.executors_total else 0)
        # 规模门槛：作业的 executor 被大面积排除，才是集群容量问题
        if ratio >= self.t["excluded_executor_ratio_cluster"]:
            if key not in self._alerted_exec:
                self._alerted_exec.add(key)
                self.emit(Alert(CLUSTER, "P0", "EXCLUSION_SPREAD",
                                "作业 Executor 被大面积拉黑（集群可用容量收缩）",
                                env, p,
                                {"executorId": eid, "taskFailures": p.get("taskFailures"),
                                 "excludedRatio": f"{ratio:.0%}",
                                 "excludedExecutors": len(st.executors_excluded)}))
        # 未达规模：单 executor 问题，归 INFRA，只记录不打扰集群值班
        elif key not in self._alerted_exec:
            self._alerted_exec.add(key)
            self.emit(Alert(INFRA, "P2", "EXECUTOR_EXCLUDED_SINGLE",
                            "单个 Executor 被拉黑（疑似宿主/进程问题，机器通道主责）",
                            env, p, {"executorId": eid, "taskFailures": p.get("taskFailures")}))

    def _on_exec_unexcluded(self, env, p, st):
        eid = str(p.get("executorId", "?"))
        st.executors_excluded.discard(eid)
        self._alerted_exec.discard((st.app_id, eid))

    def _on_node_excluded(self, env, p, st):
        host = str(p.get("hostId", "?"))
        app_key = (st.app_id, host)   # app 维度去重；跨 app 归因用独立结构
        st.nodes_excluded.add(host)
        # 跨 app 归因：同一 host 被多个不同作业排除 → 强烈指向机器本身故障
        apps = self.node_excluding_apps.setdefault(host, set())
        apps.add(st.app_id)
        if len(apps) >= self.t["infra_cross_app_node_cluster"] \
                and host not in self._cross_alerted_node:
            self._cross_alerted_node.add(host)
            self.emit(Alert(INFRA, "P1", "NODE_FAULTY_CROSS_APP",
                            "同一节点被多个作业拉黑（机器故障的 Spark 侧佐证，机器通道主责）",
                            env, p, {"host": host, "excludedByApps": len(apps)}))

        # 单作业内多节点被排除 → 作业行为在啃集群容量，归 CLUSTER
        if len(st.nodes_excluded) >= self.t["excluded_node_count_cluster"]:
            if app_key not in self._alerted_node:
                self._alerted_node.add(app_key)
                self.emit(Alert(CLUSTER, "P0", "NODE_SPREAD",
                                "作业同时拉黑多个节点（容量大面积收缩，疑似作业引发雪崩）",
                                env, p,
                                {"host": host, "excludedNodes": len(st.nodes_excluded),
                                 "executorFailures": p.get("executorFailures")}))
        elif app_key not in self._alerted_node:
            # 单节点：机器问题，INFRA 记录
            self._alerted_node.add(app_key)
            self.emit(Alert(INFRA, "P2", "NODE_EXCLUDED_SINGLE",
                            "单个节点被拉黑（机器问题，走基础设施告警，不重复打扰）",
                            env, p, {"host": host,
                                     "executorFailures": p.get("executorFailures")}))

    def _on_node_unexcluded(self, env, p, st):
        host = str(p.get("hostId", "?"))
        st.nodes_excluded.discard(host)
        self._alerted_node.discard((st.app_id, host))

    def _on_block_manager_removed(self, env, p, st):
        st.block_manager_removed += 1
        if st.block_manager_removed >= self.t["block_manager_removed_count_cluster"]:
            # 多节点 shuffle 服务丢失 → 下游大范围 FetchFailed/重算，集群级
            self.emit(Alert(CLUSTER, "P0", "BLOCK_MANAGER_STORM",
                            "多个 BlockManager/Shuffle 服务丢失（重算风暴风险）",
                            env, p,
                            {"host": p.get("host"), "executorId": p.get("executorId"),
                             "removedCount": st.block_manager_removed}))
        else:
            # 单点：机器失联，INFRA，不认为有集群级影响
            self.emit(Alert(INFRA, "P2", "BLOCK_MANAGER_LOST_SINGLE",
                            "单个 BlockManager 丢失（节点失联，机器通道主责）",
                            env, p, {"host": p.get("host"), "executorId": p.get("executorId")}))

    def _on_rdd_unpersist(self, env, p, st):
        st.rdd_unpersist += 1
        if st.rdd_unpersist >= self.t["rdd_unpersist_burst"]:
            self.emit(Alert(APP, "P2", "RDD_UNPERSIST_BURST",
                            "RDD 缓存被频繁驱逐（缓存内存不足，应用层面）",
                            env, p, {"rddId": p.get("rddId"),
                                     "unpersistCount": st.rdd_unpersist}))

    # -- MONITOR：监控管道自身，与集群/业务稳定解耦，不计集群分 -------------
    def _on_monitor_error(self, env, p, st):
        etype = p.get("errorType", "")
        if etype == "init_failed":
            self.emit(Alert(MONITOR, "P1", "MONITOR_INIT_FAILED",
                            "Listener 初始化失败（该 app 无监控数据，监控团队处理）",
                            env, p, {"errorType": etype,
                                     "message": p.get("message", "")[:160]}))
        elif etype == "shutdown_timeout" and num(p, "abandonedEvents") > 0:
            self.emit(Alert(MONITOR, "P2", "MONITOR_SHUTDOWN_TIMEOUT",
                            "关闭排空超时丢监控事件（监控管道容量问题）",
                            env, p, {"abandonedEvents": p.get("abandonedEvents")}))
        elif etype == "queue_full":
            self.emit(Alert(MONITOR, "P2", "MONITOR_QUEUE_FULL",
                            "监控队列满丢事件（管道吞吐不足）",
                            env, p, {"message": p.get("message", "")[:120]}))
        elif etype == "kafka_send_failed":
            self.emit(Alert(MONITOR, "P2", "MONITOR_KAFKA_SEND_FAILED",
                            "Kafka 发送失败（监控管道降级，不影响业务）",
                            env, p, {"message": p.get("message", "")[:120]}))

    # -- Driver 卡死：APP 级（只死这一个作业，资源由资源管理器回收）---------
    def check_heartbeat_timeout(self, now_ms=None):
        now_ms = now_ms if now_ms is not None else int(time.time() * 1000)
        timeout_ms = self.t["heartbeat_timeout_sec"] * 1000
        for app_id, st in self.apps.items():
            if st.ended or st.last_heartbeat_ms == 0:
                continue
            if now_ms - st.last_heartbeat_ms > timeout_ms:
                env = {"eventType": "heartbeat", "appId": app_id,
                       "appName": st.meta.get("appName", ""),
                       "sparkUser": st.meta.get("sparkUser", ""),
                       "timestamp": now_ms}
                self.emit(Alert(APP, "P1", "DRIVER_HEARTBEAT_LOST",
                                "Driver 心跳失联（应用挂死，重启该作业即可，非集群问题）",
                                env, {},
                                {"silentFor": human_ms(now_ms - st.last_heartbeat_ms)}))
                st.last_heartbeat_ms = now_ms

    # -- 汇总 ---------------------------------------------------------------
    def finalize(self):
        rows = []
        for app_id, st in self.apps.items():
            rows.append({
                "appId": app_id,
                "appName": st.meta.get("appName", ""),
                "sparkUser": st.meta.get("sparkUser", ""),
                "ended": st.ended,
                "categories": sorted(st.categories),
                "maxClusterSeverity": st.max_cluster_severity,
                "clusterImpact": st.impact(),
                "triggeredRules": st.rule_counts,
                "excludedNodes": sorted(st.nodes_excluded),
                "excludedExecutors": sorted(st.executors_excluded),
            })
        rows.sort(key=lambda r: r["clusterImpact"]["score"], reverse=True)
        return rows


# ---------------------------------------------------------------------------
# 输入源
# ---------------------------------------------------------------------------
def iter_jsonl(fp):
    for lineno, line in enumerate(fp, 1):
        line = line.strip()
        if not line:
            continue
        try:
            yield json.loads(line)
        except json.JSONDecodeError as e:
            print(f"[WARN] 第{lineno}行不是合法JSON，已跳过: {e}", file=sys.stderr)


def run_file(alerter, path):
    if path == "-":
        for env in iter_jsonl(sys.stdin):
            alerter.process(env)
    else:
        with open(path, "r", encoding="utf-8") as fp:
            for env in iter_jsonl(fp):
                alerter.process(env)


def run_kafka(alerter, bootstrap, topic, group, from_earliest):
    try:
        from kafka import KafkaConsumer
    except ImportError:
        print("[FATAL] Kafka 模式需要 kafka-python：pip install kafka-python\n"
              "无依赖时可改用 --file events.jsonl 或 --stdin 回放。", file=sys.stderr)
        sys.exit(3)

    consumer = KafkaConsumer(
        topic,
        bootstrap_servers=[bootstrap],
        group_id=group,
        auto_offset_reset="earliest" if from_earliest else "latest",
        enable_auto_commit=True,
        value_deserializer=lambda b: json.loads(b.decode("utf-8")),
        consumer_timeout_ms=-1,
    )
    print(f"[INFO] 已连接 Kafka {bootstrap} topic={topic} group={group} "
          f"offset={'earliest' if from_earliest else 'latest'}，等待事件…", file=sys.stderr)

    last_hb_check = time.time()
    while True:
        records = consumer.poll(timeout_ms=1000, max_records=500)
        for _tp, msgs in records.items():
            for r in msgs:
                alerter.process(r.value)
        if time.time() - last_hb_check >= 1.0:
            alerter.check_heartbeat_timeout()
            last_hb_check = time.time()


def main():
    ap = argparse.ArgumentParser(
        description="Spark Kafka 监控事件消费者：集群不稳定告警器（按责任域分类）",
        formatter_class=argparse.ArgumentDefaultsHelpFormatter)
    src = ap.add_mutually_exclusive_group()
    src.add_argument("--bootstrap", help="Kafka bootstrap，如 localhost:29092")
    src.add_argument("--file", help="回放 jsonl 事件文件，- 表示 stdin")
    src.add_argument("--stdin", action="store_true", help="从标准输入读取事件")
    ap.add_argument("--topic", default=os.environ.get("SPARK_EVENTS_TOPIC", "spark-metrics-events"))
    ap.add_argument("--group", default="spark-cluster-stability-alerter")
    ap.add_argument("--from-earliest", action="store_true")
    ap.add_argument("--alerts-jsonl", help="全部四类告警/汇总追加写入的 jsonl 文件")
    ap.add_argument("--summary-json", help="app 集群稳定性评分汇总（覆盖写）")
    ap.add_argument("--show-infra", action="store_true",
                    help="控制台也打印 INFRA 类（默认只写文件，避免与机器告警重复）")
    ap.add_argument("--show-monitor", action="store_true",
                    help="控制台也打印 MONITOR 类（默认只写文件）")
    ap.add_argument("--no-console", action="store_true")
    ap.add_argument("--config", help="Python 文件，从中加载 THRESHOLDS 覆盖默认阈值")
    ap.add_argument("--heartbeat-timeout", type=int,
                    default=THRESHOLDS["heartbeat_timeout_sec"])
    args = ap.parse_args()

    if args.config:
        ns = {}
        with open(args.config, "r", encoding="utf-8") as fp:
            exec(compile(fp.read(), args.config, "exec"), ns)
        if isinstance(ns.get("THRESHOLDS"), dict):
            THRESHOLDS.update(ns["THRESHOLDS"])
    THRESHOLDS["heartbeat_timeout_sec"] = args.heartbeat_timeout

    alerts_fp = open(args.alerts_jsonl, "a", encoding="utf-8") if args.alerts_jsonl else None
    alerter = SparkJobAlerter(
        THRESHOLDS, console=not args.no_console, alerts_fp=alerts_fp,
        show_infra=args.show_infra, show_monitor=args.show_monitor)

    try:
        if args.bootstrap:
            run_kafka(alerter, args.bootstrap, args.topic, args.group, args.from_earliest)
            return 0
        if args.stdin or args.file == "-":
            run_file(alerter, "-")
        elif args.file:
            run_file(alerter, args.file)
        else:
            if not sys.stdin.isatty():
                run_file(alerter, "-")
            else:
                ap.print_help(sys.stderr)
                print("\n[FATAL] 请指定 --bootstrap / --file / --stdin 之一", file=sys.stderr)
                return 3

        rows = alerter.finalize()
        if args.summary_json:
            with open(args.summary_json, "w", encoding="utf-8") as fp:
                json.dump(rows, fp, ensure_ascii=False, indent=2)
        if not args.no_console and rows:
            print("\n########## 集群不稳定排行（本批次，仅 CLUSTER 类计分）##########",
                  file=sys.stderr)
            for r in rows:
                ci = r["clusterImpact"]
                print(f"  {ci['score']:5.1f} [{ci['level']:8s}] {r['appId']} "
                      f"{r['appName']} (user={r['sparkUser']}, 责任域={','.join(r['categories']) or '无'})",
                      file=sys.stderr)
        cats = {a.category for a in alerter.all_alerts}
        if CLUSTER in cats:
            return 2
        if cats:
            return 1
        return 0
    finally:
        if alerts_fp:
            alerts_fp.close()


if __name__ == "__main__":
    sys.exit(main())
