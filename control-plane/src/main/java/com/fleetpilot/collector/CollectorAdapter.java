package com.fleetpilot.collector;

import com.fleetpilot.domain.Node;
import com.fleetpilot.domain.NodeSnapshot;

/**
 * 采集适配器。两条通道（SSH / 模拟 Agent）实现同一个出口，
 * 上层调度只认这个接口，不关心节点到底是什么形态。
 */
public interface CollectorAdapter {

    boolean supports(Node node);

    /**
     * 采集单个节点。实现**不得抛异常**：任何失败都应返回 reachable=false 的快照，
     * 否则调度层无法做「失败二分汇总」。
     */
    NodeSnapshot collect(Node node, long timeoutMs);
}
