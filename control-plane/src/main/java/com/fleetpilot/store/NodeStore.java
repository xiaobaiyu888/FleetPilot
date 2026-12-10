package com.fleetpilot.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fleetpilot.domain.CollectTask;
import com.fleetpilot.domain.Node;
import com.fleetpilot.domain.NodeSnapshot;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 节点与快照的持久化（SQLite）。
 *
 * 快照采用「标量列 + raw_json 全量」的混合存储：
 *  - 标量列供列表查询与过滤，避免解析 JSON；
 *  - raw_json 保留完整契约，M2/M3 需要更多字段时不用改表。
 */
@Repository
public class NodeStore {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public NodeStore(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    // ---------------------------------------------------------------- 节点

    public void upsertNodes(List<Node> nodes) {
        String now = OffsetDateTime.now().toString();
        for (Node node : nodes) {
            jdbc.update("""
                            INSERT INTO node (id, name, kind, group_name, env, role, host, ssh_port, app_port, status, created_at)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            ON CONFLICT(id) DO UPDATE SET
                              name = excluded.name,
                              kind = excluded.kind,
                              group_name = excluded.group_name,
                              env = excluded.env,
                              role = excluded.role,
                              host = excluded.host,
                              ssh_port = excluded.ssh_port,
                              app_port = excluded.app_port
                            """,
                    node.id(), node.name(), node.kind().name(), node.groupName(), node.env(),
                    node.role(), node.host(), node.sshPort(), node.appPort(), node.status().name(), now);

            jdbc.update("DELETE FROM node_tag WHERE node_id = ?", node.id());
            for (String tag : node.tags()) {
                jdbc.update("INSERT OR IGNORE INTO node_tag (node_id, tag) VALUES (?, ?)", node.id(), tag);
            }
        }
    }

    public void updateStatus(String nodeId, String status) {
        jdbc.update("UPDATE node SET status = ? WHERE id = ?", status, nodeId);
    }

    public List<Node> findNodes(String group, String role, String status, String kind) {
        StringBuilder sql = new StringBuilder("SELECT * FROM node WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (group != null && !group.isBlank()) {
            sql.append(" AND group_name = ?");
            args.add(group);
        }
        if (role != null && !role.isBlank()) {
            sql.append(" AND role = ?");
            args.add(role);
        }
        if (status != null && !status.isBlank()) {
            sql.append(" AND status = ?");
            args.add(status.toUpperCase());
        }
        if (kind != null && !kind.isBlank()) {
            sql.append(" AND kind = ?");
            args.add(kind.toUpperCase());
        }
        sql.append(" ORDER BY id");

        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), args.toArray());
        Set<String> ids = rows.stream().map(r -> (String) r.get("id")).collect(Collectors.toCollection(LinkedHashSet::new));
        Map<String, List<String>> tags = loadTags(ids);

        List<Node> result = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            String id = (String) row.get("id");
            result.add(mapNode(row, tags.getOrDefault(id, List.of())));
        }
        return result;
    }

    public Optional<Node> findNode(String id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM node WHERE id = ?", id);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = rows.get(0);
        return Optional.of(mapNode(row, loadTags(List.of(id)).getOrDefault(id, List.of())));
    }

    private Map<String, List<String>> loadTags(java.util.Collection<String> ids) {
        Map<String, List<String>> result = new HashMap<>();
        if (ids.isEmpty()) {
            return result;
        }
        String placeholders = ids.stream().map(x -> "?").collect(Collectors.joining(","));
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT node_id, tag FROM node_tag WHERE node_id IN (" + placeholders + ")", ids.toArray());
        for (Map<String, Object> row : rows) {
            result.computeIfAbsent((String) row.get("node_id"), k -> new ArrayList<>())
                    .add((String) row.get("tag"));
        }
        return result;
    }

    private Node mapNode(Map<String, Object> row, List<String> tags) {
        return new Node(
                (String) row.get("id"),
                (String) row.get("name"),
                Node.Kind.valueOf((String) row.get("kind")),
                (String) row.get("group_name"),
                (String) row.get("env"),
                (String) row.get("role"),
                (String) row.get("host"),
                toInteger(row.get("ssh_port")),
                toInteger(row.get("app_port")),
                Node.Status.valueOf((String) row.get("status")),
                tags);
    }

    // ---------------------------------------------------------------- 快照

    public void saveSnapshot(NodeSnapshot snapshot) {
        String json;
        try {
            json = mapper.writeValueAsString(snapshot);
        } catch (Exception e) {
            json = null;
        }
        NodeSnapshot.AppInfo app = snapshot.app();
        jdbc.update("""
                        INSERT OR REPLACE INTO snapshot
                        (id, node_id, collected_at, reachable, cpu_pct, mem_used_mb, disk_used_pct,
                         tomcat_state, health_status, http_code, resp_ms, error_count_5m, warn_count_5m, collect_ms, raw_json)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                UUID.randomUUID().toString(),
                snapshot.nodeId(),
                snapshot.collectedAt(),
                snapshot.reachable() ? 1 : 0,
                snapshot.cpu() == null ? null : snapshot.cpu().usagePct(),
                snapshot.mem() == null ? null : snapshot.mem().usedMb(),
                snapshot.disk().isEmpty() ? null : snapshot.disk().get(0).usedPct(),
                app == null ? null : app.tomcatState(),
                app == null ? null : app.healthStatus(),
                app == null ? null : app.httpCode(),
                app == null ? null : app.respMs(),
                snapshot.logStats() == null ? null : snapshot.logStats().errorCount5m(),
                snapshot.logStats() == null ? null : snapshot.logStats().warnCount5m(),
                snapshot.collectMs(),
                json);
    }

    public Optional<NodeSnapshot> latestSnapshot(String nodeId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT raw_json FROM snapshot WHERE node_id = ? ORDER BY collected_at DESC LIMIT 1", nodeId);
        return readSnapshot(rows);
    }

    public List<NodeSnapshot> recentSnapshots(String nodeId, int limit) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT raw_json FROM snapshot WHERE node_id = ? ORDER BY collected_at DESC LIMIT ?", nodeId, limit);
        List<NodeSnapshot> result = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Object json = row.get("raw_json");
            if (json != null) {
                try {
                    result.add(mapper.readValue((String) json, NodeSnapshot.class));
                } catch (Exception ignored) {
                    // 单条脏数据不影响整体查询
                }
            }
        }
        return result;
    }

    private Optional<NodeSnapshot> readSnapshot(List<Map<String, Object>> rows) {
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Object json = rows.get(0).get("raw_json");
        if (json == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(mapper.readValue((String) json, NodeSnapshot.class));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    // ---------------------------------------------------------------- 任务

    public void saveTask(CollectTask task) {
        jdbc.update("""
                        INSERT OR REPLACE INTO collect_task
                        (id, selector, status, total, ok, failed, elapsed_ms, started_at, finished_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                task.taskId(), task.selector(), task.status(), task.total(), task.ok(),
                task.failed(), task.elapsedMs(), task.startedAt(), task.finishedAt());
    }

    public Optional<CollectTask> findTask(String taskId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM collect_task WHERE id = ?", taskId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = rows.get(0);
        return Optional.of(new CollectTask(
                (String) row.get("id"),
                (String) row.get("selector"),
                (String) row.get("status"),
                toInteger(row.get("total")),
                toInteger(row.get("ok")),
                toInteger(row.get("failed")),
                row.get("elapsed_ms") == null ? 0L : ((Number) row.get("elapsed_ms")).longValue(),
                (String) row.get("started_at"),
                (String) row.get("finished_at"),
                List.of()));
    }

    private static Integer toInteger(Object value) {
        return value == null ? null : ((Number) value).intValue();
    }
}
