package com.fleetpilot.diagnosis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 日志压缩（瘦身）的验收测试。
 *
 * 关注两件事：
 *  1. 结构相同的日志必须归到同一模板（否则聚合没有意义）
 *  2. 结构不同的日志不能被误合并（否则会丢关键信息）
 */
class LogCompressorTest {

    @Test
    @DisplayName("同一模板的日志被合并，次数统计正确")
    void aggregatesSameTemplate() {
        List<String> lines = new ArrayList<>();
        for (int i = 1; i <= 100; i++) {
            lines.add("2026-12-10T10:00:" + String.format("%02d", i % 60) + "+08:00 ERROR " +
                    "java.sql.SQLException: ORA-01000 maximum open cursors exceeded, conn=" + i);
        }
        CompressedLog result = LogCompressor.compress(lines, 10);

        assertEquals(1, result.templates().size(), "100 条同构日志应只产生 1 个模板");
        assertEquals(100, result.templates().get(0).count());
        assertTrue(result.templates().get(0).samples().size() <= 3, "样本数应被限制");
        assertFalse(result.templates().get(0).pattern().contains("2026-12-10"),
                "时间戳应被占位符替换");
    }

    @Test
    @DisplayName("不同异常类型不能合并成一个模板")
    void keepsDistinctTemplates() {
        List<String> lines = List.of(
                "2026-12-10T10:00:00+08:00 ERROR java.net.SocketTimeoutException: Read timed out",
                "2026-12-10T10:00:01+08:00 ERROR java.sql.SQLException: ORA-01000 maximum open cursors",
                "2026-12-10T10:00:02+08:00 ERROR java.net.SocketTimeoutException: Read timed out",
                "2026-12-10T10:00:03+08:00 WARN Connection pool usage 88%"
        );
        CompressedLog result = LogCompressor.compress(lines, 10);
        assertEquals(3, result.templates().size(), "应有 3 个模板: " + result.text());
        assertEquals(2, result.templates().get(0).count(), "出现最多的模板应在首位");
    }

    @Test
    @DisplayName("2000 条日志压缩比必须足够高（M3 的成本前提）")
    void compressesStormLogs() {
        String[] patterns = {
                "java.sql.SQLException: ORA-01000 maximum open cursors exceeded",
                "java.net.SocketTimeoutException: Read timed out after %d ms",
                "Failed to acquire connection from pool, timeout %d ms",
                "Connection reset by peer",
                "GC pause %d ms, heap pressure rising",
                "Health probe failed, code %d"
        };
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            String body = patterns[i % patterns.length];
            lines.add("2026-12-10T10:00:" + String.format("%02d", i % 60) + "+08:00 ERROR "
                    + String.format(body, 100 + (i % 900)));
        }

        CompressedLog result = LogCompressor.compress(lines, 10);

        assertTrue(result.templates().size() <= 10);
        assertTrue(result.reductionRatio() >= 20,
                "压缩比应 ≥ 20:1，实际: " + result.summary());
        assertEquals(2000, result.originalLines(), "原始行数统计应准确");
        assertTrue(result.text().contains("日志共 2000 行"));
    }

    @Test
    @DisplayName("空输入不抛异常")
    void handlesEmptyInput() {
        CompressedLog result = LogCompressor.compress(List.of(), 10);
        assertEquals(0, result.originalLines());
        assertEquals(0, result.templates().size());
        assertEquals("", result.text());
    }
}
