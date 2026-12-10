package com.fleetpilot.diagnosis;

import com.fleetpilot.domain.NodeSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 规则引擎测试。
 *
 * 这组测试的价值不是"验证代码能跑"，而是**固定住诊断的常识**：
 * 给定这组指标，必须判出这个根因。以后调阈值时如果误伤，这里会立刻红。
 *
 * 构造的是 FactBundle 而不是走 HTTP —— 规则是纯函数，不需要容器。
 */
class RuleEngineTest {

    private static final List<Fact> FACTS = List.of(
            Fact.of("F1", "APP_HEALTH", "UP", "snapshot"),
            Fact.of("F2", "PORT_LISTENING", "true", "snapshot"),
            Fact.of("F3", "CPU_PCT", "30.0", "snapshot"),
            Fact.of("F4", "RESP_MS", "50", "snapshot"),
            Fact.of("F5", "ERROR_COUNT_5M", "0", "snapshot"),
            Fact.of("F6", "DISK_USED_PCT", "20.0", "snapshot")
    );

    @Test
    @DisplayName("端口不监听 + 健康 DOWN → 判 APP_DOWN")
    void detectsAppDown() {
        NodeSnapshot snapshot = snapshot("DOWN", 200, 30.0, 10, 20.0, false);
        FactBundle bundle = new FactBundle("NODE_04", snapshot, FACTS, List.of(), 0, false, null);

        List<Hypothesis> result = RuleEngine.evaluate(bundle);

        assertEquals(RootCause.APP_DOWN, result.get(0).rootCause());
        assertTrue(result.get(0).confidence() >= 0.9);
        assertFalse(result.get(0).supporting().isEmpty(), "结论必须带证据编号");
    }

    @Test
    @DisplayName("错误数激增 → 判 LOG_STORM")
    void detectsLogStorm() {
        NodeSnapshot snapshot = snapshot("UP", 200, 40.0, 2400, 20.0, true, 2000);
        FactBundle bundle = new FactBundle("NODE_05", snapshot, FACTS, List.of(), 0, false, null);

        List<Hypothesis> result = RuleEngine.evaluate(bundle);

        assertEquals(RootCause.LOG_STORM, result.get(0).rootCause());
    }

    @Test
    @DisplayName("SSH 通道只见尾部 100 行时，用错误占比也能判出日志风暴")
    void detectsLogStormFromTailSample() {
        // 真实情况：容器节点通过 SSH 只能拿到尾部 100 行，
        // errorCount5m 最大就是 100，绝对阈值 500 永远打不到。
        NodeSnapshot snapshot = snapshot("UP", 200, 40.0, 100, 20.0, true);
        FactBundle bundle = new FactBundle("NODE_05", snapshot, FACTS, List.of(), 0, false, null);

        List<Hypothesis> result = RuleEngine.evaluate(bundle);

        assertEquals(RootCause.LOG_STORM, result.get(0).rootCause(),
                "尾部 100 行全是错误也该判出日志风暴");
    }

    @Test
    @DisplayName("响应慢但 CPU 正常 → 判 SLOW_APP；CPU 高则判 HIGH_CPU")
    void distinguishesSlowAppFromHighCpu() {
        // 真实的 SLOW_APP 画像：响应慢、错误不多、CPU 不高
        FactBundle slow = new FactBundle("NODE_03",
                snapshot("UP", 200, 35.0, 10, 20.0, true, 2000), FACTS, List.of(), 0, false, null);
        assertEquals(RootCause.SLOW_APP, RuleEngine.evaluate(slow).get(0).rootCause());

        // CPU 打满时不应该判成"应用侧慢"
        FactBundle busy = new FactBundle("NODE_06",
                snapshot("UP", 200, 95.0, 10, 20.0, true), FACTS, List.of(), 0, false, null);
        assertEquals(RootCause.HIGH_CPU, RuleEngine.evaluate(busy).get(0).rootCause());
    }

    @Test
    @DisplayName("回归：CPU 偏高但未饱和（70~85）时，慢响应仍必须判 SLOW_APP")
    void slowAppWithModerateCpuStillDetected() {
        // 云端 10 场景评测里 S3 曾随机判成 NONE：模拟器 SLOW_APP 画像 CPU 区间 55~75，
        // 旧规则硬编码 CPU < 70，落在 70~75 的采样就漏判。
        // 这条用例把边界钉死，防止以后又把阈值拍脑袋改回一个更低的数。
        FactBundle bundle = new FactBundle("NODE_22",
                snapshot("UP", 200, 72.0, 10, 20.0, true, 2000), FACTS, List.of(), 0, false, null);
        assertEquals(RootCause.SLOW_APP, RuleEngine.evaluate(bundle).get(0).rootCause());
    }

    @Test
    @DisplayName("错误洪泛与慢响应同时出现时，规则只按置信度排序，不判断因果")
    void documentsCausalityLimitation() {
        // 这条测试固定一个已知边界：规则层无法区分"错误导致变慢"还是"变慢导致超时刷错误"。
        // 两个候选都会出现，LOG_STORM 置信度更高所以排在前面。
        // 真正的因果判断交给模型（M3 后续）或人。
        FactBundle both = new FactBundle("NODE_12",
                snapshot("UP", 200, 40.0, 2400, 20.0, true, 2000), FACTS, List.of(), 0, false, null);

        List<Hypothesis> result = RuleEngine.evaluate(both);
        assertEquals(RootCause.LOG_STORM, result.get(0).rootCause());
        assertTrue(result.stream().anyMatch(h -> h.rootCause() == RootCause.SLOW_APP),
                "慢响应候选也应出现，交由上层排序或人工判断");
    }

    @Test
    @DisplayName("最近有变更 + 当前异常 → 追加 CHANGE_INDUCED 候选")
    void flagsChangeInduced() {
        List<Fact.Change> changes = List.of(new Fact.Change(
                "t-1", "VERSION_SET", "FINISHED", "2026-12-10T13:00:00+08:00", List.of()));
        NodeSnapshot snapshot = snapshot("DOWN", 0, 20.0, 10, 20.0, false);
        FactBundle bundle = new FactBundle("NODE_07", snapshot, FACTS, changes, 0, false, null);

        List<Hypothesis> result = RuleEngine.evaluate(bundle);

        assertTrue(result.stream().anyMatch(h -> h.rootCause() == RootCause.CHANGE_INDUCED),
                "有变更且异常时应出现变更引入候选");
    }

    @Test
    @DisplayName("重启循环：10 分钟多次 UP→DOWN")
    void detectsRestartLoop() {
        FactBundle bundle = new FactBundle("NODE_08",
                snapshot("DOWN", 0, 30.0, 10, 20.0, false), FACTS, List.of(), 3, false, null);

        List<Hypothesis> result = RuleEngine.evaluate(bundle);

        assertTrue(result.stream().anyMatch(h -> h.rootCause() == RootCause.RESTART_LOOP));
    }

    @Test
    @DisplayName("版本漂移")
    void detectsVersionDrift() {
        FactBundle bundle = new FactBundle("NODE_09",
                snapshot("UP", 200, 20.0, 10, 20.0, true), FACTS, List.of(), 0, true, "2.0.0");

        List<Hypothesis> result = RuleEngine.evaluate(bundle);

        assertTrue(result.stream().anyMatch(h -> h.rootCause() == RootCause.VERSION_DRIFT));
    }

    @Test
    @DisplayName("一切正常 → NONE，且不应给出任何动作")
    void healthyNodeYieldsNone() {
        FactBundle bundle = new FactBundle("NODE_10",
                snapshot("UP", 200, 25.0, 5, 20.0, true), FACTS, List.of(), 0, false, null);

        List<Hypothesis> result = RuleEngine.evaluate(bundle);
        assertEquals(RootCause.NONE, result.get(0).rootCause());

        DiagnosisProvider.ProviderResult viaProvider =
                new RuleOnlyProvider().diagnose(bundle, null);
        assertTrue(viaProvider.nextActions() == null || viaProvider.nextActions().isEmpty(),
                "正常节点不该产生动作");
    }

    @Test
    @DisplayName("多个规则同时命中时按置信度排序，H1 必须是最高置信度")
    void ordersByConfidence() {
        // CPU 饱和 + 错误洪泛 + 有变更：三条规则同时命中
        List<Fact.Change> changes = List.of(new Fact.Change(
                "t-2", "APP_RESTART", "FINISHED", "2026-12-10T13:10:00+08:00", List.of()));
        FactBundle bundle = new FactBundle("NODE_11",
                snapshot("UP", 200, 92.0, 3000, 20.0, true), FACTS, changes, 0, false, null);

        List<Hypothesis> result = RuleEngine.evaluate(bundle);

        assertTrue(result.size() >= 2);
        for (int i = 0; i + 1 < result.size(); i++) {
            assertTrue(result.get(i).confidence() >= result.get(i + 1).confidence(),
                    "假设未按置信度降序");
        }
    }

    // ---------------------------------------------------------------- 构造快照

    private NodeSnapshot snapshot(String health, int httpCode, double cpu, int errors,
                                  double diskPct, boolean portListening) {
        return snapshot(health, httpCode, cpu, errors, diskPct, portListening, 50);
    }

    private NodeSnapshot snapshot(String health, int httpCode, double cpu, int errors,
                                  double diskPct, boolean portListening, int respMs) {
        List<NodeSnapshot.PortInfo> ports = portListening
                ? List.of(new NodeSnapshot.PortInfo(22, "tcp", "LISTEN", null),
                new NodeSnapshot.PortInfo(8081, "tcp", "LISTEN", null))
                : List.of(new NodeSnapshot.PortInfo(22, "tcp", "LISTEN", null));

        return new NodeSnapshot("X", "2026-12-10T13:00:00+08:00", true, 20, null,
                new NodeSnapshot.OsInfo(1000),
                new NodeSnapshot.CpuInfo(cpu, 0.5, 2),
                new NodeSnapshot.MemInfo(1755, 900, 855),
                List.of(new NodeSnapshot.DiskInfo("/", 39.3, 8.0, diskPct)),
                List.of(),
                ports,
                new NodeSnapshot.AppInfo(health.equals("DOWN") ? "DEAD" : "RUNNING",
                        health, httpCode, respMs, 200, "1.0.0"),
                List.of(),
                new NodeSnapshot.LogStats(errors, 0, errors));
    }
}
