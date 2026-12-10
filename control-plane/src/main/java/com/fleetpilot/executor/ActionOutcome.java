package com.fleetpilot.executor;

/**
 * 一次节点变更的执行结果。
 *
 * beforeJson / afterJson 存的是探针的 JSON 序列化结果，
 * 落进 node_execution 表后可用于「变更前后对比」与回滚。
 */
public record ActionOutcome(
        boolean success,
        String message,
        String beforeJson,
        String afterJson,
        String rollbackHint
) {

    public static ActionOutcome ok(String message, String before, String after, String rollbackHint) {
        return new ActionOutcome(true, message, before, after, rollbackHint);
    }

    public static ActionOutcome fail(String message, String before) {
        return new ActionOutcome(false, message, before, null, null);
    }
}
