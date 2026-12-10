package com.fleetpilot.api;

import com.fleetpilot.diagnosis.DiagnosisReport;
import com.fleetpilot.diagnosis.DiagnosisService;
import com.fleetpilot.diagnosis.NextAction;
import com.fleetpilot.service.TaskService;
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
 * M3 诊断接口。
 *
 * 注意 to-task：诊断出的动作**只能生成 M2 任务（DRAFT）**，不能直接执行。
 * 诊断可以建议，执行必须批准 —— 这条界线不能因为"AI 说的"就放开。
 */
@RestController
@RequestMapping("/api/v1")
public class DiagnosisController {

    private final DiagnosisService diagnosisService;
    private final TaskService taskService;

    public DiagnosisController(DiagnosisService diagnosisService, TaskService taskService) {
        this.diagnosisService = diagnosisService;
        this.taskService = taskService;
    }

    @PostMapping("/diagnose")
    public ResponseEntity<ApiResponse> diagnose(@RequestBody Map<String, Object> body) {
        String nodeId = body == null ? null : (String) body.get("nodeId");
        if (nodeId == null || nodeId.isBlank()) {
            return ResponseEntity.badRequest().body(ApiResponse.error(400, "nodeId is required"));
        }
        int window = body.get("changeWindowMinutes") == null
                ? 120 : ((Number) body.get("changeWindowMinutes")).intValue();
        DiagnosisReport report = diagnosisService.diagnose(nodeId, window);
        return ResponseEntity.ok(ApiResponse.ok(report));
    }

    @GetMapping("/diagnosis/{id}")
    public ResponseEntity<ApiResponse> get(@PathVariable String id) {
        return ResponseEntity.ok(ApiResponse.ok(diagnosisService.require(id)));
    }

    @GetMapping("/nodes/{nodeId}/diagnoses")
    public ApiResponse listByNode(@PathVariable String nodeId,
                                  @RequestParam(defaultValue = "10") int limit) {
        List<DiagnosisReport> reports = diagnosisService.listByNode(nodeId, limit);
        return ApiResponse.ok(Map.of("nodeId", nodeId, "count", reports.size(), "items", reports));
    }

    /**
     * 把报告的推荐动作转成 M2 任务（DRAFT）。
     *
     * V1 只支持 APP_RESTART / APP_STOP：VERSION_SET 需要目标版本，
     * 而诊断层不确定"应该升到哪个版本"，强行猜一个就是在制造风险。
     */
    @PostMapping("/diagnosis/{id}/to-task")
    public ResponseEntity<ApiResponse> toTask(@PathVariable String id,
                                              @RequestBody(required = false) Map<String, String> body) {
        DiagnosisReport report = diagnosisService.require(id);
        List<NextAction> actions = report.nextActions();
        if (actions == null || actions.isEmpty()) {
            return ResponseEntity.status(409)
                    .body(ApiResponse.error(409, "该报告没有推荐动作（可能未发现异常）"));
        }
        NextAction action = actions.get(0);
        if (action.action() == null) {
            return ResponseEntity.status(409)
                    .body(ApiResponse.error(409, "推荐动作为人工处理，无法自动转任务：" + action.reason()));
        }
        if (!"APP_RESTART".equals(action.action()) && !"APP_STOP".equals(action.action())) {
            return ResponseEntity.status(409).body(ApiResponse.error(409,
                    action.action() + " 需要额外参数，请在编排页面手工创建任务"));
        }

        String actor = body == null ? null : body.get("actor");
        var created = taskService.create(new TaskRequest(
                "诊断修复：" + report.conclusion().rootCause().label(),
                action.action(), Map.of(),
                "id=" + String.join(",", action.nodeIds()),
                1, 20000L, "BEST_EFFORT",
                actor == null ? "diagnosis" : actor));

        return ResponseEntity.ok(ApiResponse.ok(Map.of(
                "taskId", created.id(),
                "status", created.status().name(),
                "action", action.action(),
                "selector", created.targetSelector(),
                "message", "已生成任务（DRAFT），请走 计划 → 批准 → 执行"
        )));
    }
}
