package com.fleetpilot.domain;

/**
 * 审计记录。taskId + createdAt 建索引，可按任务还原完整时间线。
 *
 * 事件类型：
 *   CREATED / PLANNED / APPROVED / REJECTED / EXECUTED / RETRY_FAILED / ROLLBACK / FINISHED
 */
public record AuditEntry(
        String id,
        String taskId,
        String actor,
        String event,
        String detail,
        String createdAt
) {

    public static AuditEntry of(String id, String taskId, String actor, String event,
                                String detail, String createdAt) {
        return new AuditEntry(id, taskId, actor, event, detail, createdAt);
    }
}
