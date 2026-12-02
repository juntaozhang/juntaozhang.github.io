package com.spark.monitor.example;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;

import java.time.Duration;
import java.util.Collections;
import java.util.Properties;

/**
 * 下游消费示例：如何读取 spark-kafka-listener 上报的 JSON 监控事件。
 *
 * <p>编译运行：下游使用<b>官方 kafka-clients 依赖</b>（listener uber jar 中的 kafka 包
 * 已被 shade 重定位，不能直接用于编译）：</p>
 * <pre>
 * # Maven 引入: org.apache.kafka:kafka-clients:3.7.2
 * javac -cp kafka-clients-3.7.2.jar EventConsumerSample.java
 * java  -cp .:kafka-clients-3.7.2.jar:slf4j-api.jar:slf4j-log4j12.jar:log4j.jar \
 *       com.spark.monitor.example.EventConsumerSample localhost:29092 spark-metrics-events
 * </pre>
 * <p>注意：新消费组首次启动需要一次 rebalance（约数秒），之后才能收到消息。</p>
 *
 * <p>生产环境建议：Flink/Logstash/Kafka Connect 接入，写 ClickHouse/Elasticsearch/OpenSearch，
 * 再由 Grafana/Kibana 出看板，按 eventType 分流、按 appId 聚合。</p>
 */
public class EventConsumerSample {

    public static void main(String[] args) {
        String bootstrap = args.length > 0 ? args[0] : "localhost:29092";
        String topic = args.length > 1 ? args[1] : "spark-metrics-events";

        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "spark-monitor-consumer-sample");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "true");

        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(Collections.singletonList(topic));
            System.out.println("Consuming " + topic + " from " + bootstrap + " ...");
            while (true) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofSeconds(2));
                for (ConsumerRecord<String, String> r : records) {
                    // key = appId（同应用事件有序落同一分区），value = 事件 JSON
                    System.out.printf("[partition=%d offset=%d app=%s] %s%n",
                            r.partition(), r.offset(), r.key(), r.value());
                }
            }
        }
    }
}
