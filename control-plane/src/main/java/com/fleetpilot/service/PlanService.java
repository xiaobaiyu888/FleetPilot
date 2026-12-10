package com.fleetpilot.service;

import com.fleetpilot.domain.Node;
import com.fleetpilot.domain.Plan;
import com.fleetpilot.domain.Task;
import com.fleetpilot.executor.ExecutorAdapter;
import com.fleetpilot.executor.NodeProbe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 计划生成（dry-run）。
 *
 * 铁律：本类**不做任何写操作**。它只调用探针（读）+ 计算，产出给人看的计划。
 * 验证方式：规划前后各采一次快照，对比应完全一致。
 */
@Service
public class PlanService {

    private static final Logger log = LoggerFactory.getLogger(PlanService.class);
    private static final DateTimeFormatter PLAN_ID_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS");

    /** 单节点变更 + 验证的经验耗时，用于估算总时长。 */
    private static final long PER_NODE_ESTIMATE_MS = 7000L;

    private final TargetResolver resolver;
    private final List<ExecutorAdapter> executors;

    public PlanService(TargetResolver resolver, List<ExecutorAdapter> executors) {
        this.resolver = resolver;
        this.executors = executors;
    }

    public Plan generate(Task task, Map<String, String> params) {
        List<Node> targets = resolver.resolve(task.targetSelector(), null);
        List<Plan.Item> items = new ArrayList<>(targets.size());
        List<String> warnings = new ArrayList<>();
        int unhealthy = 0;
        int blocked = 0;

        String targetVersion = params == null ? null : params.get("version");

        for (Node node : targets) {
            ExecutorAdapter adapter = adapterFor(node);
            if (adapter == null) {
                items.add(new Plan.Item(node.id(),
                        new Plan.CurrentState("UNKNOWN", null, null, false),
                        "跳过", "无可用执行通道", Plan.RiskLevel.HIGH.name(), "无",
                        true, "没有匹配的执行适配器"));
                blocked++;
                continue;
            }

            NodeProbe probe = adapter.probe(node, 3000);
            Plan.CurrentState state = new Plan.CurrentState(
                    probe.health(), probe.version(), probe.portListening(), probe.reachable());

            boolean isBlocked = false;
            String blockReason = null;
            if (!probe.reachable()) {
                isBlocked = true;
                blockReason = "执行通道不可达：" + probe.error();
            } else if (task.action() == Task.Action.VERSION_SET
                    && targetVersion != null && targetVersion.equals(probe.version())) {
                isBlocked = true;
                blockReason = "已是目标版本 " + targetVersion + "，无需变更";
            }

            if (!probe.healthy() && probe.reachable()) {
                unhealthy++;
            }
            if (isBlocked) {
                blocked++;
            }

            items.add(new Plan.Item(node.id(), state,
                    willDo(task.action(), targetVersion),
                    expectedEffect(task.action(), targetVersion),
                    riskOf(task.action()).name(),
                    rollbackOf(task.action(), probe.version()),
                    isBlocked, blockReason));
        }

        if (blocked > 0) {
            warnings.add(blocked + " 个节点前置条件不满足，已标记 blocked，执行时将被跳过");
        }
        if (unhealthy > 0) {
            warnings.add(unhealthy + " 个节点当前不健康，变更结果可能无法验证，请确认是否继续");
        }
        if (targets.isEmpty()) {
            warnings.add("选择器没有匹配到任何节点");
        }

        int concurrency = Math.max(1, task.concurrency());
        long batches = (long) Math.ceil(items.size() / (double) concurrency);
        long estimated = batches * PER_NODE_ESTIMATE_MS;

        String planId = "p-" + PLAN_ID_FORMAT.format(java.time.LocalDateTime.now());
        log.info("生成计划 plan={} task={} action={} targets={} blocked={}",
                planId, task.id(), task.action(), items.size(), blocked);

        return new Plan(planId, task.id(), task.action(),
                overallRisk(task.action()).name(), OffsetDateTime.now().toString(),
                estimated, items, warnings);
    }

    private String willDo(Task.Action action, String version) {
        return switch (action) {
            case APP_RESTART -> "重启应用桩（kill 进程后由守护循环拉起）";
            case VERSION_SET -> "写入 /app/runtime.properties 的 version=" + version + "，然后重启应用";
            case APP_STOP -> "停止应用桩并挂起守护循环（写入 /app/.hold 标记）";
        };
    }

    private String expectedEffect(Task.Action action, String version) {
        return switch (action) {
            case APP_RESTART -> "应用中断约 2-3 秒，期间健康检查失败；重启后应恢复 UP";
            case VERSION_SET -> "应用中断约 2-3 秒；重启后版本应变为 " + version + " 且健康恢复";
            case APP_STOP -> "应用将持续不可用，直到执行 APP_RESTART";
        };
    }

    private Plan.RiskLevel riskOf(Task.Action action) {
        return switch (action) {
            case APP_RESTART -> Plan.RiskLevel.LOW;
            case VERSION_SET -> Plan.RiskLevel.MEDIUM;
            case APP_STOP -> Plan.RiskLevel.HIGH;
        };
    }

    private Plan.RiskLevel overallRisk(Task.Action action) {
        return riskOf(action);
    }

    private String rollbackOf(Task.Action action, String currentVersion) {
        return switch (action) {
            case APP_RESTART -> "再次执行 APP_RESTART";
            case VERSION_SET -> currentVersion == null ? "再次重启应用"
                    : "VERSION_SET version=" + currentVersion + "（变更前版本）";
            case APP_STOP -> "APP_RESTART";
        };
    }

    private ExecutorAdapter adapterFor(Node node) {
        for (ExecutorAdapter adapter : executors) {
            if (adapter.supports(node)) {
                return adapter;
            }
        }
        return null;
    }
}
