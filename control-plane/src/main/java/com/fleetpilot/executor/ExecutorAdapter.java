package com.fleetpilot.executor;

import com.fleetpilot.domain.Node;
import com.fleetpilot.domain.Task;

import java.util.Map;

/**
 * 执行通道适配器 —— 与 M1 的 CollectorAdapter 完全对称。
 *
 * 采集是「读两条通道」，执行是「写两条通道」：
 *   CONTAINER → SshExecutor（真实 SSH，验证鉴权/超时/失败）
 *   SIMULATED → SimulatedExecutor（Agent HTTP）
 *
 * 价值：50 台里如果混进无法 SSH 的云托管服务，只需新增一个实现，编排层一行不改。
 */
public interface ExecutorAdapter {

    boolean supports(Node node);

    /** 变更前探针：判断能不能动、记录变更前状态。 */
    NodeProbe probe(Node node, long timeoutMs);

    /**
     * 执行一个白名单动作并验证结果。
     *
     * 实现约定：不抛异常。失败一律返回 success=false 的 ActionOutcome，
     * 让执行引擎能统一做二分汇总。
     */
    ActionOutcome execute(Node node, Task.Action action, Map<String, String> params, long timeoutMs);
}
