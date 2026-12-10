package com.fleetpilot.diagnosis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fleetpilot.config.FleetProperties;
import com.fleetpilot.domain.CollectOptions;
import com.fleetpilot.domain.NodeSnapshot;
import com.fleetpilot.service.CollectService;
import com.fleetpilot.store.NodeStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 诊断编排：事实 → 瘦身 → 脱敏 → Provider → 证据校验 → 报告。
 *
 * 三个必须守住的点：
 * 1. 出网前必过脱敏（现在还没接外部 Provider，但流程已经就位，接的时候不会漏）
 * 2. **证据校验**：结论引用的证据 ID 必须真实存在，否则降级 —— 这是防幻觉的最后一道闸门
 * 3. 无论走模型还是规则，报告结构完全一致（靠 degraded 区分）
 */
@Service
public class DiagnosisService {

    private static final Logger log = LoggerFactory.getLogger(DiagnosisService.class);
    private static final DateTimeFormatter ID_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS");
    /** 快照超过这个年龄就先重采一次，避免拿陈旧数据下结论。 */
    private static final long SNAPSHOT_MAX_AGE_SEC = 60;

    private final FactCollector factCollector;
    private final DiagnosisStore store;
    private final List<DiagnosisProvider> providers;
    private final RuleOnlyProvider fallback;
    private final FleetProperties props;
    private final CollectService collectService;
    private final NodeStore nodeStore;
    private final ObjectMapper mapper = new ObjectMapper();

    public DiagnosisService(FactCollector factCollector, DiagnosisStore store,
                            List<DiagnosisProvider> providers, RuleOnlyProvider fallback,
                            FleetProperties props, CollectService collectService,
                            NodeStore nodeStore) {
        this.factCollector = factCollector;
        this.store = store;
        this.providers = providers;
        this.fallback = fallback;
        this.props = props;
        this.collectService = collectService;
        this.nodeStore = nodeStore;
    }

    public DiagnosisReport diagnose(String nodeId, int changeWindowMinutes) {
        long started = System.currentTimeMillis();
        // 先确保快照足够新：手动点「诊断」时不会自动采集，
        // 若上次采集是一小时前，模型看到的就是一小时前的状态 —— 基于陈旧数据诊断比不诊断更危险。
        refreshSnapshotIfStale(nodeId);
        FactBundle bundle = factCollector.collect(nodeId,
                changeWindowMinutes <= 0 ? 120 : changeWindowMinutes);

        CompressedLog compressed = compressLog(bundle);
        // 出网前脱敏：即使当前 Provider 是本地的，也照样走一遍，保证流程不留缺口
        Redactor.Redacted redacted = Redactor.redact(compressed.text());
        CompressedLog safeLog = new CompressedLog(compressed.templates(),
                compressed.originalLines(), compressed.reducedLines(), redacted.text());

        // 模型优先、规则兜底。不能依赖 List 注入顺序 —— 那是容器内部实现细节。
        DiagnosisProvider provider = providers.stream()
                .filter(DiagnosisProvider::available)
                .filter(DiagnosisProvider::modelBased)
                .findFirst()
                .orElseGet(() -> providers.stream()
                        .filter(DiagnosisProvider::available)
                        .filter(p -> !p.modelBased())
                        .findFirst()
                        .orElse(fallback));

        DiagnosisProvider.ProviderResult result;
        boolean degraded = false;
        String degradeReason = null;
        try {
            result = provider.diagnose(bundle, safeLog);
        } catch (Exception e) {
            log.warn("Provider {} 失败，降级到规则引擎：{}", provider.name(), e.toString());
            result = fallback.diagnose(bundle, safeLog);
            provider = fallback;
            degraded = true;
            degradeReason = "provider_error";
        }

        if (!provider.modelBased()) {
            degraded = true;
            if (degradeReason == null) {
                // 区分「没配 key」与「主动强制规则」：前者是待配置，后者是明确选择
                FleetProperties.Diagnosis d = props.diagnosis();
                boolean forcedRule = d != null && "rule".equalsIgnoreCase(d.provider());
                degradeReason = forcedRule ? "no_provider" : "no_api_key";
            }
        }

        // 证据校验：结论必须能指回 facts。对不上就**真的回落到规则结果**，
        // 而不是只把 grounded 标 false —— 只标记不替换，等于把模型编的结论留在报告里。
        boolean grounded = isGrounded(result, bundle.facts());
        if (!grounded) {
            log.warn("结论无法指回证据，回落到规则引擎 node={} cause={}", nodeId, result.rootCause());
            result = fallback.diagnose(bundle, safeLog);
            provider = fallback;
            degraded = true;
            degradeReason = "ungrounded_conclusion";
            grounded = isGrounded(result, bundle.facts());
        }

        // 结论置信度低于某个不同根因的候选时，报告会显得自相矛盾（"结论 62% / 候选 90%"）。
        // 不偷偷改结论，也不隐藏候选，而是把冲突明说出来 —— 因果方向本来就该由人拍板。
        String summary = result.summary();
        Hypothesis stronger = null;
        for (Hypothesis h : result.hypotheses()) {
            if (h.rootCause() != result.rootCause()
                    && h.confidence() > result.confidence() + 0.1
                    && (stronger == null || h.confidence() > stronger.confidence())) {
                stronger = h;
            }
        }
        if (stronger != null) {
            summary = summary + "（另有更高置信度候选：" + stronger.rootCause().name()
                    + " " + Math.round(stronger.confidence() * 100) + "%，建议人工确认因果方向）";
        }

        long elapsed = System.currentTimeMillis() - started;
        String reportId = "d-" + ID_FORMAT.format(LocalDateTime.now());

        DiagnosisReport report = new DiagnosisReport(
                reportId, nodeId, OffsetDateTime.now().toString(),
                degraded, degradeReason,
                safeLog.summary(),
                bundle.facts(),
                result.hypotheses(),
                new DiagnosisReport.Conclusion(
                        result.hypotheses().isEmpty() ? null : result.hypotheses().get(0).id(),
                        result.rootCause(), summary, result.confidence(), grounded),
                result.nextActions(),
                new DiagnosisReport.Cost(provider.name(), result.tokensIn(), result.tokensOut(), elapsed));

        store.save(report);
        log.info("诊断完成 node={} cause={} degraded={} reason={} elapsed={}ms",
                nodeId, result.rootCause(), degraded, degradeReason, elapsed);
        return report;
    }

    /**
     * 快照不存在或超过 60 秒时重采一次。
     * 采集失败不阻断诊断：沿用旧快照并在日志留痕，总比直接报错好。
     */
    private void refreshSnapshotIfStale(String nodeId) {
        String collectedAt = nodeStore.latestSnapshot(nodeId)
                .map(NodeSnapshot::collectedAt)
                .orElse(null);
        if (collectedAt != null && ageSeconds(collectedAt) <= SNAPSHOT_MAX_AGE_SEC) {
            return;
        }
        try {
            collectService.collect(new CollectOptions(null, List.of(nodeId), 0L, true));
            log.debug("诊断前已刷新快照 node={}", nodeId);
        } catch (Exception e) {
            log.warn("诊断前刷新快照失败，沿用旧快照 node={} reason={}", nodeId, e.toString());
        }
    }

    private long ageSeconds(String iso) {
        try {
            return Math.max(0,
                    Duration.between(OffsetDateTime.parse(iso), OffsetDateTime.now()).toSeconds());
        } catch (Exception e) {
            return Long.MAX_VALUE; // 解析不了就当作过期，重采一次
        }
    }

    /** 日志来自最新快照的尾部（M1 每条快照存 100 行），压缩后再脱敏。 */
    private CompressedLog compressLog(FactBundle bundle) {
        List<String> lines = new ArrayList<>();
        if (bundle.snapshot() != null && bundle.snapshot().logTail() != null) {
            bundle.snapshot().logTail().forEach(entry -> lines.add(
                    (entry.level() == null ? "" : entry.level() + " ")
                            + (entry.message() == null ? "" : entry.message())));
        }
        if (lines.isEmpty()) {
            return new CompressedLog(List.of(), 0, 0, "");
        }
        return LogCompressor.compress(lines, props.diagnosis() == null
                ? 10 : props.diagnosis().maxLogTemplates());
    }

    private boolean isGrounded(DiagnosisProvider.ProviderResult result, List<Fact> facts) {
        if (result.hypotheses().isEmpty()) {
            return false;
        }
        Set<String> ids = new HashSet<>();
        facts.forEach(f -> ids.add(f.id()));
        List<String> supporting = result.hypotheses().get(0).supporting();
        if (supporting == null || supporting.isEmpty()) {
            // "未发现异常"这类结论不需要证据，视为成立
            return result.rootCause() == RootCause.NONE;
        }
        return supporting.stream().allMatch(ids::contains);
    }

    public DiagnosisReport require(String reportId) {
        return store.find(reportId).orElseThrow(() ->
                new IllegalArgumentException("诊断报告不存在：" + reportId));
    }

    public List<DiagnosisReport> listByNode(String nodeId, int limit) {
        return store.listByNode(nodeId, Math.max(1, Math.min(limit, 50)));
    }

    String toJson(DiagnosisReport report) {
        try {
            return mapper.writeValueAsString(report);
        } catch (Exception e) {
            throw new IllegalStateException("报告序列化失败", e);
        }
    }
}
