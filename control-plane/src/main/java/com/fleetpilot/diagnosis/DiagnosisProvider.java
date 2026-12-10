package com.fleetpilot.diagnosis;

import java.util.List;

/**
 * 诊断 Provider 抽象。
 *
 * 现在只有一个实现（RuleOnlyProvider，规则引擎）。
 * 接 DeepSeek 时新增实现即可，调用方、报告结构、评测脚本都不用改 —— 这是 M3 的扩展点。
 */
public interface DiagnosisProvider {

    /** Provider 名称，写进报告的 cost.provider。 */
    String name();

    /**
     * 是否为模型驱动的 Provider。
     * 规则引擎返回 false —— 报告据此标记 degraded=true，让调用方知道"这份结论没经过模型"。
     */
    default boolean modelBased() {
        return false;
    }

    /**
     * 是否可用于当前请求（例如 LLM Provider 会检查 API Key 是否配置）。
     * 返回 false 时上层自动降级到规则引擎。
     */
    boolean available();

    /**
     * 产出结论部分。facts 由调用方填充，Provider 只负责假设排序与结论。
     */
    ProviderResult diagnose(FactBundle bundle, CompressedLog log);

    /**
     * @param hypotheses  候选假设（按置信度降序，第一条即结论依据）
     * @param summary     一句话结论
     * @param rootCause   根因枚举（评测按它比对）
     * @param confidence  置信度
     * @param nextActions 推荐动作（必须是 M2 白名单动作）
     */
    record ProviderResult(
            List<Hypothesis> hypotheses,
            String summary,
            RootCause rootCause,
            double confidence,
            List<NextAction> nextActions,
            int tokensIn,
            int tokensOut
    ) {
    }
}
