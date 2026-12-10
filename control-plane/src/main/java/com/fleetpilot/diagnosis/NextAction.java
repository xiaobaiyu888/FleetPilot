package com.fleetpilot.diagnosis;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * 推荐的下一步动作。
 *
 * **只能取 M2 白名单动作**（APP_RESTART / VERSION_SET / APP_STOP）。
 * 宁可写"需人工处理"（action=null），也不产出系统执行不了的建议 ——
 * 这是「诊断与执行闭环」的前提，也是不制造幻觉的边界。
 *
 * requiresApproval 恒为 true：任何变更都必须走 M2 的计划-确认-执行闸门。
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record NextAction(
        String action,
        List<String> nodeIds,
        String reason,
        String risk,
        boolean requiresApproval
) {

    public static NextAction of(String action, List<String> nodeIds, String reason, String risk) {
        return new NextAction(action, nodeIds, reason, risk, true);
    }

    /** 无法自动处理时的标准写法：明确说"需要人工"，而不是给个模糊建议。 */
    public static NextAction manual(List<String> nodeIds, String reason) {
        return new NextAction(null, nodeIds, reason, "UNKNOWN", true);
    }
}
