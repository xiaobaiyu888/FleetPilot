package com.fleetpilot.diagnosis;

import com.fleetpilot.domain.NodeSnapshot;

import java.util.List;

/**
 * 一次诊断的全部输入 —— 规则引擎的唯一入参。
 *
 * 刻意做成纯数据（不依赖 Spring），这样规则可以脱离容器直接单测：
 * 构造一个带 LOG_STORM 特征的 bundle，断言一定产出 LOG_STORM 假设。
 */
public record FactBundle(
        String nodeId,
        NodeSnapshot snapshot,
        List<Fact> facts,
        List<Fact.Change> recentChanges,
        int restartCount10m,
        boolean versionDrift,
        String peerMajorityVersion
) {

    /** 按 kind 找事实编号，供假设引用证据。 */
    public String factId(String kind) {
        return facts.stream()
                .filter(f -> kind.equals(f.kind()))
                .map(Fact::id)
                .findFirst()
                .orElse(null);
    }

    public boolean hasRecentChange() {
        return recentChanges != null && !recentChanges.isEmpty();
    }
}
