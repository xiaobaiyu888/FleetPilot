package com.fleetpilot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * FleetPilot 控制面入口。
 *
 * M1 范围：节点注册、双通道采集（SSH / 模拟）、快照归一化、SQLite 落库、REST 查询。
 * 不含：编排执行（M2）、AI 诊断（M3）、正式前端（M4）。
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class FleetPilotApplication {

    public static void main(String[] args) {
        // SQLite 不会自动创建父目录，启动前先确保 ./data 存在
        try {
            Files.createDirectories(Path.of("data"));
        } catch (IOException e) {
            throw new IllegalStateException("无法创建数据目录 ./data", e);
        }
        SpringApplication.run(FleetPilotApplication.class, args);
    }
}
