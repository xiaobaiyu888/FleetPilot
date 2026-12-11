package com.fleetpilot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * fleet.* 配置绑定。使用 record + 构造器绑定，配置不可变。
 */
@ConfigurationProperties(prefix = "fleet")
public record FleetProperties(Collect collect, Ssh ssh, Nodes nodes, Diagnosis diagnosis,
                              Security security) {

    /**
     * 控制台认证配置。
     *
     * @param adminUser     管理员用户名
     * @param adminPassword 明文密码，启动时用 BCrypt 编码进内存；**只从环境变量注入，不入库**
     * @param rememberKey   「记住我」的签名密钥。必须固定：每次启动随机生成会导致
     *                      上次发的 cookie 全部失效，等于每次都要重登。
     */
    public record Security(String adminUser, String adminPassword, String rememberKey) {
    }

    public record Collect(int concurrency, long nodeTimeoutMs, long pollIntervalMs, boolean pollEnabled) {
    }

    public record Ssh(String user, String password, int connectTimeoutMs) {
    }

    public record Nodes(List<ContainerNode> containers, Simulated simulated) {
    }

    public record ContainerNode(int index, String host, int sshPort, int appPort) {
    }

    public record Simulated(int count, int startIndex, String baseUrl) {
    }

    /**
     * M3 诊断相关配置。
     *
     * @param provider           auto（有 key 走模型，否则规则）/ rule（强制规则）/ deepseek（强制模型）
     * @param apiKey             DeepSeek API Key，从环境变量 DEEPSEEK_API_KEY 注入，**不入库**
     * @param baseUrl            OpenAI 兼容接口地址
     * @param model              模型名
     * @param maxLogTemplates    日志最多保留多少种模板（成本控制）
     * @param tokenBudget        单次诊断 token 上限（熔断）
     * @param timeoutMs          单次诊断超时
     * @param changeWindowMinutes 诊断时回看多久内的变更
     */
    public record Diagnosis(
            String provider,
            String apiKey,
            String baseUrl,
            String model,
            int maxLogTemplates,
            int tokenBudget,
            int timeoutMs,
            int changeWindowMinutes
    ) {
        /** 是否配置了可用的模型通道。 */
        public boolean modelConfigured() {
            return apiKey != null && !apiKey.isBlank()
                    && !"rule".equalsIgnoreCase(provider);
        }
    }
}
