package com.fleetpilot.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 节点执行记录 —— 幂等的物理基础。
 *
 * 主键是 (taskId, nodeId)，状态持久化在数据库里。
 * 续跑时 SUCCEEDED 直接跳过，不依赖内存里的"已处理集合"，
 * 因此进程重启、容器重建之后幂等依然有效。
 *
 * 加 @JsonInclude(ALWAYS)：这是对外契约对象，键必须稳定存在，
 * 不能让调用方去猜「message 到底有没有这个键」。
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record NodeExecution(
        String taskId,
        String nodeId,
        Status status,
        int attempt,
        String startedAt,
        String finishedAt,
        String message,
        String beforeJson,
        String afterJson,
        String rollbackHint
) {

    public enum Status {
        PENDING, RUNNING, SUCCEEDED, FAILED, SKIPPED
    }

    public static NodeExecution pending(String taskId, String nodeId) {
        return new NodeExecution(taskId, nodeId, Status.PENDING, 0,
                null, null, null, null, null, null);
    }

    public NodeExecution running(String when) {
        return new NodeExecution(taskId, nodeId, Status.RUNNING, attempt + 1,
                when, null, null, beforeJson, null, rollbackHint);
    }

    public NodeExecution succeeded(String when, String msg, String before, String after) {
        return new NodeExecution(taskId, nodeId, Status.SUCCEEDED, attempt,
                startedAt, when, msg, before, after, rollbackHint);
    }

    public NodeExecution failed(String when, String reason) {
        return new NodeExecution(taskId, nodeId, Status.FAILED, attempt,
                startedAt, when, reason, beforeJson, null, rollbackHint);
    }

    public NodeExecution skipped(String when, String reason) {
        return new NodeExecution(taskId, nodeId, Status.SKIPPED, attempt,
                startedAt, when, reason, beforeJson, null, rollbackHint);
    }

    public boolean isTerminalSuccess() {
        return status == Status.SUCCEEDED;
    }

    public boolean isFinished() {
        return status == Status.SUCCEEDED || status == Status.FAILED
                || status == Status.SKIPPED;
    }
}
