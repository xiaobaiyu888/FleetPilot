package com.fleetpilot.diagnosis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fleetpilot.config.FleetProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DeepSeek Provider —— 走 OpenAI 兼容的 chat/completions，**不引第三方 SDK**。
 *
 * 为什么不引 SDK：只用一个 HTTP 端点，引 SDK 换来的是版本升级与依赖冲突，
 * 而项目对这条链路的要求是「能超时、能降级、能被评测」，JDK 自带的 HttpClient 足够。
 *
 * 失败策略（与 PRD 的「四路降级」一致）：
 *   - 没配 key / 配置 rule → available=false，上层直接用规则引擎
 *   - 超时、非 200、响应不是 JSON、字段缺失 → 抛异常，上层捕获后降级到规则
 *   - 证据对不上 facts → 上层 grounded 校验失败，回落到规则结果
 * 任何一条路径都不会让诊断接口 500。宁可给规则结论，也不给不可用的报告。
 */
@Component
public class DeepSeekProvider implements DiagnosisProvider {

    private static final Logger log = LoggerFactory.getLogger(DeepSeekProvider.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DEFAULT_BASE_URL = "https://api.deepseek.com/v1/chat/completions";
    private static final String DEFAULT_MODEL = "deepseek-flash";

    private final FleetProperties props;
    private final HttpClient http;

    public DeepSeekProvider(FleetProperties props) {
        this.props = props;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @Override
    public String name() {
        return "deepseek:" + model();
    }

    @Override
    public boolean modelBased() {
        return true;
    }

    @Override
    public boolean available() {
        FleetProperties.Diagnosis d = props.diagnosis();
        return d != null && d.modelConfigured();
    }

    @Override
    public ProviderResult diagnose(FactBundle bundle, CompressedLog compressedLog) {
        FleetProperties.Diagnosis d = props.diagnosis();
        int budget = d.tokenBudget() <= 0 ? 3000 : d.tokenBudget();
        // token → 字符的保守换算：约 1.5 字符/token，再预留 800 字符给 system 与 facts。
        // 宁可少发日志，也不让单次请求超预算。
        int charBudget = Math.max(400, (int) (budget * 1.5) - 800);

        // 规则候选既喂给模型参考，也作为报告里的对照假设。
        // 只给 facts 不给候选时，模型容易把"错误日志多"当根因，而不是"应用挂了导致刷日志"。
        List<Hypothesis> ruleHypotheses = RuleEngine.evaluate(bundle);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model());
        body.put("messages", List.of(
                Map.of("role", "system", "content", DeepSeekProtocol.systemPrompt()),
                Map.of("role", "user", "content",
                        DeepSeekProtocol.userPrompt(bundle, compressedLog, charBudget, ruleHypotheses))));
        body.put("temperature", 0.1);
        // 推理模型的 reasoning_tokens 同样占用 max_tokens：
        // 700 在长 prompt 下会被推理吃光，content 变空或 JSON 被截断。
        // 2000 留足推理 + 输出空间，单次输出成本约 ¥0.001。
        body.put("max_tokens", 2000);
        body.put("stream", false);
        // JSON mode（OpenAI 兼容）：要求 prompt 中出现 "json" 字样，system prompt 已包含
        body.put("response_format", Map.of("type", "json_object"));

        String payload;
        try {
            payload = MAPPER.writeValueAsString(body);
        } catch (Exception e) {
            throw new IllegalStateException("构造模型请求失败", e);
        }

        long timeout = d.timeoutMs() <= 0 ? 20000 : d.timeoutMs();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl(d)))
                .timeout(Duration.ofMillis(timeout))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + d.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();

        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("调用模型被中断", e);
        } catch (Exception e) {
            throw new IllegalStateException("调用模型失败：" + e.getClass().getSimpleName(), e);
        }
        if (response.statusCode() != 200) {
            // 401/402/429 都在这里，交给上层降级；不把响应体写进日志，避免带出 key 或内部信息
            throw new IllegalStateException("模型返回 HTTP " + response.statusCode());
        }

        JsonNode root;
        try {
            root = MAPPER.readTree(response.body());
        } catch (Exception e) {
            throw new IllegalStateException("模型响应不是 JSON", e);
        }

        JsonNode choice = root.path("choices").path(0);
        String finishReason = choice.path("finish_reason").asText("");
        if ("length".equals(finishReason)) {
            // 半截 JSON 解析出来也是错的，直接降级比"猜"更安全
            throw new IllegalStateException("模型输出被 max_tokens 截断");
        }
        String content = choice.path("message").path("content").asText("");
        if (content.isBlank()) {
            // 推理模型偶尔把内容放进 reasoning_content；只在 content 为空时兜底
            content = choice.path("message").path("reasoning_content").asText("");
        }
        int tokensIn = root.path("usage").path("prompt_tokens").asInt(0);
        int tokensOut = root.path("usage").path("completion_tokens").asInt(0);

        DeepSeekProtocol.Parsed parsed = DeepSeekProtocol.parse(content, tokensIn, tokensOut);
        RootCause cause = parsed.rootCause();

        // 模型给的候选排第一；规则候选作为补充，保留「规则也看到了什么」的对照。
        List<Hypothesis> hypotheses = new ArrayList<>();
        hypotheses.add(Hypothesis.of("H1", cause,
                parsed.hypothesis() == null || parsed.hypothesis().isBlank()
                        ? cause.label() : parsed.hypothesis(),
                parsed.confidence(), parsed.supporting()));
        for (Hypothesis h : ruleHypotheses) {
            if (h.rootCause() == cause) {
                continue;
            }
            hypotheses.add(new Hypothesis("H" + (hypotheses.size() + 1), h.rootCause(),
                    h.title(), h.confidence(), h.supporting(), h.contradicting()));
        }

        log.info("模型诊断 node={} cause={} tokens={}/{}", bundle.nodeId(), cause, tokensIn, tokensOut);
        return new ProviderResult(hypotheses, parsed.summary(), cause, parsed.confidence(),
                buildActions(bundle, parsed), tokensIn, tokensOut);
    }

    /**
     * 只有「应用确实死了」这类确定性故障才允许自动处置。
     *
     * 模型很愿意给建议：日志风暴它也会说"重启一下"。但重启对连接池耗尽往往无效，
     * 还会清掉现场、放大影响。所以动作要和规则引擎用同一把尺子 ——
     * 宁可写"需人工"，也不给一个看起来能执行、实际会添乱的动作。
     */
    private static final java.util.Set<RootCause> AUTO_ACTION_CAUSES =
            java.util.Set.of(RootCause.APP_DOWN, RootCause.CHANGE_INDUCED);

    // 包级可见：动作策略是纯逻辑，单独测比跑 HTTP 更可靠
    List<NextAction> buildActions(FactBundle bundle, DeepSeekProtocol.Parsed parsed) {
        List<String> nodes = List.of(bundle.nodeId());
        String action = parsed.action();
        RootCause cause = parsed.rootCause();

        if (action == null) {
            if (cause == RootCause.NONE) {
                return List.of();
            }
            String reason = parsed.actionReason() == null || parsed.actionReason().isBlank()
                    ? cause.label() + "：当前动作白名单无法直接修复，需要人工介入"
                    : parsed.actionReason();
            return List.of(NextAction.manual(nodes, reason));
        }

        if (!AUTO_ACTION_CAUSES.contains(cause) || "VERSION_SET".equals(action)) {
            return List.of(NextAction.manual(nodes,
                    "模型建议 " + action + "，但根因 " + cause.name()
                            + " 不在自动处置范围（APP_DOWN / CHANGE_INDUCED），需人工确认"));
        }

        String reason = parsed.actionReason() == null || parsed.actionReason().isBlank()
                ? "模型建议：" + cause.label() : parsed.actionReason();
        return List.of(NextAction.of(action, nodes, reason, "LOW"));
    }

    private String baseUrl(FleetProperties.Diagnosis d) {
        return d.baseUrl() == null || d.baseUrl().isBlank() ? DEFAULT_BASE_URL : d.baseUrl();
    }

    private String model() {
        FleetProperties.Diagnosis d = props.diagnosis();
        return d == null || d.model() == null || d.model().isBlank() ? DEFAULT_MODEL : d.model();
    }
}
