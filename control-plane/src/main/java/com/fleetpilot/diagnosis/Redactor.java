package com.fleetpilot.diagnosis;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 脱敏器 —— 出网前的最后一道闸门。
 *
 * 设计立场：脱敏不是"注意一下"，是有单测卡住的硬约束。
 * 只要有任何外部调用（大模型 / 第三方 API），文本必须先过这里。
 *
 * 处理顺序是有讲究的：
 *   先处理凭据类（密码/token/私钥），再处理连接串，最后处理地址类。
 *   如果先替换 IP，凭据里的 IP 会先变成 <IP>，反而把「这里有凭据」这个信号弄丢了。
 *
 * 保留 127.0.0.1 / 0.0.0.0：它们不含信息量，但对「服务是否只监听回环」这类判断很关键。
 *
 * 纯函数类，可直接单测。
 */
public final class Redactor {

    // 两种回环地址要用不同占位符：共用同一个会导致恢复时串味
    // （曾经的 bug：0.0.0.0 被恢复成 127.0.0.1）
    private static final String LOOPBACK_TOKEN = "__LOOPBACK__";
    private static final String ANYADDR_TOKEN = "__ANYADDR__";

    /** 规则按顺序执行，顺序即优先级。 */
    private static final List<Rule> RULES = List.of(
            new Rule("private_key",
                    Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----"),
                    "<REDACTED_PRIVATE_KEY>"),
            new Rule("credential",
                    Pattern.compile("(?i)\\b(password|passwd|pwd|token|secret|api[_-]?key)\\b\\s*[=:]\\s*[\"']?([^\\s\"',;})]+)"),
                    "$1=<REDACTED>"),
            new Rule("bearer",
                    Pattern.compile("(?i)\\bbearer\\s+[A-Za-z0-9._\\-]{8,}"),
                    "Bearer <REDACTED>"),
            new Rule("jdbc",
                    Pattern.compile("(?i)jdbc:[a-z0-9]+://[^\\s\"']+"),
                    "jdbc:<REDACTED>"),
            new Rule("url_with_auth",
                    Pattern.compile("(?i)\\b[a-z][a-z0-9+.-]*://[^\\s/@:]+:[^\\s/@:]+@[^\\s\"']+"),
                    "<REDACTED_URL>"),
            new Rule("email",
                    Pattern.compile("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}"),
                    "<EMAIL>"),
            new Rule("domain",
                    // 注意：不能加 (?![:\w]) 这类前瞻 —— "db.prod.internal:3306" 后面跟着冒号，
                    // 加了前瞻就永远匹配不上，域名直接漏出去。
                    Pattern.compile("(?i)\\b[A-Za-z0-9][A-Za-z0-9\\-.]*\\.(com|cn|net|org|io|local|internal|lan)\\b"),
                    "<HOST>"),
            new Rule("ipv6",
                    Pattern.compile("\\b(?:[0-9a-fA-F]{1,4}:){2,7}[0-9a-fA-F]{1,4}\\b"),
                    "<IP>"),
            new Rule("ipv4",
                    Pattern.compile("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b"),
                    "<IP>"),
            new Rule("home_path",
                    Pattern.compile("/(?:root|home)/[\\w.\\-/]+"),
                    "<PATH>")
    );

    private Redactor() {
    }

    public static Redacted redact(String text) {
        if (text == null || text.isEmpty()) {
            return new Redacted("", Map.of(), 0);
        }
        String value = text.replace("127.0.0.1", LOOPBACK_TOKEN).replace("0.0.0.0", ANYADDR_TOKEN);

        Map<String, Integer> hits = new LinkedHashMap<>();
        int total = 0;
        for (Rule rule : RULES) {
            Matcher matcher = rule.pattern().matcher(value);
            if (!matcher.find()) {
                continue;
            }
            int count = 0;
            StringBuilder sb = new StringBuilder();
            do {
                count++;
                // 替换串里的 $1 会按捕获组展开；其余都是纯文字，无需额外转义
                matcher.appendReplacement(sb, rule.replacement());
            } while (matcher.find());
            matcher.appendTail(sb);
            value = sb.toString();
            hits.put(rule.name(), count);
            total += count;
        }

        value = value.replace(LOOPBACK_TOKEN, "127.0.0.1").replace(ANYADDR_TOKEN, "0.0.0.0");
        return new Redacted(value, hits, total);
    }

    private record Rule(String name, Pattern pattern, String replacement) {
    }

    /**
     * @param text 脱敏后文本
     * @param hits 各规则命中次数（用于审计"这次出网挡掉了什么"）
     */
    public record Redacted(String text, Map<String, Integer> hits, int totalHits) {

        public String summary() {
            return totalHits == 0 ? "无需脱敏" : "脱敏命中 " + totalHits + " 处 " + hits;
        }
    }
}
