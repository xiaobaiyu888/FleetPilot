package com.fleetpilot.collector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fleetpilot.domain.Node;
import com.fleetpilot.domain.NodeSnapshot;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 模拟节点采集通道：调用 node-sim 的 Agent HTTP 接口。
 *
 * 与 SshCollectorAdapter 的区别只在「怎么拿到数据」，拿到之后走同一份 toSnapshot 映射，
 * 因此两条通道的快照结构天然一致（由 SnapshotContractTest 校验）。
 */
@Component
public class SimulatedCollectorAdapter implements CollectorAdapter {

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    @Override
    public boolean supports(Node node) {
        return node.kind() == Node.Kind.SIMULATED;
    }

    @Override
    public NodeSnapshot collect(Node node, long timeoutMs) {
        String collectedAt = OffsetDateTime.now().toString();
        String base = node.host() == null ? "http://localhost:18080" : node.host();
        String url = base.replaceAll("/+$", "") + "/node/" + node.id() + "/metrics";
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return NodeSnapshot.unreachable(node.id(), collectedAt,
                        "agent returned HTTP " + response.statusCode());
            }
            return toSnapshot(node.id(), mapper.readTree(response.body()), collectedAt);
        } catch (Exception e) {
            return NodeSnapshot.unreachable(node.id(), collectedAt,
                    e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** 把 Agent 返回的 JSON 映射成统一快照。契约测试直接调用本方法。 */
    public static NodeSnapshot toSnapshot(String nodeId, JsonNode root, String collectedAt) {
        NodeSnapshot.OsInfo os = new NodeSnapshot.OsInfo(intOf(root, "os.uptimeSec"));
        NodeSnapshot.CpuInfo cpu = new NodeSnapshot.CpuInfo(
                dblOf(root, "cpu.usagePct"), dblOf(root, "cpu.load1"), intOf(root, "cpu.cores"));
        NodeSnapshot.MemInfo mem = new NodeSnapshot.MemInfo(
                intOf(root, "mem.totalMb"), intOf(root, "mem.usedMb"), intOf(root, "mem.freeMb"));

        List<NodeSnapshot.DiskInfo> disks = new ArrayList<>();
        for (JsonNode item : resolve(root, "disk")) {
            disks.add(new NodeSnapshot.DiskInfo(
                    strOf(item, "mount"), dblOf(item, "totalGb"),
                    dblOf(item, "usedGb"), dblOf(item, "usedPct")));
        }

        List<NodeSnapshot.ProcessInfo> processes = new ArrayList<>();
        for (JsonNode item : resolve(root, "processes")) {
            processes.add(new NodeSnapshot.ProcessInfo(
                    intOf(item, "pid"), strOf(item, "name"),
                    dblOf(item, "cpuPct"), dblOf(item, "memMb"), strOf(item, "state")));
        }

        List<NodeSnapshot.PortInfo> ports = new ArrayList<>();
        for (JsonNode item : resolve(root, "ports")) {
            ports.add(new NodeSnapshot.PortInfo(
                    intOf(item, "port"), strOf(item, "proto"),
                    strOf(item, "state"), intOf(item, "pid")));
        }

        NodeSnapshot.AppInfo app = new NodeSnapshot.AppInfo(
                strOf(root, "app.tomcatState"), strOf(root, "app.healthStatus"),
                intOf(root, "app.httpCode"), intOf(root, "app.respMs"),
                intOf(root, "app.jvmHeapUsedMb"), strOf(root, "app.version"));

        List<NodeSnapshot.LogEntry> logTail = new ArrayList<>();
        for (JsonNode item : resolve(root, "logTail")) {
            logTail.add(new NodeSnapshot.LogEntry(
                    strOf(item, "ts"), strOf(item, "level"),
                    strOf(item, "thread"), strOf(item, "logger"), strOf(item, "message")));
        }

        NodeSnapshot.LogStats stats = new NodeSnapshot.LogStats(
                intOf(root, "logStats.errorCount5m"),
                intOf(root, "logStats.warnCount5m"),
                intOf(root, "logStats.totalLines5m"));

        Integer reachableFlag = intOf(root, "reachable");
        boolean reachable = reachableFlag == null || reachableFlag != 0;

        return new NodeSnapshot(nodeId, collectedAt, reachable, intOf(root, "collectMs"),
                strOf(root, "error"), os, cpu, mem, disks, processes, ports, app, logTail, stats);
    }

    // ---------------------------------------------------------------- 取值辅助

    private static JsonNode resolve(JsonNode base, String dotted) {
        JsonNode current = base;
        for (String segment : dotted.split("\\.")) {
            if (current == null) {
                return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
            }
            current = current.path(segment);
        }
        return current;
    }

    private static boolean absent(JsonNode node) {
        return node == null || node.isMissingNode() || node.isNull();
    }

    private static Integer intOf(JsonNode base, String path) {
        JsonNode node = resolve(base, path);
        return absent(node) ? null : node.asInt();
    }

    private static Double dblOf(JsonNode base, String path) {
        JsonNode node = resolve(base, path);
        return absent(node) ? null : node.asDouble();
    }

    private static String strOf(JsonNode base, String path) {
        JsonNode node = resolve(base, path);
        return absent(node) ? null : node.asText();
    }
}
