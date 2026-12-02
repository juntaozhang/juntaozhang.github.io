#!/usr/bin/env bash
# Kafka 常用运维命令封装（容器内执行官方脚本）
# 用法: ./scripts/kafka-cli.sh <topic-list|topic-create|topic-info|consume|produce|broker-metrics>
set -euo pipefail

C=spark-monitor-kafka
TOPIC="${SPARK_EVENTS_TOPIC:-spark-metrics-events}"
HOST_BOOTSTRAP="${BOOTSTRAP:-localhost:29092}"

case "${1:-}" in
  topic-list)
    docker exec "$C" /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list
    ;;
  topic-create)
    # 6 分区、单副本、保留 72h
    docker exec "$C" /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 \
      --create --if-not-exists --topic "$TOPIC" --partitions 6 --replication-factor 1 \
      --config retention.ms=259200000
    ;;
  topic-info)
    docker exec "$C" /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 \
      --describe --topic "$TOPIC"
    ;;
  consume)
    # 从最新位置实时消费监控事件
    docker exec "$C" /opt/kafka/bin/kafka-console-consumer.sh \
      --bootstrap-server localhost:9092 --topic "$TOPIC" \
      --property print.timestamp=true --property print.key=true "${@:2}"
    ;;
  produce)
    docker exec -it "$C" /opt/kafka/bin/kafka-console-producer.sh \
      --bootstrap-server localhost:9092 --topic "$TOPIC"
    ;;
  broker-metrics)
    # 通过 JMX 风格的 kafka.tools 验证 broker 存活
    docker exec "$C" /opt/kafka/bin/kafka-broker-api-versions.sh --bootstrap-server localhost:9092 | head -5
    ;;
  logs)
    docker logs -f --tail=200 "$C"
    ;;
  *)
    echo "用法: $0 {topic-list|topic-create|topic-info|consume|produce|broker-metrics|logs|}"
    echo "环境变量: TOPIC(当前=$TOPIC) BOOTSTRAP(当前=$HOST_BOOTSTRAP)"
    exit 1
    ;;
esac
