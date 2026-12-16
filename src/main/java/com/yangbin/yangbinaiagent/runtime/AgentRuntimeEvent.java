package com.yangbin.yangbinaiagent.runtime;

import com.yangbin.yangbinaiagent.security.UserContext;

import java.util.*;
import java.util.regex.Pattern;

/** Only correlation IDs, closed vocabularies and whitelisted primitive measurements cross this boundary. */
public record AgentRuntimeEvent(String eventId, String traceId, String requestId, String ownerId,
                                Workspace workspace, Stage stage, EventType eventType, Status status,
                                long timestampMs, Map<String,Object> metrics) {
    public enum Workspace { CHAT, WORK, CODING, AGENT, SYSTEM }
    public enum Stage { ROUTER, TRACE, EXECUTION, SECURITY, TELEMETRY }
    public enum EventType { PIPELINE_START, PIPELINE_END, INTERCEPTOR_BEFORE, INTERCEPTOR_AFTER, INTERCEPTOR_ERROR,
        ACTION_START, ACTION_END, PIPELINE_ERROR, BLOCK, SHORT_CIRCUIT, SECURITY_AUDIT, TELEMETRY, ROUTE_DECISION, TRACE_STORED, BEST_OF_K_RANKED, HUNKS_PARSED, HUNKS_PREVIEWED, CHECKPOINT_FORKED,
        CODING_KNOWLEDGE_SEARCH, CASCADE_EVALUATED, CASCADE_ESCALATED, CASCADE_RECOVERED, CASCADE_FALLBACK, INFERENCE_SLA_BREACH, MEMORY_CONFLICT_RESOLVED, KNOWLEDGE_INGESTED, CLAIM_GROUNDING_VERIFIED, WORK_DAG_HITL_RESUMED, EVAL_AB_COMPLETED }
    public enum Status { RUNNING, SUCCEEDED, FAILED, CANCELLED, UNKNOWN, ALLOW, BLOCKED, SHORT_CIRCUITED }
    public enum Failure { VALIDATION, TIMEOUT, CANCELLED, INTERNAL }
    private static final Pattern ID = Pattern.compile("(?i)[a-f0-9]{32}|[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    private static final Set<String> COUNTERS = Set.of("durationMs", "latencyMs", "hitCount", "spanCount", "count", "order",
            "chunkCount", "tableCount", "inputTokens", "outputTokens", "ttftMs", "tpotMs");
    private static final Set<String> FLAGS = Set.of("shadowOnly", "applied", "fallback", "rerankApplied", "multimodal", "audited", "passed");

    private static final Set<String> CASCADE_REASONS = Set.of("empty_or_truncated", "invalid_json",
            "citation_tampering_or_misbind", "low_faithfulness", "low_confidence_unverified",
            "no_stronger_tier", "escalation_disabled", "budget_denied", "escalation_failed", "escalation_did_not_improve");

    public static boolean validCascadeReason(Object value) {
        return value instanceof String reason && CASCADE_REASONS.contains(reason);
    }

    public AgentRuntimeEvent {
        if (!UserContext.validId(ownerId)) throw new IllegalArgumentException("Invalid event owner");
        eventId = correlation(eventId, null);
        requestId = correlation(requestId, null);
        traceId = correlation(traceId, requestId);
        Objects.requireNonNull(workspace); Objects.requireNonNull(stage);
        Objects.requireNonNull(eventType); Objects.requireNonNull(status);
        if (timestampMs < 0) throw new IllegalArgumentException("Invalid timestamp");
        metrics = eventType == EventType.EVAL_AB_COMPLETED ? evalMetrics(metrics) : clean(metrics);
    }

    private static Map<String,Object> evalMetrics(Map<String,Object> source) {
        if (source == null || !(source.get("runId") instanceof String id) || !validCorrelationId(id)
                || !(source.get("datasetSha256") instanceof String sha) || !sha.matches("[a-f0-9]{64}")
                || !(source.get("verdict") instanceof String verdict)
                || !Set.of("PROMOTE", "REJECT_REGRESSION", "INCONCLUSIVE").contains(verdict)
                || !(source.get("mcnemarP") instanceof Number p) || !Double.isFinite(p.doubleValue())
                || p.doubleValue() < 0 || p.doubleValue() > 1
                || !(source.get("sampleCount") instanceof Integer count) || count < 1) {
            throw new IllegalArgumentException("Invalid evaluation metrics");
        }
        return Map.of("runId", id, "datasetSha256", sha, "verdict", verdict,
                "mcnemarP", p.doubleValue(), "sampleCount", count);
    }

    public static boolean validCorrelationId(String value) { return value != null && ID.matcher(value).matches(); }

    static String correlation(String value, String fallback) {
        if (value == null) return fallback == null ? UUID.randomUUID().toString() : fallback;
        if (!validCorrelationId(value)) throw new IllegalArgumentException("Invalid correlation ID");
        return value;
    }

    private static Map<String,Object> clean(Map<String,Object> source) {
        if (source == null || source.isEmpty()) return Map.of();
        var safe = new HashMap<String,Object>();
        for (String key : COUNTERS) {
            Object value = source.get(key);
            if (value instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() >= 0
                    && n.doubleValue() <= 1_000_000_000_000L) {
                if (n instanceof Double || n instanceof Float) safe.put(key, n.doubleValue());
                else safe.put(key, n.longValue());
            }
        }
        for (String key : FLAGS) if (source.get(key) instanceof Boolean flag) safe.put(key, flag);
        if (source.get("format") instanceof String format && Set.of("docx", "xlsx", "html", "pdf", "md", "txt", "png", "jpg", "code").contains(format))
            safe.put("format", format);
        if (source.get("retrievalMode") instanceof String mode && Set.of("hybrid_rrf", "bm25_fallback").contains(mode))
            safe.put("retrievalMode", mode);
        if (source.get("cascadeReason") instanceof String reason && validCascadeReason(reason)) safe.put("cascadeReason", reason);
        if (source.get("sourceType") instanceof String srcType && Set.of("rag", "mcp", "document", "user", "tool").contains(srcType))
            safe.put("sourceType", srcType);
        if (source.get("riskLevel") instanceof String risk && Set.of("NONE", "LOW", "MEDIUM", "HIGH", "CRITICAL").contains(risk))
            safe.put("riskLevel", risk);
        if (source.get("failure") instanceof Failure failure) safe.put("failure", failure);
        if (source.get("policy") instanceof PipelineDecision.Kind policy) safe.put("policy", policy);
        return Map.copyOf(safe);
    }
}
