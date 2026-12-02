package com.spark.monitor.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.io.Serializable;
import java.util.HashMap;
import java.util.Map;

/**
 * 统一监控事件信封（envelope）。
 *
 * <p>所有 Spark 监听事件都归一为该结构后写入 Kafka，下游（Flink/Logstash/自研服务）
 * 可按 {@link #eventType} 分流，按 {@link #appId} + {@link #appAttemptId} 关联同一应用。</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SparkMetricEvent implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 事件类型，见 {@link EventType}
     */
    private String eventType;

    /**
     * 事件产生时间（driver 本地毫秒时间戳）
     */
    private long timestamp;

    /**
     * Spark 应用 id（如 application_1700000000000_0001；local 模式为 local-xxxxxxxx）
     */
    private String appId;

    /**
     * 应用尝试 id（yarn-cluster 重试时区分，默认空串）
     */
    private String appAttemptId;

    private String appName;
    private String sparkUser;
    private String master;
    private String deployMode;

    /**
     * driver 主机名，便于多节点排障
     */
    private String driverHost;
    /**
     * Spark 运行时版本（如 3.2.2），从 package$.MODULE$.SPARK_VERSION 获取
     */
    private String sparkVersion;

    /**
     * 事件主体明细：Job/Stage/Task/Executor 各自的字段与指标
     */
    private Map<String, Object> payload = new HashMap<>();

    public SparkMetricEvent() {
    }

    public SparkMetricEvent(EventType type) {
        this.eventType = type.getType();
        this.timestamp = System.currentTimeMillis();
    }

    public SparkMetricEvent addField(String key, Object value) {
        if (value != null) {
            this.payload.put(key, value);
        }
        return this;
    }

    public SparkMetricEvent addFields(Map<String, Object> fields) {
        if (fields != null) {
            fields.forEach((k, v) -> {
                if (v != null) {
                    this.payload.put(k, v);
                }
            });
        }
        return this;
    }

    // ---------------- getters / setters ----------------

    public String getEventType() {
        return eventType;
    }

    public void setEventType(String eventType) {
        this.eventType = eventType;
    }

    public long getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(long timestamp) {
        this.timestamp = timestamp;
    }

    public String getAppId() {
        return appId;
    }

    public void setAppId(String appId) {
        this.appId = appId;
    }

    public String getAppAttemptId() {
        return appAttemptId;
    }

    public void setAppAttemptId(String appAttemptId) {
        this.appAttemptId = appAttemptId;
    }

    public String getAppName() {
        return appName;
    }

    public void setAppName(String appName) {
        this.appName = appName;
    }

    public String getSparkUser() {
        return sparkUser;
    }

    public void setSparkUser(String sparkUser) {
        this.sparkUser = sparkUser;
    }

    public String getMaster() {
        return master;
    }

    public void setMaster(String master) {
        this.master = master;
    }

    public String getDeployMode() {
        return deployMode;
    }

    public void setDeployMode(String deployMode) {
        this.deployMode = deployMode;
    }

    public String getDriverHost() {
        return driverHost;
    }

    public void setDriverHost(String driverHost) {
        this.driverHost = driverHost;
    }

    public void setSparkVersion(String sparkVersion) {
        this.sparkVersion = sparkVersion;
    }

    public String getSparkVersion() {
        return sparkVersion;
    }

    public Map<String, Object> getPayload() {
        return payload;
    }

    public void setPayload(Map<String, Object> payload) {
        this.payload = payload;
    }
}
