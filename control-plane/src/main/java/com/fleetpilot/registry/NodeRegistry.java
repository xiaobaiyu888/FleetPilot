package com.fleetpilot.registry;

import com.fleetpilot.config.FleetProperties;
import com.fleetpilot.domain.Node;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 节点注册表：启动时根据配置自动生成节点清单，不接受手工录入。
 *
 * 混合仿真的两类节点在此统一编号：
 *   CONTAINER  → NODE_01..NODE_06   （走 SSH）
 *   SIMULATED  → NODE_07..NODE_50   （走 Agent HTTP）
 */
@Component
public class NodeRegistry {

    private static final String[] GROUPS = {"area", "ops", "core"};
    private static final String[] ROLES = {"app", "app", "app", "db", "gateway", "app"};

    private final Map<String, Node> nodes = new LinkedHashMap<>();

    public NodeRegistry(FleetProperties props) {
        registerContainers(props.nodes().containers());
        registerSimulated(props.nodes().simulated());
    }

    private void registerContainers(List<FleetProperties.ContainerNode> containers) {
        if (containers == null) {
            return;
        }
        for (FleetProperties.ContainerNode item : containers) {
            String id = String.format("NODE_%02d", item.index());
            nodes.put(id, newNode(id, "app-" + String.format("%02d", item.index()),
                    Node.Kind.CONTAINER, item.index(), item.host(), item.sshPort(), item.appPort()));
        }
    }

    private void registerSimulated(FleetProperties.Simulated simulated) {
        if (simulated == null || simulated.count() <= 0) {
            return;
        }
        int end = simulated.startIndex() + simulated.count();
        for (int index = simulated.startIndex(); index < end; index++) {
            String id = String.format("NODE_%02d", index);
            nodes.put(id, newNode(id, "app-sim-" + String.format("%02d", index),
                    Node.Kind.SIMULATED, index, simulated.baseUrl(), null, 8081));
        }
    }

    private Node newNode(String id, String name, Node.Kind kind, int index,
                         String host, Integer sshPort, Integer appPort) {
        String group = GROUPS[index % GROUPS.length];
        String role = ROLES[index % ROLES.length];
        List<String> tags = new ArrayList<>(List.of(
                "env:sim", "group:" + group, "role:" + role, "kind:" + kind.name().toLowerCase()));
        return new Node(id, name, kind, group, "sim", role, host, sshPort, appPort,
                Node.Status.UNKNOWN, List.copyOf(tags));
    }

    public List<Node> all() {
        return List.copyOf(nodes.values());
    }

    public Optional<Node> find(String id) {
        return Optional.ofNullable(nodes.get(id));
    }

    public void updateStatus(String nodeId, Node.Status status) {
        Node current = nodes.get(nodeId);
        if (current != null) {
            nodes.put(nodeId, current.withStatus(status));
        }
    }

    public int size() {
        return nodes.size();
    }
}
