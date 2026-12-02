# Spark 全生命周期监控：KafkaSparkListener

基于 Spark `SparkListener` 机制实现的**零侵入、通用**监控组件，监听所有 Spark 作业的
Job / Stage / Task / Executor 全生命周期，采集**资源开销、Shuffle、GC、溢写与数据倾斜**等
业界主流监控指标，以 JSON 事件异步写入 Kafka，供下游（Flink / ClickHouse / ES / Grafana）
实时消费与告警。

- 开发与验证版本：**Spark 3.2.2（Scala 2.12 / JDK 8）**，API 使用兼容写法，Spark 3.x 通用
- Kafka：**3.7.2 KRaft 模式**（无需 ZooKeeper），Docker Compose 一键部署
- 设计原则：**监控故障永不影响业务作业**（异步队列隔离 + 全链路异常兜底 + 故障落盘）

---

## 1. 整体架构

```
                        Spark 应用 (driver)
 ┌──────────────────────────────────────────────────────────────┐
 │  DAGScheduler 事件总线                                        │
 │   └─ KafkaSparkListener (spark.extraListeners 注入, 零代码侵入) │
 │        ├─ 生命周期事件: app/job/stage/task/executor           │
 │        ├─ StageTaskAccumulator: p50/p95/p99、倾斜、locality   │
 │        └─ MetricsExtractor: shuffle/spill/GC/JVM 内存指标      │
 │                         │ 非阻塞 offer                        │
 │                  AsyncSinkDispatcher (有界队列 1w, 守护线程)    │
 │                         │                                     │
 │                  KafkaEventSink (lz4, 批量异步, 失败落盘)       │
 └─────────────────────────┼────────────────────────────────────┘
                           ▼
              Kafka 3.7.2 (KRaft, topic: spark-metrics-events)
              key = appId（同应用事件同分区、有序）
                           │
        ┌──────────────────┼─────────────────────┐
        ▼                  ▼                     ▼
  Flink 实时聚合     ClickHouse / ES        Kafka-UI 排障
  Grafana 看板       告警规则(失败/倾斜/GC)   http://localhost:8088
```

## 2. 目录结构

```
.
├── docker/
│   └── docker-compose-kafka.yml      # Kafka(KRaft) + 可选 Kafka-UI
├── scripts/
│   ├── install-docker-ubuntu.sh      # Docker Engine/Desktop 官方方式安装脚本
│   ├── kafka-cli.sh                  # topic/消费/生产/指标 运维封装
│   ├── run-demo.sh                   # spark-shell 一键演示
│   ├── spark-job-alerter.py          # 下游消费者：四责任域(CLUSTER/APP/INFRA/MONITOR)集群不稳定告警器
│   ├── anomaly_detection.py          # 三类异常pattern纯识别模块(零三方依赖，可单测/可挂任意事件源)
│   └── gen-sample-events.py          # 合成事件造数（无 Kafka 离线验证告警分类）
├── tests/                            # Python 侧 unittest（零三方依赖，python3 -m unittest discover -s tests）
│   └── test_anomaly_detection.py     # 三类异常识别：边界/反向/容错/模拟Kafka消费/阈值漂移守卫
├── spark-kafka-listener/             # 核心 Maven 工程（shade uber jar）
│   ├── pom.xml
│   └── src/main/java/com/spark/monitor/
│       ├── listener/  KafkaSparkListener / StageTaskAccumulator
│       ├── model/     EventType / SparkMetricEvent(事件信封)
│       ├── sink/      EventSink / KafkaEventSink / AsyncSinkDispatcher
│       └── util/      MonitorConf / MetricsExtractor
├── examples/
│   ├── monitor-demo.scala            # spark-shell 演示作业（倾斜/shuffle/spill）
│   ├── spark-defaults-monitor.conf   # 接入配置片段
│   ├── EventConsumerSample.java      # 下游 Kafka 消费示例
│   └── src/.../MonitorExampleJob.java# 端到端验证作业
└── docs/
    ├── EVENT_SCHEMA.md              # 21 类事件完整字段字典
    ├── METRICS_GAP_ANALYSIS.md      # 业界指标对标与集群健康分级
    ├── SELF_MONITORING.md           # 自监控、60s 强制关闭、Prometheus/Pushgateway
    ├── LISTENER_HEALTH_PERSISTENCE.md  # sidecar 报告、四态语义、HDFS 写入
    ├── DOWNSTREAM_INTEGRATION.md    # 下游 Kafka 消费/HDFS 处理接入指南
    └── JOB_ALERTING.md              # 集群不稳定告警：四责任域分类+规模门槛+评分+离线自测
```

## 3. 环境部署

### 3.1 Docker

本机已有 Docker Engine 29.x（snap 安装，daemon 正常、compose v2 可用）。
全新机器按官方文档安装 Engine（服务器推荐）或 Desktop（带 GUI）：

```bash
bash scripts/install-docker-ubuntu.sh
# Desktop: https://docs.docker.com/desktop/setup/install/linux/ubuntu/  （需 KVM）
```

>  snap 版 docker 有 confinement：`$HOME` 之外（如 `/usr/local/src`，且 `~/src` 是指向它的
>  软链）无法被 docker 访问。compose 文件需放在真实 home 目录下，例如 `~/spark-monitor/`。

### 3.2 Kafka（KRaft 单节点 + Kafka-UI）

```bash
# snap docker 环境建议复制到真实 home 目录再启动
mkdir -p ~/spark-monitor && cp docker/docker-compose-kafka.yml ~/spark-monitor/
cd ~/spark-monitor
docker compose -f docker-compose-kafka.yml up -d kafka            # 仅 Kafka
docker compose -f docker-compose-kafka.yml --profile ui up -d     # 含 Kafka-UI
```

| 服务 | 地址 | 说明 |
| --- | --- | --- |
| Kafka（宿主机访问） | `localhost:29092` | Spark Listener 连这个 |
| Kafka（容器网络） | `kafka:9092` | 容器内消费用 |
| Kafka-UI | http://localhost:8088 | 集群/Topic/消息浏览 |

常用运维：

```bash
bash scripts/kafka-cli.sh topic-create     # 建 spark-metrics-events（6 分区）
bash scripts/kafka-cli.sh topic-list
bash scripts/kafka-cli.sh consume          # 实时看监控事件
```

## 4. 构建 Listener

```bash
cd spark-kafka-listener
mvn clean package -DskipTests
# 产物: target/spark-kafka-listener-1.0.0.jar （约 18MB，kafka-clients 已 relocate，
# Spark/jackson/slf4j 为 provided，不会与业务依赖冲突）
```

## 5. 接入方式（三选一，业务代码零改动）

**方式一：spark-submit / spark-shell 参数（推荐先验证）**

```bash
spark-submit \
  --jars /path/to/spark-kafka-listener-1.0.0.jar \
  --conf spark.extraListeners=com.spark.monitor.listener.KafkaSparkListener \
  --conf spark.metrics.kafka.bootstrap.servers=localhost:29092 \
  --class com.example.YourJob your-job.jar
```

**方式二：properties 文件**（见 [examples/spark-defaults-monitor.conf](examples/spark-defaults-monitor.conf)）

```bash
spark-submit --properties-file examples/spark-defaults-monitor.conf --class ... app.jar
```

**方式三：集群全局生效**——把配置追加到 `$SPARK_HOME/conf/spark-defaults.conf`，
jar 放到所有节点同路径或上传 HDFS（`spark.yarn.jars` / 共享存储），所有作业自动被监控。

> YARN cluster / K8s 模式：`bootstrap.servers` 填各 executor/driver 都可达的 Kafka 地址；
> listener 运行在 **driver 端**，事件由 executor 心跳汇总到 driver 后统一上报。

## 6. 配置项

| 配置（前缀 `spark.metrics.kafka.`） | 默认值 | 说明 |
| --- | --- | --- |
| `bootstrap.servers` | `localhost:29092` | Kafka 地址，必填 |
| `topic` | `spark-metrics-events` | 事件 topic |
| `queue.capacity` | `10000` | 异步队列容量，满了丢最老监控事件，不阻塞业务 |
| `shutdown.drain.timeout.sec` | `60` | 应用结束后排空超时，超时放弃剩余事件并补发 monitor_error |
| `monitor.error.min.interval.sec` | `30` | 同类 monitor_error 限频间隔，防告警风暴 |
| `pushgateway.url` | 空 | 配置后自监控 gauge 周期推送 Pushgateway（批作业 Prometheus 接入） |
| `pushgateway.job` / `pushgateway.delete.on.exit` | `spark-listener` / `false` | 推送分组名 / 退出时是否删除分组 |
| `health.report.dir` | 空（回退 `spark.eventLog.dir`） | sidecar 健康报告目录，本地/HDFS/对象存储，原子写 |
| `health.report.filename.prefix` | 空 | sidecar 文件名前缀，默认 `{appId}.listener-health.json` |
| `acks` | `1` | 可靠性要求高可设 `all` |
| `compression.type` | `lz4` | 压缩算法 |
| `batch.size` / `linger.ms` | `32768` / `200` | 批量发送调优 |
| `buffer.memory` | `67108864` | producer 缓冲 64MB |
| `retries` | `3` | 发送重试 |
| `task.sample.rate` | `1.0` | 单 task 明细采样率，stage 聚合指标始终全量 |
| `heartbeat.interval.sec` | `30` | 心跳间隔，`<=0` 关闭 |
| `environment.enabled` | `true` | 是否上报环境信息（password/secret/token 自动脱敏） |
| `（已移除）` | 空 | Kafka 故障时事件按小时落盘的目录（jsonl，可回放） |
| `producer.*` | - | 透传任意 Kafka 原生参数，如 SASL/SSL |

SASL 鉴权示例：

```bash
--conf spark.metrics.kafka.producer.security.protocol=SASL_SSL \
--conf spark.metrics.kafka.producer.sasl.mechanism=SCRAM-SHA-256 \
--conf spark.metrics.kafka.producer.sasl.jaas.config='org.apache.kafka.common.security.scram.ScramLoginModule required username="u" password="p";'
```

## 7. 事件模型（18 类）

> 指标是否覆盖业界主流、哪些影响集群健康、Listener 的能力边界与补齐方案，
> 见专题分析 [docs/METRICS_GAP_ANALYSIS.md](docs/METRICS_GAP_ANALYSIS.md)。
> Listener 自身如何被监控、60s 强制关闭如何保证不挂作业，
> 见 [docs/SELF_MONITORING.md](docs/SELF_MONITORING.md)。
> 作业结束后如何从持久化存储确认 listener 真实结局（sidecar 报告 + 固定前缀日志），
> 见 [docs/LISTENER_HEALTH_PERSISTENCE.md](docs/LISTENER_HEALTH_PERSISTENCE.md)。
> **下游 Kafka 消费方/HDFS 报告处理方怎么接、盯哪些指标发现影响集群的 app**，
> 见 [docs/DOWNSTREAM_INTEGRATION.md](docs/DOWNSTREAM_INTEGRATION.md)。

统一信封：`eventType / timestamp / appId / appAttemptId / appName / sparkUser /
master / deployMode / driverHost / payload{...}`，消息 key 为 `appId`。

| eventType | 时机 | payload 核心内容 |
| --- | --- | --- |
| `app_start` / `app_end` | 应用起止 | 用户、master、运行时长、job/stage/task 总数 |
| `job_start` / `job_end` | Job 起止 | stage 列表、成功/失败、异常类与堆栈 |
| `stage_start` / `stage_end` | Stage 起止 | RDD/父 stage、**Spark 聚合的全量 task 指标** |
| `stage_task_metrics` | Stage 结束 | 成功失败、p50/p95/p99、倾斜分区、locality、失败原因、task 采样 |
| `executor_added` / `executor_removed` | Executor 增减 | host、核数、内存、log url |
| `executor_metrics` | 心跳（每 stage 峰值） | JVM 堆/非堆、执行/存储内存、GC 次数与耗时、进程 RSS |
| `environment` | 环境就绪 | 脱敏后的 Spark/Hadoop 属性 |
| `heartbeat` | 周期 | 存活、累计 job/stage/task、活跃 stage 数 |
| `executor_excluded` / `executor_unexcluded` | Executor 被拉黑/恢复 | executorId、taskFailures（集群可用资源收缩信号） |
| `node_excluded` / `node_unexcluded` | 整节点被拉黑/恢复 | hostId、executorFailures（节点级故障） |
| `block_manager_removed` | BlockManager 注销 | 主机/executor，缓存与 Shuffle 服务丢失信号 |
| `rdd_unpersist` | RDD 缓存被驱逐 | rddId（后续作业重算风险） |
| `sql_execution_start` / `sql_execution_end` | Spark SQL 执行起止 | executionId、description、物理计划、durationMs |
| `monitor_error` | 监控组件自身故障（限频） | errorType(init/kafka_send/queue_full/shutdown_timeout)、message、health 快照 |

> 每个 `heartbeat` 与 `app_end` 都带 `listenerHealth` 自监控快照（成功/失败/丢弃/放弃计数、
> 距上次成功发送毫秒数、最近错误）；同名指标也通过 Spark MetricsSystem 暴露到
> Prometheus（`/metrics/prometheus/`）与 JMX。应用结束时按
> `spark.metrics.kafka.shutdown.drain.timeout.sec`（默认 60s）限时排空，超时放弃剩余事件
> 并补发 `shutdown_timeout` 告警，**绝不拖慢或挂住 driver 关闭**。

重点指标（`stage_end` / `stage_task_metrics`）：

- **Shuffle**：read total/local/remote 字节、remote 落盘、fetch 等待、block 数、records；
  write 字节/记录/耗时
- **资源**：`peakExecutionMemory`、内存/磁盘溢写（spill）、JVM GC 时间、CPU 时间、结果大小
- **倾斜与长尾**：各指标最大 task 的分区号、耗时分位数、locality 退化分布
- **失败**：task 失败原因分布、FetchFailed 单独事件、JobFailed 异常全堆栈

完整字段字典见 [docs/EVENT_SCHEMA.md](docs/EVENT_SCHEMA.md)。

## 8. 实测验证记录（本机 Spark 3.2.2 local 模式）

| 场景 | 结果 |
| --- | --- |
| 正常作业（4 Job / 9 Stage / 53 Task，含 shuffle、倾斜、sort spill） | 56 事件全部入 Kafka，JSON 100% 合法，0 发送失败 |
| 失败作业（除零触发 JobFailed） | 捕获 `job_end.failed=true` + 异常堆栈、task 失败原因分布，应用本身正常退出 |
| Kafka 宕机（bootstrap 指向不可用端口） | 业务作业不受影响；事件异步入 （已移除）（10/10 落盘），恢复后可回放 |
| 资源指标 | JVM 堆 449MB、非堆 93MB、minor/major GC 次数与耗时均正确 |
| Shuffle/倾斜 | 7/9 stage 有 shuffle 流量；正确定位最大 shuffle 分区与 p95/p99 长尾 |

一键复现：

```bash
bash scripts/run-demo.sh                      # spark-shell 交互式演示
# 或端到端作业（先 mvn package，示例 jar 在 examples/target）
```

## 9. 下游生态对接建议

1. **实时看板**：Flink 消费 topic → 按 appId/stageId 聚合 → ClickHouse → Grafana
   （失败率、shuffle 排行、GC 耗时、p95 长尾、倾斜 TopN）
2. **告警规则**：`job_end.failed=true`、`failureReasonDistribution` 非空、
   `majorGcTimeMs` 突增、max/avg task 耗时比 > 10（倾斜）、heartbeat 中断
3. **轻量方案**：Kafka Connect → Elasticsearch/OpenSearch → Kibana；
   排障直接用 Kafka-UI（http://localhost:8088）
4. 消费示例见 [examples/EventConsumerSample.java](examples/EventConsumerSample.java)
5. **开箱即用的告警消费者**：[`scripts/spark-job-alerter.py`](scripts/spark-job-alerter.py)
   实时消费事件，按 **CLUSTER / APP / INFRA / MONITOR 四个责任域**分类告警，只把
   **会引起集群不稳定的作业行为**（容量大面积收缩、共享 IO 打满、重算风暴）计入集群评分；
   单点机器故障归 INFRA（机器告警通道主责）、监控自身故障归 MONITOR，均不打扰集群值班。
   app 结束输出**集群不稳定评分排行**，自动挑出真正的集群杀手；分类口径、规则与离线自测见
   [docs/JOB_ALERTING.md](docs/JOB_ALERTING.md)。
   无 Kafka 时用 `gen-sample-events.py | spark-job-alerter.py --stdin` 即可演示。
6. **三类异常 pattern 纯识别 + 单元测试**：[`scripts/anomaly_detection.py`](scripts/anomaly_detection.py)
   把「容量收缩型 / 共享 IO 压力型 / 单机影响型」的识别抽成零三方依赖的纯函数，
   [`tests/`](tests/) 用标准库 `unittest` + 内存假 Kafka 事件源做边界/反向/容错/漂移守卫测试，
   运行 `python3 -m unittest discover -s tests -v`（无需真实 Kafka、无需 pytest）。

## 10. 设计要点与边界

- **零侵入**：仅通过 `spark.extraListeners` 注册，不修改业务 jar；listener 在 driver 内运行
- **不影响业务**：事件线程只做非阻塞入队；独立守护线程发 Kafka；所有回调 try/catch 兜底；
  Kafka 故障自动落盘；初始化失败自动禁用监控并打 error 日志；**关闭严格限时（默认 60s），
  超时放弃剩余事件并补发 monitor_error，driver 退出永不被监控挂住**
- **自监控（self-observability）**：9 个自监控指标注册进 Spark MetricsSystem（Prometheus/JMX），
  心跳带 listenerHealth 快照，故障发限频 monitor_error，三通道独立、任一通道故障不致全盲
- **依赖隔离**：kafka-clients 被 shade 到 `com.spark.monitor.shaded.kafka`，
  与作业自带 kafka 版本零冲突；jackson/slf4j/spark 全部 provided
- **开销控制**：task 开始不发事件、结束按 stage 聚合；明细支持采样；producer lz4 + 批量
- 已知边界：`executor_metrics` 为 driver 收到的心跳峰值（Spark 原生机制），
  local 模式进程树 RSS 指标为 0 属正常；YARN/K8s 上指标完整
