package com.fleetpilot.executor;

/**
 * 节点的「变更前状态探针」。
 *
 * 与 M1 的 NodeSnapshot 区别：快照面向监控（几十个指标），
 * 探针面向变更决策（只关心「能不能动、动了怎么验证」）。
 *
 * @param version       当前应用版本，VERSION_SET 的验证基准
 * @param portListening 应用端口是否在监听
 */
public record NodeProbe(
        boolean reachable,
        String health,
        String version,
        Boolean portListening,
        String error
) {

    public static NodeProbe unreachable(String error) {
        return new NodeProbe(false, null, null, null, error);
    }

    public boolean healthy() {
        return "UP".equalsIgnoreCase(health);
    }
}
