package com.fleetpilot.diagnosis;

import com.fleetpilot.domain.NodeSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DeepSeek 协议的纯函数测试。
 *
 * HTTP 没法在 CI 里跑，但「prompt 有没有带上 facts」「模型套了代码块怎么办」
 * 「模型给了白名单外动作怎么办」这些必须能测 —— 否则接模型就是把不可测的东西
 * 塞进唯一的诊断链路。
 */
class DeepSeekProtocolTest {

    private static final List<Fact> FACTS = List.of(
            Fact.of("F1", "APP_HEALTH", "DOWN", "snapshot"),
            Fact.of("F2", "PORT_LISTENING", false, "snapshot"),
            Fact.of("F3", "ERROR_COUNT_5M", 12, "snapshot"));

    @Test
    @DisplayName("合法 JSON 按枚举解析，token 用量透传")
    void parsesValidResponse() {
        String content = """
                {"rootCause":"APP_DOWN","confidence":0.92,"summary":"应用未存活","hypothesis":"应用进程未存活","supporting":["F1","F2"],"nextAction":"APP_RESTART","actionReason":"拉起进程"}
                """;

        DeepSeekProtocol.Parsed parsed = DeepSeekProtocol.parse(content, 120, 40);

        assertEquals(RootCause.APP_DOWN, parsed.rootCause());
        assertEquals(0.92, parsed.confidence(), 1e-9);
        assertEquals(List.of("F1", "F2"), parsed.supporting());
        assertEquals("APP_RESTART", parsed.action());
        assertEquals(120, parsed.tokensIn());
        assertEquals(40, parsed.tokensOut());
    }

    @Test
    @DisplayName("模型套 Markdown 代码块、前后加解释也能抓到 JSON")
    void extractsJsonFromMarkdownFence() {
        String content = """
                好的，结论如下：
                ```json
                {"rootCause":"NONE","confidence":0.6,"summary":"ok","supporting":[]}
                ```
                希望有帮助。
                """;

        DeepSeekProtocol.Parsed parsed = DeepSeekProtocol.parse(content, 10, 10);
        assertEquals(RootCause.NONE, parsed.rootCause());
    }

    @Test
    @DisplayName("未知 rootCause 降为 UNKNOWN，不抛异常")
    void unknownCauseFallsBackToUnknown() {
        DeepSeekProtocol.Parsed parsed = DeepSeekProtocol.parse(
                "{\"rootCause\":\"MAGIC_CAUSE\",\"confidence\":0.9}", 1, 1);
        assertEquals(RootCause.UNKNOWN, parsed.rootCause());
    }

    @Test
    @DisplayName("模型返回中文描述而不是枚举名时，按关键词映射回枚举")
    void mapsChineseDescriptionToEnum() {
        // 实测 deepseek-flash 会这么答：直接判 UNKNOWN 等于浪费一次诊断
        DeepSeekProtocol.Parsed appDown = DeepSeekProtocol.parse(
                "{\"rootCause\":\"应用进程崩溃或未启动，导致 8081 端口无监听\",\"confidence\":0.78}", 1, 1);
        assertEquals(RootCause.APP_DOWN, appDown.rootCause());

        DeepSeekProtocol.Parsed disk = DeepSeekProtocol.parse(
                "{\"rootCause\":\"磁盘空间不足\",\"confidence\":0.8}", 1, 1);
        assertEquals(RootCause.DISK_FULL, disk.rootCause());
    }

    @Test
    @DisplayName("supporting 里混入自然语言描述时只保留 fact 编号")
    void dropsNonFactSupporting() {
        DeepSeekProtocol.Parsed parsed = DeepSeekProtocol.parse(
                "{\"rootCause\":\"APP_DOWN\",\"supporting\":[\"应用状态 DOWN\",\"F1\",\"F2\"]}", 1, 1);
        assertEquals(List.of("F1", "F2"), parsed.supporting());
    }

    @Test
    @DisplayName("白名单外动作降为 null（需人工），不产出不可执行建议")
    void nonWhitelistedActionBecomesManual() {
        DeepSeekProtocol.Parsed parsed = DeepSeekProtocol.parse(
                "{\"rootCause\":\"HIGH_CPU\",\"nextAction\":\"rm -rf /\"}", 1, 1);
        assertNull(parsed.action(), "白名单外的动作必须被丢弃");

        DeepSeekProtocol.Parsed stop = DeepSeekProtocol.parse(
                "{\"rootCause\":\"APP_DOWN\",\"nextAction\":\"app_stop\"}", 1, 1);
        assertEquals("APP_STOP", stop.action(), "大小写不同也应被规范化");
    }

    @Test
    @DisplayName("confidence 越界被夹到 0~1")
    void clampsConfidence() {
        assertEquals(1.0, DeepSeekProtocol.parse(
                "{\"rootCause\":\"NONE\",\"confidence\":9}", 1, 1).confidence(), 1e-9);
        assertEquals(0.0, DeepSeekProtocol.parse(
                "{\"rootCause\":\"NONE\",\"confidence\":-3}", 1, 1).confidence(), 1e-9);
    }

    @Test
    @DisplayName("prompt 必含 facts、规则候选与节点，日志超预算被截断")
    void promptContainsFactsAndTruncatesLog() {
        CompressedLog log = new CompressedLog(List.of(), 500, 12, "E".repeat(5000));
        List<Hypothesis> rules = List.of(
                Hypothesis.of("H1", RootCause.APP_DOWN, "应用进程未存活", 0.9, List.of("F1", "F2")));

        String user = DeepSeekProtocol.userPrompt(bundle(), log, 300, rules);

        assertTrue(user.contains("节点: NODE_04"));
        assertTrue(user.contains("F1 APP_HEALTH=DOWN"));
        assertTrue(user.contains("F2 PORT_LISTENING=false"));
        // 规则候选必须喂给模型，否则它容易把"错误日志多"当根因
        assertTrue(user.contains("规则引擎候选"));
        assertTrue(user.contains("APP_DOWN 0.90"));
        assertTrue(user.contains("[truncated]"));
        assertTrue(user.length() < 1400, "日志必须按预算截断，实际长度 " + user.length());
    }

    @Test
    @DisplayName("响应完全没有 JSON 对象时抛异常，由上层降级")
    void rejectsNonJson() {
        assertThrows(IllegalArgumentException.class,
                () -> DeepSeekProtocol.parse("模型暂时不可用", 1, 1));
    }

    // ---------------------------------------------------------------- 构造输入

    private FactBundle bundle() {
        return new FactBundle("NODE_04", snapshot(), FACTS, List.of(), 0, false, null);
    }

    private NodeSnapshot snapshot() {
        return new NodeSnapshot("NODE_04", "2026-12-10T13:00:00+08:00", true, 20, null,
                new NodeSnapshot.OsInfo(1000),
                new NodeSnapshot.CpuInfo(20.0, 0.5, 2),
                new NodeSnapshot.MemInfo(1755, 900, 855),
                List.of(new NodeSnapshot.DiskInfo("/", 39.3, 8.0, 19.8)),
                List.of(),
                List.of(new NodeSnapshot.PortInfo(22, "tcp", "LISTEN", null)),
                new NodeSnapshot.AppInfo("DEAD", "DOWN", 0, 0, 0, "1.0.0"),
                List.of(),
                new NodeSnapshot.LogStats(12, 0, 12));
    }
}
