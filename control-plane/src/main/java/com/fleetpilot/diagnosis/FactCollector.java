package com.fleetpilot.diagnosis;

import com.fleetpilot.domain.Node;
import com.fleetpilot.domain.NodeSnapshot;
import com.fleetpilot.executor.ExecutorAdapter;
import com.fleetpilot.executor.NodeProbe;
import com.fleetpilot.registry.NodeRegistry;
import com.fleetpilot.store.NodeStore;
import com.fleetpilot.store.TaskStore;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 事实采集器：把「快照 + 变更历史 + 同组版本」整理成 facts[]。
 *
 * 这是 facts 的唯一来源 —— **模型不能往这里加东西**。
 * 每条事实带编号（F1、F2...），后续假设与结论都要引用这些编号，
 * 否则视为"无依据"并降级。
 */
@Component
public class FactCollector {

    private final NodeRegistry registry;
    private final NodeStore nodeStore;
    private final TaskStore taskStore;
    private final List<ExecutorAdapter> executors;

    public FactCollector(NodeRegistry registry, NodeStore nodeStore, TaskStore taskStore,
                         List<ExecutorAdapter> executors) {
        this.registry = registry;
        this.nodeStore = nodeStore;
        this.taskStore = taskStore;
        this.executors = executors;
    }

    public FactBundle collect(String nodeId, int changeWindowMinutes) {
        Node node = registry.find(nodeId).orElseThrow(() ->
                new IllegalArgumentException("节点不存在：" + nodeId));

        NodeSnapshot snapshot = nodeStore.latestSnapshot(nodeId).orElse(null);
        String version = probeVersion(node);

        List<Fact> facts = new ArrayList<>();
        int seq = 1;

        if (snapshot != null) {
            facts.add(Fact.of("F" + seq++, "APP_HEALTH",
                    snapshot.app() == null ? null : snapshot.app().healthStatus(), "snapshot"));
            facts.add(Fact.of("F" + seq++, "PORT_LISTENING",
                    isPortListening(snapshot), "snapshot"));
            facts.add(Fact.of("F" + seq++, "CPU_PCT",
                    snapshot.cpu() == null ? null : snapshot.cpu().usagePct(), "snapshot"));
            facts.add(Fact.of("F" + seq++, "RESP_MS",
                    snapshot.app() == null ? null : snapshot.app().respMs(), "snapshot"));
            facts.add(Fact.of("F" + seq++, "ERROR_COUNT_5M",
                    snapshot.logStats() == null ? null : snapshot.logStats().errorCount5m(), "snapshot"));
            facts.add(Fact.of("F" + seq++, "DISK_USED_PCT",
                    snapshot.disk() == null || snapshot.disk().isEmpty()
                            ? null : snapshot.disk().get(0).usedPct(), "snapshot"));
            facts.add(Fact.of("F" + seq++, "COLLECTED_AT", snapshot.collectedAt(), "snapshot"));
        }

        if (version != null) {
            facts.add(Fact.of("F" + seq++, "VERSION", version, "probe"));
        }

        List<Fact.Change> changes = taskStore.findRecentChanges(nodeId,
                OffsetDateTime.now().minusMinutes(changeWindowMinutes).toString());
        if (!changes.isEmpty()) {
            Fact.Change latest = changes.get(0);
            facts.add(Fact.of("F" + seq++, "RECENT_CHANGE",
                    latest.action() + " / " + latest.status() + " / " + latest.finishedAt(), "audit"));
        }

        int restartCount = countRecentRestarts(nodeId, 10);
        facts.add(Fact.of("F" + seq++, "RESTART_COUNT_10M", restartCount, "snapshot-history"));

        String peerMajority = majorityVersion(node);
        boolean drift = version != null && peerMajority != null && !version.equals(peerMajority);
        if (drift) {
            facts.add(Fact.of("F" + seq++, "VERSION_DRIFT",
                    version + " != " + peerMajority, "peer-compare"));
        }

        return new FactBundle(nodeId, snapshot, facts, changes, restartCount, drift, peerMajority);
    }

    private String probeVersion(Node node) {
        for (ExecutorAdapter adapter : executors) {
            if (adapter.supports(node)) {
                NodeProbe probe = adapter.probe(node, 3000);
                return probe.reachable() ? probe.version() : null;
            }
        }
        return null;
    }

    private boolean isPortListening(NodeSnapshot snapshot) {
        if (snapshot.ports() == null) {
            return false;
        }
        return snapshot.ports().stream().anyMatch(p -> p.port() != null && p.port() == 8081
                && "LISTEN".equalsIgnoreCase(p.state()));
    }

    /**
     * 统计最近 N 分钟内 UP→DOWN 的次数，作为「重启循环」的依据。
     * 快照是按时间倒序返回的，所以 newer 在前、older 在后。
     */
    private int countRecentRestarts(String nodeId, int minutes) {
        String floor = OffsetDateTime.now().minusMinutes(minutes).toString();
        List<NodeSnapshot> snapshots = nodeStore.recentSnapshots(nodeId, 60).stream()
                .filter(s -> s.collectedAt() != null && s.collectedAt().compareTo(floor) >= 0)
                .toList();
        int count = 0;
        for (int i = 0; i + 1 < snapshots.size(); i++) {
            String newer = snapshots.get(i).app() == null ? null : snapshots.get(i).app().healthStatus();
            String older = snapshots.get(i + 1).app() == null ? null : snapshots.get(i + 1).app().healthStatus();
            if ("DOWN".equalsIgnoreCase(newer) && "UP".equalsIgnoreCase(older)) {
                count++;
            }
        }
        return count;
    }

    /** 同组节点的多数版本，用于识别"灰度发了一半"。 */
    private String majorityVersion(Node node) {
        List<String> versions = new ArrayList<>();
        for (Node peer : registry.all()) {
            if (!node.groupName().equals(peer.groupName()) || peer.id().equals(node.id())) {
                continue;
            }
            Optional<NodeSnapshot> snapshot = nodeStore.latestSnapshot(peer.id());
            snapshot.ifPresent(s -> {
                if (s.app() != null && s.app().version() != null) {
                    versions.add(s.app().version());
                }
            });
            if (versions.size() >= 5) {
                break; // 抽样即可，不必扫全组
            }
        }
        if (versions.isEmpty()) {
            return null;
        }
        Map<String, Integer> counter = new HashMap<>();
        versions.forEach(v -> counter.merge(v, 1, Integer::sum));
        return counter.entrySet().stream()
                .max(Comparator.comparingInt(Map.Entry::getValue))
                .map(Map.Entry::getKey)
                .orElse(null);
    }
}
