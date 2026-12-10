package com.fleetpilot.service;

import com.fleetpilot.collector.CollectorAdapter;
import com.fleetpilot.config.FleetProperties;
import com.fleetpilot.domain.CollectOptions;
import com.fleetpilot.domain.CollectTask;
import com.fleetpilot.domain.Node;
import com.fleetpilot.domain.NodeSnapshot;
import com.fleetpilot.registry.NodeRegistry;
import com.fleetpilot.store.NodeStore;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 采集调度。
 *
 * 三个关键点（也是 M2 编排内核的地基）：
 * 1. **并发槽位**：线程池大小 = fleet.collect.concurrency，超出的节点排队，
 *    不会因为 50 个节点同时 SSH 把源机打爆；
 * 2. **单节点超时不扩散**：某个节点超时只标记失败，其余节点继续；
 * 3. **成功/失败二分汇总**：CollectTask.failedNodes 直接就是「仅重跑失败节点」的输入。
 */
@Service
public class CollectService {

    private static final Logger log = LoggerFactory.getLogger(CollectService.class);
    private static final DateTimeFormatter TASK_ID_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS");

    private final List<CollectorAdapter> adapters;
    private final NodeRegistry registry;
    private final NodeStore store;
    private final FleetProperties props;
    private final TargetResolver targetResolver;
    private final ExecutorService pool;
    private final Map<String, CollectTask> tasks = new ConcurrentHashMap<>();

    public CollectService(List<CollectorAdapter> adapters, NodeRegistry registry,
                          NodeStore store, FleetProperties props, TargetResolver targetResolver) {
        this.adapters = adapters;
        this.registry = registry;
        this.store = store;
        this.props = props;
        this.targetResolver = targetResolver;
        int slots = Math.max(1, props.collect().concurrency());
        AtomicInteger seq = new AtomicInteger();
        this.pool = Executors.newFixedThreadPool(slots, runnable -> {
            Thread thread = new Thread(runnable, "collect-slot-" + seq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        log.info("采集线程池已创建，并发槽位={}", slots);
    }

    @PreDestroy
    public void shutdown() {
        pool.shutdownNow();
    }

    /** 手动或定时触发一轮采集。 */
    public CollectTask collect(CollectOptions options) {
        CollectOptions opts = options == null ? CollectOptions.defaults() : options;
        List<Node> targets = targetResolver.resolve(opts.selector(), opts.nodeIds());

        String taskId = "c-" + TASK_ID_FORMAT.format(LocalDateTime.now());
        String startedAt = OffsetDateTime.now().toString();
        long begin = System.currentTimeMillis();
        long timeoutMs = opts.timeoutMs() > 0 ? opts.timeoutMs() : props.collect().nodeTimeoutMs();

        Map<String, Future<NodeSnapshot>> futures = new LinkedHashMap<>();
        for (Node node : targets) {
            CollectorAdapter adapter = adapterFor(node);
            if (adapter == null) {
                log.warn("节点 {} 没有可用的采集适配器，跳过", node.id());
                continue;
            }
            futures.put(node.id(), pool.submit(() -> adapter.collect(node, timeoutMs)));
        }

        int ok = 0;
        List<CollectTask.FailedNode> failedNodes = new ArrayList<>();

        for (Map.Entry<String, Future<NodeSnapshot>> entry : futures.entrySet()) {
            String nodeId = entry.getKey();
            NodeSnapshot snapshot;
            try {
                snapshot = entry.getValue().get(timeoutMs + 1000L, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                entry.getValue().cancel(true);
                failedNodes.add(new CollectTask.FailedNode(nodeId, "timeout"));
                registry.updateStatus(nodeId, Node.Status.DOWN);
                persistStatus(nodeId, Node.Status.DOWN, opts);
                continue;
            } catch (Exception e) {
                failedNodes.add(new CollectTask.FailedNode(nodeId, e.getClass().getSimpleName()));
                registry.updateStatus(nodeId, Node.Status.DOWN);
                persistStatus(nodeId, Node.Status.DOWN, opts);
                continue;
            }

            if (snapshot == null) {
                failedNodes.add(new CollectTask.FailedNode(nodeId, "empty snapshot"));
                continue;
            }

            if (snapshot.reachable()) {
                ok++;
            } else {
                failedNodes.add(new CollectTask.FailedNode(nodeId,
                        snapshot.error() == null ? "unreachable" : snapshot.error()));
            }

            Node.Status status = snapshot.toNodeStatus();
            registry.updateStatus(nodeId, status);
            if (opts.shouldPersist()) {
                try {
                    store.saveSnapshot(snapshot);
                    store.updateStatus(nodeId, status.name());
                } catch (Exception e) {
                    log.warn("快照落库失败 node={} reason={}", nodeId, e.toString());
                }
            }
        }

        long elapsed = System.currentTimeMillis() - begin;
        CollectTask task = new CollectTask(taskId, opts.selector(), "FINISHED",
                futures.size(), ok, failedNodes.size(), elapsed, startedAt,
                OffsetDateTime.now().toString(), List.copyOf(failedNodes));
        tasks.put(taskId, task);
        try {
            store.saveTask(task);
        } catch (Exception e) {
            log.warn("任务落库失败 task={} reason={}", taskId, e.toString());
        }

        log.info("采集完成 task={} total={} ok={} failed={} elapsed={}ms",
                taskId, task.total(), task.ok(), task.failed(), elapsed);
        return task;
    }

    private void persistStatus(String nodeId, Node.Status status, CollectOptions opts) {
        if (!opts.shouldPersist()) {
            return;
        }
        try {
            store.updateStatus(nodeId, status.name());
        } catch (Exception ignored) {
            // 状态写失败不影响采集结果
        }
    }

    public Optional<CollectTask> findTask(String taskId) {
        CollectTask inMemory = tasks.get(taskId);
        if (inMemory != null) {
            return Optional.of(inMemory);
        }
        return store.findTask(taskId);
    }

    /** 定时轮询；默认关闭，由 fleet.collect.poll-enabled 控制。 */
    @Scheduled(fixedDelayString = "${fleet.collect.poll-interval-ms:30000}")
    public void scheduledPoll() {
        if (!props.collect().pollEnabled()) {
            return;
        }
        try {
            collect(CollectOptions.defaults());
        } catch (Exception e) {
            log.warn("定时采集异常：{}", e.toString());
        }
    }

    // 目标解析统一交给 TargetResolver：采集与变更必须共用同一套选择器语义，
    // 否则会出现「采集选中 8 台、变更却动了 9 台」这类极难排查的问题。

    private CollectorAdapter adapterFor(Node node) {
        for (CollectorAdapter adapter : adapters) {
            if (adapter.supports(node)) {
                return adapter;
            }
        }
        return null;
    }
}
