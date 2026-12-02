#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
生成符合 spark-kafka-listener 信封格式的合成事件（jsonl），用于在没有 Kafka /
没有真实 Spark 作业时离线验证 scripts/spark-job-alerter.py 的四类责任域分流。

用法：
  python3 scripts/gen-sample-events.py > tmp/sample-events.jsonl
  python3 scripts/spark-job-alerter.py --file tmp/sample-events.jsonl

场景设计（对应新分类口径：只把"会引起集群不稳定"的作业行为计入集群评分）：
  app-healthy        健康作业，零告警
  app-infra-single   单点机器故障：1 节点/1 executor/1 BlockManager，全部归 INFRA，集群分=0
  app-cross-a/b      两个不同作业都拉黑同一台 n9 → INFRA 跨 app 机器故障佐证(NODE_FAULTY_CROSS_APP)
  app-cluster-spread 作业大面积拉黑节点/executor + BlockManager 风暴 + FetchFailed 风暴 → CLUSTER/CRITICAL
  app-io-pressure    单作业超大溢写/超大 Shuffle/拉取饱和，打满共享 IO → CLUSTER/HIGH
  app-only-app       倾斜/长尾/业务失败/内存压力，只影响自己 → APP，集群分=0
  app-monitor        Listener 自身故障 → MONITOR，集群分=0
"""
import json
import sys
import time

BASE = int(time.time() * 1000)


def envelope(event_type, app_id, app_name, user, payload, ts_offset_ms):
    return {
        "eventType": event_type,
        "timestamp": BASE + ts_offset_ms,
        "appId": app_id,
        "appAttemptId": "",
        "appName": app_name,
        "sparkUser": user,
        "master": "yarn",
        "deployMode": "cluster",
        "driverHost": "10.0.0.12",
        "payload": payload,
    }


def emit(events, *args):
    events.append(envelope(*args))


def spark_props(exec_mem):
    return {"details": {"Spark Properties": {"spark.executor.memory": exec_mem}}}


def start(events, app, name, user, t, mem="4g"):
    emit(events, "app_start", app, name, user, {"startTime": BASE + t}, t)
    emit(events, "environment", app, name, user, spark_props(mem), t + 1)


def end(events, app, name, user, t, jobs=1, stages=1, tasks=10):
    emit(events, "app_end", app, name, user, {
        "endTime": BASE + t, "durationMs": t,
        "totalJobs": jobs, "totalStages": stages, "totalTasks": tasks}, t)


def build_healthy(events):
    app, name, user = "application_0001", "etl-daily-healthy", "etl"
    t = 0
    start(events, app, name, user, t)
    emit(events, "executor_added", app, name, user,
         {"executorId": "1", "host": "n1", "totalCores": 4}, t + 2)
    emit(events, "stage_end", app, name, user, {
        "stageId": 0, "stageDurationMs": 20000, "numCompleteTasks": 10,
        "diskBytesSpilled": 0, "shuffleReadTotalBytes": 50 * 1024 ** 2,
        "shuffleReadFetchWaitMs": 200, "jvmGcTimeMs": 100}, t + 40)
    emit(events, "stage_task_metrics", app, name, user, {
        "stageId": 0, "numTasks": 10, "succeededTasks": 10, "failedTasks": 0,
        "avgTaskDurationMs": 1900, "maxTaskDurationMs": 2100,
        "durationP50Ms": 1900, "durationP99Ms": 2100,
        "localityDistribution": {"PROCESS_LOCAL": 10}}, t + 40)
    end(events, app, name, user, t + 42)


def build_infra_single(events):
    """单点机器故障：10 个 executor，只挂 1 个，全部应归 INFRA / 单次 APP，集群分=0。"""
    app, name, user = "application_0002", "single-bad-node-victim", "etl"
    t = 100000
    start(events, app, name, user, t)
    for i in range(1, 11):
        emit(events, "executor_added", app, name, user,
             {"executorId": str(i), "host": f"n{i}", "totalCores": 4}, t + 10 + i)
    # 1/10 = 10% < 20% → INFRA 单 executor
    emit(events, "executor_excluded", app, name, user,
         {"executorId": "3", "taskFailures": 4, "time": BASE + t + 60000}, t + 60000)
    # 单节点（计数 1 < 2）→ INFRA 单节点
    emit(events, "node_excluded", app, name, user,
         {"hostId": "n3", "executorFailures": 4, "time": BASE + t + 60000}, t + 60000)
    # 单个 BlockManager（计数 1 < 2）→ INFRA
    emit(events, "block_manager_removed", app, name, user,
         {"blockManagerId": "BM-n3", "host": "n3", "executorId": "3",
          "time": BASE + t + 62000}, t + 62000)
    # 单次 FetchFailed（<3）→ APP，不构成风暴
    emit(events, "stage_task_metrics", app, name, user, {
        "stageId": 2, "numTasks": 100, "shuffleFailure": True,
        "failureClass": "FetchFailed", "reason": "Connection reset to n3",
        "avgTaskDurationMs": 5000, "maxTaskDurationMs": 6000,
        "durationP50Ms": 5000, "durationP99Ms": 6000}, t + 70000)
    end(events, app, name, user, t + 80000, jobs=2, stages=4, tasks=200)


def build_cross_app(events):
    """两个不同作业都拉黑同一台 n9 → 第二次触发跨 app 机器故障佐证（INFRA P1）。"""
    t = 150000
    for idx, app in enumerate(("application_0003", "application_0004"), start=1):
        name, user = f"cross-app-{idx}", "etl"
        start(events, app, name, user, t)
        emit(events, "executor_added", app, name, user,
             {"executorId": "1", "host": "n9", "totalCores": 4}, t + 2)
        emit(events, "node_excluded", app, name, user,
             {"hostId": "n9", "executorFailures": 5, "time": BASE + t + 5000}, t + 5000)
        end(events, app, name, user, t + 6000)
        t += 10000


def build_cluster_spread(events):
    """作业行为引发集群容量大面积收缩 + 重算风暴 → 多个 CLUSTER P0，CRITICAL。"""
    app, name, user = "application_0010", "runaway-cluster-killer", "adhoc"
    t = 300000
    start(events, app, name, user, t, mem="8g")
    for i in range(1, 6):  # 5 个 executor
        emit(events, "executor_added", app, name, user,
             {"executorId": str(i), "host": f"n{i}", "totalCores": 4}, t + 10 + i)
    # 排除 executor 3：1/5=20% 达门槛 → CLUSTER EXCLUSION_SPREAD
    emit(events, "executor_excluded", app, name, user,
         {"executorId": "3", "taskFailures": 4, "time": BASE + t + 60000}, t + 60000)
    # 再排除 executor 4：40%，重复 CLUSTER（衰减计分）
    emit(events, "executor_excluded", app, name, user,
         {"executorId": "4", "taskFailures": 3, "time": BASE + t + 61000}, t + 61000)
    # 第一个节点单出 → INFRA；第二个节点 → 计数达 2 → CLUSTER NODE_SPREAD
    emit(events, "node_excluded", app, name, user,
         {"hostId": "n3", "executorFailures": 4, "time": BASE + t + 62000}, t + 62000)
    emit(events, "node_excluded", app, name, user,
         {"hostId": "n4", "executorFailures": 3, "time": BASE + t + 63000}, t + 63000)
    # 两个 BlockManager 丢失 → 第二个达 2 → CLUSTER BLOCK_MANAGER_STORM
    emit(events, "block_manager_removed", app, name, user,
         {"host": "n3", "executorId": "3", "time": BASE + t + 64000}, t + 64000)
    emit(events, "block_manager_removed", app, name, user,
         {"host": "n4", "executorId": "4", "time": BASE + t + 65000}, t + 65000)
    # 连续 3 次 FetchFailed → 第三次达 3 → CLUSTER FETCH_FAILED_STORM（前两次 APP）
    for stg in range(3):
        emit(events, "stage_task_metrics", app, name, user, {
            "stageId": 10 + stg, "numTasks": 200, "shuffleFailure": True,
            "failureClass": "FetchFailed", "reason": f"shuffle fetch fail {stg}",
            "avgTaskDurationMs": 5000, "maxTaskDurationMs": 6000,
            "durationP50Ms": 5000, "durationP99Ms": 6000}, t + 70000 + stg * 1000)
    end(events, app, name, user, t + 90000, jobs=3, stages=8, tasks=600)


def build_io_pressure(events):
    """单作业超大溢写/超大 Shuffle/拉取饱和 → CLUSTER 但 HIGH（IO 压力，非容量崩溃）。"""
    app, name, user = "application_0011", "huge-shuffle-join", "etl"
    t = 500000
    start(events, app, name, user, t)
    emit(events, "executor_added", app, name, user,
         {"executorId": "1", "host": "n1", "totalCores": 4}, t + 2)
    emit(events, "stage_end", app, name, user, {
        "stageId": 0, "stageDurationMs": 100000, "numCompleteTasks": 100,
        "diskBytesSpilled": 3 * 1024 ** 3,            # 3GB ≥ 2GB → CLUSTER 共享磁盘
        "memoryBytesSpilled": 4 * 1024 ** 3,
        "shuffleReadTotalBytes": 150 * 1024 ** 3,     # 150GB ≥ 100GB → CLUSTER 网络/磁盘
        "shuffleReadFetchWaitMs": 60000,              # 60% ≥ 50% → CLUSTER 拉取饱和
        "jvmGcTimeMs": 5000}, t + 100000)
    end(events, app, name, user, t + 110000)


def build_only_app(events):
    """只影响自己的应用问题：倾斜/长尾/本地性/业务失败/内存，全部 APP，集群分=0。"""
    app, name, user = "application_0012", "skewed-aggregation", "bi"
    t = 700000
    start(events, app, name, user, t, mem="2g")
    emit(events, "executor_added", app, name, user,
         {"executorId": "1", "host": "n1", "totalCores": 4}, t + 2)
    emit(events, "executor_metrics", app, name, user, {
        "executorId": "1", "stageId": 1,
        "jvmHeapMemoryBytes": int(2 * 1024 ** 3 * 0.96),
        "processTreeJvmRssBytes": int(2 * 1024 ** 3 * 0.93),
        "majorGcCount": 6, "majorGcTimeMs": 8000}, t + 30000)
    emit(events, "stage_end", app, name, user, {
        "stageId": 1, "stageDurationMs": 120000, "numCompleteTasks": 20,
        "diskBytesSpilled": 300 * 1024 ** 2,         # 300MB：≥256MB APP，但 <2GB 非 CLUSTER
        "shuffleReadFetchWaitMs": 1000, "jvmGcTimeMs": 20000}, t + 120000)
    emit(events, "stage_task_metrics", app, name, user, {
        "stageId": 1, "numTasks": 20, "succeededTasks": 19, "failedTasks": 1,
        "avgTaskDurationMs": 4000, "maxTaskDurationMs": 100000,
        "maxDurationTaskIndex": 7,
        "durationP50Ms": 4000, "durationP99Ms": 32000,
        "maxShuffleReadBytes": 10 * 1024 ** 3, "maxShuffleReadTaskIndex": 7,
        "localityDistribution": {"PROCESS_LOCAL": 4, "ANY": 16},
        "failureReasonDistribution": {"java.lang.RuntimeException": 1},
        "taskSamples": [
            {"shuffleReadTotalBytes": 100 * 1024 ** 2},
            {"shuffleReadTotalBytes": 120 * 1024 ** 2},
            {"shuffleReadTotalBytes": 10 * 1024 ** 3}]}, t + 120000)
    emit(events, "job_end", app, name, user, {
        "jobId": 0, "result": "JobFailed", "failed": True,
        "exceptionClass": "org.apache.spark.SparkException",
        "exceptionMessage": "Job aborted due to stage failure"}, t + 122000)
    end(events, app, name, user, t + 130000)


def build_monitor(events):
    """监控管道自身故障 → MONITOR，与集群/业务稳定无关，集群分=0。"""
    app, name, user = "application_0013", "monitor-gap-job", "etl"
    t = 900000
    start(events, app, name, user, t)
    emit(events, "monitor_error", app, name, user, {
        "errorType": "init_failed",
        "message": "KafkaProducer 构造失败: Connection refused"}, t + 100)
    emit(events, "monitor_error", app, name, user, {
        "errorType": "queue_full",
        "message": "async queue capacity 10000 reached"}, t + 5000)
    end(events, app, name, user, t + 6000, jobs=0, stages=0, tasks=0)


def main():
    events = []
    build_healthy(events)
    build_infra_single(events)
    build_cross_app(events)
    build_cluster_spread(events)
    build_io_pressure(events)
    build_only_app(events)
    build_monitor(events)
    for e in events:
        sys.stdout.write(json.dumps(e, ensure_ascii=False) + "\n")
    sys.stderr.write(f"[INFO] 生成 {len(events)} 条事件，覆盖 8 个 app / 4 类责任域\n")


if __name__ == "__main__":
    main()
