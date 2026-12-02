#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
SparkKafkaListener sidecar 健康报表扫描器（方案 A 的消费侧）。

扫描 event log 同目录（或自定义目录）下所有 *.listener-health.json，
输出每个 Spark 应用的 listener 真实结局，用于事后审计/对账。

用法:
  python3 scripts/health-report-scan.py /tmp/spark-eventlog-test
  python3 scripts/health-report-scan.py /tmp/dir1 /tmp/dir2 --json      # 机器可读

HDFS 用法（脚本读本地文件系统，先把报告拉到本地临时目录）:
  hdfs dfs -get 'hdfs:///spark-logs/listener-health/*.listener-health.json' ./local-reports/
  python3 scripts/health-report-scan.py ./local-reports
平台化: 用定时 Spark/Flink 作业直接读 HDFS 目录入 ClickHouse/Hive，按 listenerStatus 聚合。
"""
import glob
import json
import os
import sys


def find_reports(dirs):
    files = []
    for d in dirs:
        files.extend(glob.glob(os.path.join(d, "**", "*.listener-health.json"), recursive=True))
    return sorted(set(files))


# Spark event log 的 appId 形态: local-xxx / local-xxx.inprogress /
# application_1700000000000_0001（可选 .lz4/.snappy/.zstd 压缩后缀）
def is_spark_event_log(name):
    if name.endswith(".crc") or name.endswith(".listener-health.json") \
            or name.endswith(".tmp") or name.startswith("."):
        return False
    base = name.split(".", 1)[0]  # 去掉 .inprogress / .lz4 等后缀
    return base.startswith("application_") or base.startswith("local-")


def app_id_from_report_name(name):
    # local-xxx.listener-health.json -> local-xxx
    return name[: -len(".listener-health.json")]


def find_missing(dirs, reported_apps):
    """同目录有 Spark event log 但没有 health 报告的 appId（监控静默缺失）"""
    missing = []
    for d in dirs:
        for root, _, files in os.walk(d):
            for name in files:
                if not is_spark_event_log(name):
                    continue
                app_id = name.split(".", 1)[0]
                if app_id not in reported_apps:
                    missing.append({"appId": app_id,
                                    "eventLog": os.path.join(root, name),
                                    "status": "MISSING_REPORT"})
    return missing


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    as_json = "--json" in sys.argv
    if not args:
        print("用法: health-report-scan.py <报告目录> [目录2 ...] [--json]")
        sys.exit(2)

    reports = find_reports(args)

    rows = []
    reported_apps = set()
    for fp in reports:
        try:
            r = json.load(open(fp, encoding="utf-8"))
        except Exception as e:
            rows.append({"file": fp, "error": "parse-failed: %s" % e})
            continue
        app_id = r.get("appId")
        reported_apps.add(app_id)
        h = r.get("health", {})
        # 优先用报告内置的单字段直判（新版），旧版报告再按规则推导
        if "listenerStatus" in r:
            ls = r.get("listenerStatus")
            cat = r.get("listenerFailureCategory")
            if ls == "HEALTHY":
                status = "OK"
            elif ls == "RECOVERED":
                status = "RECOVERED"          # 有瞬时失败但已恢复、无数据丢失，不计失败
            elif ls == "DISABLED":
                status = "INIT_FAILED"
            elif cat in ("FAILOVER_BROKEN", "SEND_FAILED", "QUEUE_FULL"):
                status = cat
            else:
                status = "DEGRADED"
        elif r.get("disabled") or h.get("lastErrorType") == "init_failed":
            status = "INIT_FAILED"          # listener 根本没启动，监控整体缺失
        elif h.get("eventsLost", 0) > 0:
            status = "EVENTS_LOST"           # 发送失败且无法恢复，真实数据丢失
        elif h.get("eventsSendFailed", 0) > 0 or r.get("shutdownDrained") is False:
            status = "SEND_FAILED"          # Kafka 发送失败/排空超时
        else:
            status = "OK"
        rows.append({
            "file": fp,
            "appId": app_id,
            "appName": r.get("appName"),
            "sparkUser": r.get("sparkUser"),
            "status": status,
            "listenerStatus": r.get("listenerStatus"),
            "listenerHealthy": r.get("listenerHealthy"),
            "totalJobs": r.get("totalJobs"),
            "failedJobs": r.get("failedJobs"),
            "drained": r.get("shutdownDrained"),
            "abandoned": r.get("shutdownAbandonedEvents"),
            "disabled": r.get("disabled"),
            "sentOk": h.get("eventsSentOk"),
            "sendFailed": h.get("eventsSendFailed"),
            "dropped": h.get("eventsDropped"),
            "eventsLost": h.get("eventsLost", 0),
            "monitorErrors": h.get("monitorErrorCount"),
            "lastErrorType": h.get("lastErrorType") or "",
            "jobs": r.get("totalJobs"),
            "stages": r.get("totalStages"),
            "tasks": r.get("totalTasks"),
            "version": r.get("listenerVersion"),
        })

    # 盲区检测：有 Spark event log 但没有任何 health 报告（driver 被强杀/节点宕机/写报告失败）
    missing_rows = find_missing(args, reported_apps)

    if not reports and not missing_rows:
        print("目录中既无 *.listener-health.json 报告，也无 Spark event log：%s" % args)
        sys.exit(2)

    if as_json:
        print(json.dumps(rows + missing_rows, ensure_ascii=False, indent=2))
        return

    # 人类可读表格
    header = ("appId", "listenerStatus", "jobTotal/failed", "failedCategory",
              "drained", "disabled", "sentOk", "sendFailed", "abandon", "lastError")
    print("\t".join(header))
    for r in rows:
        if "error" in r:
            print("PARSE_ERROR\t" + r["file"] + "\t" + r["error"])
            continue
        print("\t".join(str(x) for x in (
            r["appId"], r.get("listenerStatus") or "-",
            "%s/%s" % (r.get("totalJobs"), r.get("failedJobs")),
            r["status"], r["drained"], r["disabled"], r["sentOk"],
            r["sendFailed"], r["abandoned"], r["lastErrorType"])))
    for m in missing_rows:
        print("%s\tMISSING\t-\tMISSING_REPORT\t-\t-\t-\t-\t-\t无 health 报告（driver 异常退出/写入失败）"
              % m["appId"])

    # 分类汇总，直接回答"多少个 job 的 listener 监控失败"
    total_with_report = len(rows)
    ok = sum(1 for r in rows if r.get("status") == "OK")
    recovered = sum(1 for r in rows if r.get("status") == "RECOVERED")
    init_failed = sum(1 for r in rows if r.get("status") == "INIT_FAILED")
    send_failed = sum(1 for r in rows if r.get("status") == "SEND_FAILED")
    events_lost = sum(1 for r in rows if r.get("status") == "EVENTS_LOST")
    queue_full = sum(1 for r in rows if r.get("status") == "QUEUE_FULL")
    missing = len(missing_rows)
    # RECOVERED（瞬时抖动已恢复、无丢失）算健康，不计失败
    failed_total = init_failed + send_failed + events_lost + queue_full + missing
    print("\n===== listener 监控对账 =====")
    print("Spark 应用总数(按 event log): %d" % (total_with_report + missing))
    print("  完全健康(OK)             : %d" % ok)
    print("  瞬时抖动已恢复(RECOVERED) : %d  # 有失败但重试成功、无数据丢失，不计失败" % recovered)
    print("  初始化失败(INIT_FAILED)  : %d  # listener 未启动，该应用完全无监控" % init_failed)
    print("  发送失败(SEND_FAILED)    : %d  # Kafka 故障/排空超时，事件丢失" % send_failed)
    print("  事件丢失(EVENTS_LOST)  : %d  # 发送失败且无法恢复，真实数据丢失" % events_lost)
    print("  队列满(QUEUE_FULL)       : %d" % queue_full)
    print("  无报告(MISSING_REPORT)   : %d  # 有 event log 无 health，driver 异常退出/写失败" % missing)
    print("==> listener 监控失败的作业数: %d（RECOVERED 不计入）" % failed_total)
    sys.exit(1 if failed_total else 0)


if __name__ == "__main__":
    main()
