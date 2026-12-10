package com.fleetpilot.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * 计划（Plan）—— M2 最重要的设计判断。
 *
 * 它不是内部临时对象，而是**要入库、给人看、作为审计证据**的产物。
 * 计划里逐节点说明：现在什么样、将做什么、可能有什么影响、出问题怎么回滚。
 *
 * `blocked` 字段是关键：计划阶段就要识别「这台机器现在不适合动」
 * （SSH 不通、应用已挂、版本已经是目标值），而不是等执行时才发现。
 */
public record Plan(
        String planId,
        String taskId,
        Task.Action action,
        String riskLevel,
        String createdAt,
        long estimatedDurationMs,
        List<Item> items,
        List<String> warnings
) {

    /**
     * @param rollback 回滚方式，写成给人看的一句话
     * @param blocked  是否被前置条件拦住
     */
    public record Item(
            String nodeId,
            CurrentState currentState,
            String willDo,
            String expectedEffect,
            String riskLevel,
            String rollback,
            boolean blocked,
            String blockReason
    ) {
    }

    /**
     * 计划时刻的节点状态。
     *
     * @param version       当前应用版本（SSH 通道从 runtime.properties 读，模拟通道直接问 Agent）
     * @param portListening 应用端口是否在监听
     * @param sshReachable  采集通道是否可达
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CurrentState(
            String health,
            String version,
            Boolean portListening,
            Boolean sshReachable
    ) {
    }

    public enum RiskLevel {
        LOW, MEDIUM, HIGH
    }

    /** 计划是否还有可执行项（全被 blocked 时不该放行）。 */
    public boolean hasExecutableItems() {
        return items != null && items.stream().anyMatch(item -> !item.blocked());
    }

    public long blockedCount() {
        return items == null ? 0 : items.stream().filter(Item::blocked).count();
    }
}
