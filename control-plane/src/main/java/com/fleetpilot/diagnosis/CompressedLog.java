package com.fleetpilot.diagnosis;

import java.util.List;

/**
 * 压缩后的日志。
 *
 * @param templates    模板聚合结果（已按出现次数降序）
 * @param originalLines 原始行数
 * @param reducedLines  压缩后大致行数（用于报告展示压缩比）
 * @param text          可直接拼进 prompt 的文本块
 */
public record CompressedLog(
        List<Template> templates,
        int originalLines,
        int reducedLines,
        String text
) {

    /**
     * @param pattern 模板骨架，变量已替换为占位符
     * @param count   该模板出现次数
     * @param samples 原始样本行（最多 3 条，保留细节）
     */
    public record Template(String pattern, int count, List<String> samples) {
    }

    public double reductionRatio() {
        if (reducedLines <= 0) {
            return originalLines;
        }
        return (double) originalLines / reducedLines;
    }

    /** 报告里展示的一句话，例如 "2140 -> 18 行，6 个模板（压缩比 119:1）"。 */
    public String summary() {
        return originalLines + " -> " + reducedLines + " 行，" + templates.size()
                + " 个模板（压缩比 " + Math.round(reductionRatio()) + ":1）";
    }
}
