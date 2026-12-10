package com.fleetpilot.diagnosis;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * 诊断报告 —— 对外的唯一产物。
 *
 * 结构固定的好处：前端、评测脚本、转任务接口都只认这一份契约，
 * 不关心结论是模型给的还是规则给的（看 degraded 即可）。
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record DiagnosisReport(
        String reportId,
        String nodeId,
        String generatedAt,
        boolean degraded,
        String degradeReason,
        String logReduction,
        List<Fact> facts,
        List<Hypothesis> hypotheses,
        Conclusion conclusion,
        List<NextAction> nextActions,
        Cost cost
) {

    /**
     * @param grounded 结论引用的证据是否都真实存在于 facts 中。
     *                 false 时必须降级 —— 这是防止模型编造证据的最后一道闸门。
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Conclusion(
            String hypothesisId,
            RootCause rootCause,
            String summary,
            double confidence,
            boolean grounded
    ) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Cost(
            String provider,
            int tokensIn,
            int tokensOut,
            long elapsedMs
    ) {
    }
}
