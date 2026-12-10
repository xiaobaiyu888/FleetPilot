package com.fleetpilot.diagnosis;

import com.fleetpilot.domain.Task;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 纯规则实现的 Provider。
 *
 * 它有两个身份：
 *   1. **降级实现** —— 没有 API Key、超时、限流时，系统仍然能产出结构相同的报告
 *   2. **评测基线** —— 接上大模型后，用同一批场景对比「规则 vs 模型」，量化模型到底带来了多少提升
 *
 * 没有它，降级就是一句空话；有了它，降级是一份可比的报告。
 */
@Component
public class RuleOnlyProvider implements DiagnosisProvider {

    @Override
    public String name() {
        return "rule-engine";
    }

    @Override
    public boolean available() {
        return true;
    }

    @Override
    public ProviderResult diagnose(FactBundle bundle, CompressedLog log) {
        List<Hypothesis> hypotheses = RuleEngine.evaluate(bundle);
        Hypothesis top = hypotheses.get(0);
        RootCause cause = top.rootCause();

        String summary = buildSummary(bundle, top, log);
        List<NextAction> actions = buildActions(bundle, cause);

        return new ProviderResult(hypotheses, summary, cause, top.confidence(), actions, 0, 0);
    }

    private String buildSummary(FactBundle bundle, Hypothesis top, CompressedLog log) {
        StringBuilder sb = new StringBuilder();
        sb.append(top.rootCause().label()).append(" —— ").append(top.title());
        if (log != null && log.originalLines() > 0) {
            sb.append("；日志 ").append(log.summary());
        }
        if (bundle.hasRecentChange()) {
            Fact.Change latest = bundle.recentChanges().get(0);
            sb.append("；最近变更 ").append(latest.action())
                    .append('(').append(latest.status()).append(')');
        }
        return sb.toString();
    }

    /**
     * 动作映射遵循一条原则：**宁可不给动作，也不给错的动作**。
     * 只有明确的「应用没活着」才建议重启；其余交给人工判断。
     */
    private List<NextAction> buildActions(FactBundle bundle, RootCause cause) {
        List<String> nodes = List.of(bundle.nodeId());
        List<NextAction> actions = new ArrayList<>();

        if (cause == RootCause.APP_DOWN || cause == RootCause.CHANGE_INDUCED) {
            actions.add(NextAction.of(Task.Action.APP_RESTART.name(), nodes,
                    "拉起应用进程，随后观察健康是否恢复；若复发则需看启动日志", "LOW"));
            return actions;
        }
        if (cause == RootCause.VERSION_DRIFT) {
            // 版本漂移需要目标版本参数，规则层不确定主版本，交给人工指定
            actions.add(NextAction.manual(nodes,
                    "同组版本不一致（多数版本 " + bundle.peerMajorityVersion()
                            + "），建议确认后执行 VERSION_SET 补齐，目标版本需人工指定"));
            return actions;
        }
        if (cause == RootCause.NONE) {
            return actions; // 正常就不该有动作
        }
        actions.add(NextAction.manual(nodes,
                cause.label() + "：当前动作白名单无法直接修复，需要人工介入"));
        return actions;
    }
}
