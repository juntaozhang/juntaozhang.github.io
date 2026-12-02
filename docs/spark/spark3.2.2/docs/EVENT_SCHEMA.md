# 监控事件字段字典（EVENT_SCHEMA）

所有事件写入 Kafka topic，消息 **key = appId**（同应用有序），value 为 JSON 信封。

## 信封（每条事件都有）

| 字段 | 说明 |
| --- | --- |
| eventType | 事件类型（见下文分类） |
| timestamp | 事件时间戳 ms |
| **sparkVersion** | Spark 运行时版本（如 3.2.2） |
| appId / appAttemptId | 应用标识 |
| appName / sparkUser / master / deployMode / driverHost | 基础上下文 |
| payload | 事件体（按 eventType 不同） |

---

## 事件分类（15 类）

| 分类 | 事件 | 时机 |
| --- | --- | --- |
| 应用 | `app_start` / `app_end` | 起止，含 listenerHealth |
| 作业 | `job_start` / `job_end` | Job 起止 |
| 阶段 | `stage_start` / `stage_end` | Stage 起止 |
| 阶段进度 | `stage_progress` | 周期上报（`stage.progress.interval.sec>0`） |
| 任务聚合 | `stage_task_metrics` | Stage 结束时的 task 分布摘要 |
| Shuffle 故障 | `shuffle_fetch_failure` | FetchFailed 实时告警 |
| 资源 | `executor_added` / `executor_removed` / `executor_metrics` | Executor 增减/心跳 |
| 集群健康 | `executor_excluded` / `executor_unexcluded` / `node_excluded` / `node_unexcluded` | 黑名单事件 |
| 存储 | `block_manager_added` / `block_manager_removed` / `rdd_unpersist` | 存储层事件 |
| SQL | `sql_execution_start` / `sql_execution_end` | Spark SQL 生命周期 |
| 自监控 | `heartbeat` / `monitor_error` | 心跳与故障 |

---

## 信封 sparkVersion

```json
{"eventType": "stage_end", "sparkVersion": "3.2.2", "appId": "local-xxx", ...}
```

---

## stage_end（Spark 原生聚合）

### taskMetricDistributions（Spark UI 同构）

```json
"taskMetricDistributions": {
  "quantiles": [0.5, 0.75, 0.9, 0.95, 1.0],
  "duration":            [320, 495, 7337, 7337, 7337],
  "executorRunTime":     [...],
  "inputBytesRead":      [...],
  "inputRecordsRead":    [...],
  "outputBytesWritten":  [...],
  "outputRecordsWritten":[...],
  "shuffleReadBytes":    [...],
  "shuffleReadRecords":  [...],
  "shuffleWriteBytes":   [...],
  "shuffleWriteRecords": [...],
  "memoryBytesSpilled":  [...],
  "diskBytesSpilled":    [...],
  "peakExecutionMemory": [...],
  "totalTasks": 4
}
```

`duration` 含**运行中 task 已运行时长**（混合分布），长尾 task 未结束即可感知。
分位数由 `spark.metrics.kafka.task.duration.quantiles` 配置。

其余字段：`stageId`、`stageName`、`numTasks`、`completionTime`、`stageDurationMs`、
`failureReason`、`jvmGcTimeMs`、`peakExecutionMemoryBytes` 等 Spark 原生聚合值。

---

## stage_progress（运行中周期快照）

| 字段 | 说明 |
| --- | --- |
| snapshotTime | 快照时间戳 ms |
| stageId / numTasks / finishedTasks / runningTasks / progressRatio | 进度 |
| taskMetricDistributions | 同 stage_end（含运行中 task 时长） |
| avgDurationMs | 已完成 task 平均耗时 |
| runningElapsedMs | 运行中 task 已运行时长数组 |
| maxShuffleReadBytes / maxShuffleWriteBytes / maxSpillBytes / maxPeakExecutionMemoryBytes | 累计极值 |

---

## stage_task_metrics（stage 结束时聚合）

### taskMetricDistributions（同上）+ 以下汇总字段

| 字段 | 说明 |
| --- | --- |
| stageId / numTasks / finishedTasks / succeededTasks / failedTasks / killedTasks | 计数 |
| avgDurationMs / maxTaskDurationMs / minTaskDurationMs | 耗时统计 |
| maxDurationTaskIndex | 最慢 task 分区（倾斜定位） |
| maxShuffleReadBytes / maxShuffleWriteBytes / maxSpillBytes / maxPeakExecutionMemoryBytes | 极值 + 对应分区 index |
| failureReasonDistribution | 失败异常类 → 次数 |
| durationReservoirSize | reservoir 样本数 |
| numTasks | 总 task 数（@Deprecated `numCompleteTasks` 兼容保留） |

---

## shuffle_fetch_failure（FetchFailed 实时告警）

`stageId`、`stageAttemptId`、`reason`、`failureClass`、`failureMessage`、`task`。

---

## 业务 vs 监控（正交维度）

| 维度 | 判别字段 | 事件 |
| --- | --- | --- |
| **业务失败** | `job_end.failed=true`、`exceptionClass` | `job_end` |
| **监控异常** | `listenerStatus != HEALTHY` | sidecar / `monitor_error` |

两者互不影响。

---

## monitor_error（自监控故障）

| errorType | 含义 |
| --- | --- |
| `init_failed` | 初始化失败 |
| `kafka_send_failed` | 发送失败（限频） |
| `queue_full` | 队列满丢弃 |
| `shutdown_timeout` | 关闭超时放弃 |

---

## heartbeat（含 listenerHealth 快照）

```json
"payload": {
  "uptimeMs": 30000,
  "totalJobs": 5, "totalStages": 12,
  "activeStages": 1,
  "listenerHealth": {
    "eventsEnqueued": 130, "eventsDispatched": 130,
    "eventsSentOk": 130, "eventsSendFailed": 0, "eventsDropped": 0,
    "eventsAbandonedOnShutdown": 0,
    "eventsLost": 0,
    "errorEventsEnqueued": 0, "abandonedErrorEvents": 0,
    "sqlTrackingEvicted": 0,
    "monitorErrorCount": 0,
    "lastErrorType": "", "millisSinceLastSuccessSend": 1200,
    "disabled": false, "monitorUptimeMs": 30000
  }
}
```

**对账等式**：`eventsEnqueued = eventsDispatched + eventsAbandonedOnShutdown`

---

## sidecar 报告（`{appId}.listener-health.json`）

```json
{
  "reportType": "SparkKafkaListenerHealthReport",
  "listenerVersion": "1.0.0",
  "sparkVersion": "3.2.2",
  "appId": "local-xxx",
  "reportFileAppId": "local-xxx-abc123",
  "appName": "...", "sparkUser": "...",
  "listenerStatus": "HEALTHY",
  "listenerHealthy": true,
  "monitoringDataLoss": false,
  "monitoringUnavailable": false,
  "listenerFailureCategory": "NONE",
  "totalJobs": 5, "failedJobs": 1, "totalStages": 12,
  "shutdownDrained": true, "shutdownAbandonedEvents": 0,
  "health": { /* 同 heartbeat.listenerHealth */ }
}
```

**listenerStatus 五态**：

| 值 | 含义 | 该做什么 |
| --- | --- | --- |
| `HEALTHY` | 无故障 | 正常 |
| `RECOVERED` | 瞬时失败已恢复，无丢失 | 关注趋势 |
| `DEGRADED` | 有真实数据丢失（eventsLost>0） | 告警 |
| `DISABLED` | 初始化失败，无监控 | 紧急排查 |
| `INIT_INCOMPLETE` | 重试未完成，作业即结束 | 检查连通性 |

---

## 配置项（前缀 `spark.metrics.kafka.`）

| 配置 | 默认值 | 说明 |
| --- | --- | --- |
| `bootstrap.servers` | `localhost:29092` | Kafka 地址 |
| `topic` | `spark-metrics-events` | 事件 topic |
| `stage.progress.interval.sec` | `0`（关闭） | stage 进度快照周期 |
| `task.duration.quantiles` | `0.5,0.75,0.9,0.95,1.0` | 分位数集合 |
| `heartbeat.interval.sec` | `30` | 心跳周期 |
| `compression.type` | `lz4` | Kafka 压缩 |
| `shutdown.drain.timeout.sec` | `15` | 关闭排空超时（钳制 ≥1ms） |
| `sidecar.write.timeout.sec` | `10` | sidecar 写入超时（钳制 ≥1ms） |
| `health.report.dir` | 回退 `spark.eventLog.dir` | sidecar 报告目录 |
| `queue.capacity` | `10000` | 事件队列容量 |
| `acks` / `batch.size` / `linger.ms` / `buffer.memory` / `retries` | - | Kafka producer 调优 |
