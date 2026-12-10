package com.fleetpilot.api;

import com.fleetpilot.config.FleetProperties;
import com.fleetpilot.domain.CollectOptions;
import com.fleetpilot.domain.CollectTask;
import com.fleetpilot.domain.Node;
import com.fleetpilot.domain.NodeSnapshot;
import com.fleetpilot.registry.NodeRegistry;
import com.fleetpilot.service.CollectService;
import com.fleetpilot.store.NodeStore;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * M1 对外 REST 接口。
 *
 * 约定：
 *  - /nodes 读内存注册表（实时状态最准）
 *  - /nodes/{id}/snapshots 读数据库（历史快照）
 *  - 所有写操作（采集、画像切换）都不直接改目标节点，只触发只读行为
 */
@RestController
@RequestMapping("/api/v1")
public class FleetApiController {

    private final NodeRegistry registry;
    private final CollectService collectService;
    private final NodeStore store;
    private final FleetProperties props;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    public FleetApiController(NodeRegistry registry, CollectService collectService,
                              NodeStore store, FleetProperties props) {
        this.registry = registry;
        this.collectService = collectService;
        this.store = store;
        this.props = props;
    }

    @GetMapping("/health")
    public ApiResponse health() {
        return ApiResponse.ok(Map.of(
                "status", "UP",
                "nodes", registry.size(),
                "app", "fleetpilot-control-plane"
        ));
    }

    @GetMapping("/nodes")
    public ApiResponse listNodes(@RequestParam(required = false) String group,
                                 @RequestParam(required = false) String role,
                                 @RequestParam(required = false) String status,
                                 @RequestParam(required = false) String kind) {
        List<Node> nodes = registry.all().stream()
                .filter(node -> group == null || group.isBlank() || group.equalsIgnoreCase(node.groupName()))
                .filter(node -> role == null || role.isBlank() || role.equalsIgnoreCase(node.role()))
                .filter(node -> status == null || status.isBlank() || status.equalsIgnoreCase(node.status().name()))
                .filter(node -> kind == null || kind.isBlank() || kind.equalsIgnoreCase(node.kind().name()))
                .toList();
        return ApiResponse.ok(Map.of("count", nodes.size(), "items", nodes));
    }

    @GetMapping("/nodes/{id}")
    public ResponseEntity<ApiResponse> getNode(@PathVariable String id) {
        return registry.find(id)
                .map(node -> ResponseEntity.ok(ApiResponse.ok(node)))
                .orElseGet(() -> ResponseEntity.status(404)
                        .body(ApiResponse.error(404, "node not found: " + id)));
    }

    @GetMapping("/nodes/{id}/snapshot/latest")
    public ResponseEntity<ApiResponse> latestSnapshot(@PathVariable String id) {
        return store.latestSnapshot(id)
                .map(snapshot -> ResponseEntity.ok(ApiResponse.ok(snapshot)))
                .orElseGet(() -> ResponseEntity.status(404)
                        .body(ApiResponse.error(404, "no snapshot for node: " + id)));
    }

    @GetMapping("/nodes/{id}/snapshots")
    public ApiResponse snapshots(@PathVariable String id,
                                 @RequestParam(defaultValue = "20") int limit) {
        List<NodeSnapshot> items = store.recentSnapshots(id, Math.max(1, Math.min(limit, 200)));
        return ApiResponse.ok(Map.of("nodeId", id, "count", items.size(), "items", items));
    }

    @PostMapping("/collect")
    public ApiResponse collect(@RequestBody(required = false) CollectOptions options) {
        CollectTask task = collectService.collect(options == null ? CollectOptions.defaults() : options);
        return ApiResponse.ok(task);
    }

    @GetMapping("/collect/{taskId}")
    public ResponseEntity<ApiResponse> getTask(@PathVariable String taskId) {
        return collectService.findTask(taskId)
                .map(task -> ResponseEntity.ok(ApiResponse.ok(task)))
                .orElseGet(() -> ResponseEntity.status(404)
                        .body(ApiResponse.error(404, "task not found: " + taskId)));
    }

    /**
     * 透传故障画像到模拟器。控制面本身不保存画像状态，
     * 避免"两处都记一份、谁对不知道"的问题。
     */
    @PostMapping("/sim/nodes/{id}/profile")
    public ResponseEntity<ApiResponse> setProfile(@PathVariable String id,
                                                  @RequestBody Map<String, String> body) {
        String profile = body == null ? null : body.get("profile");
        if (profile == null || profile.isBlank()) {
            return ResponseEntity.badRequest().body(ApiResponse.error(400, "profile is required"));
        }
        String base = props.nodes().simulated().baseUrl().replaceAll("/+$", "");
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/node/" + id + "/profile"))
                    .timeout(Duration.ofSeconds(3))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"profile\":\"" + profile + "\"}"))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return ResponseEntity.status(response.statusCode())
                        .body(ApiResponse.error(response.statusCode(), response.body()));
            }
            return ResponseEntity.ok(ApiResponse.ok(Map.of("nodeId", id, "profile", profile)));
        } catch (Exception e) {
            return ResponseEntity.status(502)
                    .body(ApiResponse.error(502, "simulator unreachable: " + e.getMessage()));
        }
    }
}
