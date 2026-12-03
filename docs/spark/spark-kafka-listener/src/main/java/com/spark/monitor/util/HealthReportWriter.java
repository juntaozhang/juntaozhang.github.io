package com.spark.monitor.util;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.OutputStream;
import java.util.Map;
import java.util.UUID;

/**
 * Sidecar 健康报告写入器（方案 A）。
 *
 * <p>把 listener 的最终健康报告写到与 Spark event log 相同的存储（{@code spark.eventLog.dir}
 * 或显式配置的目录），本地文件系统与 HDFS/对象存储均走 Hadoop FileSystem API。
 * 报告是独立的伴生文件，不修改 event log，对 Spark History Server 零影响。</p>
 *
 * <p>原子写：先写 {@code .tmp.<uuid>} 临时文件，再 rename 为最终文件，避免读到半写文件；
 * 任何失败只返回 null 并记日志，绝不抛异常影响 driver 关闭。</p>
 */
public final class HealthReportWriter {

    private static final Logger log = LoggerFactory.getLogger(HealthReportWriter.class);
    // 组件版本：与 pom.xml <version> 同步维护（sidecar 报告 listenerVersion 字段来源）
    public static final String LISTENER_VERSION = "1.0.1";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HealthReportWriter() {
    }

    /**
     * @param baseDir  目标目录（本地路径或 hdfs://、s3a:// 等 Hadoop FS 路径）
     * @param fileName 最终文件名，如 local-xxx.listener-health.json
     * @param report   报告内容（可 JSON 序列化的 Map）
     * @return 成功返回最终文件路径字符串；目录为空或写入失败返回 null
     */
    public static String writeReport(String baseDir, String fileName, Map<String, Object> report) {
        // 无外部 Hadoop 配置时退回裸 Configuration（本地 file:// 测试场景）
        return writeReport(baseDir, fileName, report, null);
    }

    /**
     * 支持传入 Spark 的 Hadoop 配置，使 hdfs:// HA/Kerberos、s3a endpoint/AKSK 等
     * spark.hadoop.* 下发项对 sidecar 写入同样生效。hadoopConf 为 null 时用裸配置。
     */
    public static String writeReport(String baseDir, String fileName, Map<String, Object> report,
                                     Configuration externalConf) {
        if (baseDir == null || baseDir.isEmpty()) {
            log.info("No health report dir configured (event log disabled?), skip sidecar report");
            return null;
        }
        // 清洗文件名：只保留安全字符，防止 appId 中出现路径分隔符导致写到子目录/多文件
        String safeName = sanitizeFileName(fileName);
        Path dir = new Path(baseDir);
        Path finalPath = new Path(dir, safeName);
        Path tmpPath = new Path(dir, safeName + ".tmp." + UUID.randomUUID());

        // 提到 try 外：写入与失败清理共用同一份配置——HA/Kerberos/s3a 下
        // 裸 new Configuration() 拿不到目标 FS，清理不到临时文件（.tmp 残留远端存储）
        Configuration hadoopConf = externalConf != null
                ? mergeConfiguration(externalConf) : new Configuration();
        try {
            FileSystem fs = dir.getFileSystem(hadoopConf);
            if (!fs.exists(dir)) {
                fs.mkdirs(dir);
            }

            byte[] body = MAPPER.writerWithDefaultPrettyPrinter()
                    .writeValueAsBytes(report);

            // 1) 写临时文件
            try (OutputStream out = fs.create(tmpPath, true)) {
                out.write(body);
            }

            // 2) 幂等覆盖：目标已存在（如 attempt 重试）先删，再原子 rename。
            // 本地/HDFS rename 原子，无中间空窗；S3 rename=copy+delete 有空窗，
            // 多 attempt 并发时可能互删（已知限制，S3 原子覆盖成本高不改代码）。
            if (fs.exists(finalPath)) {
                fs.delete(finalPath, false);
            }
            if (!fs.rename(tmpPath, finalPath)) {
                // 个别 FS rename 不支持跨目录/覆盖，兜底直接删临时文件并报错
                fs.delete(tmpPath, false);
                log.error("Rename temp health report to {} returned false", finalPath);
                return null;
            }

            log.info("SPARK_LISTENER_HEALTH action=report_written path={} bytes={}",
                    finalPath, body.length);
            return finalPath.toString();
        } catch (Exception e) {
            log.warn("SPARK_LISTENER_HEALTH action=report_failed dir={} err={}: {}",
                    baseDir, e.getClass().getSimpleName(), e.getMessage());
            // 失败时尽量清理临时文件（复用写入同款配置，保证拿得到目标 FS）
            try {
                FileSystem fs = dir.getFileSystem(hadoopConf);
                fs.delete(tmpPath, false);
            } catch (Exception ignore) {
                // 清理失败也不再抛出
            }
            return null;
        }
    }

    /**
     * 拷贝一份外部配置，避免污染调用方的 Configuration 单例
     */
    private static Configuration mergeConfiguration(Configuration external) {
        Configuration copy = new Configuration();
        for (Map.Entry<String, String> e : external) {
            copy.set(e.getKey(), e.getValue());
        }
        return copy;
    }

    /**
     * 测试可见：文件名清洗（生产内部调用同名私有语义）
     */
    public static String sanitizeFileNamePublic(String name) {
        return sanitizeFileName(name);
    }

    private static String sanitizeFileName(String name) {
        if (name == null || name.isEmpty()) {
            return "unknown.listener-health.json";
        }
        // 路径分隔符与空白等替换为下划线，只保留字母数字、点、横杠、下划线，
        // 防止 appId 中出现 / 等字符导致写到子目录或一个 app 产生多个文件
        String cleaned = name.replaceAll("[^A-Za-z0-9._-]", "_");
        return cleaned.isEmpty() ? "unknown.listener-health.json" : cleaned;
    }
}
