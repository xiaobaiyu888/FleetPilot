package com.fleetpilot.diagnosis;

import com.fleetpilot.domain.NodeSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模型动作策略测试。
 *
 * 这是「AI 不能绕过执行边界」的关键一组：
 * 模型说重启就重启？不行。只有应用确实死了这类确定性故障才允许自动处置。
 */
class DeepSeekProviderTest {

    private final DeepSeekProvider provider = new DeepSeekProvider(null);

    @Test
    @DisplayName("日志风暴即使模型建议重启，也只能给「需人工」")
    void logStormNeverAutoActions() {
        List<NextAction> actions = provider.buildActions(bundle(),
                parsed(RootCause.LOG_STORM, "APP_RESTART"));

        assertEquals(1, actions.size());
        assertNull(actions.get(0).action(), "重启对连接池耗尽往往无效，必须转人工");
        assertTrue(actions.get(0).reason().contains("需人工确认"));
    }

    @Test
    @DisplayName("应用未存活允许 APP_RESTART，且仍需批准")
    void appDownAllowsRestart() {
        List<NextAction> actions = provider.buildActions(bundle(),
                parsed(RootCause.APP_DOWN, "APP_RESTART"));

        assertEquals("APP_RESTART", actions.get(0).action());
        assertTrue(actions.get(0).requiresApproval(), "任何动作都必须走 M2 批准闸门");
    }

    @Test
    @DisplayName("正常节点不产生动作")
    void noneHasNoAction() {
        assertTrue(provider.buildActions(bundle(), parsed(RootCause.NONE, null)).isEmpty());
    }

    @Test
    @DisplayName("VERSION_SET 需要目标版本，转人工")
    void versionSetGoesManual() {
        List<NextAction> actions = provider.buildActions(bundle(),
                parsed(RootCause.VERSION_DRIFT, "VERSION_SET"));

        assertNull(actions.get(0).action(), "诊断层不确定该升到哪个版本，不能替人决定");
    }

    // ---------------------------------------------------------------- 构造输入

    private DeepSeekProtocol.Parsed parsed(RootCause cause, String action) {
        return new DeepSeekProtocol.Parsed(cause, 0.8, "summary", "hypothesis",
                List.of("F1"), action, "reason", 100, 20);
    }

    private FactBundle bundle() {
        NodeSnapshot snapshot = new NodeSnapshot("NODE_04", "2026-12-10T13:00:00+08:00", true, 20, null,
                new NodeSnapshot.OsInfo(1000),
                new NodeSnapshot.CpuInfo(20.0, 0.5, 2),
                new NodeSnapshot.MemInfo(1755, 900, 855),
                List.of(new NodeSnapshot.DiskInfo("/", 39.3, 8.0, 19.8)),
                List.of(),
                List.of(new NodeSnapshot.PortInfo(22, "tcp", "LISTEN", null)),
                new NodeSnapshot.AppInfo("DEAD", "DOWN", 0, 0, 0, "1.0.0"),
                List.of(),
                new NodeSnapshot.LogStats(12, 0, 12));
        return new FactBundle("NODE_04", snapshot,
                List.of(Fact.of("F1", "APP_HEALTH", "DOWN", "snapshot")),
                List.of(), 0, false, null);
    }
}
