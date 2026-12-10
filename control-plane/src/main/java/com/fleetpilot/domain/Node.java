package com.fleetpilot.domain;

import java.util.List;

/**
 * 节点。kind 决定使用哪条采集通道。
 *
 * @param id        逻辑节点 ID，形如 NODE_07；也是脱敏后对外暴露的唯一标识
 * @param host      容器节点为容器名，模拟节点为模拟器 base url
 * @param sshPort   仅 CONTAINER 有值
 * @param status    由最近一次采集结果推导
 */
public record Node(
        String id,
        String name,
        Kind kind,
        String groupName,
        String env,
        String role,
        String host,
        Integer sshPort,
        Integer appPort,
        Status status,
        List<String> tags
) {

    public enum Kind {
        CONTAINER, SIMULATED
    }

    public enum Status {
        UNKNOWN, UP, DEGRADED, DOWN
    }

    public Node withStatus(Status newStatus) {
        return new Node(id, name, kind, groupName, env, role, host, sshPort, appPort, newStatus, tags);
    }
}
