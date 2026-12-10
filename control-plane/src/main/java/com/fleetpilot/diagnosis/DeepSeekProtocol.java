package com.fleetpilot.diagnosis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fleetpilot.domain.NodeSnapshot;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * DeepSeek 的协议细节：prompt 构造与响应解析。
 *
 * 单独抽出来是为了**可单测**：HTTP 没法在 CI 里跑，但「prompt 里有没有 facts」、
 * 「模型套了 Markdown 代码块能不能解析」、「给了白名单外的动作怎么办」
 * 这些必须能测，否则接模型就是不可维护的。
 *
 * 安全边界（和规则引擎一致）：
 *   1. prompt 里只放 facts + 已脱敏日志，不放原始日志、不放主机名
 *   2. supporting 只能引用真实 fact 编号，编造编号会被上层 grounded 校验拦下
 *   3. nextAction 只允许 M2 白名单动作，其余一律降为「需人工」
 */
final class DeepSeekProtocol {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private DeepSeekProtocol() {
    }

    static String systemPrompt() {
        return """
                你是 Java 应用故障诊断助手。只能依据用户提供的 facts 与日志判断，禁止编造事实。
                必须输出单个 JSON 对象，不要 Markdown 代码块，不要任何解释文字。格式：
                {"rootCause":"APP_DOWN","confidence":0.9,"summary":"一句话结论","hypothesis":"假设标题","supporting":["F1"],"nextAction":"APP_RESTART","actionReason":"动作理由"}

                rootCause 必须严格从下面枚举中选一个（只能填英文枚举名，不能填中文描述）：
                APP_DOWN=应用进程未存活/端口未监听/健康检查 DOWN
                LOG_STORM=错误日志激增
                SLOW_APP=响应变慢但 CPU 未饱和
                HIGH_CPU=CPU 饱和
                DISK_FULL=磁盘使用率过高
                CHANGE_INDUCED=最近有变更且随后出现异常
                VERSION_DRIFT=同组节点版本不一致
                RESTART_LOOP=短时间内反复 UP→DOWN
                NONE=未发现异常
                UNKNOWN=证据不足以判断

                supporting 只能填 facts 中真实存在的编号（例如 "F1"），不能写文字描述；没有依据填 []。
                nextAction 只能是 APP_RESTART / APP_STOP / null（null 表示需人工处理）。
                """;
    }

    /**
     * @param charBudget     日志正文的字符预算；facts 部分永远保留，只截断日志
     * @param ruleCandidates 规则引擎候选。把它们给模型看，是 PRD「模型负责归纳与排序」的落地：
     *                       不给候选时模型容易被"错误日志多"带偏，把症状当根因。
     */
    static String userPrompt(FactBundle bundle, CompressedLog log, int charBudget,
                             List<Hypothesis> ruleCandidates) {
        StringBuilder sb = new StringBuilder();
        sb.append("节点: ").append(bundle.nodeId()).append('\n');

        NodeSnapshot s = bundle.snapshot();
        if (s != null) {
            sb.append("指标: reachable=").append(s.reachable())
                    .append(", health=").append(s.app() == null ? "?" : s.app().healthStatus())
                    .append(", respMs=").append(s.app() == null ? "?" : s.app().respMs())
                    .append(", cpu=").append(s.cpu() == null ? "?" : s.cpu().usagePct())
                    .append(", errors5m=").append(s.logStats() == null ? "?" : s.logStats().errorCount5m())
                    .append(", disk=").append(diskUsage(s))
                    .append('\n');
        }

        sb.append("facts:\n");
        for (Fact f : bundle.facts()) {
            sb.append(f.id()).append(' ').append(f.kind()).append('=').append(f.value()).append('\n');
        }
        if (bundle.hasRecentChange()) {
            Fact.Change change = bundle.recentChanges().get(0);
            sb.append("最近变更: ").append(change.action()).append('/').append(change.status())
                    .append(" @ ").append(change.finishedAt()).append('\n');
        }
        if (bundle.versionDrift()) {
            sb.append("同组多数版本: ").append(bundle.peerMajorityVersion()).append('\n');
        }

        if (ruleCandidates != null && !ruleCandidates.isEmpty()) {
            sb.append("规则引擎候选（可采纳也可反驳；反驳必须在 summary 说明理由）:\n");
            for (Hypothesis h : ruleCandidates) {
                sb.append("  ").append(h.rootCause().name())
                        .append(' ').append(String.format("%.2f", h.confidence()))
                        .append(' ').append(h.title()).append('\n');
            }
        }

        sb.append("压缩日志（已脱敏）:\n");
        sb.append(truncate(log == null ? "" : log.text(), charBudget));
        return sb.toString();
    }

    private static String diskUsage(NodeSnapshot s) {
        if (s.disk() == null || s.disk().isEmpty()) {
            return "?";
        }
        NodeSnapshot.DiskInfo d = s.disk().get(0);
        return d.usedPct() + "%";
    }

    private static String truncate(String text, int budget) {
        if (text == null) {
            return "";
        }
        if (text.length() <= budget) {
            return text;
        }
        return text.substring(0, Math.max(0, budget)) + "\n...[truncated]";
    }

    static Parsed parse(String content, int tokensIn, int tokensOut) {
        String json = extractJson(content);
        if (json == null) {
            throw new IllegalArgumentException("模型响应里找不到 JSON 对象");
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException("模型响应 JSON 解析失败", e);
        }

        RootCause cause = toCause(node.path("rootCause").asText(null));
        double confidence = clamp(node.path("confidence").asDouble(0.5));
        String summary = node.path("summary").asText("");
        String hypothesis = node.path("hypothesis").asText(cause.label());

        List<String> supporting = new ArrayList<>();
        JsonNode sup = node.path("supporting");
        if (sup.isArray()) {
            sup.forEach(n -> {
                if (n.isTextual()) {
                    String id = n.asText().trim();
                    // 只接受 fact 编号。模型经常把「应用状态 DOWN」这类描述塞进 supporting，
                    // 那不是证据编号 —— 放行等于把「看起来有依据」当成有依据。
                    if (id.matches("F\\d+")) {
                        supporting.add(id);
                    }
                }
            });
        }

        String action = node.path("nextAction").isNull()
                ? null : node.path("nextAction").asText(null);
        if (action != null) {
            action = action.trim().toUpperCase(Locale.ROOT);
            if (!"APP_RESTART".equals(action) && !"APP_STOP".equals(action)
                    && !"VERSION_SET".equals(action)) {
                action = null; // 白名单外一律降为「需人工」，不产出系统执行不了的建议
            }
        }
        String actionReason = node.path("actionReason").asText(null);

        return new Parsed(cause, confidence, summary, hypothesis, supporting,
                action, actionReason, tokensIn, tokensOut);
    }

    /**
     * 枚举名大小写、前后空格、未知值都要能兜住。
     *
     * 但只做「未知→UNKNOWN」不够：实测 deepseek-flash 会返回
     * 「应用进程崩溃或未启动，导致 8081 端口无监听」这种中文描述，
     * 直接判 UNKNOWN 等于白白浪费一次诊断。所以补一层**关键词映射**，
     * 把自然语言症状映射回枚举，保证评测可判定、报告可用。
     *
     * 映射顺序按「症状确定性」排：磁盘/CPU/版本这类硬指标优先于因果推测。
     */
    static RootCause toCause(String raw) {
        if (raw == null || raw.isBlank()) {
            return RootCause.UNKNOWN;
        }
        String trimmed = raw.trim();
        try {
            return RootCause.valueOf(trimmed.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            // 不是合法枚举名，走下面的关键词兜底
        }
        String s = trimmed.toLowerCase(Locale.ROOT);
        if (s.contains("disk") || s.contains("磁盘")) {
            return RootCause.DISK_FULL;
        }
        if (s.contains("cpu")) {
            return RootCause.HIGH_CPU;
        }
        if (s.contains("版本") || s.contains("version")) {
            return RootCause.VERSION_DRIFT;
        }
        if (s.contains("重启循环") || s.contains("restart_loop") || s.contains("反复重启")) {
            return RootCause.RESTART_LOOP;
        }
        if (s.contains("未监听") || s.contains("端口") || s.contains("进程")
                || s.contains("崩溃") || s.contains("停止") || s.contains("down")
                || s.contains("不可用") || s.contains("未存活")) {
            return RootCause.APP_DOWN;
        }
        if (s.contains("日志") || s.contains("error") || s.contains("异常刷")
                || s.contains("连接池")) {
            return RootCause.LOG_STORM;
        }
        if (s.contains("慢") || s.contains("响应时间") || s.contains("slow")) {
            return RootCause.SLOW_APP;
        }
        if (s.contains("变更") || s.contains("发布") || s.contains("change")) {
            return RootCause.CHANGE_INDUCED;
        }
        if (s.contains("正常") || s.contains("无异常") || s.contains("none")) {
            return RootCause.NONE;
        }
        return RootCause.UNKNOWN;
    }

    /**
     * 模型偶尔会套 ```json 代码块或前后加解释，抓第一个**括号平衡**的对象。
     * 不能简单用 indexOf('}')：结论文本里可能出现花括号。
     */
    static String extractJson(String content) {
        if (content == null) {
            return null;
        }
        int start = content.indexOf('{');
        if (start < 0) {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < content.length(); i++) {
            char c = content.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\' && inString) {
                escaped = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
                continue;
            }
            if (inString) {
                continue;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return content.substring(start, i + 1);
                }
            }
        }
        return null;
    }

    private static double clamp(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    record Parsed(
            RootCause rootCause,
            double confidence,
            String summary,
            String hypothesis,
            List<String> supporting,
            String action,
            String actionReason,
            int tokensIn,
            int tokensOut
    ) {
    }
}
