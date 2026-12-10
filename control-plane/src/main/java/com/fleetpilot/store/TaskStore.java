package com.fleetpilot.store;

import com.fleetpilot.domain.AuditEntry;
import com.fleetpilot.domain.NodeExecution;
import com.fleetpilot.domain.Task;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 任务、节点执行记录、审计日志的持久化。
 *
 * 这里的每一个 upsert 都是幂等设计的一部分：
 * node_execution 以 (task_id, node_id) 为主键，重复写入是"更新"而不是"新增"，
 * 所以即使执行器被重复调用，也不会产生重复的执行记录。
 */
@Repository
public class TaskStore {

    private final JdbcTemplate jdbc;

    public TaskStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---------------------------------------------------------------- 任务

    public void save(Task task) {
        jdbc.update("""
                        INSERT INTO task (id, name, action, params_json, target_selector, concurrency,
                                          timeout_ms, failure_policy, status, created_by, created_at,
                                          approved_by, approved_at, parent_task_id, plan_id, plan_json)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT(id) DO UPDATE SET
                          status = excluded.status,
                          approved_by = excluded.approved_by,
                          approved_at = excluded.approved_at,
                          plan_id = excluded.plan_id,
                          plan_json = excluded.plan_json
                        """,
                task.id(), task.name(), task.action() == null ? null : task.action().name(),
                task.paramsJson(), task.targetSelector(), task.concurrency(), task.timeoutMs(),
                task.failurePolicy() == null ? null : task.failurePolicy().name(),
                task.status().name(), task.createdBy(), task.createdAt(),
                task.approvedBy(), task.approvedAt(), task.parentTaskId(),
                task.planId(), task.planJson());
    }

    public Optional<Task> find(String taskId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM task WHERE id = ?", taskId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(mapTask(rows.get(0)));
    }

    public List<Task> list(int limit) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM task ORDER BY created_at DESC LIMIT ?", limit);
        List<Task> result = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            result.add(mapTask(row));
        }
        return result;
    }

    private Task mapTask(Map<String, Object> row) {
        return new Task(
                (String) row.get("id"),
                (String) row.get("name"),
                Task.Action.of((String) row.get("action")),
                (String) row.get("params_json"),
                (String) row.get("target_selector"),
                toInt(row.get("concurrency"), 5),
                toLong(row.get("timeout_ms"), 15000L),
                Task.FailurePolicy.of((String) row.get("failure_policy")),
                Task.Status.valueOf((String) row.get("status")),
                (String) row.get("created_by"),
                (String) row.get("created_at"),
                (String) row.get("approved_by"),
                (String) row.get("approved_at"),
                (String) row.get("parent_task_id"),
                (String) row.get("plan_id"),
                (String) row.get("plan_json"));
    }

    // ---------------------------------------------------------------- 执行记录

    public void saveExecution(NodeExecution execution) {
        jdbc.update("""
                        INSERT INTO node_execution (task_id, node_id, status, attempt, started_at,
                                                    finished_at, message, before_json, after_json, rollback_hint)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT(task_id, node_id) DO UPDATE SET
                          status = excluded.status,
                          attempt = excluded.attempt,
                          started_at = excluded.started_at,
                          finished_at = excluded.finished_at,
                          message = excluded.message,
                          before_json = excluded.before_json,
                          after_json = excluded.after_json,
                          rollback_hint = excluded.rollback_hint
                        """,
                execution.taskId(), execution.nodeId(), execution.status().name(),
                execution.attempt(), execution.startedAt(), execution.finishedAt(),
                execution.message(), execution.beforeJson(), execution.afterJson(),
                execution.rollbackHint());
    }

    /** 批量初始化执行记录（规划通过时调用，全部置 PENDING）。 */
    public void initExecutions(String taskId, List<String> nodeIds) {
        for (String nodeId : nodeIds) {
            jdbc.update("""
                            INSERT INTO node_execution (task_id, node_id, status, attempt)
                            VALUES (?, ?, 'PENDING', 0)
                            ON CONFLICT(task_id, node_id) DO NOTHING
                            """, taskId, nodeId);
        }
    }

    public Optional<NodeExecution> findExecution(String taskId, String nodeId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM node_execution WHERE task_id = ? AND node_id = ?", taskId, nodeId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(mapExecution(rows.get(0)));
    }

    public List<NodeExecution> findExecutions(String taskId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM node_execution WHERE task_id = ? ORDER BY node_id", taskId);
        List<NodeExecution> result = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            result.add(mapExecution(row));
        }
        return result;
    }

    /** 按状态统计，用于二分汇总。 */
    public Map<String, Integer> countByStatus(String taskId) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status, COUNT(*) AS cnt FROM node_execution WHERE task_id = ? GROUP BY status", taskId);
        for (Map<String, Object> row : rows) {
            counts.put((String) row.get("status"), toInt(row.get("cnt"), 0));
        }
        return counts;
    }

    private NodeExecution mapExecution(Map<String, Object> row) {
        return new NodeExecution(
                (String) row.get("task_id"),
                (String) row.get("node_id"),
                NodeExecution.Status.valueOf((String) row.get("status")),
                toInt(row.get("attempt"), 0),
                (String) row.get("started_at"),
                (String) row.get("finished_at"),
                (String) row.get("message"),
                (String) row.get("before_json"),
                (String) row.get("after_json"),
                (String) row.get("rollback_hint"));
    }

    // ---------------------------------------------------------------- 审计

    /**
     * 某节点最近的变更记录（供 M3 诊断使用）。
     * 「这台机器刚被改过」比任何指标都更能解释故障，所以这是诊断里最有价值的一类事实。
     */
    public List<com.fleetpilot.diagnosis.Fact.Change> findRecentChanges(String nodeId, String sinceIso) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                        SELECT e.task_id, t.action, e.status, e.finished_at
                        FROM node_execution e JOIN task t ON t.id = e.task_id
                        WHERE e.node_id = ? AND e.finished_at IS NOT NULL AND e.finished_at >= ?
                        ORDER BY e.finished_at DESC LIMIT 10
                        """, nodeId, sinceIso);
        List<com.fleetpilot.diagnosis.Fact.Change> result = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            result.add(new com.fleetpilot.diagnosis.Fact.Change(
                    (String) row.get("task_id"),
                    (String) row.get("action"),
                    (String) row.get("status"),
                    (String) row.get("finished_at"),
                    java.util.List.of()));
        }
        return result;
    }

    public void audit(String taskId, String actor, String event, String detail) {
        jdbc.update("INSERT INTO audit_log (id, task_id, actor, event, detail, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                UUID.randomUUID().toString(), taskId, actor, event, detail,
                OffsetDateTime.now().toString());
    }

    public List<AuditEntry> findAudit(String taskId) {        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM audit_log WHERE task_id = ? ORDER BY created_at", taskId);
        List<AuditEntry> result = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            result.add(AuditEntry.of(
                    (String) row.get("id"),
                    (String) row.get("task_id"),
                    (String) row.get("actor"),
                    (String) row.get("event"),
                    (String) row.get("detail"),
                    (String) row.get("created_at")));
        }
        return result;
    }

    // ---------------------------------------------------------------- 类型转换

    private static int toInt(Object value, int fallback) {
        return value == null ? fallback : ((Number) value).intValue();
    }

    private static long toLong(Object value, long fallback) {
        return value == null ? fallback : ((Number) value).longValue();
    }
}
