package com.yangbin.yangbinaiagent.graph;

import com.yangbin.yangbinaiagent.memory.KnowledgeTriple;

import java.util.List;
import java.util.Map;

/**
 * Unified Dual-Graph Snapshot combining Knowledge Graph triples, Capability Graph telemetry,
 * and cross-layer Evidence -> Capability binding edges.
 */
public record DualGraphSnapshot(
        String schemaVersion,
        String projectId,
        int knowledgeTripleCount,
        int activeTripleCount,
        int supersededTripleCount,
        int capabilityNodeCount,
        int capabilityEdgeCount,
        int crossBindingCount,
        List<KnowledgeTriple> knowledgeTriples,
        List<CapabilityGraphNode> capabilityNodes,
        List<CapabilityGraphEdge> capabilityEdges,
        List<CrossLayerBinding> crossBindings,
        Map<String, Integer> relationCounts
) {
    public record CrossLayerBinding(
            String evidenceId,
            String knowledgeRelation,
            String capabilityNodeId,
            double weight
    ) {}
}
