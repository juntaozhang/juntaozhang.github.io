# spark-kafka-listener

Spark Listener → Kafka：监控 Spark 作业的 Job/Stage/Task/Shuffle/资源指标，零侵入。

|                |                                            |
|----------------|--------------------------------------------|
| **Spark 版本** | 3.2.2（Scala 2.12 / JDK 8，API 兼容 3.x）  |
| **Kafka**      | kafka-clients 3.7.2（已 relocate，无冲突） |
| **构建**       | JDK 8+ / Maven 3.6+                        |

## 构建

```bash
cd spark-kafka-listener
mvn clean package
# 产物: target/spark-kafka-listener-1.0.0.jar
```

## 使用

**方式一：spark-submit 参数（快速验证）**

```bash
spark-submit \
  --jars /path/to/spark-kafka-listener-1.0.0.jar \
  --conf spark.extraListeners=com.spark.monitor.listener.KafkaSparkListener \
  --conf spark.metrics.kafka.bootstrap.servers=broker1:9092 \
  --conf spark.metrics.kafka.topic=spark-metrics \
  your-job.jar
```

**方式二：spark-defaults.conf（推荐，全局生效）**

把 jar 放到所有节点同路径，或上传 HDFS。然后在
`$SPARK_HOME/conf/spark-defaults.conf` 追加：

```properties
# ===== spark-kafka-listener =====
spark.extraListeners                            com.spark.monitor.listener.KafkaSparkListener
spark.jars                                      /opt/spark/jars/spark-kafka-listener-1.0.0.jar
# Kafka 连接
spark.metrics.kafka.bootstrap.servers           broker1:9092,broker2:9092
spark.metrics.kafka.topic                       spark-metrics
# stage 运行中进度/分布快照（0=关闭）
spark.metrics.kafka.stage.progress.interval.sec 5
# 分位数集合（对齐 Spark UI TaskMetricDistributions）
spark.metrics.kafka.task.duration.quantiles     0.0,0.5,0.75,0.90,0.95,1.0
# 心跳周期
spark.metrics.kafka.heartbeat.interval.sec      30
# Kafka 故障兜底
spark.metrics.kafka.（已移除）                /data/spark-metrics-eventsLost
# sidecar 健康报告目录（回退 spark.eventLog.dir）
spark.metrics.kafka.health.report.dir           hdfs:///spark-logs/listener-health
```

之后所有 spark-submit 作业自动被监控，无需额外参数。

**方式三：spark.conf 集群级配置**

Spark on YARN/K8s 可在 `spark-defaults.conf` 或集群管理界面配置后，所有作业全局生效。jar
放共享存储（HDFS）路径更可靠：

```properties
spark.jars hdfs:///spark/jars/spark-kafka-listener-1.0.0.jar
```

## 事件一览

| 事件                                  | 时机          | 内容                                                           |
|---------------------------------------|---------------|----------------------------------------------------------------|
| `app_start` / `app_end`               | 应用起止      | appName、用户、master、运行时长                                |
| `job_start` / `job_end`               | Job 起止      | stage 列表、成败、异常堆栈                                     |
| `stage_start` / `stage_end`           | Stage 起止    | stage 元信息 + Spark 原生聚合（shuffle/spill/内存/GC）         |
| `stage_task_metrics`                  | Stage 结束    | 耗时分布（min/Q1/median/Q3/max）、bytes/records 分布、失败原因 |
| `stage_progress`                      | 周期上报      | 运行中 stage 状态（进度、耗时分布、shuffle 累计）              |
| `executor_added` / `executor_removed` | Executor 增减 | host、核数、内存                                               |
| `shuffle_fetch_failure`               | FetchFailed   | 实时告警事件                                                   |
| `heartbeat`                           | 周期          | listener 健康快照（sentOk/failed/dropped 等）                  |
| `monitor_error`                       | 故障          | listener 自身异常（限频）                                      |

消息 key = `appId`，同应用事件有序落入同一分区。

## stage_progress 示例

```json
{
  "stageId": 0,
  "numTasks": 4,
  "succeededTasks": 3,
  "runningTasks": 1,
  "progressRatio": 0.75,
  "runningElapsedMs": [
    7473
  ],
  "taskMetricDistributions": {
    "quantiles": [0.5, 0.75, 0.9, 0.95, 1.0],
    "duration": [327, 506, 7473, 7473, 7473],
    "shuffleReadBytes": [0, 0, 0, 0, 0],
    "shuffleWriteBytes": [0, 0, 0, 0, 0],
    "memoryBytesSpilled": [0, 0, 0, 0, 0],
    "diskBytesSpilled": [0, 0, 0, 0, 0], 
    "peakExecutionMemory": [0, 0, 0, 0, 0],
    "inputBytesRead": [0, 0, 0, 0, 0], 
    "inputRecordsRead": [0, 0, 0, 0, 0], 
    "outputBytesWritten": [0, 0, 0, 0, 0], 
    "outputRecordsWritten": [0, 0, 0, 0, 0], 
    "shuffleReadRecords": [0, 0, 0, 0, 0],
    "shuffleWriteRecords": [0, 0, 0, 0, 0],
    "totalTasks": 3
  }
}
```

`duration` 分布**包含运行中 task 的已运行时长**，长尾 task 未结束即可被感知。
`quantiles` 可通过 `spark.metrics.kafka.task.duration.quantiles` 自定义（默认
`0.5,0.75,0.9,0.95,1.0`）。

## 配置

| 配置                                              | 默认值                    | 说明                     |
|---------------------------------------------------|---------------------------|--------------------------|
| `spark.metrics.kafka.bootstrap.servers`           | `localhost:29092`         | Kafka 地址               |
| `spark.metrics.kafka.topic`                       | `spark-metrics-events`    | 事件 topic               |
| `spark.metrics.kafka.stage.progress.interval.sec` | `0`（关闭）               | stage 进度快照周期       |
| `spark.metrics.kafka.task.duration.quantiles`     | `0.5,0.75,0.9,0.95,1.0`   | 分位数集合               |
| `spark.metrics.kafka.heartbeat.interval.sec`      | `30`                      | 心跳周期，`0` 关闭       |
| `spark.metrics.kafka.compression.type`            | `lz4`                     | Kafka 压缩               |
| `spark.metrics.kafka.shutdown.drain.timeout.sec`  | `60`                      | 关闭排空超时             |
| `spark.metrics.kafka.sidecar.write.timeout.sec`   | `10`                      | sidecar 写入超时         |
| `spark.metrics.kafka.health.report.dir`           | 回退 `spark.eventLog.dir` | sidecar 报告目录         |
| `spark.metrics.kafka.（已移除）`                | 空                        | Kafka 故障时事件落盘目录 |


## 健康检查

**判断 listener 是否正常**：看 sidecar 报告的 `listenerStatus`，或消费 Kafka `heartbeat`。

| `listenerStatus` | 含义 | 做什么 |
|---|---|---|
| `HEALTHY` | 全程无故障 | 正常 |
| `RECOVERED` | 瞬时失败已恢复，无数据丢失 | 关注趋势 |
| `DEGRADED` | 有真实数据丢失（eventsLost/abandoned/dropped） | 告警，排查 Kafka |
| `DISABLED` | 初始化失败，完全无监控 | 紧急排查 |
| `INIT_INCOMPLETE` | 重试未完成，作业即结束 | 检查连通性 |

**区分业务失败 vs 监控异常**：`failedJobs` 是业务维度，`listenerStatus` 是监控维度，互不影响。

**Kafka 心跳判活**：超过 `3 × heartbeat.interval.sec`（默认 90s）无心跳 → 失联。心跳 `listenerHealth` 包含 `eventsSentOk/eventsSendFailed/eventsLost/monitorErrorCount`。

**monitor_error 事件**：`init_failed`（没启动）、`kafka_send_failed`（Kafka 故障）、`queue_full`（队列满丢弃）、`shutdown_timeout`（关闭超时放弃）。

**sidecar 报告位置**：`{appId}.listener-health.json`，默认写 `spark.eventLog.dir`，可用 `spark.metrics.kafka.health.report.dir` 指定。

**批量对账**：

```bash
python3 scripts/health-report-scan.py /path/to/spark-logs/
# 输出每个 app 的 listenerStatus、failedJobs、eventsLost，汇总监控失败数
```

**对账等式**：`eventsEnqueued = eventsDispatched + eventsAbandonedOnShutdown`。`eventsLost` 是最重要的告警信号。
