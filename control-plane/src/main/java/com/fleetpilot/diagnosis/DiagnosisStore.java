package com.fleetpilot.diagnosis;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 诊断报告持久化。
 *
 * 除了整份 JSON 之外，还把 root_cause / confidence / degraded 拆成标量列 ——
 * 这几个字段是评测要按类型聚合的，从 JSON 里现解析太笨。
 */
@Repository
public class DiagnosisStore {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public DiagnosisStore(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public void save(DiagnosisReport report) {
        String json;
        try {
            json = mapper.writeValueAsString(report);
        } catch (Exception e) {
            json = null;
        }
        jdbc.update("""
                        INSERT OR REPLACE INTO diagnosis
                        (id, node_id, degraded, degrade_reason, root_cause, confidence, grounded,
                         provider, tokens_in, tokens_out, elapsed_ms, report_json, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                report.reportId(), report.nodeId(),
                report.degraded() ? 1 : 0, report.degradeReason(),
                report.conclusion() == null || report.conclusion().rootCause() == null
                        ? null : report.conclusion().rootCause().name(),
                report.conclusion() == null ? null : report.conclusion().confidence(),
                report.conclusion() != null && report.conclusion().grounded() ? 1 : 0,
                report.cost() == null ? null : report.cost().provider(),
                report.cost() == null ? 0 : report.cost().tokensIn(),
                report.cost() == null ? 0 : report.cost().tokensOut(),
                report.cost() == null ? 0 : report.cost().elapsedMs(),
                json, report.generatedAt());
    }

    public Optional<DiagnosisReport> find(String reportId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT report_json FROM diagnosis WHERE id = ?", reportId);
        return rows.isEmpty() ? Optional.empty() : parse(rows.get(0));
    }

    public List<DiagnosisReport> listByNode(String nodeId, int limit) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT report_json FROM diagnosis WHERE node_id = ? ORDER BY created_at DESC LIMIT ?",
                nodeId, limit);
        List<DiagnosisReport> result = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            parse(row).ifPresent(result::add);
        }
        return result;
    }

    private Optional<DiagnosisReport> parse(Map<String, Object> row) {
        Object json = row.get("report_json");
        if (json == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(mapper.readValue((String) json, DiagnosisReport.class));
        } catch (Exception e) {
            return Optional.empty();
        }
    }
}
