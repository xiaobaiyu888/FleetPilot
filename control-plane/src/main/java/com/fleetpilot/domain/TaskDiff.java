package com.fleetpilot.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * 变更前后对比。
 *
 * 这不是"把两个快照摆在一起"就完事 —— 关键字段是 matched：
 * 它回答的是「这次变更到底有没有达到目的」，而不只是「有没有变化」。
 *
 * 例：VERSION_SET 到 2.0.0，节点重启成功（changed=true）但版本还是 1.0.0，
 * 这种"执行成功了但目标没达成"的情况，只有 matched 能表达出来。
 *
 * 对外契约对象统一 @JsonInclude(ALWAYS)：键必须稳定存在，
 * 不能让前端去猜「这个字段到底有没有」。
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record TaskDiff(
        String taskId,
        String action,
        String targetVersion,
        List<Row> rows,
        Summary summary
) {

    /**
     * @param matched 是否达成该动作的目的（VERSION_SET 看版本是否等于目标；其他动作看健康是否恢复）
     * @param note    不匹配时的说明
     */
    public record Row(
            String nodeId,
            String status,
            String beforeVersion,
            String afterVersion,
            String beforeHealth,
            String afterHealth,
            boolean changed,
            boolean matched,
            String note
    ) {
    }

    public record Summary(
            int total,
            int succeeded,
            int matched,
            int mismatched,
            int failed,
            int skipped
    ) {
    }
}
