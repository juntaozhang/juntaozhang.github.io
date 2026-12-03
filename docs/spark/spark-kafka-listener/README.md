# spark-kafka-listener

Spark Listener → Kafka：监控 Spark 作业的 Job/Stage/Task/Shuffle/资源指标，零侵入。

|                |                                            |
|----------------|--------------------------------------------|
| **Spark 版本** | 2.2.2（Scala 2.11）/ 3.2.2（Scala 2.12），JDK 8 |
| **Kafka**      | kafka-clients 3.7.2（已 relocate，无冲突） |
| **构建**       | JDK 8+ / Maven 3.6+，按 profile 选版本      |

一份代码同时支持 Spark 2.2.x 与 3.x：共享逻辑在 `src/main/java`，
版本差异（事件回调签名、个别指标访问器）收敛在 `src/main/java-spark2|java-spark3`
的 `KafkaSparkListener` 适配子类中，对外事件 schema 两版本完全一致。

## 构建

```bash
cd spark-kafka-listener
mvn -Pspark2 clean package   # Spark 2.2.2 / Scala 2.11
mvn -Pspark3 clean package   # Spark 3.2.2 / Scala 2.12（默认 profile）

# 产物: target/spark-kafka-listener-1.0.1-spark2.jar / ...-spark3.jar
```

## 使用

**方式一：spark-submit 参数（快速验证）**

```bash
spark-submit \
  --jars /path/to/spark-kafka-listener-1.0.1-<spark2|spark3>.jar \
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
spark.jars                                      /opt/spark/jars/spark-kafka-listener-1.0.1-<spark2|spark3>.jar
# Kafka 连接
spark.metrics.kafka.bootstrap.servers           broker1:9092,broker2:9092
spark.metrics.kafka.topic                       spark-metrics
# stage 运行中进度/分布快照（0=关闭）
spark.metrics.kafka.stage.progress.interval.sec 5
# 分位数集合（对齐 Spark UI TaskMetricDistributions）
spark.metrics.kafka.task.duration.quantiles     0.0,0.5,0.75,0.90,0.95,1.0
# 心跳周期
spark.metrics.kafka.heartbeat.interval.sec      30
# sidecar 健康报告目录（回退 spark.eventLog.dir）
spark.metrics.kafka.health.report.dir           hdfs:///spark-logs/listener-health
```

之后所有 spark-submit 作业自动被监控，无需额外参数。

**方式三：spark.conf 集群级配置**

Spark on YARN/K8s 可在 `spark-defaults.conf` 或集群管理界面配置后，所有作业全局生效。jar
放共享存储（HDFS）路径更可靠：

```properties
spark.jars hdfs:///spark/jars/spark-kafka-listener-1.0.1-<spark2|spark3>.jar
```

## 事件信封

每条事件只保留身份字段 + payload，**静态上下文不逐条重复**：

```json
{ "eventType": "stage_end", "timestamp": 1700000000000,
  "appId": "application_xxx", "appAttemptId": "", "payload": { ... } }
```

应用级静态上下文（`appName` / `sparkUser` / `master` / `deployMode` / `driverHost` /
`sparkVersion`）只在 `app_start` 事件与 sidecar 健康报告中各出现一次，下游需要时按
`appId` 关联取用（消息 key = appId，同应用事件有序落同一分区，关联成本低）。

## 事件一览

| 事件                                  | 时机          | 内容                                                           |
|---------------------------------------|---------------|----------------------------------------------------------------|
| `app_start` / `app_end`               | 应用起止      | appName、用户、master、运行时长                                |
| `job_start` / `job_end`               | Job 起止      | stage 列表、成败、异常类名与消息                               |
| `stage_start` / `stage_end`           | Stage 起止    | stage 元信息 + Spark 原生聚合（shuffle/spill/内存/GC）         |
| `stage_task_metrics`                  | Stage 结束    | stage 指标全集（与 `stage_progress` 共用 schema：分位分布、min/max/avg、进度、倾斜定位）；StageCompleted 事件丢失的僵尸 stage 由陈旧淘汰纯清理、不补发（driver 日志 `stale_accumulator_evicted` 留痕） |
| `stage_progress`                      | 周期上报      | stage 指标全集（与 `stage_task_metrics` 共用 schema）；已结束 stage 的残留条目超时自动淘汰，不发僵尸快照 |
| `executor_added` / `executor_removed` | Executor 增减 | host、核数、内存；`executor_added` 需 `send.static.info=true`  |
| `executor_metrics`                    | 心跳周期      | executor 级指标增量（`executor.metrics.sample.rate` 采样，两版本来源见"版本适配说明"） |
| `block_manager_added` / `block_manager_removed` | BlockManager 增减 | 存储内存（on-heap/off-heap）、host；`block_manager_added` 需 `send.static.info=true` |
| `environment`                         | 环境更新      | 脱敏后的 Spark 属性；需 `send.static.info=true` **且** `environment.enabled=true`（嵌套生效） |
| `executor_excluded` / `executor_unexcluded` / `node_excluded` / `node_unexcluded` | 资源排除/恢复 | 对外事件名两版本一致（2.2 回调为 Blacklist 系）    |
| `rdd_unpersist`                       | RDD 缓存移除  | rddId（缓存驱逐信号）                                          |
| `sql_execution_start` / `sql_execution_end` | SQL 执行起止 | executionId、运行时长（spark-sql 在 classpath 时接入）     |
| `shuffle_fetch_failure`               | FetchFailed   | 实时告警事件                                                   |
| `heartbeat`                           | 周期          | listener 健康快照（sentOk/failed/dropped 等）                  |
| `monitor_error`                       | 故障          | listener 自身异常（限频）                                      |

消息 key = `appId`，同应用事件有序落入同一分区。

**事件开关**：`executor_added`、`block_manager_added`、`environment` 默认**关闭**，
需 `spark.metrics.kafka.send.static.info=true` 才发送；`environment` 还需
`environment.enabled=true`（受总开关**嵌套控制**：单独开启 `environment.enabled`
无效，初始化时打 WARN 提示）。其余事件默认发送。

**事件总闸（opt-in）**：`spark.metrics.kafka.event.<类型>.enabled` 默认 **false**——
任何事件都需按类型显式开启才发送（集群统一开启写 `spark.defaults.conf`）；
未开启是预期静默，不计丢失。健康记账与 sidecar 报告不受总闸影响，始终工作。

**脱敏边界**：`environment` 事件按**键名**匹配过滤 `password / passwd / pwd / secret /
token / credential / access.key / jaas / private.key / keystore` 词根（如 `sasl.jaas.config`
整体过滤）；非敏感键名的**值内**嵌入秘密（如 `extraJavaOptions` 里的 `-Dxxx.password=...`）
不在按键名过滤能覆盖的范围，开启前请自查属性清单。

## stage 指标示例（stage_progress / stage_task_metrics 共用 schema）

`summary` 与 `progressSnapshot` 已合并为**一个并集 metric**：两个上报时机
（周期 `stage_progress`、stage 结束/陈旧淘汰 `stage_task_metrics`）payload 完全同
schema，分布字段直接平铺（无嵌套包装），下游只认这一个 metric。

```json
{
  "stageId": 0,
  "numTasks": 4,
  "succeededTasks": 3,
  "finishedTasks": 3,
  "progressRatio": 0.75,
  "runningTasks": 1,
  "runningElapsedMs": [7473],
  "avgTaskDurationMs": 433.3,
  "maxTaskDurationMs": 700,
  "minTaskDurationMs": 327,
  "quantiles": [0.5, 0.75, 0.9, 0.95, 1.0],
  "duration": [327, 506, 7473, 7473, 7473],
  "durationCompleted": [327, 506, 600, 650, 700],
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
  "shuffleWriteRecords": [0, 0, 0, 0, 0]
}
```

`duration` 分布**包含运行中 task 的已运行时长**（长尾 task 未结束即可被感知；
stage 结束时在途已清空，自然收敛为 completed-only，`durationCompleted` 为纯 completed 口径，task 墙钟时长；勿与 stage_end 聚合事件的 `executorRunTimeMs`（executor 运行时间）混淆）。
分位档位统一由 `spark.metrics.kafka.task.duration.quantiles` 决定（默认
`0.5,0.75,0.9,0.95,1.0`），`quantiles` 数组与各分位数组按索引对齐。

## 配置

| 配置                                              | 默认值                    | 说明                     |
|---------------------------------------------------|---------------------------|--------------------------|
| `spark.metrics.kafka.bootstrap.servers`           | `localhost:29092`         | Kafka 地址               |
| `spark.metrics.kafka.topic`                       | `spark-metrics-events`    | 事件 topic               |
| `spark.metrics.kafka.stage.progress.interval.sec` | `0`（关闭）               | stage 进度快照周期       |
| `spark.metrics.kafka.task.duration.quantiles`     | `0.5,0.75,0.9,0.95,1.0`   | 分位数集合               |
| `spark.metrics.kafka.heartbeat.interval.sec`      | `30`                      | 心跳周期，`0` 关闭       |
| `spark.metrics.kafka.compression.type`            | `lz4`                     | Kafka 压缩               |
| `spark.metrics.kafka.shutdown.drain.timeout.sec`  | `15`                      | 关闭排空超时             |
| `spark.metrics.kafka.sidecar.write.timeout.sec`   | `10`                      | sidecar 写入超时         |
| `spark.metrics.kafka.health.report.dir`           | 回退 `spark.eventLog.dir` | sidecar 报告目录         |
| `spark.metrics.kafka.health.report.filename.prefix` | 空                      | sidecar 文件名前缀       |
| `spark.metrics.kafka.send.static.info`            | `false`                   | 静态信息总开关：`executor_added`、`block_manager_added`、`environment` 需开启才发送 |
| `spark.metrics.kafka.environment.enabled`         | `false`                   | `environment` 事件开关；**受总开关嵌套控制**，须叠加 `send.static.info=true` 才生效，单独开启无效（初始化时 WARN） |
| `spark.metrics.kafka.event.<事件类型>.enabled`    | `false`                   | 事件发送总闸（opt-in）：**默认全关**，按类型显式开启才发送（例：`event.stage_end.enabled=true`）；与专用开关**叠加**生效（static 系还需 `send.static.info`、`stage_progress`/`heartbeat` 还需周期>0），全部满足才发送 |
| `spark.metrics.kafka.queue.capacity`              | `10000`                   | 异步事件队列容量（非阻塞入队，满则丢最老并计 `eventsDropped`） |
| `spark.metrics.kafka.monitor.error.min.interval.sec` | `30`                   | `monitor_error` 上报限频间隔 |
| `spark.metrics.kafka.executor.metrics.sample.rate` | `1.0`                    | executor 心跳指标采样率（0~1） |
| `spark.metrics.kafka.init.max.retries`            | `3`                       | 初始化失败重试上限       |
| `spark.metrics.kafka.duration.reservoir.size`     | `1024`                    | task 耗时采样池容量（其余指标池 ≤256） |

**底层 producer 微调项**（未配置用默认值；任意 Kafka producer 配置可经
`spark.metrics.kafka.producer.<key>` 透传）：

| 配置                                | 默认值   | 说明                                             |
|-------------------------------------|----------|--------------------------------------------------|
| `spark.metrics.kafka.acks`          | `1`      | producer acks                                    |
| `spark.metrics.kafka.batch.size`    | `32768`  | producer 批量字节                                |
| `spark.metrics.kafka.linger.ms`     | `200`    | producer 聚合延迟；越界（> delivery−request）自动钳制回 `200` 并 WARN |
| `spark.metrics.kafka.buffer.memory` | `67108864` | producer 缓冲区字节                            |
| `spark.metrics.kafka.retries`       | `3`      | producer 重试次数                                |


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

**Kafka 心跳判活**：超过 `3 × heartbeat.interval.sec`（默认 90s）无心跳 → 失联。心跳需 `spark.metrics.kafka.event.heartbeat.enabled=true` 开启（事件总闸默认关）；未开启时以 sidecar 的 `listenerStatus` 判活。心跳 `listenerHealth` 包含 `eventsSentOk/eventsSendFailed/eventsLost/monitorErrorCount`。

**monitor_error 事件**：`init_failed`（没启动）、`kafka_send_failed`（Kafka 故障）、`queue_full`（队列满丢弃）、`shutdown_timeout`（关闭超时放弃）。需 `spark.metrics.kafka.event.monitor_error.enabled=true` 开启（含 `kafka_send_failed`，与其余路径同一总闸）；未开启时故障仍由 health 计数与 sidecar 的 `lastErrorType` 留痕。

**sidecar 报告位置**：`{appId}.listener-health.json`，默认写 `spark.eventLog.dir`，可用 `spark.metrics.kafka.health.report.dir` 指定。

**批量对账**：扫描目录下全部 sidecar 报告（`*.listener-health.json`），输出每个 app 的
`listenerStatus`、`failedJobs`、`eventsLost`，并汇总监控失败数：

```bash
find /path/to/spark-logs -name '*.listener-health.json' -print0 | xargs -0 python3 -c '
import json, sys
bad = 0
for p in sys.argv[1:]:
    r = json.load(open(p))
    status = r.get("listenerStatus")
    if status not in ("HEALTHY", "RECOVERED"):
        bad += 1
    print(r.get("appId"), status,
          "failedJobs=", r.get("failedJobs"),
          "eventsLost=", r.get("health", {}).get("eventsLost"))
print("monitoring failures:", bad)'
```

**对账等式**：无丢弃、无 error 事件放弃时 `eventsEnqueued = eventsDispatched + eventsAbandonedOnShutdown` 严格成立；queue_full 丢最老事件曾计 `eventsEnqueued`、后计 `eventsDropped`（去向不在等式右侧），需加回对账；error 事件被放弃时另计 `abandonedErrorEvents`。关闭窗口后到达的迟到事件计入 `eventsDroppedAfterClose`（正常关闭的必然截断，不视为数据丢失、不触发 DEGRADED）。`eventsLost` 是最重要的告警信号。

## 版本适配说明

对外事件 schema 两版本完全一致，仅以下底层来源随 Spark API 调整：

| 事件/字段 | Spark 2.2.x | Spark 3.x | 说明 |
|---|---|---|---|
| `executor_metrics` | 心跳携带的 task 指标增量：`taskId` + `stageId` + `stageAttemptId` + 与 task 指标同名字段 | `stageId` + `stageAttemptId` + executor 级峰值内存/GC 指标 | 2.2 无 `ExecutorMetrics`（2.3+ 引入），按 Spark UI 同款 `TaskMetrics.fromAccumulatorInfos` 还原；`executor.metrics.sample.rate` 采样两侧照常生效 |
| `executor_excluded` / `node_excluded` 等 | 由 `onExecutorBlacklisted` 等回调产生 | 由 `onExecutorExcluded` 等回调产生 | 2.2 回调名为 Blacklisted/Unblacklisted（3.0+ 改名），**对外事件类型名不变** |
| `stage_*.attemptNumber` | 取自 `StageInfo.attemptId()` | 取自 `StageInfo.attemptNumber()` | 访问器命名不同，输出字段名统一 |
| `shuffleReadRemoteBytesToDisk` / `resourceProfileId` | 无（自动缺席） | 有 | 3.x 专有指标，2.2 事件中省略该字段 |
| zstd 压缩 | uber jar 内置 zstd-jni | 用集群自带 zstd-jni | Spark 2.2.2 不带 zstd-jni（2.4+ 才引入），由 `-Pspark2` 构建自动打包 |

其余事件、字段与配置项两版本完全一致（含 `spark.metrics.kafka.send.static.info`
静态信息总开关等行为）。
