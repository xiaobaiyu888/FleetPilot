package com.fleetpilot.api;

import com.fleetpilot.domain.AuditEntry;
import com.fleetpilot.domain.NodeExecution;
import com.fleetpilot.domain.Plan;
import com.fleetpilot.domain.Task;
import com.fleetpilot.service.TaskService;
import com.fleetpilot.store.TaskStore;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * M2 编排接口。
 *
 * 流程是强制的：POST /tasks → /plan → /approve → /execute。
 * 任何一步跳过都会被状态机拒绝（见 ApiExceptionHandler 的 409 映射）。
 */
@RestController
@RequestMapping("/api/v1/tasks")
public class TaskController {

    private final TaskService taskService;
    private final TaskStore taskStore;

    public TaskController(TaskService taskService, TaskStore taskStore) {
        this.taskService = taskService;
        this.taskStore = taskStore;
    }

    @PostMapping
    public ResponseEntity<ApiResponse> create(@RequestBody TaskRequest request) {
        Task task = taskService.create(request);
        return ResponseEntity.status(201).body(ApiResponse.ok(task));
    }

    @GetMapping
    public ApiResponse list(@RequestParam(defaultValue = "20") int limit) {
        List<Task> tasks = taskService.list(limit);
        return ApiResponse.ok(Map.of("count", tasks.size(), "items", tasks));
    }

    @GetMapping("/{id}")
    public ApiResponse summary(@PathVariable String id) {
        return ApiResponse.ok(taskService.summary(id));
    }

    /** dry-run：只读，不做任何写操作。 */
    @PostMapping("/{id}/plan")
    public ApiResponse plan(@PathVariable String id) {
        Plan plan = taskService.plan(id);
        return ApiResponse.ok(plan);
    }

    @GetMapping("/{id}/plan")
    public ApiResponse storedPlan(@PathVariable String id) {
        Plan plan = taskService.storedPlan(id);
        if (plan == null) {
            throw new IllegalArgumentException("该任务还没有生成计划");
        }
        return ApiResponse.ok(plan);
    }

    @PostMapping("/{id}/approve")
    public ApiResponse approve(@PathVariable String id,
                               @RequestBody(required = false) Map<String, String> body) {
        String approver = body == null ? null : body.get("approvedBy");
        return ApiResponse.ok(taskService.approve(id, approver));
    }

    @PostMapping("/{id}/reject")
    public ApiResponse reject(@PathVariable String id,
                              @RequestBody(required = false) Map<String, String> body) {
        String actor = body == null ? null : body.get("actor");
        String reason = body == null ? null : body.get("reason");
        return ApiResponse.ok(taskService.reject(id, actor, reason));
    }

    /** 异步执行：立即返回 RUNNING，进度靠 GET /tasks/{id} 轮询。 */
    @PostMapping("/{id}/execute")
    public ApiResponse execute(@PathVariable String id,
                               @RequestBody(required = false) Map<String, String> body) {
        String actor = body == null ? null : body.get("actor");
        Task task = taskService.execute(id, actor);
        return ApiResponse.ok(Map.of(
                "taskId", task.id(),
                "status", task.status().name(),
                "message", "已提交执行，请轮询 GET /api/v1/tasks/" + task.id() + " 查看进度"
        ));
    }

    @GetMapping("/{id}/executions")
    public ApiResponse executions(@PathVariable String id) {
        List<NodeExecution> executions = taskService.executions(id);
        return ApiResponse.ok(Map.of("count", executions.size(), "items", executions));
    }

    @PostMapping("/{id}/retry-failed")
    public ApiResponse retryFailed(@PathVariable String id,
                                   @RequestBody(required = false) Map<String, String> body) {
        String actor = body == null ? null : body.get("actor");
        Task retry = taskService.retryFailed(id, actor);
        return ApiResponse.ok(Map.of(
                "taskId", retry.id(),
                "parentTaskId", id,
                "selector", retry.targetSelector(),
                "status", retry.status().name(),
                "message", "已生成重跑任务，请对新任务重新执行 plan → approve → execute"
        ));
    }

    @GetMapping("/{id}/audit")
    public ApiResponse audit(@PathVariable String id) {
        List<AuditEntry> entries = taskStore.findAudit(id);
        return ApiResponse.ok(Map.of("count", entries.size(), "items", entries));
    }

    /** 变更前后对比：看的是「有没有达到目的」，不只是「有没有变化」。 */
    @GetMapping("/{id}/diff")
    public ApiResponse diff(@PathVariable String id) {
        return ApiResponse.ok(taskService.diff(id));
    }

    /** 生成回滚任务（DRAFT 状态，仍需走 plan → approve → execute）。 */
    @PostMapping("/{id}/rollback")
    public ApiResponse rollback(@PathVariable String id,
                                @RequestBody(required = false) Map<String, String> body) {
        String actor = body == null ? null : body.get("actor");
        return ApiResponse.ok(taskService.rollback(id, actor));
    }
}
