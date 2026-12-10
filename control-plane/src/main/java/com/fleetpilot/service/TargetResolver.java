package com.fleetpilot.service;

import com.fleetpilot.domain.Node;
import com.fleetpilot.registry.NodeRegistry;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 目标节点解析：把选择器表达式翻译成节点列表。
 *
 * 采集与编排必须共用同一套选择器语义 —— 否则会出现「采集选中 8 台、变更却动了 9 台」
 * 这种极难排查的问题。所以这部分被抽成独立组件，两边都调它。
 *
 * 支持的极简语法：
 *   group=area AND role=app      多条件与
 *   role=app,db                  单条件内逗号表示或
 *   id=NODE_03,NODE_04           按 ID 精确指定（重跑失败节点时用这个）
 */
@Component
public class TargetResolver {

    private final NodeRegistry registry;

    public TargetResolver(NodeRegistry registry) {
        this.registry = registry;
    }

    public List<Node> resolve(String selector, List<String> nodeIds) {
        if (nodeIds != null && !nodeIds.isEmpty()) {
            List<Node> result = new ArrayList<>(nodeIds.size());
            for (String id : nodeIds) {
                registry.find(id).ifPresent(result::add);
            }
            return result;
        }
        if (selector == null || selector.isBlank()) {
            return registry.all();
        }
        List<Node> result = new ArrayList<>();
        for (Node node : registry.all()) {
            if (matches(node, selector)) {
                result.add(node);
            }
        }
        return result;
    }

    public boolean matches(Node node, String selector) {
        for (String clause : selector.split("(?i)\\s+and\\s+")) {
            int eq = clause.indexOf('=');
            if (eq < 0) {
                continue;
            }
            String key = clause.substring(0, eq).trim().toLowerCase();
            String[] values = clause.substring(eq + 1).trim().split(",");
            boolean hit = false;
            for (String value : values) {
                if (matchesField(node, key, value.trim())) {
                    hit = true;
                    break;
                }
            }
            if (!hit) {
                return false;
            }
        }
        return true;
    }

    private boolean matchesField(Node node, String key, String value) {
        return switch (key) {
            case "group", "groupname" -> value.equalsIgnoreCase(node.groupName());
            case "role" -> value.equalsIgnoreCase(node.role());
            case "env" -> value.equalsIgnoreCase(node.env());
            case "kind" -> value.equalsIgnoreCase(node.kind().name());
            case "status" -> value.equalsIgnoreCase(node.status().name());
            case "id" -> value.equalsIgnoreCase(node.id());
            case "tag" -> node.tags().stream().anyMatch(t -> t.equalsIgnoreCase(value));
            default -> false;
        };
    }
}
