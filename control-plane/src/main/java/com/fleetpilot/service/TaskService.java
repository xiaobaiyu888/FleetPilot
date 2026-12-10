package com.fleetpilot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fleetpilot.api.TaskRequest;
import com.fleetpilot.domain.Node;
import com.fleetpilot.domain.NodeExecution;
import com.fleetpilot.domain.Plan;
import com.fleetpilot.domain.Task;
import com.fleetpilot.domain.TaskDiff;
import com.fleetpilot.executor.ActionOutcome;
import com.fleetpilot.executor.ExecutorAdapter;
import com.fleetpilot.executor.NodeProbe;
import com.fleetpilot.registry.NodeRegistry;
import com.fleetpilot.store.TaskStore;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 任务编排服务：创建 → 计划 → 批准 → 执行 → 重跑失败。
 *
 * 两条不可绕过的红线：
 * 1. **没有 APPROVED 就不能执行**。这里用状态机硬校验，不是流程约定。
 * 2. **执行按批进行，批内并发**。批大小 = 任务并发度，因此「任一时刻 RUNNING 的节点数 ≤ 并发度」
 *    是可以被审计记录验证的硬事实。
 *
 * 幂等：每个节点的执行记录以 (taskId, nodeId) 为主键，状态落库。
 * 已 SUCCEEDED 的节点再次进入执行流程时直接返回，attempt 不增加。
 */
@Service
public class TaskService {

    private static final Logger log = LoggerFactory.getLogger(TaskService.class);
    private static final DateTimeFormatter ID_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS");
    private static final String VERSION_PATTERN = "^[A-Za-z0-9._-]{1,32}$";

    private final TaskStore store;
    private final PlanService planService;
    private final TargetResolver resolver;
    private final NodeRegistry registry;
    private final List<ExecutorAdapter> executors;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ExecutorService workers;

    public TaskService(TaskStore store, PlanService planService, TargetResolver resolver,
                       NodeRegistry registry, List<ExecutorAdapter> executors) {
        this.store = store;
        this.planService = planService;
        this.resolver = resolver;
        this.registry = registry;
        this.executors = executors;
        AtomicInteger seq = new AtomicInteger();
        this.workers = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "apply-worker-" + seq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    public void shutdown() {
        workers.shutdownNow();
    }

    // ---------------------------------------------------------------- 创建

    public Task create(TaskRequest request) {
        if (request == null || request.action() == null) {
            throw new IllegalArgumentException("action is required");
        }
        Task.Action action = Task.Action.of(request.action());
        if (action == null) {
            throw new IllegalArgumentException("不支持的 action：" + request.action());
        }
        Map<String, String> params = request.params() == null ? Map.of() : request.params();
        validateParams(action, params);

        String id = "t-" + ID_FORMAT.format(LocalDateTime.now());
        Task task = new Task(id,
                request.name() == null || request.name().isBlank() ? action.name() : request.name(),
                action, toJson(params), request.targetSelector(),
                request.concurrencyOrDefault(), request.timeoutOrDefault(),
                Task.FailurePolicy.of(request.failurePolicy()),
                Task.Status.DRAFT,
                defaultActor(request.createdBy()), OffsetDateTime.now().toString(),
                null, null, null, null, null);
        store.save(task);
        store.audit(task.id(), task.createdBy(), "CREATED",
                "action=" + action + " selector=" + request.targetSelector());
        return task;
    }

    private void validateParams(Task.Action action, Map<String, String> params) {
        if (action == Task.Action.VERSION_SET) {
            String version = params.get("version");
            if (version == null || !version.matches(VERSION_PATTERN)) {
                throw new IllegalArgumentException("VERSION_SET 需要合法 version（字母数字 . _ -，长度 ≤ 32）");
            }
        }
    }

    // ---------------------------------------------------------------- 计划

    public Plan plan(String taskId) {
        Task task = require(taskId);
        if (task.status() != Task.Status.DRAFT && task.status() != Task.Status.PLANNED) {
            throw new IllegalStateException("当前状态 " + task.status() + " 不允许重新规划");
        }
        Plan plan = planService.generate(task, parseParams(task.paramsJson()));
        Task updated = task.withPlan(plan.planId(), toJson(plan));
        store.save(updated);

        List<String> nodeIds = plan.items().stream().map(Plan.Item::nodeId).toList();
        store.initExecutions(taskId, nodeIds);
        store.audit(taskId, task.createdBy(), "PLANNED",
                "plan=" + plan.planId() + " targets=" + plan.items().size()
                        + " blocked=" + plan.blockedCount() + " risk=" + plan.riskLevel());
        return plan;
    }

    // ---------------------------------------------------------------- 批准

    public Task approve(String taskId, String approver) {
        Task task = require(taskId);
        if (task.status() != Task.Status.PLANNED) {
            throw new IllegalStateException("只有 PLANNED 状态的任务可以批准，当前：" + task.status());
        }
        Task approved = task.withApproval(defaultActor(approver), OffsetDateTime.now().toString());
        store.save(approved);
        store.audit(taskId, approved.approvedBy(), "APPROVED", "plan=" + task.planId());
        return approved;
    }

    public Task reject(String taskId, String actor, String reason) {
        Task task = require(taskId);
        if (task.status() != Task.Status.PLANNED) {
            throw new IllegalStateException("只有 PLANNED 状态的任务可以驳回，当前：" + task.status());
        }
        Task rejected = task.withStatus(Task.Status.REJECTED);
        store.save(rejected);
        store.audit(taskId, defaultActor(actor), "REJECTED", reason == null ? "" : reason);
        return rejected;
    }

    // ---------------------------------------------------------------- 执行

    /**
     * 执行任务（异步）。立即返回，进度通过 GET /tasks/{id} 轮询。
     *
     * 允许两种入口：
     *  - APPROVED：首次执行
     *  - FINISHED / ABORTED：续跑。此时已 SUCCEEDED 的节点会被跳过（幂等），
     *    只补做 FAILED / PENDING / SKIPPED 的节点。
     *    「续跑」不算绕过批准 —— 该任务已经过批准闸门，且审计里会记 RESUME 事件。
     */
    public Task execute(String taskId, String actor) {
        Task task = require(taskId);
        boolean resume = task.status() == Task.Status.FINISHED
                || task.status() == Task.Status.ABORTED;
        if (task.status() != Task.Status.APPROVED && !resume) {
            throw new IllegalStateException("任务必须先批准才能执行，当前：" + task.status());
        }
        Plan plan = parsePlan(task.planJson());
        if (plan == null || !plan.hasExecutableItems()) {
            throw new IllegalStateException("计划中没有可执行节点（全部被 blocked）");
        }

        Task running = task.withStatus(Task.Status.RUNNING);
        store.save(running);
        store.audit(taskId, defaultActor(actor), resume ? "RESUMED" : "EXECUTED",
                "policy=" + task.failurePolicy() + " concurrency=" + task.concurrency());

        workers.submit(() -> runTask(running, plan));
        return running;
    }

    private void runTask(Task task, Plan plan) {
        Map<String, String> params = parseParams(task.paramsJson());
        int concurrency = Math.max(1, task.concurrency());
        boolean aborted = false;

        List<Plan.Item> items = plan.items();
        for (int index = 0; index < items.size(); index += concurrency) {
            if (aborted) {
                break;
            }
            List<Plan.Item> batch = items.subList(index, Math.min(index + concurrency, items.size()));
            List<Future<?>> futures = new ArrayList<>(batch.size());
            for (Plan.Item item : batch) {
                if (item.blocked()) {
                    store.saveExecution(NodeExecution.pending(task.id(), item.nodeId())
                            .skipped(OffsetDateTime.now().toString(), item.blockReason()));
                    continue;
                }
                futures.add(workers.submit(() -> runOne(task, item.nodeId(), params)));
            }
            for (Future<?> future : futures) {
                try {
                    future.get();
                } catch (Exception e) {
                    log.warn("节点执行任务异常：{}", e.toString());
                }
            }

            if (task.failurePolicy() == Task.FailurePolicy.ABORT_ON_FAILURE && hasFailure(task.id())) {
                aborted = true;
                skipRemaining(task.id(), items, index + concurrency,
                        "策略 ABORT_ON_FAILURE：前序节点失败，已中止");
            }
        }

        Map<String, Integer> counts = store.countByStatus(task.id());
        Task finished = task.withStatus(aborted ? Task.Status.ABORTED : Task.Status.FINISHED);
        store.save(finished);
        store.audit(task.id(), task.approvedBy(), aborted ? "ABORTED" : "FINISHED",
                "succeeded=" + counts.getOrDefault("SUCCEEDED", 0)
                        + " failed=" + counts.getOrDefault("FAILED", 0)
                        + " skipped=" + counts.getOrDefault("SKIPPED", 0));
        log.info("任务结束 task={} status={} counts={}", task.id(), finished.status(), counts);
    }

    private void runOne(Task task, String nodeId, Map<String, String> params) {
        Node node = registry.find(nodeId).orElse(null);
        if (node == null) {
            store.saveExecution(NodeExecution.pending(task.id(), nodeId)
                    .skipped(OffsetDateTime.now().toString(), "节点不存在"));
            return;
        }

        Optional<NodeExecution> existing = store.findExecution(task.id(), nodeId);
        if (existing.isPresent() && existing.get().status() == NodeExecution.Status.SUCCEEDED) {
            // 幂等：已成功的节点不再执行，attempt 保持不变
            return;
        }
        ExecutorAdapter adapter = adapterFor(node);
        if (adapter == null) {
            store.saveExecution(NodeExecution.pending(task.id(), nodeId)
                    .skipped(OffsetDateTime.now().toString(), "没有可用的执行通道"));
            return;
        }

        int attempt = existing.map(NodeExecution::attempt).orElse(0);
        int maxAttempts = task.failurePolicy() == Task.FailurePolicy.RETRY ? 3 : 1;
        String startedAt = OffsetDateTime.now().toString();
        ActionOutcome outcome = null;

        for (int i = 0; i < maxAttempts; i++) {
            attempt++;
            store.saveExecution(new NodeExecution(task.id(), nodeId, NodeExecution.Status.RUNNING,
                    attempt, startedAt, null, null, null, null, null));
            outcome = adapter.execute(node, task.action(), params, task.timeoutMs());
            if (outcome.success()) {
                break;
            }
            if (i < maxAttempts - 1) {
                log.info("节点 {} 第 {} 次执行失败，重试中：{}", nodeId, attempt, outcome.message());
            }
        }

        String finishedAt = OffsetDateTime.now().toString();
        if (outcome != null && outcome.success()) {
            store.saveExecution(new NodeExecution(task.id(), nodeId, NodeExecution.Status.SUCCEEDED,
                    attempt, startedAt, finishedAt, outcome.message(),
                    outcome.beforeJson(), outcome.afterJson(), outcome.rollbackHint()));
        } else {
            store.saveExecution(new NodeExecution(task.id(), nodeId, NodeExecution.Status.FAILED,
                    attempt, startedAt, finishedAt,
                    outcome == null ? "无执行结果" : outcome.message(),
                    outcome == null ? null : outcome.beforeJson(), null, null));
        }
    }

    private void skipRemaining(String taskId, List<Plan.Item> items, int fromIndex, String reason) {
        String when = OffsetDateTime.now().toString();
        for (int i = fromIndex; i < items.size(); i++) {
            Plan.Item item = items.get(i);
            Optional<NodeExecution> existing = store.findExecution(taskId, item.nodeId());
            if (existing.isPresent() && existing.get().isFinished()) {
                continue;
            }
            store.saveExecution(existing.orElse(NodeExecution.pending(taskId, item.nodeId()))
                    .skipped(when, reason));
        }
    }

    private boolean hasFailure(String taskId) {
        return store.countByStatus(taskId).getOrDefault("FAILED", 0) > 0;
    }

    // ---------------------------------------------------------------- 重跑失败

    /**
     * 仅对失败节点生成新任务（父任务记录保持不变）。
     * 新任务仍是 DRAFT，必须重新走「计划 → 批准」——重跑同样是变更，不能绕过闸门。
     */
    public Task retryFailed(String taskId, String actor) {
        Task parent = require(taskId);
        List<String> failed = store.findExecutions(taskId).stream()
                .filter(e -> e.status() == NodeExecution.Status.FAILED)
                .map(NodeExecution::nodeId)
                .toList();
        if (failed.isEmpty()) {
            throw new IllegalStateException("任务没有失败节点，无需重跑");
        }

        String selector = "id=" + String.join(",", failed);
        String id = "t-" + ID_FORMAT.format(LocalDateTime.now());
        Task retry = new Task(id, parent.name() + "（重跑失败）", parent.action(),
                parent.paramsJson(), selector, parent.concurrency(), parent.timeoutMs(),
                parent.failurePolicy(), Task.Status.DRAFT, defaultActor(actor),
                OffsetDateTime.now().toString(), null, null, parent.id(), null, null);
        store.save(retry);
        store.audit(id, retry.createdBy(), "RETRY_FAILED",
                "parent=" + parent.id() + " nodes=" + failed.size() + " selector=" + selector);
        return retry;
    }

    // ---------------------------------------------------------------- 查询

    public Task require(String taskId) {
        return store.find(taskId).orElseThrow(() ->
                new IllegalArgumentException("任务不存在：" + taskId));
    }

    public Optional<Task> find(String taskId) {
        return store.find(taskId);
    }

    public List<Task> list(int limit) {
        return store.list(Math.max(1, Math.min(limit, 100)));
    }

    public List<NodeExecution> executions(String taskId) {
        return store.findExecutions(taskId);
    }

    public Map<String, Object> summary(String taskId) {
        Task task = require(taskId);
        Map<String, Integer> counts = store.countByStatus(taskId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("task", task);
        result.put("counts", counts);
        result.put("executions", store.findExecutions(taskId));
        return result;
    }

    public Plan storedPlan(String taskId) {
        Task task = require(taskId);
        return parsePlan(task.planJson());
    }

    // ---------------------------------------------------------------- 变更对比

    /**
     * 变更前后对比。
     *
     * 关注点不是「有没有变化」，而是「有没有达到目的」：
     * 节点重启了但版本没变，属于"执行成功但目标未达成"，必须能被识别出来。
     */
    public TaskDiff diff(String taskId) {
        Task task = require(taskId);
        Map<String, String> params = parseParams(task.paramsJson());
        String targetVersion = params.get("version");

        List<TaskDiff.Row> rows = new ArrayList<>();
        int succeeded = 0;
        int matched = 0;
        int mismatched = 0;
        int failed = 0;
        int skipped = 0;

        for (NodeExecution execution : store.findExecutions(taskId)) {
            NodeProbe before = parseProbe(execution.beforeJson());
            NodeProbe after = parseProbe(execution.afterJson());

            switch (execution.status()) {
                case SUCCEEDED -> succeeded++;
                case FAILED -> failed++;
                case SKIPPED -> skipped++;
                default -> {
                }
            }

            boolean changed = before != null && after != null
                    && (!eq(before.version(), after.version())
                    || !eq(before.health(), after.health()));

            boolean isMatched;
            String note = null;
            if (execution.status() != NodeExecution.Status.SUCCEEDED) {
                isMatched = false;
                note = execution.status() == NodeExecution.Status.FAILED ? "执行失败" : "未执行";
            } else if (task.action() == Task.Action.VERSION_SET && targetVersion != null) {
                isMatched = targetVersion.equals(after == null ? null : after.version());
                if (!isMatched) {
                    note = "版本未达目标（期望 " + targetVersion + "）";
                }
            } else {
                // APP_RESTART / APP_STOP：成功即视为达成
                isMatched = true;
            }

            if (execution.status() == NodeExecution.Status.SUCCEEDED) {
                if (isMatched) {
                    matched++;
                } else {
                    mismatched++;
                }
            }

            rows.add(new TaskDiff.Row(
                    execution.nodeId(),
                    execution.status().name(),
                    before == null ? null : before.version(),
                    after == null ? null : after.version(),
                    before == null ? null : before.health(),
                    after == null ? null : after.health(),
                    changed, isMatched, note));
        }

        return new TaskDiff(taskId, task.action() == null ? null : task.action().name(),
                targetVersion, rows,
                new TaskDiff.Summary(rows.size(), succeeded, matched, mismatched, failed, skipped));
    }

    private boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private NodeProbe parseProbe(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return mapper.readValue(json, NodeProbe.class);
        } catch (Exception e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- 回滚

    /**
     * 生成回滚任务。**不自动执行** —— 回滚同样是变更，必须重新走「计划 → 批准」。
     *
     * 策略：
     *  - VERSION_SET：按「变更前版本」分组，每个版本生成一个任务
     *    （不同节点原本版本可能不同，无法用一个任务表达）
     *  - APP_RESTART / APP_STOP：生成一个 APP_RESTART 任务把应用拉起来
     *
     * 变更前版本缺失的节点无法回滚，会在 warnings 里列出来而不是静默忽略。
     */
    public Map<String, Object> rollback(String taskId, String actor) {
        Task task = require(taskId);
        if (task.status() != Task.Status.FINISHED && task.status() != Task.Status.ABORTED) {
            throw new IllegalStateException("只有已完成（FINISHED/ABORTED）的任务可以回滚，当前：" + task.status());
        }

        List<NodeExecution> succeeded = store.findExecutions(taskId).stream()
                .filter(e -> e.status() == NodeExecution.Status.SUCCEEDED)
                .toList();
        if (succeeded.isEmpty()) {
            throw new IllegalStateException("没有执行成功的节点，无需回滚");
        }

        List<String> warnings = new ArrayList<>();
        List<Task> created = new ArrayList<>();

        if (task.action() == Task.Action.VERSION_SET) {
            Map<String, List<String>> byVersion = new LinkedHashMap<>();
            for (NodeExecution execution : succeeded) {
                NodeProbe before = parseProbe(execution.beforeJson());
                if (before == null || before.version() == null) {
                    warnings.add(execution.nodeId() + " 缺少变更前版本，无法回滚");
                    continue;
                }
                byVersion.computeIfAbsent(before.version(), k -> new ArrayList<>()).add(execution.nodeId());
            }
            for (Map.Entry<String, List<String>> entry : byVersion.entrySet()) {
                Task rollback = newTask(task, Task.Action.VERSION_SET,
                        Map.of("version", entry.getKey()),
                        "id=" + String.join(",", entry.getValue()),
                        "回滚到 " + entry.getKey(), actor);
                created.add(rollback);
            }
        } else {
            Task rollback = newTask(task, Task.Action.APP_RESTART, Map.of(),
                    "id=" + succeeded.stream().map(NodeExecution::nodeId)
                            .reduce((a, b) -> a + "," + b).orElse(""),
                    "恢复应用", actor);
            created.add(rollback);
        }

        List<Map<String, Object>> summary = new ArrayList<>();
        for (Task rollback : created) {
            summary.add(Map.of("taskId", rollback.id(),
                    "action", rollback.action().name(),
                    "selector", rollback.targetSelector(),
                    "status", rollback.status().name()));
        }
        return Map.of("rollbackTasks", summary, "warnings", warnings, "note",
                "回滚任务为 DRAFT 状态，请重新执行 plan → approve → execute");
    }

    private Task newTask(Task parent, Task.Action action, Map<String, String> params,
                         String selector, String name, String actor) {
        String id = "t-" + ID_FORMAT.format(LocalDateTime.now());
        Task task = new Task(id, parent.name() + "（" + name + "）", action, toJson(params),
                selector, parent.concurrency(), parent.timeoutMs(), parent.failurePolicy(),
                Task.Status.DRAFT, defaultActor(actor), OffsetDateTime.now().toString(),
                null, null, parent.id(), null, null);
        store.save(task);
        store.audit(id, task.createdBy(), "ROLLBACK",
                "parent=" + parent.id() + " action=" + action + " selector=" + selector);
        return task;
    }

    // ---------------------------------------------------------------- 辅助

    private ExecutorAdapter adapterFor(Node node) {
        for (ExecutorAdapter adapter : executors) {
            if (adapter.supports(node)) {
                return adapter;
            }
        }
        return null;
    }

    private String defaultActor(String actor) {
        return actor == null || actor.isBlank() ? "anonymous" : actor;
    }

    private String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("序列化失败", e);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> parseParams(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return mapper.readValue(json, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private Plan parsePlan(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return mapper.readValue(json, Plan.class);
        } catch (Exception e) {
            log.warn("计划反序列化失败：{}", e.toString());
            return null;
        }
    }
}
