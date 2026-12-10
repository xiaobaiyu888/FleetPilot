package com.fleetpilot.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 任务定义 —— 一次变更的不可变意图。
 *
 * 状态机（PRD 第 3.4 节）：
 *   DRAFT --plan--> PLANNED --approve--> APPROVED --execute--> RUNNING --> FINISHED
 *                      |                                          |
 *                      +-- reject --> REJECTED                    +--> ABORTED（策略触发）
 *
 * 没有 APPROVED，execute 接口必须拒绝。这是代码级保证，不是流程约定。
 *
 * @param planJson 批准时看到的计划快照。存下来是为了审计能证明「批准的人当时看到了什么」，
 *                 事后修改计划不会影响已存证据。
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record Task(
        String id,
        String name,
        Action action,
        String paramsJson,
        String targetSelector,
        int concurrency,
        long timeoutMs,
        FailurePolicy failurePolicy,
        Status status,
        String createdBy,
        String createdAt,
        String approvedBy,
        String approvedAt,
        String parentTaskId,
        String planId,
        String planJson
) {

    /** V1 动作白名单。刻意不提供自由 shell。 */
    public enum Action {
        APP_RESTART,
        VERSION_SET,
        APP_STOP;

        public static Action of(String value) {
            if (value == null) {
                return null;
            }
            try {
                return Action.valueOf(value.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }

    public enum FailurePolicy {
        /** 首个失败即停止后续节点（灰度发布） */
        ABORT_ON_FAILURE,
        /** 跑完所有节点，最后汇总（批量巡检） */
        BEST_EFFORT,
        /** 失败节点自动重试（紧急修复） */
        RETRY;

        public static FailurePolicy of(String value) {
            if (value == null) {
                return BEST_EFFORT;
            }
            try {
                return FailurePolicy.valueOf(value.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                return BEST_EFFORT;
            }
        }
    }

    public enum Status {
        DRAFT, PLANNED, APPROVED, RUNNING, FINISHED, ABORTED, REJECTED
    }

    public Task withStatus(Status newStatus) {
        return new Task(id, name, action, paramsJson, targetSelector, concurrency, timeoutMs,
                failurePolicy, newStatus, createdBy, createdAt, approvedBy, approvedAt,
                parentTaskId, planId, planJson);
    }

    public Task withPlan(String newPlanId, String newPlanJson) {
        return new Task(id, name, action, paramsJson, targetSelector, concurrency, timeoutMs,
                failurePolicy, Status.PLANNED, createdBy, createdAt, approvedBy, approvedAt,
                parentTaskId, newPlanId, newPlanJson);
    }

    public Task withApproval(String approver, String when) {
        return new Task(id, name, action, paramsJson, targetSelector, concurrency, timeoutMs,
                failurePolicy, Status.APPROVED, createdBy, createdAt, approver, when,
                parentTaskId, planId, planJson);
    }
}
