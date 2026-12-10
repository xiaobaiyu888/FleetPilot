package com.fleetpilot.service;

import com.fleetpilot.domain.Node;
import com.fleetpilot.registry.NodeRegistry;
import com.fleetpilot.store.NodeStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 启动时把注册表里的节点写入数据库（幂等），并把上次的节点状态回填到内存注册表。
 *
 * 放在 ApplicationRunner 而不是 @PostConstruct，是为了确保 spring.sql.init
 * 已经把 schema.sql 执行完、表结构就绪。
 *
 * 为什么要回填状态：注册表是内存结构，进程一重启所有节点就变回 UNKNOWN，
 * 界面看起来像"全部失联"，直到下一次采集才恢复 —— 这是假象，会误导人。
 * 状态本来就持久化在 node 表里，启动时读回来即可。
 */
@Component
public class StartupRegistrar implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(StartupRegistrar.class);

    private final NodeRegistry registry;
    private final NodeStore store;

    public StartupRegistrar(NodeRegistry registry, NodeStore store) {
        this.registry = registry;
        this.store = store;
    }

    @Override
    public void run(ApplicationArguments args) {
        store.upsertNodes(registry.all());

        int restored = 0;
        List<Node> stored = store.findNodes(null, null, null, null);
        for (Node node : stored) {
            if (node.status() != null && node.status() != Node.Status.UNKNOWN) {
                registry.updateStatus(node.id(), node.status());
                restored++;
            }
        }

        log.info("节点注册完成：{} 个节点已写入数据库，回填历史状态 {} 个", registry.size(), restored);
    }
}
