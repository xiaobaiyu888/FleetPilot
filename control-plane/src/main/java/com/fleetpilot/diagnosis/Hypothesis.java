package com.fleetpilot.diagnosis;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * 候选假设。
 *
 * 由规则引擎产出（或模型排序后），带支持/反驳证据的事实编号。
 * confidence 是**规则基线置信度**，不是模型编出来的数字 —— 这样它可以被回归测试固定住。
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record Hypothesis(
        String id,
        RootCause rootCause,
        String title,
        double confidence,
        List<String> supporting,
        List<String> contradicting
) {

    public static Hypothesis of(String id, RootCause cause, String title, double confidence,
                                List<String> supporting) {
        return new Hypothesis(id, cause, title, confidence, supporting, List.of());
    }
}
