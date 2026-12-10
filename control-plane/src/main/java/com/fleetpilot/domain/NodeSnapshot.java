package com.fleetpilot.domain;

import java.util.List;

/**
 * 节点快照 —— 全系统唯一的数据契约。
 *
 * 设计要点：
 * 1. 两条采集通道（SSH / 模拟 Agent）必须产出**字段完全一致**的结构，由
 *    SnapshotContractTest 兜住，任何一方加字段都必须同步。
 * 2. 采集失败时仍返回对象（reachable=false + error），不抛异常给调度层，
 *    这样 M2 的「失败二分汇总」可以直接按对象聚合。
 * 3. 字段缺失一律用 null 占位，不省略键，避免下游做存在性判断。
 */
public record NodeSnapshot(
        String nodeId,
        String collectedAt,
        boolean reachable,
        Integer collectMs,
        String error,
        OsInfo os,
        CpuInfo cpu,
        MemInfo mem,
        List<DiskInfo> disk,
        List<ProcessInfo> processes,
        List<PortInfo> ports,
        AppInfo app,
        List<LogEntry> logTail,
        LogStats logStats
) {

    public record OsInfo(Integer uptimeSec) {
    }

    public record CpuInfo(Double usagePct, Double load1, Integer cores) {
    }

    public record MemInfo(Integer totalMb, Integer usedMb, Integer freeMb) {
    }

    public record DiskInfo(String mount, Double totalGb, Double usedGb, Double usedPct) {
    }

    public record ProcessInfo(Integer pid, String name, Double cpuPct, Double memMb, String state) {
    }

    public record PortInfo(Integer port, String proto, String state, Integer pid) {
    }

    public record AppInfo(String tomcatState, String healthStatus, Integer httpCode, Integer respMs,
                          Integer jvmHeapUsedMb, String version) {
    }

    public record LogEntry(String ts, String level, String thread, String logger, String message) {
    }

    public record LogStats(Integer errorCount5m, Integer warnCount5m, Integer totalLines5m) {
    }

    /** 采集失败时的标准返回：字段齐全、可序列化、可聚合。 */
    public static NodeSnapshot unreachable(String nodeId, String collectedAt, String error) {
        return new NodeSnapshot(
                nodeId, collectedAt, false, null, error,
                new OsInfo(null), new CpuInfo(null, null, null), new MemInfo(null, null, null),
                List.of(), List.of(), List.of(),
                new AppInfo(null, null, null, null, null, null),
                List.of(), new LogStats(null, null, null)
        );
    }

    /** 由快照推导节点状态，避免两处各写一套判断。 */
    public Node.Status toNodeStatus() {
        if (!reachable) {
            return Node.Status.DOWN;
        }
        String health = app == null ? null : app.healthStatus();
        if (health == null) {
            return Node.Status.UNKNOWN;
        }
        return switch (health.toUpperCase()) {
            case "UP" -> Node.Status.UP;
            case "DEGRADED" -> Node.Status.DEGRADED;
            default -> Node.Status.DOWN;
        };
    }
}
