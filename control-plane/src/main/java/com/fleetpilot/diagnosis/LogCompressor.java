package com.fleetpilot.diagnosis;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 日志瘦身：把成千上万行日志压成「模板聚合 + 少量样本」。
 *
 * 为什么必须做：LOG_STORM 场景 5 分钟 2000+ 条错误，原样送模型既贵又慢，
 * 而且 95% 是同一个模板的重复。压缩后信息密度反而更高。
 *
 * 做法（简化版 Drain 思路）：
 *   1. 模板化：时间戳/IP/UUID/路径/数字/端口替换为占位符 → 相同结构归为同一模板
 *   2. 聚合：按模板计数
 *   3. 取样：每个模板保留最多 3 条**原始**行（原始行保留细节，模板只用于聚合）
 *
 * 这是一个纯函数类，不依赖 Spring，可直接单测。
 */
public final class LogCompressor {

    private static final Pattern TS = Pattern.compile(
            "\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:[+-]\\d{2}:?\\d{2})?");
    private static final Pattern UUID = Pattern.compile(
            "\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b");
    private static final Pattern IPV4 = Pattern.compile("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b");
    private static final Pattern HEX = Pattern.compile("\\b0x[0-9a-fA-F]+\\b");
    private static final Pattern PATH = Pattern.compile("(?<![\\w.])/(?:[\\w.\\-]+/)*[\\w.\\-]+");
    private static final Pattern PORT = Pattern.compile(":\\d{2,5}\\b");
    private static final Pattern NUMBER = Pattern.compile("\\b\\d+\\b");

    private static final int MAX_SAMPLES_PER_TEMPLATE = 3;

    private LogCompressor() {
    }

    /**
     * @param lines         原始日志行
     * @param maxTemplates  最多保留多少种模板（按出现次数降序）
     */
    public static CompressedLog compress(List<String> lines, int maxTemplates) {
        if (lines == null || lines.isEmpty()) {
            return new CompressedLog(List.of(), 0, 0, "");
        }

        Map<String, int[]> counts = new LinkedHashMap<>();
        Map<String, List<String>> samples = new LinkedHashMap<>();

        for (String raw : lines) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String template = toTemplate(raw);
            counts.computeIfAbsent(template, k -> new int[]{0})[0]++;
            List<String> bucket = samples.computeIfAbsent(template, k -> new ArrayList<>());
            if (bucket.size() < MAX_SAMPLES_PER_TEMPLATE) {
                bucket.add(raw.trim());
            }
        }

        List<CompressedLog.Template> templates = counts.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue()[0], a.getValue()[0]))
                .limit(Math.max(1, maxTemplates))
                .map(e -> new CompressedLog.Template(e.getKey(), e.getValue()[0],
                        List.copyOf(samples.getOrDefault(e.getKey(), List.of()))))
                .toList();

        int counted = counts.values().stream().mapToInt(v -> v[0]).sum();
        String text = render(templates, counted);
        int reduced = templates.size() * (MAX_SAMPLES_PER_TEMPLATE + 1);
        return new CompressedLog(templates, counted, reduced, text);
    }

    /** 把一行日志压成模板：把「会变化的片段」替换成占位符，保留「结构」。 */
    static String toTemplate(String line) {
        String value = line;
        value = TS.matcher(value).replaceAll("<TS>");
        value = UUID.matcher(value).replaceAll("<UUID>");
        value = IPV4.matcher(value).replaceAll("<IP>");
        value = HEX.matcher(value).replaceAll("<HEX>");
        value = PATH.matcher(value).replaceAll("<PATH>");
        value = PORT.matcher(value).replaceAll(":<PORT>");
        value = NUMBER.matcher(value).replaceAll("<N>");
        // 连续空白折叠，避免缩进差异导致同一模板被拆开
        return value.replaceAll("\\s{2,}", " ").trim();
    }

    private static String render(List<CompressedLog.Template> templates, int totalLines) {
        StringBuilder sb = new StringBuilder();
        sb.append("日志共 ").append(totalLines).append(" 行，聚合为 ")
                .append(templates.size()).append(" 个模板（按出现次数降序）：\n");
        int index = 1;
        for (CompressedLog.Template template : templates) {
            sb.append('[').append(index++).append("] x").append(template.count())
                    .append(' ').append(template.pattern()).append('\n');
            for (String sample : template.samples()) {
                sb.append("      样本: ").append(sample).append('\n');
            }
        }
        return sb.toString();
    }
}
