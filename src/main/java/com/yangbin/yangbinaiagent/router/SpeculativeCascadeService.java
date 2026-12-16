package com.yangbin.yangbinaiagent.router;

import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.rag.CitationVerifier.EvidenceChunk;
import com.yangbin.yangbinaiagent.router.CascadeQualityGate.CascadePolicy;
import com.yangbin.yangbinaiagent.router.CascadeQualityGate.GateVerdict;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import static com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent.EventType.*;
import static com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent.Status.*;

/** Executes one draft and at most one budget-admitted replacement. Never retries side effects itself. */
@Service
public class SpeculativeCascadeService {
    public enum EscalationTarget { STRONGEST, NEXT }
    public record CascadeRequest(String initialTier, List<EvidenceChunk> evidence, boolean requireJson,
                                 double routerConfidence, boolean cascadeAllowed, EscalationTarget target) {
        public CascadeRequest {
            Objects.requireNonNull(initialTier);
            evidence = evidence == null ? List.of() : List.copyOf(evidence);
            Objects.requireNonNull(target);
        }
        public CascadeRequest(String initialTier, List<EvidenceChunk> evidence, boolean requireJson,
                              double routerConfidence, boolean cascadeAllowed) {
            this(initialTier, evidence, requireJson, routerConfidence, cascadeAllowed, EscalationTarget.STRONGEST);
        }
        @Override public String toString() {
            return "CascadeRequest[evidenceCount=" + evidence.size() + ", requireJson=" + requireJson + "]";
        }
    }

    /** cascaded means a second execution was attempted, not that its answer was selected. */
    public record CascadeResult(String answer, String finalTier, boolean cascaded, boolean recovered,
                                String fallbackReason, GateVerdict draftVerdict, GateVerdict escalationVerdict) {
        public String triggerReason() { return draftVerdict == null ? null : draftVerdict.triggerReason(); }
        public boolean escalationDidNotImprove() { return "escalation_did_not_improve".equals(fallbackReason); }
        public GateVerdict selectedVerdict() { return recovered ? escalationVerdict : draftVerdict; }
        @Override public String toString() {
            return "CascadeResult[cascaded=" + cascaded + ", recovered=" + recovered + ", fallback=" + fallbackReason + "]";
        }
    }

    public record CascadeStats(boolean enabled, long evaluatedCount, long triggeredCount, long recoveredCount,
                               long keptDraftCount, long budgetDeniedCount, long escalationFailedCount,
                               double avgGateLatencyMs, Map<String, Long> triggerReasons) {
        public CascadeStats { triggerReasons = Map.copyOf(triggerReasons); }
        static CascadeStats disabled() { return new CascadeStats(false, 0, 0, 0, 0, 0, 0, 0, Map.of()); }
    }

    private final RouterProperties properties;
    private final CascadeQualityGate gate;
    private final AgentEventBus events;
    private final TaskTraceStore traces;
    private final Counters total = new Counters();
    private final Map<String, Counters> byOwner = new HashMap<>();

    public SpeculativeCascadeService(RouterProperties properties, CascadeQualityGate gate,
                                     AgentEventBus events, TaskTraceStore traces) {
        this.properties = properties;
        this.gate = gate;
        this.events = events;
        this.traces = traces;
    }

    public CascadeResult execute(CascadeRequest req, Function<String, String> tierExecutor,
                                 BooleanSupplier escalationBudgetAdmit) {
        String initial = req.initialTier();
        if (!properties.isCascadeEnabled() || !req.cascadeAllowed())
            return new CascadeResult(tierExecutor.apply(initial), initial, false, false, null, null, null);

        long start = System.nanoTime();
        var context = Correlation.capture();
        var policy = new CascadePolicy(properties.getCascadeMinFaithfulness(), properties.getCascadeConfidenceReviewFloor());
        String draft = tierExecutor.apply(initial); // No draft exists to fall back to if this call fails.
        GateVerdict first = gate.evaluate(draft, req.evidence(), req.requireJson(), req.routerConfidence(), initial, policy);
        publish(context, CASCADE_EVALUATED, first.passed() ? SUCCEEDED : BLOCKED, first.triggerReason(), first);
        CascadeResult result = first.passed()
                ? new CascadeResult(draft, initial, false, false, null, first, null)
                : escalate(req, draft, first, policy, context, tierExecutor, escalationBudgetAdmit);
        record(context.owner(), result);
        if (!first.passed()) {
            if (result.recovered()) publish(context, CASCADE_RECOVERED, SUCCEEDED, first.triggerReason(), result.escalationVerdict());
            else publish(context, CASCADE_FALLBACK, FAILED, result.fallbackReason(), result.escalationVerdict());
        }
        trace(context, result, (System.nanoTime() - start) / 1_000_000);
        return result;
    }

    private CascadeResult escalate(CascadeRequest req, String draft, GateVerdict first, CascadePolicy policy,
                                   Correlation context, Function<String, String> executor, BooleanSupplier admit) {
        String initial = req.initialTier();
        String target = strongerTier(initial, req.target());
        String blocked = null;
        if (properties.getCascadeMaxEscalations() == 0) blocked = "escalation_disabled";
        else if (target == null) blocked = "no_stronger_tier";
        else if (!admitted(admit)) blocked = "budget_denied";
        if (blocked != null) return new CascadeResult(draft, initial, false, false, blocked, first, null);

        publish(context, CASCADE_ESCALATED, RUNNING, first.triggerReason(), null);
        try {
            String candidate = executor.apply(target);
            GateVerdict second = gate.evaluate(candidate, req.evidence(), req.requireJson(), req.routerConfidence(), target, policy);
            if (second.passed() || improved(first, second))
                return new CascadeResult(candidate, target, true, true, null, first, second);
            return new CascadeResult(draft, initial, true, false, "escalation_did_not_improve", first, second);
        } catch (RuntimeException failed) {
            return new CascadeResult(draft, initial, true, false, "escalation_failed", first, null);
        }
    }

    private static boolean admitted(BooleanSupplier admit) {
        try { return admit != null && admit.getAsBoolean(); }
        catch (RuntimeException unavailable) { return false; }
    }

    // A better ratio must not hide a structural failure or introduce an integrity violation.
    private static boolean improved(GateVerdict first, GateVerdict second) {
        return "low_faithfulness".equals(second.triggerReason()) && second.faithfulnessScore() > first.faithfulnessScore();
    }

    private static String strongerTier(String tier, EscalationTarget target) {
        return switch (tier) {
            case "local" -> target == EscalationTarget.NEXT ? "flash" : "pro";
            case "flash" -> "pro";
            case "mm_ocr_text" -> target == EscalationTarget.NEXT ? "mm_local_vlm" : "mm_cloud_vlm";
            case "mm_local_vlm" -> "mm_cloud_vlm";
            default -> null;
        };
    }

    private static String currentOwner() {
        try { return UserContext.current().id(); }
        catch (IllegalStateException missing) { return null; }
    }

    // Capture once before callbacks. Never recover an absent principal as admin or accept an owner from a prompt.
    private record Correlation(String owner, String request, String trace) {
        static Correlation capture() {
            String request = MDC.get("requestId"), trace = MDC.get("traceId");
            if (!AgentRuntimeEvent.validCorrelationId(request)) request = UUID.randomUUID().toString();
            return new Correlation(currentOwner(), request, AgentRuntimeEvent.validCorrelationId(trace) ? trace : request);
        }
    }

    private void publish(Correlation context, AgentRuntimeEvent.EventType type, AgentRuntimeEvent.Status status,
                         String reason, GateVerdict verdict) {
        if (context.owner() == null) return;
        var metrics = new HashMap<String, Object>();
        if (reason != null) metrics.put("cascadeReason", reason);
        if (verdict != null) {
            metrics.put("passed", verdict.passed());
            metrics.put("latencyMs", verdict.gateLatencyNanos() / 1_000_000.0);
        }
        try {
            events.publish(new AgentRuntimeEvent(null, context.trace(), context.request(), context.owner(),
                    AgentRuntimeEvent.Workspace.SYSTEM, AgentRuntimeEvent.Stage.ROUTER, type, status,
                    System.currentTimeMillis(), metrics));
        } catch (RuntimeException ignored) { /* Observers cannot change execution or budget decisions. */ }
    }

    private void trace(Correlation context, CascadeResult result, long durationMs) {
        if (context.owner() == null) return;
        var meta = new HashMap<String, Object>();
        meta.put("tier", RouterProperties.TIER_NAMES.contains(result.finalTier()) ? result.finalTier() : "unknown");
        meta.put("attempts", result.cascaded() ? 2 : 1);
        meta.put("applied", result.recovered());
        meta.put("fallback", result.fallbackReason() != null);
        meta.put("passed", result.selectedVerdict().passed());
        if (result.triggerReason() != null)
            meta.put("cascadeReason", result.fallbackReason() == null ? result.triggerReason() : result.fallbackReason());
        try {
            traces.recordSpan(context.owner(), context.request(), "cascade", "cascade",
                    result.selectedVerdict().passed() ? "SUCCEEDED" : "FAILED", durationMs, meta);
        } catch (RuntimeException ignored) { /* Best-effort span, not a separate task completion. */ }
    }

    // Only constant-size bookkeeping is locked. Executors, admission, verification and observers run outside it.
    private synchronized void record(String owner, CascadeResult result) {
        total.add(result);
        byOwner.computeIfAbsent(owner, ignored -> new Counters()).add(result);
    }

    public synchronized CascadeStats stats() { return total.snapshot(properties.isCascadeEnabled()); }

    synchronized CascadeStats currentUserStats() {
        return byOwner.getOrDefault(currentOwner(), new Counters()).snapshot(properties.isCascadeEnabled());
    }

    private static final class Counters {
        private long evaluated, triggered, recovered, denied, failed, gateCalls, nanos;
        private final Map<String, Long> reasons = new HashMap<>();

        void add(CascadeResult result) {
            evaluated++;
            gateCalls++;
            nanos += result.draftVerdict().gateLatencyNanos();
            if (result.escalationVerdict() != null) {
                gateCalls++;
                nanos += result.escalationVerdict().gateLatencyNanos();
            }
            if (result.triggerReason() != null) {
                triggered++;
                reasons.merge(result.triggerReason(), 1L, Long::sum);
            }
            if (result.recovered()) recovered++;
            if ("budget_denied".equals(result.fallbackReason())) denied++;
            if ("escalation_failed".equals(result.fallbackReason())) failed++;
        }

        CascadeStats snapshot(boolean enabled) {
            return new CascadeStats(enabled, evaluated, triggered, recovered, triggered - recovered, denied, failed,
                    gateCalls == 0 ? 0 : nanos / (1_000_000.0 * gateCalls), reasons);
        }
    }
}
