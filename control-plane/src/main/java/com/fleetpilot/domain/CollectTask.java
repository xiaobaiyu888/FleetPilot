package com.fleetpilot.domain;

import java.util.List;

/**
 * 采集任务结果 —— M2 的「成功/失败二分汇总 + 仅重跑失败节点」在这里打基础。
 */
public record CollectTask(
        String taskId,
        String selector,
        String status,
        int total,
        int ok,
        int failed,
        long elapsedMs,
        String startedAt,
        String finishedAt,
        List<FailedNode> failedNodes
) {

    public record FailedNode(String nodeId, String reason) {
    }

    public static CollectTask empty(String taskId) {
        return new CollectTask(taskId, null, "RUNNING", 0, 0, 0, 0L, null, null, List.of());
    }
}
