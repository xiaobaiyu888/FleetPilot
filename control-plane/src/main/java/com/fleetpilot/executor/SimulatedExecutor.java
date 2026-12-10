package com.fleetpilot.executor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fleetpilot.config.FleetProperties;
import com.fleetpilot.domain.Node;
import com.fleetpilot.domain.Task;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * 模拟节点的执行通道：调用 node-sim 的变更接口。
 *
 * 与 SshExecutor 的区别只在「怎么下发动作」，
 * 探针结构（NodeProbe）与验证逻辑（等健康恢复 / 等版本生效）完全一致。
 */
@Component
public class SimulatedExecutor implements ExecutorAdapter {

    private static final Logger log = LoggerFactory.getLogger(SimulatedExecutor.class);

    private final FleetProperties props;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    public SimulatedExecutor(FleetProperties props) {
        this.props = props;
    }

    @Override
    public boolean supports(Node node) {
        return node.kind() == Node.Kind.SIMULATED;
    }

    private String baseUrl() {
        String base = props.nodes().simulated().baseUrl();
        return base.replaceAll("/+$", "");
    }

    @Override
    public NodeProbe probe(Node node, long timeoutMs) {
        try {
            JsonNode metrics = getJson("/node/" + node.id() + "/metrics", timeoutMs);
            JsonNode app = metrics.path("app");
            String health = app.path("healthStatus").asText(null);
            String version = app.path("version").asText(null);

            boolean portListening = false;
            int appPort = node.appPort() == null ? 8081 : node.appPort();
            for (JsonNode item : metrics.path("ports")) {
                if (item.path("port").asInt(-1) == appPort) {
                    portListening = true;
                    break;
                }
            }
            return new NodeProbe(true, health, version, portListening, null);
        } catch (Exception e) {
            log.debug("probe 失败 node={} reason={}", node.id(), e.toString());
            return NodeProbe.unreachable(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @Override
    public ActionOutcome execute(Node node, Task.Action action, Map<String, String> params, long timeoutMs) {
        NodeProbe before = probe(node, Math.min(timeoutMs, 5000));
        String beforeJson = toJson(before);
        if (!before.reachable()) {
            return ActionOutcome.fail("变更前探针失败：" + before.error(), beforeJson);
        }

        String expectVersion = null;
        try {
            switch (action) {
                case APP_RESTART -> postJson("/node/" + node.id() + "/restart",
                        "{\"downtimeSec\":2}", timeoutMs);
                case APP_STOP -> postJson("/node/" + node.id() + "/stop", "{}", timeoutMs);
                case VERSION_SET -> {
                    String version = params == null ? null : params.get("version");
                    if (version == null || !version.matches("^[A-Za-z0-9._-]{1,32}$")) {
                        return ActionOutcome.fail("版本号不合法（仅允许字母数字 . _ -，长度 ≤ 32）", beforeJson);
                    }
                    expectVersion = version;
                    postJson("/node/" + node.id() + "/version",
                            "{\"version\":\"" + version + "\"}", timeoutMs);
                    postJson("/node/" + node.id() + "/restart",
                            "{\"downtimeSec\":2}", timeoutMs);
                }
                default -> {
                    return ActionOutcome.fail("不支持的动作：" + action, beforeJson);
                }
            }
        } catch (Exception e) {
            return ActionOutcome.fail("执行失败：" + e.getClass().getSimpleName() + " " + e.getMessage(), beforeJson);
        }

        boolean wantDown = action == Task.Action.APP_STOP;
        long deadline = System.currentTimeMillis() + timeoutMs;
        NodeProbe after = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(700L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            after = probe(node, 3000);
            if (!after.reachable()) {
                continue;
            }
            if (wantDown) {
                if (!after.healthy() || Boolean.FALSE.equals(after.portListening())) {
                    break;
                }
            } else if (after.healthy() && (expectVersion == null || expectVersion.equals(after.version()))) {
                break;
            }
        }

        String afterJson = toJson(after);
        if (after == null || !after.reachable()) {
            return ActionOutcome.fail("验证阶段节点不可达", beforeJson);
        }
        if (wantDown) {
            return (!after.healthy() || Boolean.FALSE.equals(after.portListening()))
                    ? ActionOutcome.ok("应用已停止", beforeJson, afterJson, "APP_RESTART")
                    : ActionOutcome.fail("停止后应用仍在响应", beforeJson);
        }
        if (!after.healthy()) {
            return ActionOutcome.fail("重启后健康检查未通过（" + after.health() + "）", beforeJson);
        }
        if (expectVersion != null && !expectVersion.equals(after.version())) {
            return ActionOutcome.fail("版本未生效，期望 " + expectVersion + " 实际 " + after.version(), beforeJson);
        }
        String rollback = before.version() == null ? "APP_RESTART"
                : "VERSION_SET version=" + before.version();
        return ActionOutcome.ok("变更完成并验证通过", beforeJson, afterJson, rollback);
    }

    private JsonNode getJson(String path, long timeoutMs) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("agent HTTP " + response.statusCode());
        }
        return mapper.readTree(response.body());
    }

    private void postJson(String path, String body, long timeoutMs) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("agent HTTP " + response.statusCode() + " " + response.body());
        }
    }

    private String toJson(NodeProbe probe) {
        try {
            return probe == null ? null : mapper.writeValueAsString(probe);
        } catch (Exception e) {
            return null;
        }
    }
}
