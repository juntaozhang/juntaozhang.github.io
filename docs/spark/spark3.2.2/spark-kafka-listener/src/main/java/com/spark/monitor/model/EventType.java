package com.spark.monitor.model;

/**
 * 监控事件类型，覆盖业界主流 Spark 监控（SparkListener 事件流 / Spark Event Log）的全生命周期：
 * 应用、Job、Stage、Task、Executor、资源与 Shuffle 指标。
 */
public enum EventType {

    // ---------- 应用级 ----------
    APP_START("app_start"),
    APP_END("app_end"),

    // ---------- Job 级 ----------
    JOB_START("job_start"),
    JOB_END("job_end"),

    // ---------- Stage 级 ----------
    STAGE_START("stage_start"),
    STAGE_END("stage_end"),
    /**
     * stage 运行中的周期性进度/长尾快照（仅在有活跃 stage 时发）
     */
    STAGE_PROGRESS("stage_progress"),

    // ---------- Task 级（按 stage 聚合，避免每条 task 一个事件打爆 Kafka）----------
    STAGE_TASK_METRICS("stage_task_metrics"),

    // ---------- Executor / 资源 ----------
    EXECUTOR_ADDED("executor_added"),
    EXECUTOR_REMOVED("executor_removed"),
    EXECUTOR_METRICS("executor_metrics"),
    // 集群健康: executor/节点被排除（黑名单）与恢复，直接影响可用资源与调度
    EXECUTOR_EXCLUDED("executor_excluded"),
    EXECUTOR_UNEXCLUDED("executor_unexcluded"),
    NODE_EXCLUDED("node_excluded"),
    NODE_UNEXCLUDED("node_unexcluded"),
    // 集群健康: BlockManager（存储/Shuffle 服务）注销
    BLOCK_MANAGER_ADDED("block_manager_added"),
    BLOCK_MANAGER_REMOVED("block_manager_removed"),
    // 缓存管理: RDD unpersist（缓存被驱逐/释放，影响后续作业重算）
    RDD_UNPERSIST("rdd_unpersist"),

    // ---------- Spark SQL（DataFrame/Dataset/SQL 作业，反射接入避免硬依赖 spark-sql）----------
    SQL_EXECUTION_START("sql_execution_start"),
    SQL_EXECUTION_END("sql_execution_end"),

    // ---------- 环境信息（属性、依赖）----------
    ENVIRONMENT("environment"),

    // ---------- 心跳保活，便于下游判断 driver 存活 ----------
    HEARTBEAT("heartbeat"),

    // ---------- Shuffle 故障告警（业务侧，FetchFailed 实时事件）----------
    SHUFFLE_FETCH_FAILURE("shuffle_fetch_failure"),

    // ---------- 监控组件自身异常（自监控）：发送失败/队列满/关闭超时丢弃等 ----------
    MONITOR_ERROR("monitor_error");

    private final String type;

    EventType(String type) {
        this.type = type;
    }

    public String getType() {
        return type;
    }
}
