#!/usr/bin/env bash
# ============================================================
# 端到端演示: 用 spark-shell 跑带 Shuffle/Spill 的示例作业,
# 验证 KafkaSparkListener 把全生命周期事件写入 Kafka。
#
# 前置:
#   1. docker compose -f ~/spark-monitor/docker-compose-kafka.yml up -d kafka
#   2. mvn -q -DskipTests package  (产出 target/spark-kafka-listener-1.0.0.jar)
# ============================================================
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SPARK_HOME="${SPARK_HOME:-$HOME/tools/spark-3.2.2-bin-hadoop3.2}"
LISTENER_JAR="$(ls "$ROOT/spark-kafka-listener/target/spark-kafka-listener-"*.jar | grep -v original | head -1)"
BOOTSTRAP="${BOOTSTRAP:-localhost:29092}"
TOPIC="${TOPIC:-spark-metrics-events}"

echo ">> SPARK_HOME   = $SPARK_HOME"
echo ">> LISTENER_JAR = $LISTENER_JAR"
echo ">> KAFKA        = $BOOTSTRAP topic=$TOPIC"

# 另开一个终端可实时观察事件:
#   docker exec -it spark-monitor-kafka /opt/kafka/bin/kafka-console-consumer.sh \
#     --bootstrap-server localhost:9092 --topic spark-metrics-events --from-beginning
exec "$SPARK_HOME/bin/spark-shell" \
  --master "local[4]" \
  --name "spark-kafka-listener-demo" \
  --jars "$LISTENER_JAR" \
  --conf spark.extraListeners=com.spark.monitor.listener.KafkaSparkListener \
  --conf "spark.metrics.kafka.bootstrap.servers=$BOOTSTRAP" \
  --conf "spark.metrics.kafka.topic=$TOPIC" \
  --conf spark.metrics.kafka.heartbeat.interval.sec=10 \
  --conf spark.metrics.kafka.task.sample.rate=1.0 \
  --conf spark.sql.shuffle.partitions=8 \
  -i "$ROOT/examples/monitor-demo.scala"
