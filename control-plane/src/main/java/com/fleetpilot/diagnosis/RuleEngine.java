package com.fleetpilot.diagnosis;

import com.fleetpilot.domain.NodeSnapshot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 规则引擎 R1..R8。
 *
 * 这是整个诊断系统的「常识层」：不依赖任何模型，纯阈值 + 布尔逻辑。
 * 它有两个作用：
 *   1. 无大模型时作为完整实现（降级路径）
 *   2. 有大模型时提供候选假设，模型只负责排序与解释 —— 防止模型凭空发明结论
 *
 * 全部为静态方法，可直接单测。
 *
 * **已知边界**：规则只能识别"症状"，判断不了因果方向。
 * 例如错误洪泛与响应变慢常常同时出现，规则无法回答"是错误导致变慢，还是变慢导致超时刷错误"。
 * 所以这里输出的是**候选列表**而不是单一结论；因果判断交给模型或人。
 * 承认这条边界，比假装规则能给出唯一答案更诚实，也更安全。
 */
public final class RuleEngine {

    // 阈值集中在这里，方便按现场情况调整，也方便评测时做敏感性分析
    public static final int LOG_STORM_ERROR_THRESHOLD = 500;
    /** SSH 通道只能看到尾部 100 行，用占比判据兜底 */
    public static final int LOG_STORM_RATIO_MIN_LINES = 50;
    public static final double LOG_STORM_ERROR_RATIO = 0.5;
    public static final double SLOW_APP_RESP_MS = 1000;
    public static final double HIGH_CPU_THRESHOLD = 85;
    /**
     * R3 的上界必须与「CPU 饱和」阈值对齐，只排除算力瓶颈即可。
     * 曾经凭感觉设成 70，结果模拟器 SLOW_APP 画像的 CPU 区间是 55~75，
     * 约 1/4 采样落在 70~75 就被判成 NONE —— 云端评测 S3 随机失败才暴露。
     * 阈值不能脱离被检测对象的数据分布单独拍脑袋定。
     */
    public static final double SLOW_APP_CPU_CEILING = HIGH_CPU_THRESHOLD;
    public static final double DISK_THRESHOLD_PCT = 85;
    public static final int RESTART_LOOP_THRESHOLD = 2;

    private RuleEngine() {
    }

    /**
     * @return 按置信度降序的候选假设；无任何异常时返回一条 NONE
     */
    public static List<Hypothesis> evaluate(FactBundle bundle) {
        List<Hypothesis> found = new ArrayList<>();
        NodeSnapshot snapshot = bundle.snapshot();
        if (snapshot == null || !snapshot.reachable()) {
            found.add(Hypothesis.of("H0", RootCause.APP_DOWN, "节点不可达，无法获取指标",
                    0.5, List.of()));
            return found;
        }

        double cpu = value(snapshot.cpu() == null ? null : snapshot.cpu().usagePct(), -1);
        double respMs = snapshot.app() == null || snapshot.app().respMs() == null
                ? -1 : snapshot.app().respMs();
        int errors = snapshot.logStats() == null || snapshot.logStats().errorCount5m() == null
                ? 0 : snapshot.logStats().errorCount5m();
        double diskPct = snapshot.disk() == null || snapshot.disk().isEmpty()
                ? -1 : value(snapshot.disk().get(0).usedPct(), -1);

        boolean appDown = isAppDown(snapshot);
        boolean portListening = isPortListening(snapshot);

        // R1 应用未存活
        if (appDown || !portListening) {
            List<String> support = ids(bundle, "APP_HEALTH", "PORT_LISTENING");
            found.add(Hypothesis.of("H1", RootCause.APP_DOWN,
                    "应用进程未存活（健康检查失败 / 端口未监听）", 0.9, support));
        }

        // R2 日志风暴
        // 注意两条采集通道的语义不同：
        //   模拟器 → errorCount5m 是真实 5 分钟窗口，可能上千
        //   SSH    → 只统计尾部 100 行，最大就是 100，永远到不了绝对阈值
        // 所以用「绝对数 or 占比」双判据，否则容器节点的日志风暴永远查不出来。
        int totalLines = snapshot.logStats() == null || snapshot.logStats().totalLines5m() == null
                ? 0 : snapshot.logStats().totalLines5m();
        double errorRatio = totalLines > 0 ? (double) errors / totalLines : 0;
        boolean logStorm = errors > LOG_STORM_ERROR_THRESHOLD
                || (totalLines >= LOG_STORM_RATIO_MIN_LINES && errorRatio >= LOG_STORM_ERROR_RATIO);
        if (logStorm) {
            String detail = errors > LOG_STORM_ERROR_THRESHOLD
                    ? "5 分钟 " + errors + " 条"
                    : String.format("尾部采样错误占比 %.0f%%", errorRatio * 100);
            found.add(Hypothesis.of("H2", RootCause.LOG_STORM,
                    "错误日志激增（" + detail + "）", 0.8,
                    ids(bundle, "ERROR_COUNT_5M")));
        }

        // R3 响应变慢（CPU 未饱和 → 排除算力问题，疑应用侧阻塞）
        if (respMs > SLOW_APP_RESP_MS && cpu >= 0 && cpu <= SLOW_APP_CPU_CEILING) {
            found.add(Hypothesis.of("H3", RootCause.SLOW_APP,
                    "响应时间变慢（" + (int) respMs + " ms）而 CPU 未饱和，疑应用侧阻塞", 0.75,
                    ids(bundle, "RESP_MS", "CPU_PCT")));
        }

        // R4 CPU 饱和
        if (cpu > HIGH_CPU_THRESHOLD) {
            found.add(Hypothesis.of("H4", RootCause.HIGH_CPU,
                    "CPU 饱和（" + String.format("%.1f", cpu) + "%）", 0.8,
                    ids(bundle, "CPU_PCT")));
        }

        // R5 磁盘将满
        if (diskPct > DISK_THRESHOLD_PCT) {
            found.add(Hypothesis.of("H5", RootCause.DISK_FULL,
                    "磁盘使用率过高（" + String.format("%.1f", diskPct) + "%）", 0.85,
                    ids(bundle, "DISK_USED_PCT")));
        }

        // R6 变更引入（最近改过 + 现在不正常）
        if (bundle.hasRecentChange() && (appDown || !portListening || errors > LOG_STORM_ERROR_THRESHOLD)) {
            found.add(Hypothesis.of("H6", RootCause.CHANGE_INDUCED,
                    "最近 2 小时内有过变更，且变更后出现异常，疑变更引入", 0.7,
                    ids(bundle, "RECENT_CHANGE", "APP_HEALTH")));
        }

        // R7 版本漂移
        if (bundle.versionDrift()) {
            found.add(Hypothesis.of("H7", RootCause.VERSION_DRIFT,
                    "同组节点版本不一致（多数版本 " + bundle.peerMajorityVersion() + "）", 0.65,
                    ids(bundle, "VERSION", "VERSION_DRIFT")));
        }

        // R8 重启循环
        if (bundle.restartCount10m() >= RESTART_LOOP_THRESHOLD) {
            found.add(Hypothesis.of("H8", RootCause.RESTART_LOOP,
                    "10 分钟内反复 UP→DOWN " + bundle.restartCount10m() + " 次，疑启动即崩", 0.75,
                    ids(bundle, "RESTART_COUNT_10M")));
        }

        if (found.isEmpty()) {
            found.add(Hypothesis.of("H0", RootCause.NONE, "未发现明显异常", 0.6, List.of()));
        }

        found.sort(Comparator.comparingDouble(Hypothesis::confidence).reversed());
        // 重新编号，保证 H1 是最高置信度
        List<Hypothesis> numbered = new ArrayList<>(found.size());
        for (int i = 0; i < found.size(); i++) {
            Hypothesis h = found.get(i);
            numbered.add(new Hypothesis("H" + (i + 1), h.rootCause(), h.title(),
                    h.confidence(), h.supporting(), h.contradicting()));
        }
        return numbered;
    }

    private static boolean isAppDown(NodeSnapshot snapshot) {
        return snapshot.app() != null && "DOWN".equalsIgnoreCase(snapshot.app().healthStatus());
    }

    /** 端口判断：8081 是否在监听（应用端口固定为容器内 8081）。 */
    private static boolean isPortListening(NodeSnapshot snapshot) {
        if (snapshot.ports() == null || snapshot.ports().isEmpty()) {
            return false;
        }
        return snapshot.ports().stream().anyMatch(p -> p.port() != null && p.port() == 8081
                && "LISTEN".equalsIgnoreCase(p.state()));
    }

    private static List<String> ids(FactBundle bundle, String... kinds) {
        List<String> result = new ArrayList<>();
        for (String kind : kinds) {
            String id = bundle.factId(kind);
            if (id != null) {
                result.add(id);
            }
        }
        return result;
    }

    private static double value(Double v, double fallback) {
        return v == null ? fallback : v;
    }
}
