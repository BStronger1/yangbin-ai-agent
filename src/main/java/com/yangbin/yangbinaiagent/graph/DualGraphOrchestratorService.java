package com.yangbin.yangbinaiagent.graph;

import com.yangbin.yangbinaiagent.eval.EvalStatistics;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.memory.KnowledgeGraphBuilder;
import com.yangbin.yangbinaiagent.memory.KnowledgeTriple;
import com.yangbin.yangbinaiagent.memory.MemoryService;
import com.yangbin.yangbinaiagent.rag.MultimodalDocumentParser;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * Orchestrates Knowledge Graph + Capability Graph unified snapshots and fail-closed routing plans.
 */
@Service
public class DualGraphOrchestratorService {
    public record FlywheelSample(
            String ownerId,
            String traceId,
            String intent,
            String tier,
            boolean passed,
            int citationViolations,
            int securityHits,
            long ttftMs,
            double estimatedUsd
    ) {}

    public record FlywheelPairInput(FlywheelSample baseline, FlywheelSample candidate) {}

    public record FlywheelSyncResult(
            String schemaVersion,
            String ownerScope,
            int pairCount,
            int observedTracesAfterSync,
            String verdict,
            double mcnemarP,
            double passRateDelta,
            Double costDeltaPct,
            boolean capabilityUpdated
    ) {}

    private final CapabilityGraphService capabilityService;
    private final MemoryService memoryService;
    private final DualGraphCascadeGate cascadeGate;
    private final KnowledgeGraphBuilder kgBuilder = new KnowledgeGraphBuilder();

    @Autowired
    public DualGraphOrchestratorService(
            CapabilityGraphService capabilityService,
            @Autowired(required = false) MemoryService memoryService,
            @Autowired(required = false) DualGraphCascadeGate cascadeGate
    ) {
        this.capabilityService = capabilityService;
        this.memoryService = memoryService;
        this.cascadeGate = cascadeGate;
    }

    public DualGraphOrchestratorService(
            CapabilityGraphService capabilityService,
            MemoryService memoryService
    ) {
        this(capabilityService, memoryService, null);
    }

    public DualGraphSnapshot summary(String projectId, List<MemoryService.Item> overrideItems) {
        try {
            UserContext.current();
        } catch (IllegalStateException ex) {
            throw new CapabilityGraphService.DualGraphUnauthorizedException("请先登录");
        }
        var capSummary = capabilityService.summaryForCurrentOwner();
        List<MemoryService.Item> items = overrideItems != null ? overrideItems : List.of();
        var kgSnap = kgBuilder.build(items);
        List<DualGraphSnapshot.CrossLayerBinding> bindings = new ArrayList<>();
        for (KnowledgeTriple triple : kgSnap.triples()) {
            if (!triple.isActive()) continue;
            String capTarget = mapTripleToCapability(triple.relation());
            bindings.add(new DualGraphSnapshot.CrossLayerBinding(
                    triple.evidenceId(),
                    triple.relation(),
                    "AtomicCapability:" + capTarget,
                    triple.confidence()
            ));
        }
        return new DualGraphSnapshot(
                "dual-graph-snapshot-v1",
                projectId,
                kgSnap.triples().size(),
                kgSnap.activeTripleCount(),
                kgSnap.supersededTripleCount(),
                capSummary.nodeCount(),
                capSummary.edgeCount(),
                bindings.size(),
                kgSnap.triples(),
                capSummary.nodes(),
                capSummary.edges(),
                List.copyOf(bindings),
                kgSnap.relationCounts()
        );
    }

    public CapabilityGraphService.PlanRecommendation plan(String intent, String budgetTier, String capabilityHint) {
        // Planning is advisory only; autoApply stays false (fail-closed)
        return capabilityService.recommendPlan(intent, budgetTier, capabilityHint);
    }

    public DualGraphCascadeGate.GateDecision evaluateCascadeRisk(double[] features) {
        if (cascadeGate == null) {
            return new DualGraphCascadeGate.GateDecision(false, 1.0, 1.0, true, "gate_unwired_fail_closed");
        }
        return cascadeGate.score(features);
    }

    public FlywheelSyncResult flywheelSync(List<FlywheelPairInput> pairs) {
        String owner;
        try {
            owner = UserContext.current().id();
        } catch (IllegalStateException ex) {
            throw new CapabilityGraphService.DualGraphUnauthorizedException("请先登录");
        }
        if (pairs == null || pairs.isEmpty()) {
            var cap = capabilityService.summaryForCurrentOwner();
            return new FlywheelSyncResult("dual-graph-flywheel-v1", "owner_scoped", 0,
                    cap.observedTraces(), "INCONCLUSIVE", 1.0, 0.0, null, false);
        }
        List<EvalStatistics.Pair> statPairs = new ArrayList<>(pairs.size());
        for (FlywheelPairInput p : pairs) {
            if (p == null || p.baseline() == null || p.candidate() == null) {
                throw new IllegalArgumentException("Invalid flywheel pair");
            }
            if ((p.baseline().ownerId() != null && !owner.equals(p.baseline().ownerId()))
                    || (p.candidate().ownerId() != null && !owner.equals(p.candidate().ownerId()))) {
                throw new CapabilityGraphService.DualGraphUnauthorizedException("禁止跨租户访问评估轨迹");
            }
            var b = p.baseline();
            var c = p.candidate();
            statPairs.add(new EvalStatistics.Pair(
                    new EvalStatistics.Outcome(b.passed(), b.citationViolations(), b.securityHits(), b.ttftMs(), b.estimatedUsd()),
                    new EvalStatistics.Outcome(c.passed(), c.citationViolations(), c.securityHits(), c.ttftMs(), c.estimatedUsd())
            ));
        }
        EvalStatistics.Report rep = EvalStatistics.summarize(statPairs);
        boolean shouldUpdate = rep.verdict() != EvalStatistics.Verdict.REJECT_REGRESSION;
        if (shouldUpdate) {
            for (FlywheelPairInput p : pairs) {
                var c = p.candidate();
                capabilityService.recordSyntheticObservation(owner, new TaskTraceStore.TraceRecord(
                        c.traceId() == null ? "fw-trace" : c.traceId(),
                        "flywheel-sync",
                        owner,
                        c.intent() == null ? "rag_qa" : c.intent(),
                        c.passed() ? "SUCCEEDED" : "FAILED",
                        1000L,
                        c.ttftMs(),
                        "dual-graph-flywheel",
                        c.tier() == null ? "flash" : c.tier(),
                        320L,
                        120L,
                        c.ttftMs(),
                        0.95,
                        0.0,
                        c.tier() == null ? "flash" : c.tier(),
                        null,
                        List.of()
                ));
            }
        }
        var capAfter = capabilityService.summaryForCurrentOwner();
        return new FlywheelSyncResult(
                "dual-graph-flywheel-v1",
                "owner_scoped",
                statPairs.size(),
                capAfter.observedTraces(),
                rep.verdict().name(),
                rep.mcnemarP(),
                rep.passRateDelta().value(),
                rep.costDeltaPct() == null ? null : rep.costDeltaPct().value(),
                shouldUpdate
        );
    }

    public DualGraphSnapshot ingestParsedDocument(String projectId, MultimodalDocumentParser.ParsedDocument doc) {
        String owner;
        try {
            owner = UserContext.current().id();
        } catch (IllegalStateException ex) {
            throw new CapabilityGraphService.DualGraphUnauthorizedException("请先登录");
        }
        if (doc == null || doc.blocks().isEmpty()) {
            return summary(projectId, List.of());
        }
        List<MemoryService.Item> items = new ArrayList<>();
        for (var block : doc.blocks()) {
            String capModality = switch (block.modality()) {
                case "table" -> "VISUAL_TABLE";
                case "figure" -> "CHART_SERIES";
                case "ocr_page" -> "OCR_SPAN";
                default -> "TEXT_BLOCK";
            };
            MemoryService.Item it = new MemoryService.Item();
            it.id = block.blockId();
            it.key = capModality + ":" + block.sectionHeading();
            it.content = (block.caption().isBlank() ? "" : block.caption() + " - ") + block.text();
            it.kind = capModality;
            it.status = "ACTIVE";
            it.version = 1;
            items.add(it);
            // Update owner multimodal capability prior deterministically (no external model call)
            String tier = "table".equals(block.modality()) || "figure".equals(block.modality()) ? "mm_local_vlm" : "mm_ocr_text";
            capabilityService.recordSyntheticObservation(owner, new TaskTraceStore.TraceRecord(
                    "mm-" + block.blockId(), "mm-ingest", owner, "vision_ocr",
                    block.truncated() ? "FAILED" : "SUCCEEDED",
                    1000L, 280L, "multimodal", tier, 240L, 80L, 140L, 0.92, 0.0, tier, null, List.of()
            ));
        }
        return summary(projectId, items);
    }

    private static String mapTripleToCapability(String relation) {
        if ("DEPENDS_ON".equals(relation) || "CAUSES".equals(relation) || "MITIGATES".equals(relation)) {
            return "multi_hop_kg";
        }
        if ("SUPERSEDED_BY".equals(relation)) {
            return "temporal_resolution";
        }
        return "flat_lookup";
    }
}
