package com.fleetpilot.diagnosis;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * 事实 —— 诊断的客观依据。
 *
 * 铁律：facts 只能来自 M1 快照与 M2 审计，**不允许由模型生成**。
 * 每条事实有稳定编号（F1、F2...），结论必须能指回编号，否则视为"无依据"并降级。
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record Fact(
        String id,
        String kind,
        String value,
        String source
) {

    public static Fact of(String id, String kind, Object value, String source) {
        return new Fact(id, kind, value == null ? null : String.valueOf(value), source);
    }

    /**
     * 最近变更事实 —— 诊断里最有价值的一类上下文。
     * 「这台机器 10 分钟前刚被改过」比任何指标都更能解释故障。
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Change(
            String taskId,
            String action,
            String status,
            String finishedAt,
            List<String> failedNodes
    ) {
    }
}
