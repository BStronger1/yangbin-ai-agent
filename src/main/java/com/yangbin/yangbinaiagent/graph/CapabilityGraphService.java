package com.yangbin.yangbinaiagent.graph;

import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Owner-scoped Bayesian Capability Graph built from WAL TaskTraceStore telemetry and cold-start priors.
 */
@Service
public class CapabilityGraphService {
    public record CapabilityPlanCandidate(
            String intent,
            String capability,
            String strategy,
            String tier,
            double expectedSuccess,
            double epistemicUncertainty,
            double p95Ms,
            double avgTokens,
            double avgUsd,
            int sampleCount,
            double utility
    ) {}

    public record CapabilityGraphSummary(
            String schemaVersion,
            String ownerScope,
            int observedTraces,
            int nodeCount,
            int edgeCount,
            List<CapabilityGraphNode> nodes,
            List<CapabilityGraphEdge> edges
    ) {}

    public record PlanRecommendation(
            String budgetTier,
            boolean autoApply,
            CapabilityPlanCandidate recommended,
            List<CapabilityPlanCandidate> candidates
    ) {}

    private static final Map<String, List<String>> INTENT_CAPABILITIES = Map.of(
            "rag_qa", List.of("flat_lookup", "table_verify"),
            "multi_hop_reasoning", List.of("multi_hop_kg", "temporal_resolution"),
            "table_verification", List.of("table_verify", "flat_lookup"),
            "coding_repair", List.of("code_patch", "multi_hop_kg"),
            "vision_ocr", List.of("ocr_vision", "table_verify"),
            "general_chat", List.of("flat_lookup")
    );

    private static final Map<String, Double> STRATEGY_BASE_TOKENS = Map.of(
            "no_rag", 0.0,
            "flat_bm25", 420.0,
            "flat_hybrid_rrf", 520.0,
            "dual_graph_1hop", 360.0,
            "dual_graph_gnn_2hop", 310.0,
            "mm_ocr_parser", 480.0
    );

    private static final Map<String, Double> TIER_COST_PER_1K = Map.of(
            "local", 0.00015,
            "flash", 0.00060,
            "pro", 0.00280
    );

    private static final Map<String, Double> TIER_BASE_LATENCY = Map.of(
            "local", 220.0,
            "flash", 1150.0,
            "pro", 2950.0
    );

    private static final class MutableEdge {
        final String sourceId;
        final String targetId;
        final String relation;
        double alpha;
        double beta;
        int sampleCount;
        double avgTokens;
        double avgUsd;
        final List<Double> latencies = new ArrayList<>();

        MutableEdge(String sourceId, String targetId, String relation, double alpha, double beta,
                    double avgTokens, double avgUsd, double initLatencyMs) {
            this.sourceId = sourceId;
            this.targetId = targetId;
            this.relation = relation;
            this.alpha = alpha;
            this.beta = beta;
            this.avgTokens = avgTokens;
            this.avgUsd = avgUsd;
            this.latencies.add(initLatencyMs);
        }

        void observe(boolean success, double latencyMs, double tokens, double costUsd) {
            if (success) alpha += 1.0;
            else beta += 1.0;
            int prev = sampleCount++;
            avgTokens = (avgTokens * prev + Math.max(0.0, tokens)) / sampleCount;
            avgUsd = (avgUsd * prev + Math.max(0.0, costUsd)) / sampleCount;
            latencies.add(Math.max(0.0, latencyMs));
            if (latencies.size() > 500) {
                latencies.remove(0);
            }
        }

        double successRate() {
            return alpha / Math.max(alpha + beta, 1e-9);
        }

        double uncertainty() {
            double total = alpha + beta;
            return Math.sqrt(Math.max((alpha * beta) / Math.max(total * total * (total + 1.0), 1e-9), 0.0));
        }

        double p95Ms() {
            if (latencies.isEmpty()) return 250.0;
            List<Double> sorted = new ArrayList<>(latencies);
            Collections.sort(sorted);
            int idx = Math.min(sorted.size() - 1, Math.max(0, (int) Math.ceil(0.95 * sorted.size()) - 1));
            return sorted.get(idx);
        }

        CapabilityGraphEdge toRecord() {
            return new CapabilityGraphEdge(sourceId, targetId, relation,
                    round6(successRate()), round6(uncertainty()), round3(p95Ms()),
                    round2(avgTokens), round6(avgUsd), sampleCount);
        }
    }

    private final TaskTraceStore traceStore;
    private final Map<String, List<TaskTraceStore.TraceRecord>> syntheticObservations = new LinkedHashMap<>();

    @Autowired
    public CapabilityGraphService(@Autowired(required = false) TaskTraceStore traceStore) {
        this.traceStore = traceStore;
    }

    public synchronized void recordSyntheticObservation(String owner, TaskTraceStore.TraceRecord record) {
        if (owner == null || owner.isBlank() || record == null) return;
        syntheticObservations.computeIfAbsent(owner, k -> new ArrayList<>()).add(record);
    }

    public CapabilityGraphSummary summaryForCurrentOwner() {
        String owner = requireOwner();
        GraphState state = buildState(owner);
        return new CapabilityGraphSummary(
                "capability-graph-v1",
                "owner_scoped",
                state.observedTraces,
                state.nodes.size(),
                state.edges.size(),
                List.copyOf(state.nodes.values()),
                state.edges.values().stream().map(MutableEdge::toRecord).toList()
        );
    }

    public PlanRecommendation recommendPlan(String intent, String budgetTier, String capabilityHint) {
        String owner = requireOwner();
        String normIntent = INTENT_CAPABILITIES.containsKey(intent) ? intent : "rag_qa";
        String normBudget = Set.of("economy", "balanced", "quality").contains(budgetTier) ? budgetTier : "balanced";
        GraphState state = buildState(owner);

        double lamCost = switch (normBudget) {
            case "economy" -> 140.0;
            case "quality" -> 8.0;
            default -> 45.0;
        };
        double lamLat = switch (normBudget) {
            case "economy" -> 0.00012;
            case "quality" -> 0.00001;
            default -> 0.00005;
        };

        String intentNode = "TaskIntent:" + normIntent;
        List<MutableEdge> reqEdges = state.edges.values().stream()
                .filter(e -> e.sourceId.equals(intentNode) && "REQUIRES".equals(e.relation))
                .toList();
        if (capabilityHint != null && !capabilityHint.isBlank()) {
            String hintedNode = "AtomicCapability:" + capabilityHint;
            List<MutableEdge> filtered = reqEdges.stream().filter(e -> e.targetId.equals(hintedNode)).toList();
            if (!filtered.isEmpty()) reqEdges = filtered;
        }

        List<CapabilityPlanCandidate> candidates = new ArrayList<>();
        for (MutableEdge e1 : reqEdges) {
            String capLabel = state.nodes.get(e1.targetId).label();
            for (MutableEdge e2 : state.edges.values()) {
                if (!e2.sourceId.equals(e1.targetId) || !"SUPPORTED_BY".equals(e2.relation)) continue;
                String stratLabel = state.nodes.get(e2.targetId).label();
                for (MutableEdge e3 : state.edges.values()) {
                    if (!e3.sourceId.equals(e2.targetId) || !"EXECUTES_ON".equals(e3.relation)) continue;
                    String tierLabel = state.nodes.get(e3.targetId).label();
                    double succ = Math.min(0.99, Math.max(0.01,
                            0.2 * e1.successRate() + 0.4 * e2.successRate() + 0.4 * e3.successRate()));
                    double unc = 0.5 * (e2.uncertainty() + e3.uncertainty());
                    double p95 = e3.p95Ms();
                    double avgUsd = e3.avgUsd;
                    double utility = succ - lamCost * avgUsd - lamLat * p95 - 0.05 * unc;
                    candidates.add(new CapabilityPlanCandidate(
                            normIntent, capLabel, stratLabel, tierLabel,
                            round6(succ), round6(unc), round2(p95), round2(e3.avgTokens),
                            round6(avgUsd), e3.sampleCount, round6(utility)
                    ));
                }
            }
        }
        candidates.sort(Comparator.comparingDouble(CapabilityPlanCandidate::utility).reversed());
        CapabilityPlanCandidate best = candidates.isEmpty() ? null : candidates.get(0);
        List<CapabilityPlanCandidate> top = candidates.size() > 6 ? candidates.subList(0, 6) : candidates;
        return new PlanRecommendation(normBudget, false, best, List.copyOf(top));
    }

    private static final class GraphState {
        final Map<String, CapabilityGraphNode> nodes = new LinkedHashMap<>();
        final Map<String, MutableEdge> edges = new LinkedHashMap<>();
        int observedTraces = 0;

        void ensureNode(String type, String label) {
            String id = type + ":" + label;
            nodes.putIfAbsent(id, new CapabilityGraphNode(id, type, label, Map.of()));
        }

        MutableEdge ensureEdge(String src, String dst, String rel, double a, double b,
                               double avgTok, double avgUsd, double initLat) {
            String key = src + "->" + dst + ":" + rel;
            return edges.computeIfAbsent(key, k -> new MutableEdge(src, dst, rel, a, b, avgTok, avgUsd, initLat));
        }
    }

    private synchronized GraphState buildState(String owner) {
        GraphState s = new GraphState();
        INTENT_CAPABILITIES.forEach((intent, caps) -> {
            s.ensureNode("TaskIntent", intent);
            for (int i = 0; i < caps.size(); i++) {
                String cap = caps.get(i);
                s.ensureNode("AtomicCapability", cap);
                s.ensureEdge("TaskIntent:" + intent, "AtomicCapability:" + cap, "REQUIRES",
                        4.0 - 0.5 * i, 1.0, 200.0, 0.0002, 40.0);
            }
        });

        Map<String, List<Object[]>> capStrats = Map.of(
                "flat_lookup", List.of(new Object[]{"flat_hybrid_rrf", 3.5, 1.0}, new Object[]{"flat_bm25", 3.0, 1.2}, new Object[]{"dual_graph_1hop", 3.8, 1.0}),
                "multi_hop_kg", List.of(new Object[]{"dual_graph_gnn_2hop", 4.5, 0.8}, new Object[]{"dual_graph_1hop", 2.8, 1.6}, new Object[]{"flat_hybrid_rrf", 1.5, 2.8}),
                "temporal_resolution", List.of(new Object[]{"dual_graph_gnn_2hop", 4.4, 0.9}, new Object[]{"dual_graph_1hop", 3.2, 1.3}, new Object[]{"flat_bm25", 1.2, 3.2}),
                "table_verify", List.of(new Object[]{"dual_graph_1hop", 4.0, 1.0}, new Object[]{"flat_hybrid_rrf", 3.2, 1.4}, new Object[]{"mm_ocr_parser", 3.5, 1.2}),
                "code_patch", List.of(new Object[]{"dual_graph_gnn_2hop", 4.2, 1.0}, new Object[]{"dual_graph_1hop", 3.4, 1.3}, new Object[]{"no_rag", 2.0, 2.0}),
                "ocr_vision", List.of(new Object[]{"mm_ocr_parser", 4.3, 0.9}, new Object[]{"dual_graph_1hop", 3.0, 1.5})
        );
        capStrats.forEach((cap, list) -> {
            s.ensureNode("AtomicCapability", cap);
            for (Object[] row : list) {
                String strat = (String) row[0];
                s.ensureNode("StrategyTool", strat);
                double tok = STRATEGY_BASE_TOKENS.getOrDefault(strat, 400.0);
                s.ensureEdge("AtomicCapability:" + cap, "StrategyTool:" + strat, "SUPPORTED_BY",
                        (double) row[1], (double) row[2], tok, tok * 0.0005 / 1000.0, 60.0);
            }
        });

        for (String strat : STRATEGY_BASE_TOKENS.keySet()) {
            s.ensureNode("StrategyTool", strat);
            double tok = STRATEGY_BASE_TOKENS.get(strat) + 320.0;
            for (String tier : TIER_COST_PER_1K.keySet()) {
                s.ensureNode("ModelTier", tier);
                double a = "dual_graph_gnn_2hop".equals(strat) ? 4.4 : ("dual_graph_1hop".equals(strat) ? 3.8 : 3.0);
                double b = "pro".equals(tier) ? 0.6 : ("flash".equals(tier) ? 0.8 : 1.2);
                double cost = (tok / 1000.0) * TIER_COST_PER_1K.get(tier);
                double lat = TIER_BASE_LATENCY.get(tier) + (strat.contains("gnn") ? 45.0 : 20.0);
                s.ensureEdge("StrategyTool:" + strat, "ModelTier:" + tier, "EXECUTES_ON",
                        a, b, tok, cost, lat);
            }
        }

        List<TaskTraceStore.TraceRecord> traces = new ArrayList<>();
        if (traceStore != null) {
            try {
                traces.addAll(traceStore.listTraces(owner, null, 200));
            } catch (RuntimeException ignored) {
                // Keep cold-start priors if trace store has no entries for this owner yet
            }
        }
        traces.addAll(syntheticObservations.getOrDefault(owner, List.of()));
        for (TaskTraceStore.TraceRecord tr : traces) {
            observeTrace(s, tr);
        }
        return s;
    }

    private void observeTrace(GraphState s, TaskTraceStore.TraceRecord tr) {
        if (tr == null) return;
        s.observedTraces++;
        boolean ok = "SUCCEEDED".equalsIgnoreCase(tr.status());
        String intent = mapTaskToIntent(tr.taskType());
        String cap = INTENT_CAPABILITIES.getOrDefault(intent, List.of("flat_lookup")).get(0);
        String strat = inferStrategy(tr);
        String tier = TIER_COST_PER_1K.containsKey(tr.routerTier()) ? tr.routerTier() : "flash";
        double tokens = (tr.inputTokens() != null ? tr.inputTokens() : 0L)
                + (tr.outputTokens() != null ? tr.outputTokens() : 0L);
        if (tokens <= 0) tokens = STRATEGY_BASE_TOKENS.getOrDefault(strat, 400.0) + 320.0;
        Double usd = ModelGovernance.estimateCostUsd(tr.model(), tr.inputTokens(), tr.outputTokens());
        double cost = usd != null ? usd : (tokens / 1000.0) * TIER_COST_PER_1K.getOrDefault(tier, 0.0006);
        double lat = Math.max(10.0, tr.durationMs());

        s.ensureNode("TaskIntent", intent);
        s.ensureNode("AtomicCapability", cap);
        s.ensureNode("StrategyTool", strat);
        s.ensureNode("ModelTier", tier);

        s.ensureEdge("TaskIntent:" + intent, "AtomicCapability:" + cap, "REQUIRES", 2.0, 1.0, 200.0, 0.0002, 40.0)
                .observe(ok, lat * 0.1, tokens * 0.1, cost * 0.1);
        s.ensureEdge("AtomicCapability:" + cap, "StrategyTool:" + strat, "SUPPORTED_BY", 2.0, 1.0, 400.0, 0.0003, 60.0)
                .observe(ok, lat * 0.25, tokens * 0.35, cost * 0.2);
        s.ensureEdge("StrategyTool:" + strat, "ModelTier:" + tier, "EXECUTES_ON", 2.0, 1.0, 600.0, 0.0005, 300.0)
                .observe(ok, lat, tokens, cost);
    }

    private static String mapTaskToIntent(String taskType) {
        if (taskType == null) return "rag_qa";
        String t = taskType.toLowerCase(Locale.ROOT);
        if (t.contains("coding")) return "coding_repair";
        if (t.contains("vision") || t.contains("mm")) return "vision_ocr";
        if (t.contains("table")) return "table_verification";
        if (t.contains("multi") || t.contains("research")) return "multi_hop_reasoning";
        if (t.contains("chat")) return "general_chat";
        return "rag_qa";
    }

    private static String inferStrategy(TaskTraceStore.TraceRecord tr) {
        if (tr.spans() != null) {
            for (var sp : tr.spans()) {
                if ("vision".equals(sp.kind())) return "mm_ocr_parser";
                if ("memory".equals(sp.kind())) return "dual_graph_1hop";
                if ("rag".equals(sp.kind())) return "flat_hybrid_rrf";
            }
        }
        return "coding".equalsIgnoreCase(tr.taskType()) ? "dual_graph_gnn_2hop" : "flat_hybrid_rrf";
    }

    private static String requireOwner() {
        try {
            return UserContext.current().id();
        } catch (IllegalStateException ex) {
            throw new DualGraphUnauthorizedException("请先登录");
        }
    }

    public static final class DualGraphUnauthorizedException extends RuntimeException {
        public DualGraphUnauthorizedException(String message) { super(message); }
    }

    private static double round6(double v) { return Math.round(v * 1_000_000.0) / 1_000_000.0; }
    private static double round3(double v) { return Math.round(v * 1_000.0) / 1_000.0; }
    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
}
