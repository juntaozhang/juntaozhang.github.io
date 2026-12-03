package com.spark.monitor.util;

import org.junit.Test;
import static org.junit.Assert.*;

/** 回归：Shuffle 故障类名识别（基于原始 failureClass，不依赖被包装异常） */
public class MetricsExtractorTest {

    @Test
    public void testShuffleFailureClassDetection() {
        assertTrue(MetricsExtractor.isShuffleFailureClass("org.apache.spark.FetchFailed"));
        assertTrue(MetricsExtractor.isShuffleFailureClass(
                "org.apache.spark.shuffle.FetchFailedException"));
        assertTrue(MetricsExtractor.isShuffleFailureClass(
                "org.apache.spark.shuffle.MetadataFetchFailedException"));
    }

    @Test
    public void testNonShuffleFailuresNotMisclassified() {
        assertFalse(MetricsExtractor.isShuffleFailureClass("java.lang.ArithmeticException"));
        assertFalse(MetricsExtractor.isShuffleFailureClass("org.apache.spark.SparkException"));
        assertFalse(MetricsExtractor.isShuffleFailureClass(null));
        assertFalse(MetricsExtractor.isShuffleFailureClass(""));
    }

    /** 回归: 类名含 Shuffle 的业务异常不得误报 shuffle_fetch_failure */
    @Test
    public void testShuffleNamedBusinessExceptionNotMisclassified() {
        assertFalse(MetricsExtractor.isShuffleFailureClass("com.biz.CustomShuffleException"));
        assertFalse(MetricsExtractor.isShuffleFailureClass("com.biz.data.Shuffle"));
    }

    @Test
    public void testWrappedRuntimeExceptionNotShuffle() {
        // 包装后的 RuntimeException 类名已丢失原始信息，应判 false（根因回归）
        RuntimeException wrapped =
                new RuntimeException("org.apache.spark.FetchFailed: boom");
        assertFalse(MetricsExtractor.isShuffleFailure(wrapped));
    }

    @Test
    public void testSanitizeFileName() {
        assertEquals("a_b_c.json", HealthReportWriter.sanitizeFileNamePublic("a/b c.json"));
        assertEquals("unknown.listener-health.json",
                HealthReportWriter.sanitizeFileNamePublic(null));
        assertEquals("unknown.listener-health.json",
                HealthReportWriter.sanitizeFileNamePublic(""));
        // 正常文件名保持不变
        assertEquals("application_1_0001.listener-health.json",
                HealthReportWriter.sanitizeFileNamePublic(
                        "application_1_0001.listener-health.json"));
    }
}
